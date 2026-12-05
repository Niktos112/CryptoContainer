package dev.alsatianconsulting.cryptocontainer.gallery

/** One directory entry as reported by the native layer. */
data class VolEntry(
    val name: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedSec: Long
)

/**
 * Read-only, thread-safe view of a mounted volume's filesystem. Everything the media
 * gallery and the streaming provider need, and nothing that writes.
 */
interface VolumeReader {
    /** Directory listing with sizes and times, or null if the folder could not be read. */
    fun listDetailed(path: String): List<VolEntry>?

    /** File size in bytes, or a negative value on error. */
    fun fileSize(path: String): Long

    /**
     * Reads up to [length] bytes at [offset] into [dst] at [dstOffset].
     * Returns the number of bytes read, 0 at end of file, or a negative value on error.
     */
    fun readRange(path: String, offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int
}

/** Parses `"<d|f>\t<size>\t<mtime>\t<name>"`; returns null for malformed lines. */
fun parseDetailedEntry(line: String?): VolEntry? {
    if (line == null) return null
    val parts = line.split('\t', limit = 4)
    if (parts.size != 4 || parts[3].isEmpty()) return null
    val isDir = when (parts[0]) { "d" -> true; "f" -> false; else -> return null }
    return VolEntry(
        name = parts[3],
        isDir = isDir,
        size = parts[1].toLongOrNull() ?: 0L,
        modifiedSec = parts[2].toLongOrNull() ?: 0L
    )
}

fun joinVolumePath(dir: String, name: String): String =
    if (dir == "/" || dir.isEmpty()) "/$name" else "$dir/$name"

/** Reads exactly [length] bytes (fewer only at EOF). Returns the data or null on I/O error. */
fun VolumeReader.readFully(path: String, offset: Long, length: Int): ByteArray? {
    if (length <= 0) return ByteArray(0)
    val buf = ByteArray(length)
    var total = 0
    while (total < length) {
        val n = readRange(path, offset + total, buf, total, length - total)
        if (n < 0) return null
        if (n == 0) break
        total += n
    }
    return if (total == length) buf else buf.copyOf(total)
}
