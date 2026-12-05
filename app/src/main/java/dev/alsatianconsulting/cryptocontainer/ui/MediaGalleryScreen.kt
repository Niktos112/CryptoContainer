package dev.alsatianconsulting.cryptocontainer.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.ViewModule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import dev.alsatianconsulting.cryptocontainer.gallery.GalleryController
import dev.alsatianconsulting.cryptocontainer.gallery.MediaItem
import dev.alsatianconsulting.cryptocontainer.gallery.MediaKind
import dev.alsatianconsulting.cryptocontainer.gallery.MediaStreamRegistry
import dev.alsatianconsulting.cryptocontainer.gallery.MediaTypes
import dev.alsatianconsulting.cryptocontainer.gallery.Thumb
import dev.alsatianconsulting.cryptocontainer.gallery.VolumeReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class KindFilter { ALL, IMAGE, VIDEO }
private enum class SortMode(val label: String, val byDate: Boolean) {
    NEWEST("Newest first", true), OLDEST("Oldest first", true),
    NAME("Name", false), SIZE("Largest first", false)
}

private sealed interface GridEntry {
    data class Header(val title: String) : GridEntry
    data class Media(val item: MediaItem) : GridEntry
}

private val monthFormat = DateTimeFormatter.ofPattern("LLLL yyyy", Locale.getDefault())

private fun buildEntries(items: List<MediaItem>, kind: KindFilter, sort: SortMode, folder: String?): List<GridEntry> {
    val filtered = items.filter {
        (kind == KindFilter.ALL || (kind == KindFilter.IMAGE) == (it.kind == MediaKind.IMAGE)) &&
            (folder == null || it.folder == folder)
    }
    val sorted = when (sort) {
        SortMode.NEWEST -> filtered.sortedByDescending { it.modifiedSec }
        SortMode.OLDEST -> filtered.sortedBy { it.modifiedSec }
        SortMode.NAME -> filtered.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        SortMode.SIZE -> filtered.sortedByDescending { it.size }
    }
    if (!sort.byDate) return sorted.map { GridEntry.Media(it) }
    val out = ArrayList<GridEntry>(sorted.size + 32)
    var last: String? = null
    val zone = ZoneId.systemDefault()
    for (m in sorted) {
        val title = if (m.modifiedSec <= 0) "Unknown date"
        else monthFormat.format(Instant.ofEpochSecond(m.modifiedSec).atZone(zone))
        if (title != last) { out.add(GridEntry.Header(title)); last = title }
        out.add(GridEntry.Media(m))
    }
    return out
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun MediaGalleryScreen(
    controller: GalleryController,
    driveLabel: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val items by controller.items.collectAsState()
    val scan by controller.scan.collectAsState()

    var kind by remember { mutableStateOf(KindFilter.ALL) }
    var sort by remember { mutableStateOf(SortMode.NEWEST) }
    var folder by remember { mutableStateOf<String?>(null) }
    var columns by remember { mutableIntStateOf(3) }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var sortMenu by remember { mutableStateOf(false) }
    var folderMenu by remember { mutableStateOf(false) }
    var exportStatus by remember { mutableStateOf<String?>(null) }

    val entries by produceState(emptyList<GridEntry>(), items, kind, sort, folder) {
        value = withContext(Dispatchers.Default) { buildEntries(items, kind, sort, folder) }
    }
    val folders = remember(items) {
        items.groupingBy { it.folder }.eachCount().entries.sortedBy { it.key.lowercase() }.take(300)
    }
    val mediaCount = remember(entries) { entries.count { it is GridEntry.Media } }
    val selectedItems = remember(selected, items) { items.filter { it.path in selected } }

    BackHandler(enabled = true) { if (selected.isNotEmpty()) selected = emptySet() else onBack() }

    val treePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@rememberLauncherForActivityResult
        val toExport = selectedItems
        scope.launch {
            exportStatus = "Saving ${toExport.size} file(s)…"
            val (ok, failed) = exportItems(context, controller.reader, toExport, tree) { done ->
                exportStatus = "Saving… $done / ${toExport.size}"
            }
            exportStatus = if (failed == 0) "Saved $ok file(s)" else "Saved $ok, failed $failed"
            selected = emptySet()
        }
    }

    LaunchedEffect(Unit) { controller.startScan() }

    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    val density = LocalContext.current.resources.displayMetrics.density
    val targetPx = ((screenWidthDp / columns) * density).toInt().coerceIn(96, 400)

    Column(modifier = modifier.fillMaxSize()) {
        // ── Top bar ─────────────────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { if (selected.isNotEmpty()) selected = emptySet() else onBack() }) {
                Icon(if (selected.isNotEmpty()) Icons.Default.Close else Icons.Default.ArrowBack, "Back")
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (selected.isNotEmpty()) "${selected.size} selected" else "Gallery · $driveLabel",
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    when {
                        scan.running -> "Scanning… ${scan.found} items in ${scan.directories} folders"
                        else -> "$mediaCount items" +
                            if (scan.unreadableDirs > 0) " · ${scan.unreadableDirs} folder(s) unreadable" else ""
                    },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (selected.isNotEmpty()) {
                IconButton(onClick = { shareItems(context, selectedItems) }) { Icon(Icons.Default.Share, "Share") }
                IconButton(onClick = { treePicker.launch(null) }) { Icon(Icons.Default.Download, "Save to phone") }
            } else {
                IconButton(onClick = { controller.startScan(force = true) }, enabled = !scan.running) {
                    Icon(Icons.Default.Refresh, "Rescan")
                }
                IconButton(onClick = { columns = if (columns >= 5) 2 else columns + 1 }) {
                    Icon(Icons.Default.ViewModule, "Grid size")
                }
            }
        }

        // ── Filters ─────────────────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(kind == KindFilter.ALL, { kind = KindFilter.ALL }, { Text("All") })
            FilterChip(kind == KindFilter.IMAGE, { kind = KindFilter.IMAGE }, { Text("Photos") })
            FilterChip(kind == KindFilter.VIDEO, { kind = KindFilter.VIDEO }, { Text("Videos") })
            Box {
                FilterChip(
                    folder != null, { folderMenu = true },
                    { Text(folder?.substringAfterLast('/')?.ifEmpty { "/" } ?: "All folders", maxLines = 1) },
                    leadingIcon = { Icon(Icons.Default.Folder, null, Modifier.size(18.dp)) }
                )
                DropdownMenu(expanded = folderMenu, onDismissRequest = { folderMenu = false }) {
                    DropdownMenuItem(text = { Text("All folders") }, onClick = { folder = null; folderMenu = false })
                    folders.forEach { (path, count) ->
                        DropdownMenuItem(
                            text = { Text("$path  ($count)", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            onClick = { folder = path; folderMenu = false }
                        )
                    }
                }
            }
            Box {
                FilterChip(
                    false, { sortMenu = true }, { Text(sort.label) },
                    leadingIcon = { Icon(Icons.Default.Sort, null, Modifier.size(18.dp)) }
                )
                DropdownMenu(expanded = sortMenu, onDismissRequest = { sortMenu = false }) {
                    SortMode.entries.forEach { m ->
                        DropdownMenuItem(text = { Text(m.label) }, onClick = { sort = m; sortMenu = false })
                    }
                }
            }
        }

        exportStatus?.let {
            Text(it, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }

        // ── Grid ────────────────────────────────────────────────────────────
        if (entries.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (scan.running) CircularProgressIndicator()
                else Text("No photos or videos found", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(columns),
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                items(
                    items = entries,
                    key = { e -> when (e) { is GridEntry.Header -> "h:${e.title}"; is GridEntry.Media -> e.item.path } },
                    span = { e -> if (e is GridEntry.Header) GridItemSpan(maxLineSpan) else GridItemSpan(1) },
                    contentType = { e -> if (e is GridEntry.Header) 0 else 1 }
                ) { e ->
                    when (e) {
                        is GridEntry.Header -> Text(
                            e.title, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                            style = MaterialTheme.typography.titleSmall
                        )
                        is GridEntry.Media -> MediaCell(
                            item = e.item, controller = controller, targetPx = targetPx,
                            isSelected = e.item.path in selected, selectionMode = selected.isNotEmpty(),
                            onClick = {
                                if (selected.isNotEmpty()) selected = toggle(selected, e.item.path)
                                else openInPlayer(context, e.item)
                            },
                            onLongClick = { selected = toggle(selected, e.item.path) }
                        )
                    }
                }
            }
        }
    }
}

private fun toggle(set: Set<String>, path: String): Set<String> = if (path in set) set - path else set + path

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaCell(
    item: MediaItem,
    controller: GalleryController,
    targetPx: Int,
    isSelected: Boolean,
    selectionMode: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val thumb by produceState<Thumb?>(controller.thumbnails.peek(item), item.cacheKey, targetPx) {
        // Runs only while the cell is on screen; scrolling away cancels it, so a fast fling
        // never queues up reads for items nobody sees.
        val loader = controller.thumbnails
        if (value?.isFull == true) return@produceState
        loader.loadQuick(item, targetPx)?.let { value = it }
        if (value?.isFull != true) {
            delay(120)   // let a fling settle before paying for a full decode
            loader.loadFull(item, targetPx)?.let { value = it }
        }
    }

    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        val t = thumb
        if (t != null) {
            Image(
                bitmap = t.bitmap.asImageBitmap(), contentDescription = item.name,
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()
            )
        }
        if (item.kind == MediaKind.VIDEO) {
            Row(
                modifier = Modifier.align(Alignment.BottomStart).padding(4.dp)
                    .clip(RoundedCornerShape(4.dp)).background(Color(0x99000000)).padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.PlayArrow, null, Modifier.size(14.dp), tint = Color.White)
                t?.durationMs?.takeIf { it > 0 }?.let {
                    Text(formatDuration(it), color = Color.White, fontSize = 11.sp)
                }
            }
        }
        if (isSelected) {
            Box(Modifier.fillMaxSize().background(Color(0x553366FF)))
            Icon(Icons.Default.CheckCircle, "Selected", tint = Color.White,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(22.dp))
        } else if (selectionMode) {
            Box(Modifier.align(Alignment.TopEnd).padding(6.dp).size(20.dp)
                .clip(RoundedCornerShape(10.dp)).background(Color(0x66000000)))
        }
    }
}

private fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}

// ── Opening, sharing, exporting ───────────────────────────────────────────────

/** Streams the file to the user's player; no decrypted copy is written to phone storage. */
private fun openInPlayer(context: Context, item: MediaItem) {
    val uri = MediaStreamRegistry.register(context, item)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, MediaTypes.mimeFor(item.name))
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        clipData = ClipData.newRawUri(item.name, uri)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No app installed that can open this file", Toast.LENGTH_LONG).show()
    }
}

private fun shareItems(context: Context, items: List<MediaItem>) {
    if (items.isEmpty()) return
    val uris = ArrayList<Uri>(items.map { MediaStreamRegistry.register(context, it) })
    val allImages = items.all { it.kind == MediaKind.IMAGE }
    val allVideos = items.all { it.kind == MediaKind.VIDEO }
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).apply {
            type = MediaTypes.mimeFor(items[0].name)
            putExtra(Intent.EXTRA_STREAM, uris[0])
        }
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = if (allImages) "image/*" else if (allVideos) "video/*" else "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        }
    }
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    intent.clipData = ClipData.newRawUri("media", uris[0]).also { clip ->
        uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
    }
    try {
        context.startActivity(Intent.createChooser(intent, "Share"))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "Nothing to share with", Toast.LENGTH_LONG).show()
    }
}

/** Copies the selected files, decrypting in 256 KiB chunks straight into the chosen folder. */
private suspend fun exportItems(
    context: Context,
    reader: VolumeReader?,
    items: List<MediaItem>,
    tree: Uri,
    onProgress: (done: Int) -> Unit
): Pair<Int, Int> = withContext(Dispatchers.IO) {
    val root = DocumentFile.fromTreeUri(context, tree) ?: return@withContext 0 to items.size
    if (reader == null) return@withContext 0 to items.size
    var ok = 0; var failed = 0
    val buf = ByteArray(256 * 1024)
    for ((index, item) in items.withIndex()) {
        var name = item.name
        var n = 1
        while (root.findFile(name) != null) {
            name = item.name.substringBeforeLast('.', item.name) + " ($n)" +
                item.name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            n++
        }
        val doc = root.createFile(MediaTypes.mimeFor(item.name), name)
        var good = false
        if (doc != null) {
            good = try {
                context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                    var off = 0L
                    while (off < item.size) {
                        val r = reader.readRange(item.path, off, buf, 0, buf.size)
                        if (r <= 0) return@use false
                        out.write(buf, 0, r); off += r
                    }
                    true
                } ?: false
            } catch (_: Throwable) { false }
            if (!good) doc.delete()
        }
        if (good) ok++ else failed++
        withContext(Dispatchers.Main) { onProgress(index + 1) }
    }
    ok to failed
}
