package dev.alsatianconsulting.cryptocontainer.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

/**
 * USB Mass Storage Bulk-Only Transport (BOT) + SCSI driver providing sector-level access
 * to a USB drive without root.
 *
 * [readSectors], [writeSectors] and [flush] are called from native code (JNI). They never
 * throw: any failure is reported as null / false, because a Java exception left pending
 * inside a JNI callback would corrupt the native caller.
 *
 * All access is serialised by an internal lock. Reads go through a read-ahead cache of
 * encrypted sectors (see [SectorReadCache]).
 */
class UsbMassStorage private constructor(
    private val connection: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val bulkIn: UsbEndpoint,
    private val bulkOut: UsbEndpoint,
    val blockCount: Long,
    val blockSize: Int,
    private val lun: Int = 0
) : AutoCloseable {

    private val lock = Any()
    private var cbwTag = 1
    @Volatile private var closed = false
    private var maxXferBytes = MAX_XFER_BYTES
    private val useCdb16 = blockCount > 0xFFFFFFFFL

    /** Last SCSI sense key from a failed command (0x07 = DATA PROTECT / write-protected). */
    @Volatile var lastSenseKey: Int = 0
        private set

    private val cache = SectorReadCache(blockSize, blockCount) { lba, count -> rawRead(lba, count) }

    companion object {
        private const val CBW_SIGNATURE = 0x43425355  // "USBC"
        private const val CSW_SIGNATURE = 0x53425355  // "USBS"
        private const val CBW_SIZE = 31
        private const val CSW_SIZE = 13
        private const val TIMEOUT_MS = 5000
        private const val MAX_XFER_BYTES = 128 * 1024
        private const val FALLBACK_XFER_BYTES = 32 * 1024
        private const val CMD_RETRIES = 3

        /** Open a mass-storage device. Returns null if incompatible or the drive never becomes ready. */
        fun open(manager: UsbManager, device: UsbDevice): UsbMassStorage? {
            val iface = (0 until device.interfaceCount)
                .map { device.getInterface(it) }
                .firstOrNull {
                    it.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE &&
                    it.interfaceSubclass == 6 &&
                    it.interfaceProtocol == 0x50
                } ?: return null
            val eps = (0 until iface.endpointCount).map { iface.getEndpoint(it) }
            val bulkIn = eps.firstOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN
            } ?: return null
            val bulkOut = eps.firstOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT
            } ?: return null

            val conn = manager.openDevice(device) ?: return null
            if (!conn.claimInterface(iface, true)) {
                conn.close()
                return null
            }
            return try {
                val probe = UsbMassStorage(conn, iface, bulkIn, bulkOut, blockCount = 0, blockSize = 512)
                if (!probe.waitUntilReady()) {
                    conn.releaseInterface(iface); conn.close(); return null
                }
                val cap = probe.readCapacity()
                if (cap == null) {
                    conn.releaseInterface(iface); conn.close(); return null
                }
                UsbMassStorage(conn, iface, bulkIn, bulkOut, blockCount = cap.first + 1L, blockSize = cap.second)
            } catch (t: Throwable) {
                try { conn.close() } catch (_: Throwable) {}
                null
            }
        }
    }

    // ── API used by native code ───────────────────────────────────────────

    /** Read [count] sectors at [lba]. Returns count*blockSize bytes, or null on error. */
    fun readSectors(lba: Long, count: Int): ByteArray? = try {
        synchronized(lock) { if (closed) null else cache.read(lba, count) }
    } catch (_: Throwable) { null }

    /** Write sector-aligned [data] at [lba]. */
    fun writeSectors(lba: Long, data: ByteArray): Boolean = try {
        synchronized(lock) {
            if (closed || data.size % blockSize != 0 || lba < 0 ||
                lba + data.size / blockSize > blockCount) false
            else rawWrite(lba, data).also { ok -> if (ok) cache.onWrite(lba, data) }
        }
    } catch (_: Throwable) { false }

    /** SCSI SYNCHRONIZE CACHE: make the drive commit its internal write cache to the medium. */
    fun flush(): Boolean = try {
        synchronized(lock) {
            if (closed) false else {
                val cdb = ByteArray(10).also { it[0] = 0x35 }
                // Drives that do not implement the command are not an error.
                execute(cdb, ByteArray(0), dataIn = false) || lastSenseKey == 0x05
            }
        }
    } catch (_: Throwable) { false }

    /** The physical device is gone: fail all further I/O immediately. */
    fun markDetached() { detached = true; closed = true }
    fun isDetached(): Boolean = detached
    @Volatile private var detached = false

    // ── Raw I/O (lock held by callers) ────────────────────────────────────

    private fun rawRead(lba: Long, count: Int): ByteArray? {
        val buf = ByteArray(count * blockSize)
        var done = 0
        while (done < count) {
            val batch = minOf(count - done, maxXferBytes / blockSize).coerceAtLeast(1)
            val chunk = ByteArray(batch * blockSize)
            var ok = execute(rwCdb(false, lba + done, batch), chunk, dataIn = true)
            if (!ok && maxXferBytes > FALLBACK_XFER_BYTES) {
                // Some drives reject large transfers; degrade once and carry on.
                maxXferBytes = FALLBACK_XFER_BYTES
                return rawRead(lba, count)
            }
            if (!ok) return null
            System.arraycopy(chunk, 0, buf, done * blockSize, chunk.size)
            done += batch
        }
        return buf
    }

    private fun rawWrite(lba: Long, data: ByteArray): Boolean {
        val total = data.size / blockSize
        var done = 0
        while (done < total) {
            val batch = minOf(total - done, maxXferBytes / blockSize).coerceAtLeast(1)
            val chunk = data.copyOfRange(done * blockSize, (done + batch) * blockSize)
            if (!execute(rwCdb(true, lba + done, batch), chunk, dataIn = false)) return false
            done += batch
        }
        return true
    }

    private fun rwCdb(write: Boolean, lba: Long, count: Int): ByteArray {
        return if (useCdb16 || lba + count > 0xFFFFFFFFL) {
            ByteArray(16).also {
                it[0] = if (write) 0x8A.toByte() else 0x88.toByte()
                for (i in 0 until 8) it[2 + i] = (lba ushr (56 - 8 * i)).toByte()
                for (i in 0 until 4) it[10 + i] = (count ushr (24 - 8 * i)).toByte()
            }
        } else {
            ByteArray(10).also {
                it[0] = if (write) 0x2A else 0x28
                for (i in 0 until 4) it[2 + i] = (lba ushr (24 - 8 * i)).toByte()
                it[7] = (count ushr 8).toByte()
                it[8] = count.toByte()
            }
        }
    }

    private fun readCapacity(): Pair<Long, Int>? {
        val buf = ByteArray(8)
        val cdb10 = ByteArray(10).also { it[0] = 0x25 }
        if (!execute(cdb10, buf, dataIn = true)) return null
        var last = beLong(buf, 0, 4)
        var blk = beLong(buf, 4, 4).toInt()
        if (last == 0xFFFFFFFFL) {   // drive larger than 2 TiB: use READ CAPACITY(16)
            val b16 = ByteArray(32)
            val cdb16 = ByteArray(16).also { it[0] = 0x9E.toByte(); it[1] = 0x10; it[13] = 32 }
            if (!execute(cdb16, b16, dataIn = true)) return null
            last = beLong(b16, 0, 8)
            blk = beLong(b16, 8, 4).toInt()
        }
        if (blk <= 0 || last < 0) return null
        return last to blk
    }

    /** TEST UNIT READY with retries: spinning-up disks and fresh sticks report NOT READY / UNIT ATTENTION first. */
    private fun waitUntilReady(): Boolean {
        repeat(12) {
            if (executeOnce(ByteArray(6), ByteArray(0), dataIn = false) == 0) return true
            requestSense()
            try { Thread.sleep(400) } catch (_: InterruptedException) { return false }
        }
        return false
    }

    // ── BOT transport ─────────────────────────────────────────────────────

    /** Run a command with sense-aware retries and BOT reset recovery. */
    private fun execute(cdb: ByteArray, data: ByteArray, dataIn: Boolean): Boolean {
        for (attempt in 0 until CMD_RETRIES) {
            if (closed) return false
            when (executeOnce(cdb, data, dataIn)) {
                0 -> return true
                1 -> {   // CHECK CONDITION
                    val key = requestSense()
                    lastSenseKey = key
                    // NOT READY (2) / UNIT ATTENTION (6) are transient; everything else is final.
                    if (key != 0x02 && key != 0x06) return false
                    try { Thread.sleep(150L * (attempt + 1)) } catch (_: InterruptedException) { return false }
                }
                else -> if (!resetRecovery()) return false
            }
        }
        return false
    }

    /** Returns CSW status (0 ok, 1 failed, 2 phase error) or -1 on transport error. */
    private fun executeOnce(cdb: ByteArray, data: ByteArray, dataIn: Boolean): Int {
        val tag = cbwTag++
        val cbw = ByteArray(CBW_SIZE)
        putLE(cbw, 0, CBW_SIGNATURE); putLE(cbw, 4, tag); putLE(cbw, 8, data.size)
        cbw[12] = if (dataIn) 0x80.toByte() else 0x00
        cbw[13] = lun.toByte()
        cbw[14] = cdb.size.toByte()
        System.arraycopy(cdb, 0, cbw, 15, cdb.size)

        if (connection.bulkTransfer(bulkOut, cbw, CBW_SIZE, TIMEOUT_MS) != CBW_SIZE) return -1

        if (data.isNotEmpty()) {
            val ep = if (dataIn) bulkIn else bulkOut
            var done = 0
            while (done < data.size) {
                val chunk = minOf(data.size - done, ep.maxPacketSize * 64)
                val n = connection.bulkTransfer(ep, data, done, chunk, TIMEOUT_MS)
                if (n < 0) {
                    clearHalt(ep)   // STALL: clear it, then the CSW still has to be read
                    break
                }
                done += n
                if (n == 0) break
            }
        }

        val csw = ByteArray(CSW_SIZE)
        var n = connection.bulkTransfer(bulkIn, csw, CSW_SIZE, TIMEOUT_MS)
        if (n != CSW_SIZE) {   // one retry after clearing a stalled IN endpoint
            clearHalt(bulkIn)
            n = connection.bulkTransfer(bulkIn, csw, CSW_SIZE, TIMEOUT_MS)
            if (n != CSW_SIZE) return -1
        }
        if (getLE(csw, 0) != CSW_SIGNATURE || getLE(csw, 4) != tag) return 2
        return csw[12].toInt() and 0xFF
    }

    /** REQUEST SENSE; returns the sense key (0 if it could not be read). */
    private fun requestSense(): Int {
        val buf = ByteArray(18)
        val cdb = ByteArray(6).also { it[0] = 0x03; it[4] = 18 }
        return if (executeOnce(cdb, buf, dataIn = true) == 0) buf[2].toInt() and 0x0F else 0
    }

    private fun clearHalt(ep: UsbEndpoint) {
        connection.controlTransfer(0x02, 0x01, 0, ep.address, null, 0, TIMEOUT_MS)
    }

    /** Bulk-Only Mass Storage Reset (class request 0xFF) followed by clearing both halts. */
    private fun resetRecovery(): Boolean {
        val r = connection.controlTransfer(0x21, 0xFF, 0, iface.id, null, 0, TIMEOUT_MS)
        if (r < 0) return false
        clearHalt(bulkIn); clearHalt(bulkOut)
        return true
    }

    override fun close() {
        synchronized(lock) {
            if (closed && !connectionOpen) return
            closed = true
            cache.clear()
        }
        connectionOpen = false
        try { connection.releaseInterface(iface) } catch (_: Throwable) {}
        try { connection.close() } catch (_: Throwable) {}
    }

    @Volatile private var connectionOpen = true

    // ── helpers ───────────────────────────────────────────────────────────

    private fun beLong(b: ByteArray, off: Int, len: Int): Long {
        var v = 0L
        for (i in 0 until len) v = (v shl 8) or (b[off + i].toLong() and 0xFF)
        return v
    }
    private fun getLE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
    private fun putLE(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v ushr 8).toByte()
        b[off + 2] = (v ushr 16).toByte(); b[off + 3] = (v ushr 24).toByte()
    }
}
