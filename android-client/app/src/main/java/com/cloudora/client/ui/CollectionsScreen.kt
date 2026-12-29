package com.cloudora.client.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.CircleShape
import coil.compose.AsyncImage
import com.cloudora.client.AlbumCollectionDto
import com.cloudora.client.PhotosApi
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.SmartCollectionsDto
import com.cloudora.client.ui.components.ButtonVariant
import com.cloudora.client.ui.components.CloudoraAccentIconBadge
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.components.CloudoraCard
import com.cloudora.client.ui.components.CloudoraCardEmphasis
import com.cloudora.client.ui.components.SamsungGalleryTopFadeScrim
import com.cloudora.client.ui.components.SamsungGalleryTopOverlay
import com.cloudora.client.ui.components.rememberChromeVisibleOnScroll
import com.cloudora.client.ui.components.rememberCloudoraBottomBarInset
import com.cloudora.client.ui.components.CloudoraMediaThumbnail
import com.cloudora.client.ui.components.EmptyState
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.URLEncoder

private data class SmartBucketUi(
    val key: String,
    val title: String,
    val count: Int,
    val icon: ImageVector,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CollectionsScreen(
    serverUrl: String,
    cookie: String,
    deviceId: String,
    pendingAddItems: List<RemoteEntryDto> = emptyList(),
    onClearPendingAdd: () -> Unit = {},
    onOpenViewer: (RemoteEntryDto, List<RemoteEntryDto>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }

    var smart by remember { mutableStateOf(SmartCollectionsDto()) }
    var albums by remember { mutableStateOf<List<AlbumCollectionDto>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    var activeSmartKey by remember { mutableStateOf<String?>(null) }
    var activeAlbum by remember { mutableStateOf<AlbumCollectionDto?>(null) }
    var detailItems by remember { mutableStateOf<List<RemoteEntryDto>>(emptyList()) }
    var detailLoading by remember { mutableStateOf(false) }

    var showCreateDialog by remember { mutableStateOf(false) }
    var newTitle by remember { mutableStateOf("") }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }
    var selectedTrashIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showClearAllTrashConfirm by remember { mutableStateOf(false) }
    var showDeleteSelectedTrashConfirm by remember { mutableStateOf(false) }
    var trashBusy by remember { mutableStateOf(false) }

    fun reloadOverview() {
        scope.launch {
            loading = true
            val res = withContext(Dispatchers.IO) { PhotosApi.getCollections(serverUrl, cookie) }
            res.onSuccess {
                smart = it.smart
                albums = it.albums
            }
            loading = false
        }
    }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank()) reloadOverview()
    }

    fun openSmart(key: String) {
        activeSmartKey = key
        activeAlbum = null
        selectedTrashIds = emptySet()
        scope.launch {
            detailLoading = true
            val res = withContext(Dispatchers.IO) {
                when (key) {
                    "favorites" -> PhotosApi.getTimeline(serverUrl, cookie, favorite = true, kind = "all")
                    "recent" -> PhotosApi.getTimeline(serverUrl, cookie, sort = "added_desc", kind = "media")
                    "videos" -> PhotosApi.getTimeline(serverUrl, cookie, kind = "video")
                    "screenshots" -> PhotosApi.getTimeline(serverUrl, cookie, screenshot = true, kind = "all")
                    "documents" -> PhotosApi.getTimeline(serverUrl, cookie, kind = "document")
                    "archived" -> PhotosApi.getTimeline(serverUrl, cookie, archived = "only", kind = "all")
                    "trash" -> PhotosApi.getTimeline(serverUrl, cookie, deleted = "only", archived = "include", kind = "all")
                    else -> PhotosApi.getTimeline(serverUrl, cookie)
                }
            }
            res.onSuccess { detailItems = it.items }
            detailLoading = false
        }
    }

    fun openAlbumDetail(album: AlbumCollectionDto) {
        activeAlbum = album
        activeSmartKey = null
        renameText = album.title
        scope.launch {
            detailLoading = true
            val res = withContext(Dispatchers.IO) { PhotosApi.getCollectionItems(serverUrl, cookie, album.id, album.sortOrder) }
            res.onSuccess { detailItems = it }
            detailLoading = false
        }
    }

    if (pendingAddItems.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = onClearPendingAdd,
            containerColor = palette.surface,
            titleContentColor = palette.text,
            textContentColor = palette.text,
            title = { Text("Add ${pendingAddItems.size} item(s) to Album") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (albums.isEmpty()) {
                        Text("Create an album first to organize items.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    } else {
                        albums.forEach { a ->
                            Surface(
                                shape = ControlShape,
                                color = palette.surface2,
                                border = BorderStroke(1.dp, palette.border),
                                modifier = Modifier.fillMaxWidth().clickable {
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            PhotosApi.addCollectionItems(serverUrl, cookie, a.id, pendingAddItems)
                                        }
                                        onClearPendingAdd()
                                        reloadOverview()
                                    }
                                },
                            ) {
                                Row(modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(a.title, fontWeight = FontWeight.Medium)
                                    Text("${a.mediaCount}", color = palette.muted)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onClearPendingAdd()
                    showCreateDialog = true
                }) { Text("New Album") }
            },
            dismissButton = {
                TextButton(onClick = onClearPendingAdd) { Text("Cancel") }
            },
        )
    }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            containerColor = palette.surface,
            title = { Text("Create Album", color = palette.text) },
            text = {
                OutlinedTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    label = { Text("Album name") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newTitle.isNotBlank(),
                    onClick = {
                        val t = newTitle.trim()
                        showCreateDialog = false
                        newTitle = ""
                        scope.launch {
                            withContext(Dispatchers.IO) { PhotosApi.createCollection(serverUrl, cookie, t) }
                            reloadOverview()
                        }
                    },
                ) { Text("Create") }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showRenameDialog && activeAlbum != null) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            containerColor = palette.surface,
            title = { Text("Rename Album", color = palette.text) },
            text = {
                OutlinedTextField(value = renameText, onValueChange = { renameText = it }, singleLine = true)
            },
            confirmButton = {
                TextButton(onClick = {
                    val alb = activeAlbum!!
                    val nextTitle = renameText.trim()
                    showRenameDialog = false
                    if (nextTitle.isNotBlank()) {
                        scope.launch {
                            withContext(Dispatchers.IO) { PhotosApi.updateCollection(serverUrl, cookie, alb.id, title = nextTitle) }
                            activeAlbum = alb.copy(title = nextTitle)
                            reloadOverview()
                        }
                    }
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text("Cancel") }
            },
        )
    }

    val bottomInset = rememberCloudoraBottomBarInset()

    if (activeSmartKey != null || activeAlbum != null) {
        val headerTitle = activeAlbum?.title ?: when (activeSmartKey) {
            "favorites" -> "Favorites"
            "recent" -> "Recently Added"
            "videos" -> "Videos"
            "screenshots" -> "Screenshots"
            "documents" -> "Documents"
            "archived" -> "Archive"
            "trash" -> "Trash"
            else -> "Collection"
        }
        val detailGridState = rememberLazyGridState()
        val isTrash = activeSmartKey == "trash"
        val allTrashIds = remember(detailItems) { detailItems.map { it.entryId }.filter { it.isNotBlank() } }
        val allTrashSelected = isTrash && allTrashIds.isNotEmpty() && selectedTrashIds.size >= allTrashIds.size
        val chromeVisible = rememberChromeVisibleOnScroll(
            gridState = detailGridState,
            forceVisible = detailLoading || detailItems.isEmpty() || selectedTrashIds.isNotEmpty(),
            key = activeSmartKey to activeAlbum?.id,
        )
        var topChromePx by remember { mutableIntStateOf(0) }
        val topChromeDp = with(LocalDensity.current) { topChromePx.toDp() }

        Box(modifier = modifier.fillMaxSize()) {
            if (detailLoading) {
                Box(modifier = Modifier.fillMaxSize().padding(top = topChromeDp, bottom = bottomInset), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
            } else if (detailItems.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize().padding(CloudoraSpacing.lg).padding(top = topChromeDp, bottom = bottomInset), contentAlignment = Alignment.Center) {
                    EmptyState(
                        icon = Icons.Rounded.CollectionsBookmark,
                        title = "No items in $headerTitle",
                        description = "Items will show up here as soon as added.",
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3),
                    state = detailGridState,
                    contentPadding = PaddingValues(
                        top = topChromeDp,
                        bottom = if (selectedTrashIds.isNotEmpty()) bottomInset + 72.dp else bottomInset,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    items(detailItems, key = { "${it.deviceId}:${it.volumeKey}:${it.entryId}" }) { item ->
                        val isSel = isTrash && item.entryId in selectedTrashIds
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .background(palette.surface2)
                                .combinedClickable(
                                    onClick = {
                                        if (isTrash && selectedTrashIds.isNotEmpty()) {
                                            selectedTrashIds = if (isSel) selectedTrashIds - item.entryId else selectedTrashIds + item.entryId
                                        } else {
                                            onOpenViewer(item, detailItems)
                                        }
                                    },
                                    onLongClick = {
                                        if (isTrash && item.entryId.isNotBlank()) {
                                            selectedTrashIds = if (isSel) selectedTrashIds - item.entryId else selectedTrashIds + item.entryId
                                        }
                                    },
                                ),
                        ) {
                            CloudoraMediaThumbnail(
                                item = item,
                                serverUrl = serverUrl,
                                defaultDeviceId = deviceId,
                                imageLoader = imageLoader,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (isTrash && selectedTrashIds.isNotEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(6.dp)
                                        .size(22.dp)
                                        .clip(CircleShape)
                                        .background(if (isSel) palette.accent else Color.Black.copy(alpha = 0.55f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (isSel) {
                                        Icon(
                                            Icons.Rounded.Check,
                                            contentDescription = "Selected",
                                            tint = Color.White,
                                            modifier = Modifier.size(14.dp),
                                        )
                                    }
                                }
                            }
                            if (isTrash && selectedTrashIds.isEmpty()) {
                                Surface(
                                    color = Color.Black.copy(alpha = 0.65f),
                                    shape = RoundedCornerShape(4.dp),
                                    modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).clickable {
                                        scope.launch {
                                            withContext(Dispatchers.IO) { PhotosApi.restoreItems(serverUrl, cookie, listOf(item.entryId)) }
                                            detailItems = detailItems.filterNot { it.entryId == item.entryId }
                                        }
                                    },
                                ) {
                                    Text("Restore", style = MaterialTheme.typography.labelSmall, color = Color.White, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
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
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = CloudoraSpacing.xs, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = {
                            selectedTrashIds = emptySet()
                            activeSmartKey = null
                            activeAlbum = null
                            reloadOverview()
                        }) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = palette.text)
                        }
                        Text(headerTitle, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = palette.text)
                    }
                    if (isTrash && detailItems.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.padding(end = CloudoraSpacing.xs),
                        ) {
                            CloudoraButton(
                                text = if (allTrashSelected) "None" else "Select All",
                                variant = ButtonVariant.Secondary,
                                height = 34.dp,
                                enabled = !trashBusy,
                                onClick = {
                                    selectedTrashIds = if (allTrashSelected) emptySet() else allTrashIds.toSet()
                                },
                            )
                            CloudoraButton(
                                text = "Clear All",
                                variant = ButtonVariant.Danger,
                                height = 34.dp,
                                enabled = !trashBusy,
                                onClick = { showClearAllTrashConfirm = true },
                            )
                        }
                    } else if (activeAlbum != null) {
                        Row {
                            IconButton(onClick = { showRenameDialog = true }) {
                                Icon(Icons.Rounded.Edit, contentDescription = "Rename album", tint = palette.text)
                            }
                            IconButton(onClick = {
                                val alb = activeAlbum!!
                                scope.launch {
                                    withContext(Dispatchers.IO) { PhotosApi.deleteCollection(serverUrl, cookie, alb.id) }
                                    activeAlbum = null
                                    reloadOverview()
                                }
                            }) {
                                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete album", tint = palette.danger)
                            }
                        }
                    }
                }
            }

            if (isTrash && selectedTrashIds.isNotEmpty()) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = CloudoraSpacing.md)
                        .padding(bottom = bottomInset + 8.dp),
                    shape = RoundedCornerShape(20.dp),
                    color = palette.surface.copy(alpha = 0.94f),
                    border = BorderStroke(1.dp, palette.border),
                    shadowElevation = 10.dp,
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            IconButton(onClick = { selectedTrashIds = emptySet() }, modifier = Modifier.size(32.dp)) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear selection", tint = palette.text, modifier = Modifier.size(18.dp))
                            }
                            Text(
                                "${selectedTrashIds.size} selected",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.text,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            CloudoraButton(
                                text = "Restore",
                                variant = ButtonVariant.Secondary,
                                height = 34.dp,
                                enabled = !trashBusy,
                                onClick = {
                                    val ids = selectedTrashIds.toList()
                                    scope.launch {
                                        trashBusy = true
                                        withContext(Dispatchers.IO) { PhotosApi.restoreItems(serverUrl, cookie, ids) }
                                        detailItems = detailItems.filterNot { it.entryId in selectedTrashIds }
                                        selectedTrashIds = emptySet()
                                        smart = smart.copy(trash = (smart.trash - ids.size).coerceAtLeast(0))
                                        trashBusy = false
                                    }
                                },
                            )
                            CloudoraButton(
                                text = "Delete",
                                variant = ButtonVariant.Danger,
                                height = 34.dp,
                                enabled = !trashBusy,
                                onClick = { showDeleteSelectedTrashConfirm = true },
                            )
                        }
                    }
                }
            }
        }

        if (showClearAllTrashConfirm) {
            AlertDialog(
                onDismissRequest = { showClearAllTrashConfirm = false },
                containerColor = palette.surface,
                titleContentColor = palette.text,
                textContentColor = palette.text,
                title = { Text("Clear All Trash?") },
                text = {
                    Text("Permanently delete all ${detailItems.size} item(s) in Trash from your device and cloud backups? This cannot be undone.")
                },
                confirmButton = {
                    CloudoraButton(
                        text = "Clear All",
                        variant = ButtonVariant.Danger,
                        enabled = !trashBusy,
                        onClick = {
                            showClearAllTrashConfirm = false
                            scope.launch {
                                trashBusy = true
                                val res = withContext(Dispatchers.IO) { PhotosApi.emptyTrash(serverUrl, cookie, null) }
                                if (res.isSuccess) {
                                    detailItems = emptyList()
                                    selectedTrashIds = emptySet()
                                    smart = smart.copy(trash = 0)
                                }
                                trashBusy = false
                            }
                        },
                    )
                },
                dismissButton = {
                    TextButton(onClick = { showClearAllTrashConfirm = false }) { Text("Cancel") }
                },
            )
        }

        if (showDeleteSelectedTrashConfirm) {
            val count = selectedTrashIds.size
            AlertDialog(
                onDismissRequest = { showDeleteSelectedTrashConfirm = false },
                containerColor = palette.surface,
                titleContentColor = palette.text,
                textContentColor = palette.text,
                title = { Text("Delete Permanently?") },
                text = {
                    Text("Permanently delete $count selected item(s) from Trash, your device, and cloud backups? This cannot be undone.")
                },
                confirmButton = {
                    CloudoraButton(
                        text = "Delete",
                        variant = ButtonVariant.Danger,
                        enabled = !trashBusy,
                        onClick = {
                            showDeleteSelectedTrashConfirm = false
                            val ids = selectedTrashIds.toList()
                            scope.launch {
                                trashBusy = true
                                val res = withContext(Dispatchers.IO) { PhotosApi.emptyTrash(serverUrl, cookie, ids) }
                                if (res.isSuccess) {
                                    detailItems = detailItems.filterNot { it.entryId in selectedTrashIds }
                                    selectedTrashIds = emptySet()
                                    smart = smart.copy(trash = (smart.trash - ids.size).coerceAtLeast(0))
                                }
                                trashBusy = false
                            }
                        },
                    )
                },
                dismissButton = {
                    TextButton(onClick = { showDeleteSelectedTrashConfirm = false }) { Text("Cancel") }
                },
            )
        }
        return
    }

    val smartList = listOf(
        SmartBucketUi("favorites", "Favorites", smart.favorites, Icons.Rounded.FavoriteBorder),
        SmartBucketUi("recent", "Recently Added", smart.recentlyAdded, Icons.Rounded.Schedule),
        SmartBucketUi("videos", "Videos", smart.videos, Icons.Rounded.Videocam),
        SmartBucketUi("screenshots", "Screenshots", smart.screenshots, Icons.Rounded.Screenshot),
        SmartBucketUi("documents", "Documents", smart.documents, Icons.Rounded.Description),
        SmartBucketUi("archived", "Archive", smart.archived, Icons.Rounded.Archive),
        SmartBucketUi("trash", "Trash", smart.trash, Icons.Rounded.DeleteOutline),
    )

    Box(modifier = modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
            contentPadding = PaddingValues(top = CloudoraSpacing.md, bottom = bottomInset),
        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        item(span = { GridItemSpan(2) }) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Collections", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = palette.text)
                CloudoraButton(
                    text = "New Album",
                    leadingIcon = Icons.Rounded.Add,
                    role = com.cloudora.client.ui.theme.CloudoraSemanticRole.STORAGE,
                    height = 38.dp,
                    onClick = { showCreateDialog = true },
                )
            }
        }

        items(smartList, key = { it.key }) { bucket ->
            val bucketRole = when (bucket.key) {
                "favorites" -> com.cloudora.client.ui.theme.CloudoraSemanticRole.PHOTOS
                "videos" -> com.cloudora.client.ui.theme.CloudoraSemanticRole.DROP
                "documents" -> com.cloudora.client.ui.theme.CloudoraSemanticRole.CLOUD
                "recent" -> com.cloudora.client.ui.theme.CloudoraSemanticRole.STORAGE
                "screenshots" -> com.cloudora.client.ui.theme.CloudoraSemanticRole.AI
                "archived" -> com.cloudora.client.ui.theme.CloudoraSemanticRole.WARNING
                else -> com.cloudora.client.ui.theme.CloudoraSemanticRole.NEUTRAL
            }
            CloudoraCard(
                role = bucketRole,
                emphasis = CloudoraCardEmphasis.COMPACT,
                modifier = Modifier.fillMaxWidth().clickable { openSmart(bucket.key) },
                contentPadding = PaddingValues(CloudoraSpacing.sm),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CloudoraAccentIconBadge(
                        icon = bucket.icon,
                        role = bucketRole,
                        size = 36.dp,
                    )
                    Column {
                        Text(bucket.title, style = MaterialTheme.typography.labelLarge, color = palette.text)
                        Text("${bucket.count}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    }
                }
            }
        }

        item(span = { GridItemSpan(2) }) {
            Text(
                "Albums",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = palette.text,
                modifier = Modifier.padding(top = CloudoraSpacing.sm),
            )
        }

        if (loading) {
            item(span = { GridItemSpan(2) }) {
                Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
            }
        } else if (albums.isEmpty()) {
            item(span = { GridItemSpan(2) }) {
                EmptyState(
                    icon = Icons.Rounded.PhotoAlbum,
                    title = "No user albums yet",
                    description = "Tap New Album above to organize photos without duplicating records.",
                )
            }
        } else {
            items(albums, key = { it.id }) { album ->
                CloudoraCard(
                    modifier = Modifier.fillMaxWidth().clickable { openAlbumDetail(album) },
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Box(modifier = Modifier.fillMaxWidth().aspectRatio(1.25f).background(palette.surface2), contentAlignment = Alignment.Center) {
                        val cov = album.coverItem
                        if (cov != null && cov.entryId.isNotBlank()) {
                            CloudoraMediaThumbnail(
                                item = cov,
                                serverUrl = serverUrl,
                                defaultDeviceId = deviceId,
                                imageLoader = imageLoader,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, tint = palette.muted)
                        }
                    }
                    Column(modifier = Modifier.padding(CloudoraSpacing.sm)) {
                        Text(album.title, style = MaterialTheme.typography.labelLarge, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${album.mediaCount} items", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    }
                }
            }
        }
        }
        SamsungGalleryTopFadeScrim()
    }
}
