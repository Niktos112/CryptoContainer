package dev.alsatianconsulting.cryptocontainer.usb

/**
 * Small LRU read-ahead cache of *encrypted* device sectors.
 *
 * A USB bulk-only transaction costs far more than the 512 bytes a filesystem driver
 * usually asks for, and FAT/NTFS/exFAT metadata walks issue thousands of tiny reads.
 * Small reads are therefore served from aligned chunks fetched in one transaction.
 * Large reads bypass the cache. Only ciphertext is cached, never plaintext.
 *
 * Not thread-safe: the owner must serialise access.
 */
class SectorReadCache(
    private val blockSize: Int,
    private val totalBlocks: Long,
    chunkBytes: Int = 128 * 1024,
    maxBytes: Int = 8 * 1024 * 1024,
    private val loader: (lba: Long, count: Int) -> ByteArray?
) {
    private val chunkBlocks: Int = maxOf(1, chunkBytes / blockSize)
    private val bypassBlocks: Int = maxOf(1, chunkBlocks / 2)
    private val maxChunks: Int = maxOf(2, maxBytes / (chunkBlocks * blockSize))
    private val chunks = object : LinkedHashMap<Long, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
            size > maxChunks
    }

    var hits = 0L; private set
    var misses = 0L; private set

    fun read(lba: Long, count: Int): ByteArray? {
        if (count <= 0) return ByteArray(0)
        if (lba < 0 || lba + count > totalBlocks) return null
        if (count >= bypassBlocks) return loader(lba, count)

        val out = ByteArray(count * blockSize)
        val firstChunk = lba / chunkBlocks
        val lastChunk = (lba + count - 1) / chunkBlocks
        for (ci in firstChunk..lastChunk) {
            val chunk = chunkAt(ci) ?: return null
            val chunkStart = ci * chunkBlocks
            val from = maxOf(lba, chunkStart)
            val to = minOf(lba + count, chunkStart + chunk.size / blockSize)
            if (to <= from) return null
            System.arraycopy(
                chunk, ((from - chunkStart) * blockSize).toInt(),
                out, ((from - lba) * blockSize).toInt(),
                ((to - from) * blockSize).toInt()
            )
        }
        return out
    }

    /** Keep cached chunks coherent with a write that has just succeeded. */
    fun onWrite(lba: Long, data: ByteArray) {
        val count = data.size / blockSize
        if (count <= 0) return
        val firstChunk = lba / chunkBlocks
        val lastChunk = (lba + count - 1) / chunkBlocks
        for (ci in firstChunk..lastChunk) {
            val chunk = chunks[ci] ?: continue
            val chunkStart = ci * chunkBlocks
            val from = maxOf(lba, chunkStart)
            val to = minOf(lba + count, chunkStart + chunk.size / blockSize)
            if (to <= from) continue
            System.arraycopy(
                data, ((from - lba) * blockSize).toInt(),
                chunk, ((from - chunkStart) * blockSize).toInt(),
                ((to - from) * blockSize).toInt()
            )
        }
    }

    fun clear() {
        chunks.values.forEach { it.fill(0) }
        chunks.clear()
    }

    private fun chunkAt(index: Long): ByteArray? {
        chunks[index]?.let { hits++; return it }
        misses++
        val start = index * chunkBlocks
        val n = minOf(chunkBlocks.toLong(), totalBlocks - start).toInt()
        if (n <= 0) return null
        val data = loader(start, n) ?: return null
        if (data.size != n * blockSize) return null
        chunks[index] = data
        return data
    }
}
