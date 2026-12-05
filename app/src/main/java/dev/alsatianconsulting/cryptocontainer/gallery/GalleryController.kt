package dev.alsatianconsulting.cryptocontainer.gallery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class ScanState(
    val running: Boolean = false,
    val directories: Int = 0,
    val found: Int = 0,
    val unreadableDirs: Int = 0,
    val finished: Boolean = false
)

/**
 * Per-mount gallery state: the media index, the scan, and the thumbnail cache. Created when
 * a volume is mounted and shut down (all memory wiped) when it is locked or unplugged, so
 * the index survives switching between "Files" and "Gallery" but never outlives the mount.
 */
class GalleryController(val reader: VolumeReader) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scanJob: Job? = null

    val thumbnails = ThumbnailLoader(reader)

    private val _items = MutableStateFlow<List<MediaItem>>(emptyList())
    val items: StateFlow<List<MediaItem>> = _items
    private val _scan = MutableStateFlow(ScanState())
    val scan: StateFlow<ScanState> = _scan

    fun startScan(force: Boolean = false) {
        if (scanJob?.isActive == true) return
        if (!force && _scan.value.finished) return
        scanJob?.cancel()
        val acc = ArrayList<MediaItem>()
        _items.value = emptyList()
        _scan.value = ScanState(running = true)
        scanJob = scope.launch {
            val core = MediaScanCore(reader, isCancelled = { !isActive })
            val result = core.scan(
                onBatch = { batch -> acc.addAll(batch); _items.value = ArrayList(acc) },
                onProgress = { dirs, found -> _scan.value = _scan.value.copy(running = true, directories = dirs, found = found) }
            )
            _scan.value = ScanState(
                running = false, directories = result.directories, found = result.found,
                unreadableDirs = result.unreadableDirs, finished = !result.cancelled
            )
        }
    }

    fun shutdown() {
        scope.cancel()
        thumbnails.clear()
        _items.value = emptyList()
        _scan.value = ScanState()
    }
}
