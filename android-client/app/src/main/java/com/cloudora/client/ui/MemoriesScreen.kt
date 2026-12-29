package com.cloudora.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.cloudora.client.MemoriesResponseDto
import com.cloudora.client.MemoryGroupDto
import com.cloudora.client.PhotosApi
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.ui.components.ButtonVariant
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraCard
import com.cloudora.client.ui.components.CloudoraCardEmphasis
import com.cloudora.client.ui.components.CloudoraMediaThumbnail
import com.cloudora.client.ui.components.EmptyState
import com.cloudora.client.ui.components.SamsungGalleryTopOverlay
import com.cloudora.client.ui.components.rememberChromeVisibleOnScroll
import com.cloudora.client.ui.components.rememberCloudoraBottomBarInset
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.Calendar

@Composable
fun MemoriesScreen(
    serverUrl: String,
    cookie: String,
    deviceId: String,
    onOpenViewer: (RemoteEntryDto, List<RemoteEntryDto>) -> Unit,
    onOpenHighlights: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }

    var data by remember { mutableStateOf<MemoriesResponseDto?>(null) }
    var loading by remember { mutableStateOf(true) }
    var activeGroup by remember { mutableStateOf<MemoryGroupDto?>(null) }
    var showControls by remember { mutableStateOf(false) }

    fun reload(force: Boolean = false) {
        scope.launch {
            loading = true
            val res = withContext(Dispatchers.IO) { PhotosApi.getMemories(serverUrl, cookie, force) }
            res.onSuccess { data = it }
            loading = false
        }
    }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank()) reload(false)
    }

    // Travel clusters ONLY when real EXIF GPS exists
    val travelGroups = remember(data) {
        val d = data ?: return@remember emptyList()
        val all = (d.recentHighlights + d.monthly.flatMap { it.items } + d.onThisDay.flatMap { it.items })
            .distinctBy { it.entryId }
            .filter { it.gpsLat != null && it.gpsLon != null }
        all.groupBy { "${"%.1f".format(it.gpsLat)},${"%.1f".format(it.gpsLon)}" }
            .filter { it.value.size >= 2 }
            .map { (cell, list) ->
                MemoryGroupDto(
                    id = "travel:$cell",
                    kind = "travel",
                    title = list.first().locationLabel.ifBlank { cell },
                    subtitle = "${list.size} geotagged photos",
                    count = list.size,
                    coverItem = list.first(),
                    items = list,
                )
            }
    }

    val bottomInset = rememberCloudoraBottomBarInset()

    if (activeGroup != null) {
        val grp = activeGroup!!
        val detailGridState = rememberLazyGridState()
        val chromeVisible = rememberChromeVisibleOnScroll(
            gridState = detailGridState,
            forceVisible = grp.items.isEmpty(),
            key = grp.id,
        )
        var topChromePx by remember { mutableIntStateOf(0) }
        val topChromeDp = with(LocalDensity.current) { topChromePx.toDp() }

        Box(modifier = modifier.fillMaxSize()) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = detailGridState,
                contentPadding = PaddingValues(top = topChromeDp, bottom = bottomInset),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(grp.items, key = { "${it.deviceId}:${it.volumeKey}:${it.entryId}" }) { item ->
                    Box(
                        modifier = Modifier.aspectRatio(1f).background(palette.surface2).clickable { onOpenViewer(item, grp.items) },
                    ) {
                        CloudoraMediaThumbnail(item = item, serverUrl = serverUrl, defaultDeviceId = deviceId, imageLoader = imageLoader, modifier = Modifier.fillMaxSize())
                    }
                }
            }

            SamsungGalleryTopOverlay(
                visible = chromeVisible,
                onMeasuredHeightPx = { topChromePx = it },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.xs, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        IconButton(onClick = { activeGroup = null }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = palette.text)
                        }
                        Text(grp.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row {
                        IconButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    PhotosApi.updateMemoryPrefs(
                                        serverUrl,
                                        cookie,
                                        favoriteMemoryId = if (!grp.isFavorite) grp.id else null,
                                        unfavoriteMemoryId = if (grp.isFavorite) grp.id else null,
                                    )
                                }
                                activeGroup = grp.copy(isFavorite = !grp.isFavorite)
                                reload(false)
                            }
                        }) {
                            Icon(if (grp.isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder, contentDescription = "Favorite", tint = palette.text)
                        }
                        IconButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { PhotosApi.updateMemoryPrefs(serverUrl, cookie, hideMemoryId = grp.id) }
                                activeGroup = null
                                reload(false)
                            }
                        }) {
                            Icon(Icons.Rounded.VisibilityOff, contentDescription = "Hide memory", tint = palette.muted)
                        }
                    }
                }
            }
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = CloudoraSpacing.md, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Memories", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = palette.text)
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    CloudoraButton(
                        text = "Highlights",
                        leadingIcon = Icons.Rounded.AutoAwesome,
                        height = 36.dp,
                        onClick = { onOpenHighlights(Calendar.getInstance().get(Calendar.YEAR)) },
                    )
                    IconButton(onClick = { showControls = !showControls }) {
                        Icon(Icons.Rounded.Tune, contentDescription = "Memory controls", tint = palette.text)
                    }
                    IconButton(onClick = { reload(true) }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = palette.text)
                    }
                }
            }
        }

        if (showControls && data != null) {
            item {
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Memories Engine", style = MaterialTheme.typography.titleSmall, color = palette.text)
                            Text("Turn Memories on or off across your devices.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        }
                        Switch(
                            checked = !data!!.disabled,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    withContext(Dispatchers.IO) { PhotosApi.updateMemoryPrefs(serverUrl, cookie, disabled = !enabled) }
                                    reload(false)
                                }
                            },
                        )
                    }
                }
            }
        }

        if (loading) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
            }
        } else if (data?.disabled == true) {
            item {
                EmptyState(
                    icon = Icons.Rounded.VisibilityOff,
                    title = "Memories are disabled",
                    description = "Re-enable Memories in Memory Controls.",
                    action = {
                        CloudoraButton("Enable Memories", onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { PhotosApi.updateMemoryPrefs(serverUrl, cookie, disabled = false) }
                                reload(false)
                            }
                        })
                    },
                )
            }
        } else if (data != null) {
            item {
                Text("On This Day (${data!!.monthDay})", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text)
            }
            if (data!!.onThisDay.isEmpty()) {
                item {
                    CloudoraCard {
                        Text("No memories from previous years on this date yet.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                }
            } else {
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm)) {
                        items(data!!.onThisDay, key = { it.id }) { m ->
                            CloudoraCard(
                                role = com.cloudora.client.ui.theme.CloudoraSemanticRole.PHOTOS,
                                emphasis = CloudoraCardEmphasis.HERO,
                                modifier = Modifier.width(200.dp).clickable { activeGroup = m },
                                contentPadding = PaddingValues(0.dp),
                            ) {
                                Box(modifier = Modifier.fillMaxWidth().aspectRatio(1.25f).background(palette.surface2)) {
                                    m.coverItem?.let { cov ->
                                        CloudoraMediaThumbnail(item = cov, serverUrl = serverUrl, defaultDeviceId = deviceId, imageLoader = imageLoader, modifier = Modifier.fillMaxSize())
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(
                                                androidx.compose.ui.graphics.Brush.verticalGradient(
                                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f)),
                                                )
                                            ),
                                    )
                                }
                                Column(modifier = Modifier.padding(10.dp)) {
                                    Text(m.title, style = MaterialTheme.typography.titleSmall, color = palette.text)
                                    Text("${m.year} · ${m.count} items", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                                }
                            }
                        }
                    }
                }
            }

            if (travelGroups.isNotEmpty() || data!!.trips.isNotEmpty()) {
                item {
                    Text("Trips & Travel", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text)
                }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm)) {
                        items(data!!.trips, key = { "trip_${it.id}" }) { t ->
                            CloudoraCard(
                                modifier = Modifier.width(200.dp).clickable {
                                    scope.launch {
                                        val detail = withContext(Dispatchers.IO) {
                                            com.cloudora.client.intelligence.IntelligenceApi.getTripItems(serverUrl, cookie, t.id)
                                        }.getOrNull()
                                        if (detail != null) {
                                            activeGroup = MemoryGroupDto(
                                                id = "trip:${t.id}",
                                                kind = "travel",
                                                title = detail.first.title,
                                                subtitle = "${t.startDate.take(10)} -> ${t.endDate.take(10)} · ${t.totalCount} items",
                                                count = t.totalCount,
                                                coverItem = detail.second.firstOrNull(),
                                                items = detail.second,
                                            )
                                        }
                                    }
                                },
                                contentPadding = PaddingValues(10.dp),
                            ) {
                                Icon(Icons.Rounded.Luggage, contentDescription = null, tint = palette.accent)
                                Spacer(Modifier.height(6.dp))
                                Text(t.title, style = MaterialTheme.typography.labelLarge, color = palette.text)
                                Text("${t.photoCount} photos · ${t.videoCount} videos", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            }
                        }
                        items(travelGroups, key = { it.id }) { m ->
                            CloudoraCard(
                                modifier = Modifier.width(180.dp).clickable { activeGroup = m },
                                contentPadding = PaddingValues(10.dp),
                            ) {
                                Icon(Icons.Rounded.Place, contentDescription = null, tint = palette.text)
                                Spacer(Modifier.height(6.dp))
                                Text(m.title, style = MaterialTheme.typography.labelLarge, color = palette.text)
                                Text(m.subtitle, style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            }
                        }
                    }
                }
            }

            item {
                Text("Monthly Memories", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text)
            }
            items(data!!.monthly, key = { it.id }) { m ->
                CloudoraCard(
                    modifier = Modifier.fillMaxWidth().clickable {
                        scope.launch {
                            val res = withContext(Dispatchers.IO) { PhotosApi.getTimeline(serverUrl, cookie, month = m.month, limit = 150) }
                            val full = res.getOrNull()?.items ?: m.items
                            activeGroup = m.copy(items = full)
                        }
                    },
                    contentPadding = PaddingValues(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Box(modifier = Modifier.size(64.dp).background(palette.surface2)) {
                            m.coverItem?.let { cov ->
                                CloudoraMediaThumbnail(item = cov, serverUrl = serverUrl, defaultDeviceId = deviceId, imageLoader = imageLoader, modifier = Modifier.fillMaxSize())
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(m.title, style = MaterialTheme.typography.titleSmall, color = palette.text)
                            Text("${m.photoCount} photos · ${m.videoCount} videos", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        }
                        Icon(Icons.Rounded.ChevronRight, contentDescription = null, tint = palette.muted)
                    }
                }
            }

            if (data!!.recentHighlights.isNotEmpty()) {
                item {
                    Text("Recent Highlights", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text)
                }
                item {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(data!!.recentHighlights, key = { "rec:${it.entryId}" }) { item ->
                            Box(modifier = Modifier.size(110.dp).background(palette.surface2).clickable { onOpenViewer(item, data!!.recentHighlights) }) {
                                CloudoraMediaThumbnail(item = item, serverUrl = serverUrl, defaultDeviceId = deviceId, imageLoader = imageLoader, modifier = Modifier.fillMaxSize())
                            }
                        }
                    }
                }
            }
        }
    }
}
