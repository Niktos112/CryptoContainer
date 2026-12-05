package dev.alsatianconsulting.cryptocontainer.jni

object CryptoNative {
    init {
        System.loadLibrary("cryptocore")
    }

    external fun vcOpen(
        containerPath: String,
        password: ByteArray,
        pim: Int,
        hidden: Boolean,
        keyfilePaths: Array<String>,
        protectionPassword: ByteArray,
        protectionPim: Int
    ): Long
    external fun vcOpenFd(
        fd: Int,
        password: ByteArray,
        pim: Int,
        hidden: Boolean,
        readOnly: Boolean,
        keyfilePaths: Array<String>,
        protectionPassword: ByteArray,
        protectionPim: Int
    ): Long
    external fun vcClose(handle: Long)
    external fun vcList(handle: Long, path: String): Array<String>
    external fun vcReadFile(handle: Long, path: String, destPath: String): Int
    external fun vcWriteFile(handle: Long, path: String, srcPath: String): Int
    external fun vcMkdir(handle: Long, path: String): Int
    external fun vcDelete(handle: Long, path: String): Int
    external fun vcGetFsType(handle: Long): Int
    external fun vcIsReadOnly(handle: Long): Boolean
    external fun vcGetMountWarning(handle: Long): Int
    external fun vcRequestCancel()
    external fun vcClearCancel()
    external fun vcCreateVolume(
        containerPath: String,
        sizeBytes: Long,
        filesystem: String,
        algorithm: String,
        hash: String,
        pim: Int,
        password: ByteArray,
        keyfilePaths: Array<String>,
        hiddenSizeBytes: Long,
        hiddenPassword: ByteArray,
        hiddenKeyfilePaths: Array<String>,
        hiddenPim: Int,
        readOnly: Boolean
    ): Int
    external fun vcCreateVolumeFd(
        fd: Int,
        sizeBytes: Long,
        filesystem: String,
        algorithm: String,
        hash: String,
        pim: Int,
        password: ByteArray,
        keyfilePaths: Array<String>,
        hiddenSizeBytes: Long,
        hiddenPassword: ByteArray,
        hiddenKeyfilePaths: Array<String>,
        hiddenPim: Int,
        readOnly: Boolean
    ): Int
    /**
     * Open a VeraCrypt volume on a USB mass storage device.
     *
     * [sectorReader] must be a [dev.alsatianconsulting.cryptocontainer.usb.UsbMassStorage]
     * (readSectors / writeSectors / flush are called back via JNI).
     *
     * [volumeType]: 0 = standard/outer, 1 = hidden, 2 = auto-detect (standard, then hidden).
     * Hidden-volume protection is requested by passing a non-empty [protectionPassword]
     * and/or [protectionKeyfilePaths]; it only applies to a read/write standard volume.
     *
     * Returns a positive handle on success, or a negative error code on failure:
     *   -1001 = wrong password / not a VeraCrypt volume
     *   -1002 = wrong hidden-volume protection password
     */
    external fun vcOpenUsbDrive(
        sectorReader: Any,
        totalSectors: Long,
        sectorSize: Int,
        password: ByteArray,
        pim: Int,
        volumeType: Int,
        readOnly: Boolean,
        keyfilePaths: Array<String>,
        protectionPassword: ByteArray,
        protectionPim: Int,
        protectionKeyfilePaths: Array<String>
    ): Long

    /**
     * Detailed directory listing. Each entry is `"<d|f>\t<size>\t<mtimeEpochSec>\t<name>"`.
     * Returns null on error (an empty array is a genuinely empty folder).
     */
    external fun vcListDetailed(handle: Long, path: String): Array<String>?
    /** File size in bytes, or a negative errno. */
    external fun vcFileSize(handle: Long, path: String): Long
    /** Random-access read. Returns bytes copied (0 = EOF) or a negative errno. */
    external fun vcReadRange(handle: Long, path: String, offset: Long, dst: ByteArray, dstOffset: Int, length: Int): Int
    /** 0 = no hidden-volume protection, 1 = active, 2 = triggered (write was blocked). */
    external fun vcGetProtectionState(handle: Long): Int
    external fun vcIsHiddenVolume(handle: Long): Boolean
    /** Flush filesystem metadata and the USB device write cache. 0 on success. */
    external fun vcFlush(handle: Long): Int
}
