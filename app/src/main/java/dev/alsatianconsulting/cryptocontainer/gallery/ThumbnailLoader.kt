package dev.alsatianconsulting.cryptocontainer.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

class Thumb(val bitmap: Bitmap, val isFull: Boolean, val durationMs: Long = 0L)

/**
 * Two-stage, memory-only thumbnail pipeline.
 *
 *  1. [loadQuick] – for JPEGs reads only the first 128 KiB and uses the embedded EXIF
 *     thumbnail: a whole screen of previews appears almost instantly, even over USB 2.0.
 *  2. [loadFull] – decodes a properly down-sampled image (or one video frame through
 *     random-access reads) and replaces the quick preview.
 *
 * Thumbnails are never written to disk: they are decrypted data and live only in this
 * in-memory LRU, which is wiped when the volume is locked.
 */
class ThumbnailLoader(private val reader: VolumeReader) {
    private val cache = object : LruCache<String, Thumb>(cacheBytes()) {
        override fun sizeOf(key: String, value: Thumb): Int = value.bitmap.allocationByteCount
    }
    private val quickGate = Semaphore(3)
    private val fullGate = Semaphore(2)

    fun peek(item: MediaItem): Thumb? = cache.get(item.cacheKey)

    suspend fun loadQuick(item: MediaItem, targetPx: Int): Thumb? {
        peek(item)?.let { return it }
        if (item.kind != MediaKind.IMAGE || !MediaTypes.isJpeg(item.name)) return null
        return withContext(Dispatchers.IO) {
            quickGate.withPermit {
                peek(item) ?: runCatching { quickJpeg(item, targetPx) }.getOrNull()?.also { cache.put(item.cacheKey, it) }
            }
        }
    }

    suspend fun loadFull(item: MediaItem, targetPx: Int): Thumb? {
        peek(item)?.takeIf { it.isFull }?.let { return it }
        return withContext(Dispatchers.IO) {
            fullGate.withPermit {
                peek(item)?.takeIf { it.isFull } ?: runCatching {
                    if (item.kind == MediaKind.IMAGE) fullImage(item, targetPx) else videoFrame(item, targetPx)
                }.getOrNull()?.also { cache.put(item.cacheKey, it) }
            }
        }
    }

    fun clear() { cache.evictAll() }

    // ── decoders ──────────────────────────────────────────────────────────

    private fun quickJpeg(item: MediaItem, targetPx: Int): Thumb? {
        val head = reader.readFully(item.path, 0, minOf(item.size, HEAD_BYTES.toLong()).toInt()) ?: return null
        val exif = ExifInterface(ByteArrayInputStream(head))
        if (!exif.hasThumbnail()) return null
        val bytes = exif.thumbnailBytes ?: return null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.RGB_565
        }) ?: return null
        val oriented = applyOrientation(bmp, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1))
        // A tiny embedded thumbnail is only "full" when the grid cell is small too.
        return Thumb(oriented, isFull = maxOf(oriented.width, oriented.height) >= targetPx)
    }

    private fun fullImage(item: MediaItem, targetPx: Int): Thumb? {
        if (item.size > MAX_IMAGE_BYTES) return null
        val data = reader.readFully(item.path, 0, item.size.toInt()) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= targetPx) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }) ?: return null
        val orientation = if (MediaTypes.isJpeg(item.name) || MediaTypes.extension(item.name).startsWith("he")) {
            runCatching { ExifInterface(ByteArrayInputStream(data)).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }
                .getOrDefault(1)
        } else 1
        return Thumb(shrink(applyOrientation(bmp, orientation), targetPx), isFull = true)
    }

    private fun videoFrame(item: MediaItem, targetPx: Int): Thumb? {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(VolumeMediaDataSource(reader, item.path, item.size))
            val duration = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val timeUs = minOf(1_000_000L, duration * 1000L / 10)
            var frame: Bitmap? = if (Build.VERSION.SDK_INT >= 27) {
                mmr.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, targetPx, targetPx)
            } else {
                mmr.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
            if (frame == null) frame = mmr.getFrameAtTime()
            return frame?.let { Thumb(shrink(it, targetPx), isFull = true, durationMs = duration) }
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun applyOrientation(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true).also { if (it !== src) src.recycle() }
    }

    private fun shrink(src: Bitmap, targetPx: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        val maxSide = targetPx * 3 / 2
        if (longest <= maxSide) return src
        val scale = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(src, (src.width * scale).toInt().coerceAtLeast(1),
            (src.height * scale).toInt().coerceAtLeast(1), true).also { if (it !== src) src.recycle() }
    }

    private companion object {
        const val HEAD_BYTES = 128 * 1024
        const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
        fun cacheBytes(): Int = minOf(64L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 6).toInt()
    }
}
