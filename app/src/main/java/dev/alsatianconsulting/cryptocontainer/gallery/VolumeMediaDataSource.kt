package dev.alsatianconsulting.cryptocontainer.gallery

import android.media.MediaDataSource
import java.io.IOException

/**
 * Lets MediaMetadataRetriever pull a video frame straight out of the encrypted volume by
 * random access, so a thumbnail only costs the container header plus one keyframe instead of
 * decrypting the whole file. A small read window absorbs the retriever's many tiny reads.
 */
class VolumeMediaDataSource(
    private val reader: VolumeReader,
    private val path: String,
    private val fileSize: Long
) : MediaDataSource() {
    private val window = ByteArray(WINDOW)
    private var winStart = -1L
    private var winLen = 0

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= fileSize) return -1
        if (size == 0) return 0
        val want = minOf(size.toLong(), fileSize - position).toInt()
        if (want > WINDOW) return directRead(position, buffer, offset, want)
        if (winStart < 0 || position < winStart || position + want > winStart + winLen) {
            val n = reader.readRange(path, position, window, 0, minOf(WINDOW.toLong(), fileSize - position).toInt())
            if (n <= 0) throw IOException("read failed ($n)")
            winStart = position; winLen = n
        }
        val from = (position - winStart).toInt()
        val n = minOf(want, winLen - from)
        System.arraycopy(window, from, buffer, offset, n)
        return n
    }

    private fun directRead(position: Long, buffer: ByteArray, offset: Int, want: Int): Int {
        val n = reader.readRange(path, position, buffer, offset, want)
        if (n < 0) throw IOException("read failed ($n)")
        return if (n == 0) -1 else n
    }

    override fun getSize(): Long = fileSize
    override fun close() { winStart = -1; winLen = 0 }

    private companion object { const val WINDOW = 256 * 1024 }
}
