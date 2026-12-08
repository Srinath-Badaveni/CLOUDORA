package com.cloudora.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.cloudora.client.AlbumCollectionDto
import com.cloudora.client.PhotosApi
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.TimelineMonthBucketDto
import com.cloudora.client.ui.components.ButtonVariant
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraChip
import com.cloudora.client.ui.components.CloudoraMediaThumbnail
import com.cloudora.client.ui.components.EmptyState
import com.cloudora.client.ui.components.SamsungGalleryTopOverlay
import com.cloudora.client.ui.components.SearchField
import com.cloudora.client.ui.components.rememberChromeVisibleOnScroll
import com.cloudora.client.ui.components.rememberCloudoraBottomBarInset
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.Locale

@Composable
fun SearchScreen(
    serverUrl: String,
    cookie: String,
    deviceId: String,
    onOpenViewer: (RemoteEntryDto, List<RemoteEntryDto>) -> Unit,
    modifier: Modifier = Modifier,
    externalQuery: String? = null,
    onExternalQueryChange: ((String) -> Unit)? = null,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }

    var localQuery by remember { mutableStateOf("") }
    val query = externalQuery ?: localQuery
    val setQuery: (String) -> Unit = { next ->
        localQuery = next
        onExternalQueryChange?.invoke(next)
    }
    var kindFilter by remember { mutableStateOf("all") } // all | photo | video | document
    var favOnly by remember { mutableStateOf(false) }
    var screenshotOnly by remember { mutableStateOf(false) }
    var selectedAlbumId by remember { mutableStateOf("") }

    var allItems by remember { mutableStateOf<List<RemoteEntryDto>>(emptyList()) }
    var albums by remember { mutableStateOf<List<AlbumCollectionDto>>(emptyList()) }
    var months by remember { mutableStateOf<List<TimelineMonthBucketDto>>(emptyList()) }
    var albumItemsSet by remember { mutableStateOf<Set<String>?>(null) }
    var loading by remember { mutableStateOf(true) }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank()) {
            loading = true
            withContext(Dispatchers.IO) {
                PhotosApi.getTimeline(serverUrl, cookie, limit = 200, kind = "all").onSuccess { allItems = it.items }
                PhotosApi.getCollections(serverUrl, cookie).onSuccess { albums = it.albums }
                PhotosApi.getTimelineMonths(serverUrl, cookie).onSuccess { months = it }
            }
            loading = false
        }
    }

    LaunchedEffect(selectedAlbumId) {
        if (selectedAlbumId.isBlank()) {
            albumItemsSet = null
        } else {
            val res = withContext(Dispatchers.IO) { PhotosApi.getCollectionItems(serverUrl, cookie, selectedAlbumId) }
            albumItemsSet = res.getOrNull()?.map { it.entryId }?.toSet()
        }
    }

    val filtered = remember(allItems, query, kindFilter, favOnly, screenshotOnly, albumItemsSet) {
        val q = query.trim().lowercase(Locale.US)
        allItems.filter { item ->
            if (kindFilter != "all" && item.mediaKind != kindFilter) return@filter false
            if (favOnly && !item.isFavorite) return@filter false
            if (screenshotOnly && !item.isScreenshot) return@filter false
            val aSet = albumItemsSet
            if (aSet != null && item.entryId !in aSet) return@filter false
            if (q.isBlank()) return@filter true
            val hay = listOf(
                item.name,
                item.mediaKind,
                item.mimeCategory,
                item.takenAt.take(10),
                if (item.isFavorite) "favorite favorites" else "",
                if (item.isScreenshot) "screenshot screenshots" else "",
                item.cameraModel,
                item.locationLabel,
            ).joinToString(" ").lowercase(Locale.US)
            hay.contains(q)
        }
    }

    val hasFilters = query.isNotBlank() || kindFilter != "all" || favOnly || screenshotOnly || selectedAlbumId.isNotBlank()
    val bottomInset = rememberCloudoraBottomBarInset()
    val resultsGridState = rememberLazyGridState()
    val chromeVisible = rememberChromeVisibleOnScroll(
        gridState = resultsGridState,
        forceVisible = loading || filtered.isEmpty(),
    )
    var topChromePx by remember { mutableIntStateOf(0) }
    val topChromeDp = with(LocalDensity.current) { topChromePx.toDp() }

    Box(modifier = modifier.fillMaxSize()) {
        if (loading) {
            Box(modifier = Modifier.fillMaxSize().padding(top = topChromeDp, bottom = bottomInset), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = palette.accent)
            }
        } else if (filtered.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize().padding(CloudoraSpacing.lg).padding(top = topChromeDp, bottom = bottomInset), contentAlignment = Alignment.Center) {
                EmptyState(
                    icon = Icons.Rounded.Search,
                    title = "No matching media",
                    description = "Try a filename, date (YYYY-MM), or clear filters.",
                    action = if (hasFilters) {
                        {
                            CloudoraButton(
                                text = "Reset Filters",
                                variant = ButtonVariant.Secondary,
                                onClick = {
                                    setQuery("")
                                    kindFilter = "all"
                                    favOnly = false
                                    screenshotOnly = false
                                    selectedAlbumId = ""
                                },
                            )
                        }
                    } else null,
                )
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                state = resultsGridState,
                contentPadding = PaddingValues(top = topChromeDp, bottom = bottomInset),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(filtered, key = { "${it.deviceId}:${it.volumeKey}:${it.entryId}" }) { item ->
                    Box(
                        modifier = Modifier.aspectRatio(1f).background(palette.surface2).clickable { onOpenViewer(item, filtered) },
                    ) {
                        CloudoraMediaThumbnail(item = item, serverUrl = serverUrl, defaultDeviceId = deviceId, imageLoader = imageLoader, modifier = Modifier.fillMaxSize())
                    }
                }
            }
        }

        SamsungGalleryTopOverlay(
            visible = chromeVisible,
            onMeasuredHeightPx = { topChromePx = it },
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.md, vertical = CloudoraSpacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Search", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = palette.text)
                if (hasFilters) {
                    TextButton(onClick = {
                        setQuery("")
                        kindFilter = "all"
                        favOnly = false
                        screenshotOnly = false
                        selectedAlbumId = ""
                    }) {
                        Text("Reset")
                    }
                }
            }

            if (externalQuery == null) {
                SearchField(
                    value = query,
                    onValueChange = { setQuery(it) },
                    placeholder = "Filename, 2026-08, videos, favorites…",
                    modifier = Modifier.padding(horizontal = CloudoraSpacing.md),
                )
            }

            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = CloudoraSpacing.md, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item { CloudoraChip("All", selected = kindFilter == "all", onClick = { kindFilter = "all" }) }
                item { CloudoraChip("Photos", selected = kindFilter == "photo", onClick = { kindFilter = "photo" }) }
                item { CloudoraChip("Videos", selected = kindFilter == "video", onClick = { kindFilter = "video" }) }
                item { CloudoraChip("Documents", selected = kindFilter == "document", onClick = { kindFilter = "document" }) }
                item { CloudoraChip("Favorites", selected = favOnly, onClick = { favOnly = !favOnly }) }
                item { CloudoraChip("Screenshots", selected = screenshotOnly, onClick = { screenshotOnly = !screenshotOnly }) }
                items(albums.take(6), key = { it.id }) { a ->
                    CloudoraChip(
                        label = a.title,
                        selected = selectedAlbumId == a.id,
                        onClick = { selectedAlbumId = if (selectedAlbumId == a.id) "" else a.id },
                    )
                }
                if (query.isBlank()) {
                    items(months.take(4), key = { it.month }) { m ->
                        CloudoraChip(label = m.month, selected = query == m.month, onClick = { setQuery(if (query == m.month) "" else m.month) })
                    }
                }
            }

            Text(
                text = "${filtered.size} item(s)",
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
                modifier = Modifier.padding(horizontal = CloudoraSpacing.md, vertical = 2.dp),
            )
        }
    }
}
