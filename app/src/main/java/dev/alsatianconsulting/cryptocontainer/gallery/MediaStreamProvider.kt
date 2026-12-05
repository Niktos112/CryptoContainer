package dev.alsatianconsulting.cryptocontainer.gallery

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.ProxyFileDescriptorCallback
import android.os.storage.StorageManager
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.OsConstants
import java.io.FileNotFoundException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Hands media players a content:// URI whose bytes are decrypted on demand.
 *
 * The player gets a seekable proxy file descriptor backed by [VolumeReader.readRange], so
 * playback starts immediately, seeking works, and **no decrypted copy is written to phone
 * storage**. Each URI holds an unguessable token; the provider is not exported and access is
 * only granted to the app the user picked. Everything is revoked when the volume locks.
 */
object MediaStreamRegistry {
    private class Entry(val item: MediaItem)

    private val entries = ConcurrentHashMap<String, Entry>()
    private val random = SecureRandom()
    @Volatile private var reader: VolumeReader? = null
    @Volatile var onActivity: (() -> Unit)? = null

    fun authority(context: Context) = "${context.packageName}.mediastream"

    fun attach(reader: VolumeReader) { this.reader = reader }

    /** Revoke every URI and detach from the volume (called on lock / unplug). */
    fun revokeAll() {
        reader = null
        entries.clear()
    }

    fun register(context: Context, item: MediaItem): Uri {
        val token = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        entries[token] = Entry(item)
        return Uri.Builder().scheme("content").authority(authority(context))
            .appendPath(token).appendPath(item.name).build()
    }

    internal fun lookup(uri: Uri): MediaItem? = uri.pathSegments.firstOrNull()?.let { entries[it]?.item }
    internal fun currentReader(): VolumeReader? = reader
}

class MediaStreamProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? = MediaStreamRegistry.lookup(uri)?.let { MediaTypes.mimeFor(it.name) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                       selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val item = MediaStreamRegistry.lookup(uri) ?: return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val row = cols.map { c ->
            when (c) {
                OpenableColumns.DISPLAY_NAME -> item.name
                OpenableColumns.SIZE -> item.size
                else -> null
            }
        }
        return MatrixCursor(cols).apply { addRow(row) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read-only")
        val item = MediaStreamRegistry.lookup(uri) ?: throw FileNotFoundException("expired")
        val reader = MediaStreamRegistry.currentReader() ?: throw FileNotFoundException("volume locked")
        val ctx = context ?: throw FileNotFoundException()
        val thread = HandlerThread("vc-media-stream").apply { start() }
        val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        return try {
            sm.openProxyFileDescriptor(ParcelFileDescriptor.MODE_READ_ONLY,
                StreamCallback(item, thread), Handler(thread.looper))
        } catch (t: Throwable) {
            thread.quit()
            throw FileNotFoundException(t.message)
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private class StreamCallback(private val item: MediaItem, private val thread: HandlerThread) :
        ProxyFileDescriptorCallback() {

        override fun onGetSize(): Long = item.size

        override fun onRead(offset: Long, size: Int, data: ByteArray): Int {
            val reader = MediaStreamRegistry.currentReader() ?: throw ErrnoException("onRead", OsConstants.EBADF)
            MediaStreamRegistry.onActivity?.invoke()
            var total = 0
            while (total < size) {
                val n = reader.readRange(item.path, offset + total, data, total, size - total)
                if (n < 0) throw ErrnoException("onRead", OsConstants.EIO)
                if (n == 0) break
                total += n
            }
            return total
        }

        override fun onRelease() { thread.quitSafely() }
    }
}
