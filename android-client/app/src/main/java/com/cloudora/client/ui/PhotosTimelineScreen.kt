package com.cloudora.client.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.cloudora.client.CloudApiClient
import com.cloudora.client.PhotosApi
import com.cloudora.client.PhotosCatalogDiskCache
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.TimelineMonthBucketDto
import com.cloudora.client.ui.components.ButtonVariant
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraCard
import com.cloudora.client.ui.components.CloudoraChip
import com.cloudora.client.ui.components.CloudoraMediaThumbnail
import com.cloudora.client.ui.components.EmptyState
import com.cloudora.client.ui.components.SamsungGalleryTopOverlay
import com.cloudora.client.ui.components.StatusPill
import com.cloudora.client.ui.components.StatusTone
import com.cloudora.client.ui.components.rememberChromeVisibleOnScroll
import com.cloudora.client.ui.components.rememberCloudoraBottomBarInset
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import com.cloudora.client.ui.theme.PillShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatPhotoDayLabel(iso: String): String {
    if (iso.isBlank()) return "Undated"
    val parsed = runCatching {
        val clean = iso.replace("Z", "+0000")
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).parse(clean.take(19))
    }.getOrNull() ?: return iso.take(10)
    val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val yest = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(System.currentTimeMillis() - 86400_000L))
    val key = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(parsed)
    return when (key) {
        today -> "Today"
        yest -> "Yesterday"
        else -> SimpleDateFormat("EEE, MMM d, yyyy", Locale.US).format(parsed)
    }
}

private fun formatVideoDuration(ms: Long): String {
    if (ms <= 0L) return "Video"
    val totalSec = (ms / 1000L).toInt()
    val m = totalSec / 60
    val s = totalSec % 60
    return "$m:${s.toString().padStart(2, '0')}"
}

private sealed class TimelineGridRow {
    data class Header(val key: String, val label: String, val count: Int, val entryIds: List<String>) : TimelineGridRow()
    data class Tile(val entry: RemoteEntryDto) : TimelineGridRow()
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PhotosTimelineScreen(
    serverUrl: String,
    cookie: String,
    deviceId: String,
    uploadStatus: String?,
    refreshNonce: Int,
    onOpenViewer: (RemoteEntryDto, List<RemoteEntryDto>) -> Unit,
    onAddToAlbum: (List<RemoteEntryDto>) -> Unit,
    onUploadClick: () -> Unit,
    onShareEntry: (RemoteEntryDto) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val config = LocalConfiguration.current
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }

    var items by remember { mutableStateOf<List<RemoteEntryDto>>(emptyList()) }
    var months by remember { mutableStateOf<List<TimelineMonthBucketDto>>(emptyList()) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var hasMore by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var isOfflineCache by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    var mediaKind by remember { mutableStateOf("media") }
    var sortOrder by remember { mutableStateOf("taken_desc") }
    var selectedMonth by remember { mutableStateOf<String?>(null) }
    var columnCountOffset by remember { mutableIntStateOf(0) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var actionStatus by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(actionStatus) {
        if (actionStatus != null) {
            kotlinx.coroutines.delay(3000L)
            actionStatus = null
        }
    }

    val baseCols = if (config.screenWidthDp >= 720) 5 else 3
    val colCount = (baseCols + columnCountOffset).coerceIn(2, 6)
    val gridState = rememberLazyGridState()

    fun loadTimeline(reset: Boolean, cursor: String? = null) {
        scope.launch {
            var paintedFromCache = false
            if (reset) {
                if (selectedMonth == null) {
                    val snap = withContext(Dispatchers.IO) {
                        PhotosCatalogDiskCache.loadTimelineSnapshot(context, "${mediaKind}_$sortOrder")
                    }
                    if (snap.isNotEmpty()) {
                        items = snap
                        isOfflineCache = false
                        loading = false
                        paintedFromCache = true
                    }
                }
                if (!paintedFromCache) {
                    loading = true
                }
                error = null
            } else {
                loadingMore = true
            }
            val res = withContext(Dispatchers.IO) {
                PhotosCatalogDiskCache.flushOfflineOps(context, serverUrl, cookie)
                PhotosApi.getTimeline(
                    serverUrl = serverUrl,
                    cookie = cookie,
                    cursor = cursor,
                    limit = 120,
                    sort = sortOrder,
                    kind = mediaKind,
                    month = selectedMonth,
                )
            }
            res.onSuccess { page ->
                isOfflineCache = false
                nextCursor = page.nextCursor
                hasMore = page.hasMore
                val updated = if (reset) page.items else items + page.items
                items = updated
                if (reset && selectedMonth == null) {
                    withContext(Dispatchers.IO) {
                        PhotosCatalogDiskCache.saveTimelineSnapshot(context, "${mediaKind}_$sortOrder", updated)
                    }
                }
            }.onFailure { err ->
                if (reset) {
                    if (paintedFromCache) {
                        isOfflineCache = true
                        hasMore = false
                    } else {
                        val cached = withContext(Dispatchers.IO) {
                            PhotosCatalogDiskCache.loadTimelineSnapshot(context, "${mediaKind}_$sortOrder")
                        }
                        if (cached.isNotEmpty()) {
                            items = cached
                            isOfflineCache = true
                            hasMore = false
                        } else {
                            error = err.message ?: "Unable to load photos"
                        }
                    }
                }
            }
            loading = false
            loadingMore = false
        }
    }

    LaunchedEffect(serverUrl, cookie, mediaKind, sortOrder, selectedMonth, refreshNonce) {
        if (cookie.isNotBlank() && serverUrl.startsWith("http")) {
            loadTimeline(reset = true)
            val mRes = withContext(Dispatchers.IO) { PhotosApi.getTimelineMonths(serverUrl, cookie) }
            mRes.onSuccess { months = it }
        }
    }

    // Infinite scroll near bottom
    val shouldLoadMore by remember {
        derivedStateOf {
            val total = gridState.layoutInfo.totalItemsCount
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            hasMore && !loadingMore && total > 0 && lastVisible >= total - 12
        }
    }
    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore && nextCursor != null) {
            loadTimeline(reset = false, cursor = nextCursor)
        }
    }

    val rows = remember(items, sortOrder) {
        val grouped = linkedMapOf<String, MutableList<RemoteEntryDto>>()
        for (it in items) {
            val ts = if (sortOrder == "added_desc") it.uploadedAt.ifBlank { it.modifiedAt } else it.takenAt.ifBlank { it.modifiedAt }
            val dayKey = ts.take(10).ifBlank { "undated" }
            grouped.getOrPut(dayKey) { mutableListOf() }.add(it)
        }
        buildList {
            for ((dayKey, list) in grouped) {
                val sampleTs = if (sortOrder == "added_desc") list.first().uploadedAt.ifBlank { list.first().modifiedAt } else list.first().takenAt.ifBlank { list.first().modifiedAt }
                add(TimelineGridRow.Header(dayKey, formatPhotoDayLabel(sampleTs), list.size, list.map { it.entryId }))
                for (entry in list) add(TimelineGridRow.Tile(entry))
            }
        }
    }

    val bottomInset = rememberCloudoraBottomBarInset()
    val chromeVisible = rememberChromeVisibleOnScroll(
        gridState = gridState,
        forceVisible = selectedIds.isNotEmpty() || loading || error != null || items.isEmpty(),
    )
    var topChromePx by remember { mutableIntStateOf(0) }
    val topChromeDp = with(LocalDensity.current) { topChromePx.toDp() }

    Box(modifier = modifier.fillMaxSize()) {
        when {
            loading -> {
                Box(modifier = Modifier.fillMaxSize().padding(top = topChromeDp, bottom = bottomInset), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent, strokeWidth = 2.5.dp)
                }
            }
            error != null -> {
                Box(modifier = Modifier.fillMaxSize().padding(CloudoraSpacing.lg).padding(top = topChromeDp, bottom = bottomInset), contentAlignment = Alignment.Center) {
                    EmptyState(
                        icon = Icons.Rounded.CloudOff,
                        title = "Unable to load Photos",
                        description = error ?: "Check connection",
                        action = { CloudoraButton("Retry", onClick = { loadTimeline(reset = true) }) },
                    )
                }
            }
            items.isEmpty() -> {
                Box(modifier = Modifier.fillMaxSize().padding(CloudoraSpacing.lg).padding(top = topChromeDp, bottom = bottomInset), contentAlignment = Alignment.Center) {
                    EmptyState(
                        icon = Icons.Rounded.PhotoLibrary,
                        title = "No photos yet",
                        description = "Upload encrypted photos/videos or enable Auto Backup in Library.",
                        action = { CloudoraButton("Upload Photo", leadingIcon = Icons.Rounded.Upload, onClick = onUploadClick) },
                    )
                }
            }
            else -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(colCount),
                    state = gridState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(top = topChromeDp, bottom = bottomInset),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(
                        items = rows,
                        key = { r ->
                            when (r) {
                                is TimelineGridRow.Header -> "hdr:${r.key}"
                                is TimelineGridRow.Tile -> "tile:${r.entry.deviceId}:${r.entry.volumeKey}:${r.entry.entryId}"
                            }
                        },
                        span = { r ->
                            when (r) {
                                is TimelineGridRow.Header -> GridItemSpan(colCount)
                                is TimelineGridRow.Tile -> GridItemSpan(1)
                            }
                        },
                    ) { row ->
                        when (row) {
                            is TimelineGridRow.Header -> {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = CloudoraSpacing.md, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = row.label,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = palette.text,
                                    )
                                    Text(
                                        text = "${row.count}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.muted,
                                    )
                                }
                            }
                            is TimelineGridRow.Tile -> {
                                val entry = row.entry
                                val isSel = entry.entryId in selectedIds
                                val isVid = entry.mediaKind == "video" || entry.mimeCategory == "video"

                                Box(
                                    modifier = Modifier
                                        .aspectRatio(1f)
                                        .background(palette.surface2)
                                        .combinedClickable(
                                            onClick = {
                                                if (selectedIds.isNotEmpty()) {
                                                    selectedIds = if (isSel) selectedIds - entry.entryId else selectedIds + entry.entryId
                                                } else {
                                                    onOpenViewer(entry, items)
                                                }
                                            },
                                            onLongClick = {
                                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                selectedIds = if (isSel) selectedIds - entry.entryId else selectedIds + entry.entryId
                                            },
                                        ),
                                ) {
                                    CloudoraMediaThumbnail(
                                        item = entry,
                                        serverUrl = serverUrl,
                                        defaultDeviceId = deviceId,
                                        imageLoader = imageLoader,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .then(if (isSel) Modifier.padding(6.dp).clip(RoundedCornerShape(6.dp)) else Modifier),
                                    )
                                    if (isSel) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.TopStart)
                                                .padding(6.dp)
                                                .size(22.dp)
                                                .clip(CircleShape)
                                                .background(palette.accent),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(Icons.Rounded.Check, contentDescription = null, tint = palette.onAccent, modifier = Modifier.size(14.dp))
                                        }
                                    }
                                    if (entry.isFavorite) {
                                        Icon(
                                            Icons.Rounded.Favorite,
                                            contentDescription = "Favorite",
                                            tint = Color.White,
                                            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(15.dp),
                                        )
                                    }
                                    if (isVid) {
                                        Surface(
                                            color = Color.Black.copy(alpha = 0.65f),
                                            shape = RoundedCornerShape(4.dp),
                                            modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp),
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                                            ) {
                                                Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = Color.White, modifier = Modifier.size(12.dp))
                                                Text(formatVideoDuration(entry.durationMs), style = MaterialTheme.typography.labelSmall, color = Color.White)
                                            }
                                        }
                                    }
                                    if (entry.inDrive || entry.inCloudCache || entry.hasVideoCache) {
                                        Icon(
                                            Icons.Rounded.CloudDone,
                                            contentDescription = "Backed up to cloud",
                                            tint = Color.White.copy(alpha = 0.85f),
                                            modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp).size(13.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (loadingMore) {
                        item(span = { GridItemSpan(colCount) }) {
                            Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = palette.accent, modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                            }
                        }
                    }
                }
            }
        }

        SamsungGalleryTopOverlay(
            visible = chromeVisible,
            onMeasuredHeightPx = { topChromePx = it },
        ) {
            if (selectedIds.isNotEmpty()) {
                val allSelected = items.isNotEmpty() && selectedIds.size == items.size
                val anyPinned = items.any { it.entryId in selectedIds && it.pinnedImportant }
                CloudoraCard(
                    elevated = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.xs),
                    contentPadding = PaddingValues(horizontal = CloudoraSpacing.sm, vertical = CloudoraSpacing.xs),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            IconButton(
                                onClick = { selectedIds = emptySet() },
                                modifier = Modifier.size(38.dp),
                            ) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear selection", tint = palette.text)
                            }
                            Text(
                                "${selectedIds.size} selected",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = palette.text,
                            )
                        }
                        CloudoraChip(
                            label = if (allSelected) "None" else "All",
                            selected = allSelected,
                            leadingIcon = Icons.Rounded.SelectAll,
                            onClick = {
                                selectedIds = if (allSelected) emptySet() else items.map { it.entryId }.toSet()
                            },
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CloudoraChip(
                            label = if (anyPinned) "Unpin" else "Pin Important",
                            selected = anyPinned,
                            leadingIcon = if (anyPinned) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                            onClick = {
                                val picked = items.filter { it.entryId in selectedIds }
                                val wantPin = picked.any { !it.pinnedImportant }
                                selectedIds = emptySet()
                                actionStatus = if (wantPin) "Pinning ${picked.size} item(s) as Important in Cloud..." else "Unpinning ${picked.size} item(s)..."
                                scope.launch(Dispatchers.IO) {
                                    var done = 0
                                    var lastErr: String? = null
                                    for (entry in picked) {
                                        val dev = entry.deviceId.ifBlank { deviceId }
                                        val vol = entry.volumeKey.ifBlank { "internal" }
                                        val res = CloudApiClient.toggleImportantPinAndSync(
                                            serverUrl = serverUrl,
                                            cookie = cookie,
                                            deviceId = dev,
                                            volumeKey = vol,
                                            entryId = entry.entryId,
                                            pinnedImportant = wantPin,
                                        )
                                        if (res.isSuccess) done++ else lastErr = res.exceptionOrNull()?.message
                                    }
                                    withContext(Dispatchers.Main) {
                                        val doneIds = picked.map { it.entryId }.toSet()
                                        if (done > 0) {
                                            items = items.map { if (it.entryId in doneIds) it.copy(pinnedImportant = wantPin) else it }
                                        }
                                        actionStatus = if (done > 0) {
                                            if (wantPin) "Pinned $done item(s) Important (protected in Cloud)" else "Unpinned $done item(s)"
                                        } else {
                                            lastErr ?: "Pin Important failed"
                                        }
                                    }
                                }
                            },
                        )
                        CloudoraChip(
                            label = "Save to Cloud",
                            selected = false,
                            leadingIcon = Icons.Rounded.CloudUpload,
                            onClick = {
                                val picked = items.filter { it.entryId in selectedIds }
                                selectedIds = emptySet()
                                actionStatus = "Saving ${picked.size} item(s) to Cloud cache..."
                                scope.launch(Dispatchers.IO) {
                                    val groups = picked.groupBy {
                                        it.deviceId.ifBlank { deviceId } to it.volumeKey.ifBlank { "internal" }
                                    }
                                    var lastMsg: String? = null
                                    var anyOk = false
                                    var anyErr: String? = null
                                    for ((key, grp) in groups) {
                                        val res = CloudApiClient.saveFilesToCloudLru(
                                            serverUrl = serverUrl,
                                            cookie = cookie,
                                            deviceId = key.first,
                                            volumeKey = key.second,
                                            items = grp,
                                        )
                                        res.onSuccess { msg ->
                                            anyOk = true
                                            lastMsg = msg
                                        }.onFailure { err ->
                                            anyErr = err.message
                                        }
                                    }
                                    withContext(Dispatchers.Main) {
                                        if (anyOk) {
                                            val doneIds = picked.map { it.entryId }.toSet()
                                            items = items.map { if (it.entryId in doneIds) it.copy(inCloudCache = true) else it }
                                        }
                                        actionStatus = when {
                                            anyOk -> lastMsg ?: "Saved ${picked.size} item(s) to Cloud cache"
                                            else -> anyErr ?: "Save to Cloud failed"
                                        }
                                    }
                                }
                            },
                        )
                        CloudoraChip(
                            label = "Favorite",
                            selected = false,
                            leadingIcon = Icons.Rounded.FavoriteBorder,
                            onClick = {
                                val ids = selectedIds.toList()
                                items = items.map { if (it.entryId in selectedIds) it.copy(isFavorite = true) else it }
                                selectedIds = emptySet()
                                scope.launch(Dispatchers.IO) { PhotosApi.batchFlags(serverUrl, cookie, ids, isFavorite = true) }
                            },
                        )
                        CloudoraChip(
                            label = "Album",
                            selected = false,
                            leadingIcon = Icons.Rounded.CreateNewFolder,
                            onClick = {
                                val picked = items.filter { it.entryId in selectedIds }
                                selectedIds = emptySet()
                                onAddToAlbum(picked)
                            },
                        )
                        if (selectedIds.size == 1) {
                            CloudoraChip(
                                label = "Share",
                                selected = false,
                                leadingIcon = Icons.Rounded.Share,
                                onClick = {
                                    val single = items.firstOrNull { it.entryId in selectedIds }
                                    selectedIds = emptySet()
                                    if (single != null) onShareEntry(single)
                                },
                            )
                        }
                        CloudoraChip(
                            label = "Archive",
                            selected = false,
                            leadingIcon = Icons.Rounded.Archive,
                            onClick = {
                                val ids = selectedIds.toList()
                                items = items.filterNot { it.entryId in selectedIds }
                                selectedIds = emptySet()
                                scope.launch(Dispatchers.IO) { PhotosApi.batchFlags(serverUrl, cookie, ids, isArchived = true) }
                            },
                        )
                        CloudoraChip(
                            label = "Trash",
                            selected = false,
                            leadingIcon = Icons.Rounded.DeleteOutline,
                            onClick = {
                                val ids = selectedIds.toList()
                                items = items.filterNot { it.entryId in selectedIds }
                                selectedIds = emptySet()
                                scope.launch(Dispatchers.IO) { PhotosApi.batchFlags(serverUrl, cookie, ids, isDeleted = true) }
                            },
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Photos",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.text,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { columnCountOffset = (columnCountOffset + 1).let { if (baseCols + it > 5) -1 else it } }) {
                            Icon(Icons.Rounded.GridView, contentDescription = "Grid density", tint = palette.text)
                        }
                        IconButton(onClick = {
                            sortOrder = when (sortOrder) {
                                "taken_desc" -> "taken_asc"
                                "taken_asc" -> "added_desc"
                                else -> "taken_desc"
                            }
                        }) {
                            Icon(Icons.Rounded.SwapVert, contentDescription = "Change sort", tint = palette.text)
                        }
                        IconButton(onClick = onUploadClick) {
                            Icon(Icons.Rounded.AddPhotoAlternate, contentDescription = "Upload photo", tint = palette.text)
                        }
                        IconButton(onClick = { loadTimeline(reset = true) }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = palette.text)
                        }
                    }
                }

                // Filter & Month Jump Chips
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        CloudoraChip(
                            label = when (sortOrder) {
                                "taken_asc" -> "Oldest"
                                "added_desc" -> "Recently added"
                                else -> "Newest"
                            },
                            selected = false,
                            onClick = {
                                sortOrder = when (sortOrder) {
                                    "taken_desc" -> "taken_asc"
                                    "taken_asc" -> "added_desc"
                                    else -> "taken_desc"
                                }
                            },
                        )
                    }
                    item { CloudoraChip("All", selected = mediaKind == "media", onClick = { mediaKind = "media" }) }
                    item { CloudoraChip("Photos", selected = mediaKind == "photo", onClick = { mediaKind = "photo" }) }
                    item { CloudoraChip("Videos", selected = mediaKind == "video", onClick = { mediaKind = "video" }) }
                    items(months, key = { it.month }) { m ->
                        CloudoraChip(
                            label = "${m.month} (${m.count})",
                            selected = selectedMonth == m.month,
                            onClick = { selectedMonth = if (selectedMonth == m.month) null else m.month },
                        )
                    }
                }
            }

            if (isOfflineCache) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.md, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("Offline mode · showing cached gallery", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    StatusPill("Offline", StatusTone.Warn, showDot = true)
                }
            }

            if (!uploadStatus.isNullOrBlank()) {
                Surface(color = palette.surface2, modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.md, vertical = 4.dp), shape = ControlShape) {
                    Text(uploadStatus, style = MaterialTheme.typography.bodySmall, color = palette.text, modifier = Modifier.padding(10.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            actionStatus?.let { msg ->
                Surface(color = palette.surface2, modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.md, vertical = 4.dp), shape = ControlShape) {
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.text, modifier = Modifier.padding(10.dp), maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
