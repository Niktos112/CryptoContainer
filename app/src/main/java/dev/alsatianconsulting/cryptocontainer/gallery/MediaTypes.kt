package dev.alsatianconsulting.cryptocontainer.gallery

enum class MediaKind { IMAGE, VIDEO }

data class MediaItem(
    val path: String,        // absolute path inside the volume, e.g. "/DCIM/IMG_001.jpg"
    val name: String,
    val folder: String,      // parent folder path ("/" for the root)
    val size: Long,
    val modifiedSec: Long,
    val kind: MediaKind
) {
    /** Stable cache key: a changed file (size/mtime) never reuses an old thumbnail. */
    val cacheKey: String get() = "$path|$size|$modifiedSec"
}

object MediaTypes {
    private val images = mapOf(
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "jpe" to "image/jpeg", "png" to "image/png",
        "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp",
        "heic" to "image/heic", "heif" to "image/heif", "avif" to "image/avif"
    )
    private val videos = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime",
        "mkv" to "video/x-matroska", "webm" to "video/webm", "3gp" to "video/3gpp",
        "3g2" to "video/3gpp2", "avi" to "video/x-msvideo", "ts" to "video/mp2t",
        "mts" to "video/mp2t", "m2ts" to "video/mp2t", "mpg" to "video/mpeg", "mpeg" to "video/mpeg",
        "wmv" to "video/x-ms-wmv", "flv" to "video/x-flv"
    )

    fun extension(name: String): String = name.substringAfterLast('.', "").lowercase()

    fun classify(name: String): MediaKind? {
        // Skip macOS AppleDouble sidecars ("._IMG_0001.jpg"): they carry a media extension but are not media.
        if (name.startsWith("._")) return null
        val ext = extension(name)
        return when {
            ext in images -> MediaKind.IMAGE
            ext in videos -> MediaKind.VIDEO
            else -> null
        }
    }

    fun mimeFor(name: String): String {
        val ext = extension(name)
        return images[ext] ?: videos[ext] ?: "application/octet-stream"
    }

    fun isJpeg(name: String): Boolean = extension(name).let { it == "jpg" || it == "jpeg" || it == "jpe" }
}
