package dev.alsatianconsulting.cryptocontainer.usb

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import dev.alsatianconsulting.cryptocontainer.gallery.GalleryController
import dev.alsatianconsulting.cryptocontainer.gallery.MediaStreamRegistry
import dev.alsatianconsulting.cryptocontainer.gallery.VolEntry
import dev.alsatianconsulting.cryptocontainer.gallery.VolumeReader
import dev.alsatianconsulting.cryptocontainer.gallery.parseDetailedEntry
import dev.alsatianconsulting.cryptocontainer.jni.CryptoNative
import dev.alsatianconsulting.cryptocontainer.util.InactivityTimer
import dev.alsatianconsulting.cryptocontainer.util.charArrayToUtf8Bytes
import dev.alsatianconsulting.cryptocontainer.util.secureDelete
import dev.alsatianconsulting.cryptocontainer.util.stageUrisToCacheFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val ACTION_USB_PERMISSION = "dev.alsatianconsulting.cryptocontainer.USB_PERMISSION"

enum class UsbVolumeType(val nativeCode: Int) { STANDARD(0), HIDDEN(1), AUTO(2) }

/** What the user asked for when unlocking. Secrets are CharArrays and are wiped after use. */
class UsbMountOptions(
    val volumeType: UsbVolumeType = UsbVolumeType.AUTO,
    val pim: Int = 0,
    /** Default is read-only: nothing can be modified or damaged unless the user opts in. */
    val readOnly: Boolean = true,
    val keyfileUris: List<String> = emptyList(),
    /** Protect a hidden volume while the outer volume is mounted read/write. */
    val protectionPassword: CharArray? = null,
    val protectionPim: Int = 0,
    val protectionKeyfileUris: List<String> = emptyList()
) {
    val protectsHiddenVolume: Boolean
        get() = !readOnly && volumeType != UsbVolumeType.HIDDEN &&
            (!(protectionPassword?.isEmpty() ?: true) || protectionKeyfileUris.isNotEmpty())
}

enum class HiddenProtection { NONE, ACTIVE, TRIGGERED }

sealed interface UsbDriveState {
    object Idle : UsbDriveState
    // _permTick increments each time permission is granted, forcing Compose to reread
    // hasPermission even though device/name haven't changed.
    data class DeviceAttached(val device: UsbDevice, val name: String, val _permTick: Int = 0) : UsbDriveState
    object Unlocking : UsbDriveState
    data class Mounted(
        val device: UsbDevice,
        val handle: Long,
        val blockCount: Long,
        val blockSize: Int,
        val label: String,
        /** What was actually opened (matters for auto-detect). */
        val hidden: Boolean = false,
        val readOnly: Boolean = false,
        val protection: HiddenProtection = HiddenProtection.NONE
    ) : UsbDriveState
    data class Error(val message: String) : UsbDriveState
}

class UsbDriveManager(private val context: Context) {

    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<UsbDriveState>(UsbDriveState.Idle)
    val state: StateFlow<UsbDriveState> = _state

    /** One-off message after a lock/unplug, e.g. "Safe to remove". */
    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice
    fun clearNotice() { _notice.value = null }

    @Volatile private var massStorage: UsbMassStorage? = null
    @Volatile private var currentHandle: Long = 0L
    private var teardown: Job? = null

    /** Media index + thumbnails for the mounted drive; null while nothing is mounted. */
    @Volatile var gallery: GalleryController? = null
        private set

    private val inactivity = InactivityTimer(scope, timeoutMs = 10 * 60 * 1000L) {
        if (currentHandle != 0L) {
            close()
            _notice.value = "Drive locked after 10 minutes of inactivity."
        }
    }
    @Volatile private var lastTouch = 0L
    /** Reset the auto-lock timer; throttled so streaming reads stay cheap. */
    fun touch() {
        val now = System.currentTimeMillis()
        if (now - lastTouch > 5_000L) { lastTouch = now; inactivity.ping() }
    }

    // ── Device lifecycle ─────────────────────────────────────────────────────

    fun onDeviceAttached(device: UsbDevice) {
        val isMassStorage = (0 until device.interfaceCount).any {
            device.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
        }
        if (!isMassStorage) return
        if (_state.value is UsbDriveState.Mounted || _state.value is UsbDriveState.Unlocking) return
        _state.value = UsbDriveState.DeviceAttached(
            device = device,
            name   = device.productName ?: "USB Drive"
        )
        // Auto-request permission so the user only sees the OS dialog, not a button
        if (!usbManager.hasPermission(device)) {
            requestPermission(device)
        }
    }

    /** Call after the OS permission dialog grants access. Increments the tick so
     *  Compose recomposes and reads hasPermission() = true. */
    fun onPermissionGranted(device: UsbDevice) {
        val current = _state.value
        if (current is UsbDriveState.DeviceAttached && current.device == device) {
            _state.value = current.copy(_permTick = current._permTick + 1)
        } else {
            onDeviceAttached(device)
        }
    }

    fun onDeviceDetached(device: UsbDevice) {
        when (val s = _state.value) {
            is UsbDriveState.Mounted -> if (s.device == device) {
                // Pulled without locking: stop all I/O at once (no use of a dead connection),
                // tear down natively, and tell the user the drive may be inconsistent.
                massStorage?.markDetached()
                val wasWritable = !s.readOnly
                close()
                _state.value = UsbDriveState.Error(
                    if (wasWritable)
                        "The drive was removed while it was unlocked. Recent changes may not have been " +
                        "saved; run a filesystem check on a computer before relying on it."
                    else "The drive was removed."
                )
            }
            is UsbDriveState.DeviceAttached -> if (s.device == device) _state.value = UsbDriveState.Idle
            else -> Unit
        }
    }

    /** Scan for USB mass storage devices already connected at startup. */
    fun checkExistingDevices() {
        usbManager.deviceList.values.forEach { onDeviceAttached(it) }
    }

    // ── Permission ───────────────────────────────────────────────────────────

    fun hasPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

    fun requestPermission(device: UsbDevice) {
        // API 34+ forbids FLAG_MUTABLE with an *implicit* Intent.
        // UsbManager adds EXTRA_PERMISSION_GRANTED to the returned intent, so the
        // PendingIntent must remain mutable.  Making the Intent explicit (setPackage)
        // satisfies the Android 14 requirement while keeping mutability.
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE
        } else {
            0
        }
        val pi = PendingIntent.getBroadcast(
            context, 0,
            Intent(ACTION_USB_PERMISSION).apply { setPackage(context.packageName) },
            flags
        )
        usbManager.requestPermission(device, pi)
    }

    // ── Mount ────────────────────────────────────────────────────────────────

    /**
     * Unlock the drive. [password] and [options]' protection password are wiped before this
     * returns, success or not. Returns 0 on success, a negative code otherwise (the reason is
     * published as [UsbDriveState.Error]).
     */
    suspend fun mount(device: UsbDevice, password: CharArray, options: UsbMountOptions): Int =
        withContext(Dispatchers.IO) {
            teardown?.join()   // never reuse the device while a previous unmount is still flushing
            _state.value = UsbDriveState.Unlocking

            val staged = mutableListOf<java.io.File>()
            val passwordBytes = charArrayToUtf8Bytes(password)
            val protectionBytes = options.protectionPassword?.let { charArrayToUtf8Bytes(it) } ?: ByteArray(0)
            try {
                val keyfiles = stageUrisToCacheFiles(context, options.keyfileUris, "vc-keyfiles", "keyfile")
                    ?: return@withContext fail("Could not read the keyfiles", -1003)
                staged += keyfiles
                val protKeyfiles = stageUrisToCacheFiles(context, options.protectionKeyfileUris, "vc-keyfiles", "pkeyfile")
                    ?: return@withContext fail("Could not read the protection keyfiles", -1003)
                staged += protKeyfiles

                val ms = UsbMassStorage.open(usbManager, device)
                    ?: return@withContext fail(
                        "Cannot open the USB drive. Make sure a disk is inserted and ready, then replug it.", -1)

                val handle = try {
                    CryptoNative.vcOpenUsbDrive(
                        sectorReader = ms,
                        totalSectors = ms.blockCount,
                        sectorSize = ms.blockSize,
                        password = passwordBytes,
                        pim = options.pim,
                        volumeType = options.volumeType.nativeCode,
                        readOnly = options.readOnly,
                        keyfilePaths = keyfiles.map { it.absolutePath }.toTypedArray(),
                        protectionPassword = protectionBytes,
                        protectionPim = options.protectionPim,
                        protectionKeyfilePaths = protKeyfiles.map { it.absolutePath }.toTypedArray()
                    )
                } catch (t: Throwable) { 0L }

                if (handle <= 0L) {
                    ms.close()
                    return@withContext fail(
                        when (handle) {
                            -1001L -> "Wrong password, PIM or keyfiles, or this is not a VeraCrypt volume" +
                                when (options.volumeType) {
                                    UsbVolumeType.HIDDEN -> " (hidden volume selected)."
                                    UsbVolumeType.STANDARD -> " (outer volume selected)."
                                    UsbVolumeType.AUTO -> "."
                                }
                            -1002L -> "Wrong hidden-volume protection password or keyfiles. " +
                                "The drive was NOT unlocked, so nothing could be damaged."
                            0L -> "Unlocked, but the filesystem could not be mounted (unsupported or damaged)."
                            else -> "Failed to open drive (code $handle)"
                        },
                        handle.toInt().coerceAtMost(-1)
                    )
                }

                massStorage = ms
                currentHandle = handle
                val reader = ManagerReader(handle)
                gallery = GalleryController(reader)
                MediaStreamRegistry.attach(reader)
                MediaStreamRegistry.onActivity = { touch() }
                touch()
                _state.value = UsbDriveState.Mounted(
                    device = device, handle = handle,
                    blockCount = ms.blockCount, blockSize = ms.blockSize,
                    label = device.productName ?: "USB Drive",
                    hidden = CryptoNative.vcIsHiddenVolume(handle),
                    readOnly = CryptoNative.vcIsReadOnly(handle),
                    protection = protectionOf(handle)
                )
                0
            } finally {
                passwordBytes.fill(0); protectionBytes.fill(0)
                password.fill('\u0000'); options.protectionPassword?.fill('\u0000')
                staged.forEach { secureDelete(it) }
            }
        }

    private fun fail(message: String, code: Int): Int {
        _state.value = UsbDriveState.Error(message)
        return code
    }

    private fun protectionOf(handle: Long): HiddenProtection = when (CryptoNative.vcGetProtectionState(handle)) {
        1 -> HiddenProtection.ACTIVE
        2 -> HiddenProtection.TRIGGERED
        else -> HiddenProtection.NONE
    }

    /** Re-read the hidden-volume-protection latch after writes and publish it to the UI. */
    private fun refreshProtection() {
        val s = _state.value as? UsbDriveState.Mounted ?: return
        if (s.handle != currentHandle) return
        val p = protectionOf(s.handle)
        if (p != s.protection) _state.value = s.copy(protection = p)
    }

    // ── Filesystem operations (file browser) ──────────────────────────────

    fun list(path: String): Array<String> =
        if (currentHandle > 0L) CryptoNative.vcList(currentHandle, path) else emptyArray()

    fun readFile(path: String, destPath: String): Int {
        touch()
        return if (currentHandle > 0L) CryptoNative.vcReadFile(currentHandle, path, destPath) else -1
    }

    fun writeFile(path: String, srcPath: String): Int {
        touch()
        val h = currentHandle
        if (h <= 0L) return -1
        val rc = CryptoNative.vcWriteFile(h, path, srcPath)
        if (rc == 0) CryptoNative.vcFlush(h)      // push it to the medium, not just the drive's cache
        refreshProtection()
        return rc
    }

    fun mkdir(path: String): Int {
        touch()
        val h = currentHandle
        if (h <= 0L) return -1
        return CryptoNative.vcMkdir(h, path).also { refreshProtection() }
    }

    fun delete(path: String): Int {
        touch()
        val h = currentHandle
        if (h <= 0L) return -1
        return CryptoNative.vcDelete(h, path).also { refreshProtection() }
    }

    fun isReadOnly(): Boolean =
        currentHandle > 0L && CryptoNative.vcIsReadOnly(currentHandle)

    /** Read-only view used by the gallery and the media streaming provider. */
    val reader: VolumeReader? get() = currentHandle.takeIf { it > 0L }?.let { ManagerReader(it) }

    private inner class ManagerReader(private val h: Long) : VolumeReader {
        private fun live() = currentHandle == h

        override fun listDetailed(path: String): List<VolEntry>? {
            if (!live()) return null
            touch()
            val raw = CryptoNative.vcListDetailed(h, path) ?: return null
            return raw.mapNotNull { parseDetailedEntry(it) }
        }

        override fun fileSize(path: String): Long = if (live()) CryptoNative.vcFileSize(h, path) else -1L

        override fun readRange(path: String, offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int =
            if (live()) CryptoNative.vcReadRange(h, path, offset, dst, dstOffset, length) else -9
    }

    // ── Unmount ───────────────────────────────────────────────────────────

    /**
     * Safe unmount. The UI updates immediately; the slow part (waiting for in-flight reads,
     * flushing filesystem metadata and the drive's write cache, wiping caches) runs in the
     * background and ends with a "safe to remove" notice, or a warning if the flush failed.
     */
    fun close() {
        val h = currentHandle
        val ms = massStorage
        currentHandle = 0L           // new operations now fail fast
        massStorage = null
        inactivity.cancel()
        MediaStreamRegistry.revokeAll()
        gallery?.shutdown()
        gallery = null
        _state.value = UsbDriveState.Idle

        teardown = scope.launch {
            var flushed = true
            if (h != 0L) {
                if (ms != null && !ms.isDetached()) flushed = CryptoNative.vcFlush(h) == 0
                try { CryptoNative.vcClose(h) } catch (_: Throwable) {}   // waits for in-flight reads
                if (ms != null && !ms.isDetached()) flushed = ms.flush() && flushed
            }
            ms?.close()
            secureDelete(context.cacheDir.resolve("usb-export"))
            secureDelete(context.cacheDir.resolve("usb-import-tmp"))
            if (h != 0L && _notice.value == null) {
                _notice.value = if (flushed) "Drive locked. It is safe to unplug."
                else "Drive locked, but writing to it may not have finished. Wait a moment before unplugging."
            }
            if (_state.value is UsbDriveState.Idle) checkExistingDevices()
        }
    }
}
