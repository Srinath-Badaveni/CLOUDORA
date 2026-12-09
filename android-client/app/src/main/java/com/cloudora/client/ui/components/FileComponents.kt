package com.cloudora.client.ui.components

import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Size
import com.cloudora.client.RemoteEntryDto
import com.cloudora.client.fmtBytes
import com.cloudora.client.ui.theme.CardShape
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.PillShape
import com.cloudora.client.ui.theme.TabularStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URLEncoder

private object BlurPlaceholderCache {
    private val cache = object : LruCache<String, ImageBitmap>(128) {}

    fun get(key: String): ImageBitmap? = synchronized(cache) { cache.get(key) }

    fun put(key: String, bmp: ImageBitmap) {
        synchronized(cache) { cache.put(key, bmp) }
    }
}

@Immutable
data class FileActionCallbacks(
    val onOpen: (RemoteEntryDto) -> Unit,
    val onLongPress: (RemoteEntryDto) -> Unit,
    val onOpenSheet: (RemoteEntryDto) -> Unit,
)

@Composable
fun CategoryIconBadge(isDir: Boolean, category: String, large: Boolean) {
    if (isDir) {
        Box(
            modifier = Modifier
                .size(if (large) 58.dp else 44.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(CloudoraTheme.palette.accentSoft),
            contentAlignment = Alignment.Center,
        ) {
            DualToneFolderIcon(size = if (large) 38.dp else 28.dp)
        }
        return
    }
    val palette = CloudoraTheme.palette
    val (icon, tint, bg) = when {
        category == "image" -> Triple(Icons.Rounded.Image, palette.ok, palette.okSoft)
        category == "video" -> Triple(Icons.Rounded.Videocam, palette.accent2, palette.accentSoft)
        category == "pdf" -> Triple(Icons.Rounded.PictureAsPdf, palette.danger, palette.dangerSoft)
        category == "text" || category == "document" -> Triple(Icons.Rounded.Description, palette.warn, palette.warnSoft)
        category == "audio" -> Triple(Icons.Rounded.AudioFile, palette.secondary, palette.accentSoft)
        else -> Triple(Icons.Rounded.InsertDriveFile, palette.muted, palette.surface2)
    }
    Box(
        modifier = Modifier
            .size(if (large) 58.dp else 44.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bg),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(if (large) 28.dp else 22.dp))
    }
}

private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "svg", "avif")
private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "3gp")

private fun RemoteEntryDto.isImageFile(): Boolean {
    if (isDir) return false
    val ext = name.substringAfterLast('.', "").lowercase()
    return mimeCategory == "image" || ext in IMAGE_EXTENSIONS
}

private fun RemoteEntryDto.isVideoFile(): Boolean {
    if (isDir) return false
    val ext = name.substringAfterLast('.', "").lowercase()
    return mimeCategory == "video" || ext in VIDEO_EXTENSIONS
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileGridCard(
    item: RemoteEntryDto,
    thumbnailUrl: String?,
    previewUrl: String?,
    imageLoader: ImageLoader,
    isSelected: Boolean,
    selectionMode: Boolean,
    isOnline: Boolean,
    callbacks: FileActionCallbacks,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val isImage = item.isImageFile()
    val isVideo = item.isVideoFile()
    val isMedia = isImage || isVideo
    val borderColor = if (isSelected) palette.accent else palette.border
    val bgColor = if (isSelected) palette.surface3 else palette.surface
    val interactionSource = remember { MutableInteractionSource() }
    val pressScale = rememberOneUiPressScale(interactionSource, pressedScale = 0.968f)
    var usePreviewFallback by remember(thumbnailUrl, isOnline) { mutableStateOf(false) }
    var imageFailed by remember(thumbnailUrl, isOnline) { mutableStateOf(false) }
    val activeUrl = if (usePreviewFallback && isImage && !previewUrl.isNullOrBlank()) previewUrl else thumbnailUrl
    val req = remember(context, activeUrl) {
        activeUrl?.let {
            ImageRequest.Builder(context)
                .data(it)
                .size(Size(360, 270))
                .crossfade(110)
                .build()
        }
    }

    Surface(
        shape = CardShape,
        color = bgColor,
        border = BorderStroke(if (isSelected) 2.dp else 0.8.dp, borderColor),
        shadowElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(CardShape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = { callbacks.onOpen(item) },
                onLongClick = { callbacks.onLongPress(item) },
            ),
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(4f / 3f)
                    .background(palette.surface2),
                contentAlignment = Alignment.Center,
            ) {
                if (isMedia && req != null && !imageFailed) {
                    AsyncImage(
                        model = req,
                        imageLoader = imageLoader,
                        contentDescription = item.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        onError = {
                            if (!usePreviewFallback && isImage && !previewUrl.isNullOrBlank()) {
                                usePreviewFallback = true
                            } else {
                                imageFailed = true
                            }
                        },
                    )
                } else {
                    CategoryIconBadge(item.isDir, item.mimeCategory, large = true)
                }

                if (isVideo) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.62f))
                            .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = "Video", tint = Color.White, modifier = Modifier.size(22.dp))
                    }
                }

                if (selectionMode || isSelected) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .size(24.dp)
                            .clip(CircleShape)
                            .background(if (isSelected) palette.accent else Color.Black.copy(alpha = 0.55f))
                            .border(1.5.dp, if (isSelected) palette.accent else Color.White.copy(alpha = 0.7f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (isSelected) {
                            Icon(Icons.Rounded.Check, contentDescription = "Selected", tint = palette.onAccent, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = CloudoraSpacing.sm, end = 4.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = if (item.isDir) "Folder" else fmtBytes(item.size),
                        style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        color = palette.muted,
                        maxLines = 1,
                    )
                }
                if (isOnline && !selectionMode) {
                    IconButton(
                        onClick = { callbacks.onOpenSheet(item) },
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(Icons.Rounded.MoreHoriz, contentDescription = "Actions for ${item.name}", tint = palette.muted)
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FileListRow(
    item: RemoteEntryDto,
    isSelected: Boolean,
    selectionMode: Boolean,
    isOnline: Boolean,
    callbacks: FileActionCallbacks,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val bgColor = if (isSelected) palette.surface3 else palette.surface
    val borderColor = if (isSelected) palette.accent else palette.border
    val rowShape = RoundedCornerShape(24.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val pressScale = rememberOneUiPressScale(interactionSource, pressedScale = 0.978f)

    Surface(
        shape = rowShape,
        color = bgColor,
        border = BorderStroke(if (isSelected) 1.5.dp else 0.8.dp, borderColor),
        shadowElevation = 0.dp,
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer {
                scaleX = pressScale
                scaleY = pressScale
            }
            .clip(rowShape)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = { callbacks.onOpen(item) },
                onLongClick = { callbacks.onLongPress(item) },
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 60.dp)
                .padding(start = CloudoraSpacing.sm, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selectionMode || isSelected) {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) palette.accent else palette.surface2)
                        .border(1.5.dp, if (isSelected) palette.accent else palette.border, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isSelected) {
                        Icon(Icons.Rounded.Check, contentDescription = "Selected", tint = palette.onAccent, modifier = Modifier.size(15.dp))
                    }
                }
                Spacer(Modifier.width(CloudoraSpacing.sm))
            }

            CategoryIconBadge(item.isDir, item.mimeCategory, large = false)
            Spacer(Modifier.width(CloudoraSpacing.sm))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (item.isDir) "Folder" else "${fmtBytes(item.size)} · ${item.mimeCategory}",
                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                    color = palette.muted,
                    maxLines = 1,
                )
            }

            if (isOnline && !selectionMode) {
                IconButton(
                    onClick = { callbacks.onOpenSheet(item) },
                    modifier = Modifier.size(48.dp),
                ) {
                    Icon(Icons.Rounded.MoreHoriz, contentDescription = "Actions for ${item.name}", tint = palette.muted)
                }
            }
        }
    }
}

/**
 * Shared monochrome gallery thumbnail with blur placeholder + automatic 404 fallback
 * to E2EE full preview stream (matching FileGridCard behavior) so all tabs render thumbnails.
 */
@Composable
fun CloudoraMediaThumbnail(
    item: RemoteEntryDto,
    serverUrl: String,
    defaultDeviceId: String,
    imageLoader: ImageLoader,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val base = serverUrl.trim().trimEnd('/')
    val dev = item.deviceId.ifBlank { defaultDeviceId }
    val lowerName = remember(item.name) { item.name.lowercase() }
    val extBadge = remember(item.name, item.mimeCategory) {
        val ext = item.name.substringAfterLast('.', "").trim()
        if (ext.isNotBlank() && ext.length <= 8) ext.uppercase() else item.mimeCategory.ifBlank { "FILE" }.uppercase()
    }
    val isVideo = item.mediaKind == "video" || item.isVideoFile()
    val isImage = !isVideo && (item.mediaKind == "photo" || item.isImageFile())
    val isPdf = item.mimeCategory == "pdf" || lowerName.endsWith(".pdf")
    val isSheet = item.mimeCategory == "spreadsheet" || lowerName.substringAfterLast('.', "") in setOf("xlsx", "xls", "ods", "csv")
    val isAudio = item.mimeCategory == "audio" || lowerName.substringAfterLast('.', "") in setOf("mp3", "m4a", "wav", "ogg", "flac", "aac")
    val isArchive = item.mimeCategory == "archive" || lowerName.substringAfterLast('.', "") in setOf("zip", "rar", "7z", "tar", "gz")
    val isCodeOrText = item.mimeCategory == "text" || lowerName.substringAfterLast('.', "") in setOf(
        "txt", "md", "json", "log", "xml", "yaml", "yml", "html", "htm", "css", "js", "ts", "tsx", "jsx", "py", "kt", "java", "sql", "sh", "ini", "conf"
    )
    val isDocumentLike = !isImage && !isVideo
    val shouldFetchThumb = isImage || isVideo || isPdf
    val canFallback = isImage && (item.size <= 0L || item.size <= 14L * 1024L * 1024L)

    val thumbUrl = remember(base, dev, item.volumeKey, item.entryId, item.thumbPackDriveId, item.thumbOffset, item.thumbLength) {
        if (base.isBlank() || dev.isBlank() || item.entryId.isBlank()) null
        else if (item.thumbPackDriveId.isNotBlank() && item.thumbLength > 0L) {
            "$base/api/files/thumb-pack/${URLEncoder.encode(item.thumbPackDriveId, "UTF-8")}?entryId=${URLEncoder.encode(item.entryId, "UTF-8")}&off=${item.thumbOffset}&len=${item.thumbLength}&vId=${URLEncoder.encode(item.vaultId, "UTF-8")}&kv=${item.keyVersion}&vkv=${item.vaultKeyVersion}"
        } else {
            "$base/api/files/thumbnail?deviceId=${URLEncoder.encode(dev, "UTF-8")}&volumeKey=${URLEncoder.encode(item.volumeKey.ifBlank { "internal" }, "UTF-8")}&entryId=${URLEncoder.encode(item.entryId, "UTF-8")}"
        }
    }
    val previewUrl = remember(base, dev, item.volumeKey, item.entryId, item.relativePath, item.encryptionVersion) {
        if (base.isBlank() || dev.isBlank() || item.entryId.isBlank()) null
        else if (item.encryptionVersion in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3")) {
            "$base/api/transfers/download?deviceId=${URLEncoder.encode(dev, "UTF-8")}&volumeKey=${URLEncoder.encode(item.volumeKey.ifBlank { "internal" }, "UTF-8")}&fileId=${URLEncoder.encode(item.entryId, "UTF-8")}"
        } else {
            "$base/api/transfers/download?deviceId=${URLEncoder.encode(dev, "UTF-8")}&volumeKey=${URLEncoder.encode(item.volumeKey.ifBlank { "internal" }, "UTF-8")}&path=${URLEncoder.encode(item.relativePath, "UTF-8")}&preview=1"
        }
    }

    var usePreviewFallback by remember(thumbUrl) { mutableStateOf(false) }
    var imageLoaded by remember(thumbUrl) { mutableStateOf(false) }
    var imageFailed by remember(thumbUrl) { mutableStateOf(false) }
    val activeUrl = if (usePreviewFallback && canFallback && !previewUrl.isNullOrBlank()) previewUrl else thumbUrl
    val req = remember(context, activeUrl) {
        activeUrl?.let {
            ImageRequest.Builder(context)
                .data(it)
                .size(Size(320, 320))
                .crossfade(100)
                .build()
        }
    }

    val cachedBlur = remember(item.blurDataUrl) {
        if (item.blurDataUrl.isBlank()) null else BlurPlaceholderCache.get(item.blurDataUrl)
    }
    val blurBmp by produceState(initialValue = cachedBlur, item.blurDataUrl, imageLoaded) {
        if (value != null || imageLoaded) return@produceState
        val b64 = item.blurDataUrl.substringAfter("base64,", "")
        if (b64.isBlank()) return@produceState
        val decoded = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
            }.getOrNull()
        }
        if (decoded != null) {
            BlurPlaceholderCache.put(item.blurDataUrl, decoded)
            value = decoded
        }
    }

    val (docIcon, docTint) = remember(isPdf, isSheet, isAudio, isArchive, isCodeOrText, item.mediaKind, item.mimeCategory) {
        when {
            isPdf -> Icons.Rounded.PictureAsPdf to Color(0xFFEF4444)
            isSheet -> Icons.Rounded.TableChart to Color(0xFF22C55E)
            isAudio -> Icons.Rounded.AudioFile to Color(0xFFA855F7)
            isArchive -> Icons.Rounded.FolderZip to Color(0xFFF59E0B)
            isCodeOrText -> Icons.Rounded.Code to Color(0xFF38BDF8)
            item.mediaKind == "document" || item.mimeCategory == "document" -> Icons.Rounded.Description to Color(0xFF3B82F6)
            else -> Icons.Rounded.InsertDriveFile to Color(0xFF9CA3AF)
        }
    }

    Box(modifier = modifier.background(palette.surface2), contentAlignment = Alignment.Center) {
        if (blurBmp != null && !imageLoaded) {
            Image(
                bitmap = blurBmp!!,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (shouldFetchThumb && req != null && !imageFailed) {
            AsyncImage(
                model = req,
                imageLoader = imageLoader,
                contentDescription = item.name,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { imageLoaded = true },
                onError = {
                    if (!usePreviewFallback && canFallback && !previewUrl.isNullOrBlank()) {
                        usePreviewFallback = true
                    } else {
                        imageFailed = true
                    }
                },
            )
        } else if (isDocumentLike) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(docTint.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = docIcon,
                        contentDescription = extBadge,
                        tint = docTint,
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.height(5.dp))
                Surface(
                    shape = PillShape,
                    color = docTint.copy(alpha = 0.18f),
                ) {
                    Text(
                        text = extBadge,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.text,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
                Spacer(Modifier.height(14.dp))
            }
        } else {
            Icon(
                if (isVideo) Icons.Rounded.Videocam else Icons.Rounded.Image,
                contentDescription = null,
                tint = palette.muted,
            )
        }

        if (isDocumentLike || (imageFailed && item.name.isNotBlank())) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.72f))
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            ) {
                Text(
                    text = item.name.ifBlank { extBadge },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (item.size > 0L) {
                    Text(
                        text = fmtBytes(item.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.75f),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}
