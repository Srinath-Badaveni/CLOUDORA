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
import com.cloudora.client.intelligence.DetectedTripDto
import com.cloudora.client.intelligence.IntelligenceApi
import com.cloudora.client.intelligence.LocalIndexManager
import com.cloudora.client.intelligence.NlQueryParser
import com.cloudora.client.intelligence.NlpPipeline
import com.cloudora.client.intelligence.SearchSessionContext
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
    var kindFilter by remember { mutableStateOf("all") } // all | photo | video | document | other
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
                val merged = LinkedHashMap<String, RemoteEntryDto>()
                PhotosApi.getTimeline(serverUrl, cookie, limit = 500, kind = "all").onSuccess { p ->
                    p.items.forEach { merged.putIfAbsent("${it.deviceId}:${it.volumeKey}:${it.entryId}", it) }
                }
                PhotosApi.getTimeline(serverUrl, cookie, limit = 200, kind = "document").onSuccess { p ->
                    p.items.forEach { merged.putIfAbsent("${it.deviceId}:${it.volumeKey}:${it.entryId}", it) }
                }
                PhotosApi.getTimeline(serverUrl, cookie, limit = 200, kind = "other").onSuccess { p ->
                    p.items.forEach { merged.putIfAbsent("${it.deviceId}:${it.volumeKey}:${it.entryId}", it) }
                }
                allItems = merged.values.toList()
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

    var trips by remember { mutableStateOf<List<DetectedTripDto>>(emptyList()) }
    var serverFacetItems by remember { mutableStateOf<List<RemoteEntryDto>?>(null) }
    var unbackedOnly by remember { mutableStateOf(false) }
    var sessionContext by remember { mutableStateOf(SearchSessionContext()) }

    LaunchedEffect(serverUrl, cookie, allItems.size) {
        if (allItems.isNotEmpty()) {
            withContext(Dispatchers.Default) { LocalIndexManager.incrementalSync(context, allItems, enabled = true) }
        }
    }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank()) {
            withContext(Dispatchers.IO) { IntelligenceApi.getTrips(serverUrl, cookie) }.onSuccess { trips = it }
        }
    }

    val searchPlan = remember(query, sessionContext, allItems.size, trips.size) {
        NlpPipeline.buildPlan(
            rawQuery = query,
            context = sessionContext,
            isIndexStale = LocalIndexManager.getStatus().state.name == "STALE",
            hasNoMedia = !loading && allItems.isEmpty(),
            candidateTripsCount = trips.count { it.status != "dismissed" },
        )
    }

    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.length >= 3) {
            kotlinx.coroutines.delay(750)
            if (sessionContext.turns.lastOrNull()?.rawQuery != trimmed) {
                sessionContext = sessionContext.push(trimmed, searchPlan.intent, searchPlan.filters)
            }
        }
    }

    LaunchedEffect(searchPlan, kindFilter, unbackedOnly, screenshotOnly) {
        val f = searchPlan.filters
        val needServer = unbackedOnly ||
            f.backupState == "unbacked_only" ||
            f.sortBy == "size_desc" ||
            f.sortBy == "uploaded_desc" ||
            f.monthDay != null
        if (!needServer || cookie.isBlank()) {
            serverFacetItems = null
        } else {
            val res = withContext(Dispatchers.IO) {
                IntelligenceApi.searchFacets(
                    serverUrl = serverUrl,
                    cookie = cookie,
                    kind = if (kindFilter != "all") kindFilter else f.kind,
                    backupState = if (unbackedOnly) "unbacked_only" else if (f.backupState == "failed_backup") "unbacked_only" else f.backupState,
                    fromDate = f.fromDate,
                    toDate = f.toDate,
                    year = f.year,
                    monthDay = f.monthDay,
                    isScreenshot = screenshotOnly || f.isScreenshot,
                    sortBy = if (f.sortBy == "relevance") null else f.sortBy,
                )
            }
            serverFacetItems = res.getOrNull()
        }
    }

    val executionResult = remember(allItems, serverFacetItems, searchPlan, trips, kindFilter, favOnly, screenshotOnly, albumItemsSet) {
        serverFacetItems?.let { return@remember (it to emptyList<DetectedTripDto>()) }
        val pre = allItems.filter { item ->
            if (kindFilter != "all" && item.mediaKind != kindFilter) return@filter false
            if (favOnly && !item.isFavorite) return@filter false
            if (screenshotOnly && !item.isScreenshot) return@filter false
            val aSet = albumItemsSet
            if (aSet != null && item.entryId !in aSet) return@filter false
            true
        }
        NlpPipeline.executeLocally(pre, searchPlan, trips)
    }
    val filtered = executionResult.first
    val matchingTrips = executionResult.second

    val hasFilters = query.isNotBlank() || kindFilter != "all" || favOnly || screenshotOnly || unbackedOnly || selectedAlbumId.isNotBlank()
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
                                    unbackedOnly = false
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
                        unbackedOnly = false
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
                    placeholder = "Filename, PDF, docs, 2026-08, videos…",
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
                item { CloudoraChip("Docs & PDFs", selected = kindFilter == "document", onClick = { kindFilter = "document" }) }
                item { CloudoraChip("Other", selected = kindFilter == "other", onClick = { kindFilter = "other" }) }
                item { CloudoraChip("Favorites", selected = favOnly, onClick = { favOnly = !favOnly }) }
                item { CloudoraChip("Screenshots", selected = screenshotOnly, onClick = { screenshotOnly = !screenshotOnly }) }
                item { CloudoraChip("Not Backed Up", selected = unbackedOnly, onClick = { unbackedOnly = !unbackedOnly }) }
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
                } else {
                    items(listOf("Only videos", "Oldest first", "Exclude screenshots", "Previous trip")) { ref ->
                        CloudoraChip(label = "+ $ref", selected = false, onClick = { setQuery(ref) })
                    }
                    if (sessionContext.turns.size > 1) {
                        item {
                            CloudoraChip(label = "Undo", selected = false, onClick = {
                                sessionContext = sessionContext.undo()
                                setQuery(sessionContext.turns.lastOrNull()?.rawQuery ?: "")
                            })
                        }
                    }
                    if (searchPlan.clarificationSuggestions.isNotEmpty()) {
                        items(searchPlan.clarificationSuggestions) { sug ->
                            CloudoraChip(label = sug, selected = false, onClick = { setQuery(sug) })
                        }
                    }
                }
            }

            if (query.isNotBlank()) {
                val planNote = buildString {
                    append("${searchPlan.confidenceLevel} (${(searchPlan.confidenceScore * 100).toInt()}%)")
                    if (searchPlan.explanation.isNotEmpty()) append(" · ${searchPlan.explanation.joinToString(" · ")}")
                }
                Text(
                    text = planNote,
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.muted,
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = CloudoraSpacing.md, vertical = 1.dp),
                )
            }

            if (matchingTrips.isNotEmpty()) {
                Text(
                    text = "Matching Trips: ${matchingTrips.joinToString(", ") { "${it.title} (${it.totalCount})" }}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.accent,
                    modifier = Modifier.padding(horizontal = CloudoraSpacing.md, vertical = 2.dp),
                )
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
