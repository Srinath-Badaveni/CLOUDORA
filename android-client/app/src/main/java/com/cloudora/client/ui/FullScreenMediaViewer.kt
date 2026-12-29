package com.cloudora.client.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.cloudora.client.ClientStreamingVideoPlayer
import com.cloudora.client.CloudApiClient
import com.cloudora.client.PhotosApi
import com.cloudora.client.PhotosCatalogDiskCache
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.crypto.MediaCacheManager
import com.cloudora.client.ui.components.ButtonVariant
import com.cloudora.client.ui.components.CloudoraButton
import com.cloudora.client.ui.theme.CloudoraMotion
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URLEncoder

private fun isValidImageBytes(bytes: ByteArray): Boolean {
    if (bytes.isEmpty()) return false
    return runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        bounds.outWidth > 0 && bounds.outHeight > 0
    }.getOrDefault(false)
}

private fun decodeBoundedPreviewBitmap(bytes: ByteArray, maxDim: Int = 2048): androidx.compose.ui.graphics.ImageBitmap? {
    if (bytes.isEmpty()) return null
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var inSample = 1
        while (bounds.outWidth / inSample > maxDim || bounds.outHeight / inSample > maxDim) {
            inSample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = inSample
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)?.asImageBitmap()
    } catch (_: Throwable) {
        null
    }
}

private fun formatFileSizeReadable(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format("%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format("%.1f MB", mb)
    return String.format("%.2f GB", mb / 1024.0)
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun FullScreenMediaViewer(
    items: List<RemoteEntryDto>,
    initialEntry: RemoteEntryDto,
    serverUrl: String,
    cookie: String,
    defaultDeviceId: String,
    onDismiss: () -> Unit,
    onDownload: (RemoteEntryDto) -> Unit,
    onShare: (RemoteEntryDto) -> Unit,
    onAddToAlbum: (RemoteEntryDto) -> Unit,
    onItemMutated: (RemoteEntryDto) -> Unit,
    onItemDeleted: (RemoteEntryDto) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val palette = CloudoraTheme.palette
    val imageLoader = remember(cookie) { buildCloudoraImageLoader(context) { cookie } }

    val startIdx = remember(items, initialEntry) {
        items.indexOfFirst { it.entryId == initialEntry.entryId && it.volumeKey == initialEntry.volumeKey }
            .takeIf { it >= 0 } ?: 0
    }
    val pagerState = rememberPagerState(initialPage = startIdx) { items.size.coerceAtLeast(1) }

    val motion = CloudoraTheme.motion
    var chromeVisible by remember { mutableStateOf(true) }
    var showInfoSheet by remember { mutableStateOf(false) }
    var currentZoom by remember { mutableFloatStateOf(1f) }
    var actionStatusMsg by remember { mutableStateOf<String?>(null) }
    val videoControlsBottomPad by animateDpAsState(
        targetValue = if (chromeVisible) 70.dp else 0.dp,
        animationSpec = tween(durationMillis = motion.duration(CloudoraMotion.MediumMs)),
        label = "videoControlsBottomPad",
    )

    LaunchedEffect(actionStatusMsg) {
        if (actionStatusMsg != null) {
            delay(2800L)
            actionStatusMsg = null
        }
    }

    val currentEntry = items.getOrElse(pagerState.currentPage) { initialEntry }

    // Prefetch adjacent thumbnails + full-res photo bytes cleanly for 0ms swipe transitions
    val prefetchInFlight = remember { java.util.Collections.synchronizedSet(mutableSetOf<String>()) }
    LaunchedEffect(pagerState.currentPage) {
        currentZoom = 1f
        val base = serverUrl.trim().trimEnd('/')
        val neighbors = listOfNotNull(
            items.getOrNull(pagerState.currentPage + 1),
            items.getOrNull(pagerState.currentPage - 1),
            items.getOrNull(pagerState.currentPage + 2),
        )
        for (n in neighbors) {
            val dev = n.deviceId.ifBlank { defaultDeviceId }
            if (n.entryId.isNotBlank() && dev.isNotBlank() && base.isNotBlank()) {
                val u = if (n.thumbPackDriveId.isNotBlank() && n.thumbLength > 0L) {
                    "$base/api/files/thumb-pack/${URLEncoder.encode(n.thumbPackDriveId, "UTF-8")}?entryId=${URLEncoder.encode(n.entryId, "UTF-8")}&off=${n.thumbOffset}&len=${n.thumbLength}&vId=${URLEncoder.encode(n.vaultId, "UTF-8")}&kv=${n.keyVersion}&vkv=${n.vaultKeyVersion}"
                } else {
                    "$base/api/files/thumbnail?deviceId=${URLEncoder.encode(dev, "UTF-8")}&volumeKey=${URLEncoder.encode(n.volumeKey, "UTF-8")}&entryId=${URLEncoder.encode(n.entryId, "UTF-8")}"
                }
                imageLoader.enqueue(ImageRequest.Builder(context).data(u).build())
            }
        }
        // Background full-res prefetch for adjacent photos into MediaCacheManager
        withContext(Dispatchers.IO) {
            for (n in neighbors) {
                val dev = n.deviceId.ifBlank { defaultDeviceId }
                val nExt = n.name.substringAfterLast('.', "").lowercase()
                val nIsVid = n.mediaKind == "video" || n.mimeCategory == "video" || nExt in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v")
                if (nIsVid || n.entryId.isBlank() || dev.isBlank()) continue
                if (n.size > 24L * 1024L * 1024L) continue
                val existing = MediaCacheManager.getCachedFile(context.cacheDir, dev, n)
                if (existing != null) continue
                if (!prefetchInFlight.add(n.entryId)) continue
                try {
                    CloudApiClient.fetchPreviewBytes(
                        serverUrl = serverUrl,
                        cookie = cookie,
                        deviceId = dev,
                        volumeKey = n.volumeKey.ifBlank { "internal" },
                        path = n.relativePath,
                        entryId = n.entryId,
                        encryptionVersion = n.encryptionVersion,
                    ).onSuccess { fetched ->
                        MediaCacheManager.putBytes(context.cacheDir, dev, n, fetched)
                    }
                } finally {
                    prefetchInFlight.remove(n.entryId)
                }
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            HorizontalPager(
                state = pagerState,
                userScrollEnabled = currentZoom <= 1.05f,
                modifier = Modifier.fillMaxSize(),
            ) { page ->
                val item = items.getOrElse(page) { initialEntry }
                val effDeviceId = item.deviceId.ifBlank { defaultDeviceId }
                val ext = item.name.substringAfterLast('.', "").lowercase()
                val isVid = item.mediaKind == "video" || item.mimeCategory == "video" || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v")

                if (isVid) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        ClientStreamingVideoPlayer(
                            entry = item,
                            serverUrl = serverUrl,
                            cookie = cookie,
                            deviceId = effDeviceId,
                            bottomControlsPadding = videoControlsBottomPad,
                            onControlsToggle = { visible -> chromeVisible = visible },
                        )
                    }
                } else {
                    var scale by remember(item.entryId) { mutableFloatStateOf(1f) }
                    var offsetX by remember(item.entryId) { mutableFloatStateOf(0f) }
                    var offsetY by remember(item.entryId) { mutableFloatStateOf(0f) }
                    var fullBytes by remember(item.entryId) { mutableStateOf<ByteArray?>(null) }
                    var loadErr by remember(item.entryId) { mutableStateOf<String?>(null) }
                    var loadingFull by remember(item.entryId) { mutableStateOf(true) }
                    var retryKey by remember(item.entryId) { mutableIntStateOf(0) }

                    LaunchedEffect(item.entryId, retryKey) {
                        loadingFull = true
                        loadErr = null
                        val res = withContext(Dispatchers.IO) {
                            MediaCacheManager.pruneExpired(context.cacheDir)
                            val cached = MediaCacheManager.getCachedFile(context.cacheDir, effDeviceId, item)
                            val validCached = cached?.let { f ->
                                runCatching { f.readBytes() }.getOrNull()?.takeIf { b ->
                                    isValidImageBytes(b)
                                }
                            }
                            if (validCached != null) {
                                Result.success(validCached)
                            } else {
                                if (cached != null) runCatching { cached.delete() }
                                CloudApiClient.fetchPreviewBytes(
                                    serverUrl = serverUrl,
                                    cookie = cookie,
                                    deviceId = effDeviceId,
                                    volumeKey = item.volumeKey.ifBlank { "internal" },
                                    path = item.relativePath,
                                    entryId = item.entryId,
                                    encryptionVersion = item.encryptionVersion,
                                ).onSuccess { fetched ->
                                    MediaCacheManager.putBytes(context.cacheDir, effDeviceId, item, fetched)
                                }
                            }
                        }
                        loadingFull = false
                        res.onSuccess { fullBytes = it }.onFailure { loadErr = it.message }
                    }

                    val thumbUrl = remember(item.entryId, effDeviceId, serverUrl, item.thumbPackDriveId, item.thumbOffset, item.thumbLength) {
                        val b = serverUrl.trim().trimEnd('/')
                        if (item.entryId.isBlank() || effDeviceId.isBlank() || b.isBlank()) null
                        else if (item.thumbPackDriveId.isNotBlank() && item.thumbLength > 0L) {
                            "$b/api/files/thumb-pack/${URLEncoder.encode(item.thumbPackDriveId, "UTF-8")}?entryId=${URLEncoder.encode(item.entryId, "UTF-8")}&off=${item.thumbOffset}&len=${item.thumbLength}&vId=${URLEncoder.encode(item.vaultId, "UTF-8")}&kv=${item.keyVersion}&vkv=${item.vaultKeyVersion}"
                        } else {
                            "$b/api/files/thumbnail?deviceId=${URLEncoder.encode(effDeviceId, "UTF-8")}&volumeKey=${URLEncoder.encode(item.volumeKey, "UTF-8")}&entryId=${URLEncoder.encode(item.entryId, "UTF-8")}"
                        }
                    }

                    val fullBmp = remember(fullBytes) {
                        fullBytes?.let { decodeBoundedPreviewBitmap(it) }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(item.entryId) {
                                detectTapGestures(
                                    onTap = { chromeVisible = !chromeVisible },
                                    onDoubleTap = {
                                        if (scale > 1.05f) {
                                            scale = 1f
                                            offsetX = 0f
                                            offsetY = 0f
                                        } else {
                                            scale = 2.5f
                                        }
                                        if (page == pagerState.currentPage) currentZoom = scale
                                    },
                                )
                            }
                            .pointerInput(item.entryId) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    var isPinching = false
                                    do {
                                        val event = awaitPointerEvent()
                                        val canceled = event.changes.any { it.isConsumed }
                                        if (canceled) break
                                        val pointerCount = event.changes.count { it.pressed }
                                        if (pointerCount >= 2) isPinching = true
                                        val shouldHandle = isPinching || pointerCount >= 2 || scale > 1.05f
                                        if (shouldHandle) {
                                            val zoomChange = event.calculateZoom()
                                            val panChange = event.calculatePan()
                                            val nextScale = (scale * zoomChange).coerceIn(1f, 4.5f)
                                            scale = nextScale
                                            if (page == pagerState.currentPage) currentZoom = nextScale
                                            if (nextScale > 1.05f) {
                                                val maxPanX = size.width * (nextScale - 1f) * 0.55f
                                                val maxPanY = size.height * (nextScale - 1f) * 0.55f
                                                offsetX = (offsetX + panChange.x).coerceIn(-maxPanX, maxPanX)
                                                offsetY = (offsetY + panChange.y).coerceIn(-maxPanY, maxPanY)
                                            } else {
                                                offsetX = 0f
                                                offsetY = 0f
                                            }
                                            event.changes.forEach { it.consume() }
                                        }
                                    } while (event.changes.any { it.pressed })
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (fullBmp != null) {
                            Image(
                                bitmap = fullBmp,
                                contentDescription = item.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        scaleX = scale
                                        scaleY = scale
                                        translationX = offsetX
                                        translationY = offsetY
                                    },
                            )
                        } else if (thumbUrl != null) {
                            AsyncImage(
                                model = ImageRequest.Builder(context).data(thumbUrl).build(),
                                imageLoader = imageLoader,
                                contentDescription = item.name,
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else if (item.blurDataUrl.contains("base64,")) {
                            val blurBmp = remember(item.blurDataUrl) {
                                runCatching {
                                    val b64 = item.blurDataUrl.substringAfter("base64,")
                                    val b = Base64.decode(b64, Base64.DEFAULT)
                                    BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                                }.getOrNull()
                            }
                            if (blurBmp != null) {
                                Image(bitmap = blurBmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                            }
                        }

                        if (loadingFull) {
                            CircularProgressIndicator(
                                color = Color.White,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 84.dp).size(26.dp),
                                strokeWidth = 2.dp,
                            )
                        } else if (loadErr != null && fullBmp == null) {
                            Surface(
                                color = Color(0xCC121215),
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.padding(CloudoraSpacing.lg),
                            ) {
                                Column(
                                    modifier = Modifier.padding(CloudoraSpacing.md),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(loadErr ?: "Load failed", color = Color.White, style = MaterialTheme.typography.bodySmall)
                                    Button(onClick = { retryKey++ }) { Text("Retry") }
                                }
                            }
                        }
                    }
                }
            }

            // Top Chrome
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(tween(durationMillis = motion.duration(CloudoraMotion.FastMs))),
                exit = fadeOut(tween(durationMillis = motion.duration(CloudoraMotion.FastMs))),
                modifier = Modifier.align(Alignment.TopCenter),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.8f), Color.Transparent)))
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = Color.White)
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = currentEntry.name,
                                style = MaterialTheme.typography.titleSmall,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${pagerState.currentPage + 1}/${items.size.coerceAtLeast(1)} · ${currentEntry.takenAt.take(10)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.72f),
                            )
                        }
                    }
                    Row {
                        IconButton(onClick = {
                            val nextFav = !currentEntry.isFavorite
                            onItemMutated(currentEntry.copy(isFavorite = nextFav))
                            scope.launch(Dispatchers.IO) {
                                val res = PhotosApi.patchFlags(serverUrl, cookie, currentEntry.entryId, isFavorite = nextFav)
                                if (res.isFailure) {
                                    PhotosCatalogDiskCache.queueOfflineOp(
                                        context,
                                        JSONObject().put("type", "flag").put("entryId", currentEntry.entryId).put("isFavorite", nextFav),
                                    )
                                }
                            }
                        }) {
                            Icon(
                                if (currentEntry.isFavorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                contentDescription = "Favorite",
                                tint = Color.White,
                            )
                        }
                        IconButton(onClick = { showInfoSheet = true }) {
                            Icon(Icons.Rounded.Info, contentDescription = "Photo details", tint = Color.White)
                        }
                    }
                }
            }

            // Bottom Action Bar (with clear compact labels)
            AnimatedVisibility(
                visible = chromeVisible,
                enter = fadeIn(tween(durationMillis = motion.duration(CloudoraMotion.FastMs))),
                exit = fadeOut(tween(durationMillis = motion.duration(CloudoraMotion.FastMs))),
                modifier = Modifier.align(Alignment.BottomCenter),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.90f))))
                        .windowInsetsPadding(WindowInsets.navigationBars)
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val effDev = currentEntry.deviceId.ifBlank { defaultDeviceId }
                    val effVol = currentEntry.volumeKey.ifBlank { "internal" }

                    ViewerBottomActionItem(
                        icon = Icons.Rounded.Share,
                        label = "Share",
                        onClick = { onShare(currentEntry) },
                        modifier = Modifier.weight(1f),
                    )
                    ViewerBottomActionItem(
                        icon = Icons.Rounded.CreateNewFolder,
                        label = "Album",
                        onClick = { onAddToAlbum(currentEntry) },
                        modifier = Modifier.weight(1f),
                    )
                    ViewerBottomActionItem(
                        icon = if (currentEntry.pinnedImportant) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                        label = if (currentEntry.pinnedImportant) "Pinned" else "Pin",
                        tint = if (currentEntry.pinnedImportant) Color(0xFFFFD54F) else Color.White,
                        onClick = {
                            val wantPin = !currentEntry.pinnedImportant
                            onItemMutated(currentEntry.copy(pinnedImportant = wantPin))
                            actionStatusMsg = if (wantPin) "Pinning Important to Cloud..." else "Unpinning Important..."
                            scope.launch(Dispatchers.IO) {
                                val res = CloudApiClient.toggleImportantPinAndSync(
                                    serverUrl = serverUrl,
                                    cookie = cookie,
                                    deviceId = effDev,
                                    volumeKey = effVol,
                                    entryId = currentEntry.entryId,
                                    pinnedImportant = wantPin,
                                )
                                withContext(Dispatchers.Main) {
                                    actionStatusMsg = res.getOrElse { it.message ?: "Pin update failed" }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    ViewerBottomActionItem(
                        icon = if (currentEntry.inCloudCache) Icons.Rounded.CloudDone else Icons.Rounded.CloudUpload,
                        label = "Cloud",
                        onClick = {
                            actionStatusMsg = "Saving to Cloud cache..."
                            scope.launch(Dispatchers.IO) {
                                val res = CloudApiClient.saveFilesToCloudLru(
                                    serverUrl = serverUrl,
                                    cookie = cookie,
                                    deviceId = effDev,
                                    volumeKey = effVol,
                                    items = listOf(currentEntry),
                                )
                                withContext(Dispatchers.Main) {
                                    if (res.isSuccess) {
                                        onItemMutated(currentEntry.copy(inCloudCache = true))
                                    }
                                    actionStatusMsg = res.getOrElse { it.message ?: "Save to Cloud failed" }
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    ViewerBottomActionItem(
                        icon = Icons.Rounded.Download,
                        label = "Phone",
                        onClick = { onDownload(currentEntry) },
                        modifier = Modifier.weight(1f),
                    )
                    ViewerBottomActionItem(
                        icon = if (currentEntry.isArchived) Icons.Rounded.Unarchive else Icons.Rounded.Archive,
                        label = "Archive",
                        onClick = {
                            val nextArch = !currentEntry.isArchived
                            onItemMutated(currentEntry.copy(isArchived = nextArch))
                            scope.launch(Dispatchers.IO) {
                                PhotosApi.patchFlags(serverUrl, cookie, currentEntry.entryId, isArchived = nextArch)
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    ViewerBottomActionItem(
                        icon = if (currentEntry.isDeleted) Icons.Rounded.RestoreFromTrash else Icons.Rounded.DeleteOutline,
                        label = if (currentEntry.isDeleted) "Restore" else "Trash",
                        onClick = {
                            scope.launch(Dispatchers.IO) {
                                PhotosApi.batchFlags(serverUrl, cookie, listOf(currentEntry.entryId), isDeleted = !currentEntry.isDeleted)
                            }
                            onItemDeleted(currentEntry)
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            actionStatusMsg?.let { msg ->
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = Color(0xD916161B),
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .padding(top = 68.dp, start = 20.dp, end = 20.dp),
                ) {
                    Text(
                        text = msg,
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (showInfoSheet) {
            ModalBottomSheet(
                onDismissRequest = { showInfoSheet = false },
                containerColor = palette.surface,
                contentColor = palette.text,
            ) {
                val effDev = currentEntry.deviceId.ifBlank { defaultDeviceId }
                val effVol = currentEntry.volumeKey.ifBlank { "internal" }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = CloudoraSpacing.lg, vertical = CloudoraSpacing.sm)
                        .padding(bottom = CloudoraSpacing.xl),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Details", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CloudoraButton(
                            text = if (currentEntry.pinnedImportant) "Pinned Important" else "Pin Important",
                            leadingIcon = if (currentEntry.pinnedImportant) Icons.Rounded.Star else Icons.Rounded.StarBorder,
                            variant = if (currentEntry.pinnedImportant) ButtonVariant.Primary else ButtonVariant.Secondary,
                            onClick = {
                                val wantPin = !currentEntry.pinnedImportant
                                onItemMutated(currentEntry.copy(pinnedImportant = wantPin))
                                actionStatusMsg = if (wantPin) "Pinning Important to Cloud..." else "Unpinning Important..."
                                scope.launch(Dispatchers.IO) {
                                    val res = CloudApiClient.toggleImportantPinAndSync(
                                        serverUrl = serverUrl,
                                        cookie = cookie,
                                        deviceId = effDev,
                                        volumeKey = effVol,
                                        entryId = currentEntry.entryId,
                                        pinnedImportant = wantPin,
                                    )
                                    withContext(Dispatchers.Main) {
                                        actionStatusMsg = res.getOrElse { it.message ?: "Pin update failed" }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        CloudoraButton(
                            text = if (currentEntry.inCloudCache) "Saved to Cloud" else "Save to Cloud",
                            leadingIcon = if (currentEntry.inCloudCache) Icons.Rounded.CloudDone else Icons.Rounded.CloudUpload,
                            variant = ButtonVariant.Secondary,
                            onClick = {
                                actionStatusMsg = "Saving to Cloud LRU..."
                                scope.launch(Dispatchers.IO) {
                                    val res = CloudApiClient.saveFilesToCloudLru(
                                        serverUrl = serverUrl,
                                        cookie = cookie,
                                        deviceId = effDev,
                                        volumeKey = effVol,
                                        items = listOf(currentEntry),
                                    )
                                    withContext(Dispatchers.Main) {
                                        if (res.isSuccess) {
                                            onItemMutated(currentEntry.copy(inCloudCache = true))
                                        }
                                        actionStatusMsg = res.getOrElse { it.message ?: "Save to Cloud failed" }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Text(
                        text = "Pin Important saves only to your dedicated Important Cloud role (never auto-removed). Save to Cloud uploads an encrypted copy to your LRU Cloud Cache for offline access.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    DetailLine("Filename", currentEntry.name)
                    DetailLine("Capture Date", currentEntry.takenAt.ifBlank { "Unavailable" })
                    DetailLine("Uploaded", currentEntry.uploadedAt.ifBlank { currentEntry.modifiedAt })
                    DetailLine(
                        "Resolution",
                        if (currentEntry.width > 0 && currentEntry.height > 0) "${currentEntry.width} × ${currentEntry.height}" else "Not recorded",
                    )
                    DetailLine("Size", formatFileSizeReadable(currentEntry.size))
                    DetailLine("Type", currentEntry.mediaKind.ifBlank { currentEntry.mimeCategory })
                    if (currentEntry.cameraMake.isNotBlank() || currentEntry.cameraModel.isNotBlank()) {
                        DetailLine("Camera", "${currentEntry.cameraMake} ${currentEntry.cameraModel}".trim())
                    }
                    if (currentEntry.locationLabel.isNotBlank()) {
                        DetailLine("Location", currentEntry.locationLabel)
                    }
                    DetailLine("Encryption", "${currentEntry.encryptionVersion} (keys stored on device only)")
                    val providers = buildList {
                        if (currentEntry.onAgent) add("Agent Device")
                        if (currentEntry.inDrive) add("Google Drive")
                        if (currentEntry.inCloudCache && currentEntry.cloudCacheProvider.isNotBlank()) add(currentEntry.cloudCacheProvider)
                        if (currentEntry.hasVideoCache) add("Video Cache (${currentEntry.videoCacheProvider})")
                    }.joinToString(" · ").ifBlank { currentEntry.storageBackend }
                    DetailLine("Storage & Replicas", providers)
                    DetailLine("Backup State", if (currentEntry.inDrive || currentEntry.inCloudCache || currentEntry.hasVideoCache) "Backed up to Cloud" else "On device only")
                }
            }
        }
    }
}

@Composable
private fun ViewerBottomActionItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Color.White,
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(21.dp))
        Text(
            text = label,
            fontSize = 10.sp,
            color = Color.White.copy(alpha = 0.88f),
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    val palette = CloudoraTheme.palette
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = palette.muted)
        Spacer(Modifier.height(2.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = palette.text)
        Spacer(Modifier.height(8.dp))
        HorizontalDivider(color = palette.border)
    }
}
