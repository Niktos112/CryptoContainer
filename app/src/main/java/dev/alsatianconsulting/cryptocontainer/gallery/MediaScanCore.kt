package dev.alsatianconsulting.cryptocontainer.gallery

/**
 * Breadth-first crawl of a volume collecting media files. Plain synchronous code so it can
 * be unit-tested; [GalleryController] runs it on a background thread.
 */
class MediaScanCore(
    private val reader: VolumeReader,
    private val isCancelled: () -> Boolean,
    private val batchSize: Int = 200,
    private val batchIntervalMs: Long = 300,
    private val clock: () -> Long = System::currentTimeMillis
) {
    class Result(val directories: Int, val unreadableDirs: Int, val found: Int, val cancelled: Boolean)

    companion object {
        private val skipDirs = setOf(
            "\$recycle.bin", "system volume information", ".trashes", ".spotlight-v100",
            ".fseventsd", "lost+found", ".thumbnails", ".thumbs", "\$extend", "\$recycle"
        )
        fun shouldSkipDir(name: String): Boolean {
            val n = name.lowercase()
            return n in skipDirs || n.startsWith(".trash-")
        }
    }

    fun scan(onBatch: (List<MediaItem>) -> Unit, onProgress: (dirs: Int, found: Int) -> Unit): Result {
        val queue = ArrayDeque<String>()
        queue.addLast("/")
        var dirs = 0; var bad = 0; var found = 0
        var pending = ArrayList<MediaItem>()
        var lastFlush = clock()

        fun flush() {
            if (pending.isNotEmpty()) { onBatch(pending); pending = ArrayList() }
            onProgress(dirs, found)
            lastFlush = clock()
        }

        while (queue.isNotEmpty()) {
            if (isCancelled()) { flush(); return Result(dirs, bad, found, true) }
            val dir = queue.removeFirst()
            val entries = reader.listDetailed(dir)
            dirs++
            if (entries == null) { bad++; continue }
            for (e in entries) {
                if (e.isDir) {
                    if (!shouldSkipDir(e.name)) queue.addLast(joinVolumePath(dir, e.name))
                    continue
                }
                val kind = MediaTypes.classify(e.name) ?: continue
                if (e.size <= 0L) continue
                pending.add(MediaItem(joinVolumePath(dir, e.name), e.name, dir, e.size, e.modifiedSec, kind))
                found++
            }
            if (pending.size >= batchSize || clock() - lastFlush >= batchIntervalMs) flush()
        }
        flush()
        return Result(dirs, bad, found, false)
    }
}
