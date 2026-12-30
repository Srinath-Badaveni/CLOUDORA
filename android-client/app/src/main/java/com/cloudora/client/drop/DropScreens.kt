package com.cloudora.client.drop

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.cloudora.client.CloudApiClient
import com.cloudora.client.DeviceDto
import com.cloudora.client.ui.components.*
import com.cloudora.client.ui.theme.CloudoraSemanticRole
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class DropSubTab { SEND, HISTORY, SETTINGS }

@Composable
fun DropHomeScreen(
    serverUrl: String = "",
    cookie: String? = null,
    registeredDevices: List<DeviceDto> = emptyList(),
    pendingOAuthCode: String? = null,
    onConsumeOAuthCode: () -> Unit = {},
    initialSharedUris: List<Uri> = emptyList(),
    onConsumeSharedUris: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val palette = CloudoraTheme.palette
    val scope = rememberCoroutineScope()
    val repository = remember { DropRepository(context) }
    val transferManager = remember { DropTransferManager(context, repository) }
    val settings by repository.settings.collectAsState()
    val history by repository.history.collectAsState()
    val devices by repository.devices.collectAsState()
    val progress by transferManager.progress.collectAsState()
    val pkceResult by DropUploadStateBus.pkceResult.collectAsState()

    var subTab by remember { mutableStateOf(DropSubTab.SEND) }
    var selectedMedia by remember { mutableStateOf<List<DropSelectedMedia>>(emptyList()) }
    var selectedRecipient by remember { mutableStateOf<DropDeviceRecord?>(null) }
    var connectedAccounts by remember { mutableStateOf<List<CloudApiClient.GoogleDriveAccountItem>>(emptyList()) }
    var loadingAccounts by remember { mutableStateOf(false) }
    var isAuthed by remember { mutableStateOf(repository.driveService.isAuthenticated()) }
    var authedEmail by remember { mutableStateOf(repository.driveService.getConnectedEmail()) }
    var hasOfflinePkce by remember { mutableStateOf(repository.driveService.hasOfflinePkce()) }
    var statusMsg by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var fromGalleryShare by remember { mutableStateOf(false) }

    fun activateBackendAccount(account: CloudApiClient.GoogleDriveAccountItem) {
        val ck = cookie?.takeIf { it.isNotBlank() } ?: return
        if (!serverUrl.startsWith("http")) return
        scope.launch {
            busy = true
            errorMsg = ""
            val res = withContext(Dispatchers.IO) {
                CloudApiClient.mintGoogleDriveAccountToken(serverUrl, ck, account.id)
            }
            busy = false
            res.onSuccess { minted ->
                repository.driveService.setBackendAccountSession(
                    serverUrl = serverUrl,
                    cookie = ck,
                    accountId = minted.accountId,
                    email = minted.email.ifBlank { account.email },
                    accessToken = minted.accessToken,
                    expiresInSec = minted.expiresInSec,
                )
                repository.updateSettings {
                    it.copy(
                        selectedAccountId = minted.accountId,
                        connectedEmail = minted.email.ifBlank { account.email },
                    )
                }
                repository.refreshAuthSettings()
                isAuthed = true
                authedEmail = minted.email.ifBlank { account.email }
                statusMsg = "Active Google Drive: $authedEmail"
                withContext(Dispatchers.IO) { repository.registerSelfAndFetchDevices(registeredDevices) }
            }.onFailure { err ->
                errorMsg = err.message ?: "Failed to activate Google Drive account"
            }
        }
    }

    fun refreshConnectedAccounts() {
        val ck = cookie?.takeIf { it.isNotBlank() } ?: return
        if (!serverUrl.startsWith("http")) return
        scope.launch {
            loadingAccounts = true
            val res = withContext(Dispatchers.IO) { CloudApiClient.fetchCloudServicesState(serverUrl, ck) }
            loadingAccounts = false
            res.onSuccess { usage ->
                val list = usage.gdrive.accounts
                connectedAccounts = list
                val preferred = list.firstOrNull { it.id == settings.selectedAccountId }
                    ?: list.firstOrNull { it.enabled }
                    ?: list.firstOrNull()
                if (preferred != null) {
                    if (settings.selectedAccountId.isBlank()) {
                        repository.updateSettings {
                            it.copy(selectedAccountId = preferred.id, connectedEmail = preferred.email)
                        }
                    }
                    if (!isAuthed) {
                        activateBackendAccount(preferred)
                    }
                }
            }
        }
    }

    LaunchedEffect(serverUrl, cookie) {
        refreshConnectedAccounts()
    }

    LaunchedEffect(registeredDevices) {
        repository.setRegisteredDevicesImmediate(registeredDevices)
    }

    LaunchedEffect(isAuthed, registeredDevices) {
        if (isAuthed) {
            withContext(Dispatchers.IO) { repository.registerSelfAndFetchDevices(registeredDevices) }
        }
    }

    LaunchedEffect(devices) {
        if (selectedRecipient == null && devices.isNotEmpty()) {
            selectedRecipient = devices.firstOrNull { it.platform.startsWith("android-agent", ignoreCase = true) && it.approved && !it.revoked }
                ?: devices.firstOrNull { it.approved && !it.revoked }
        }
    }

    LaunchedEffect(pkceResult) {
        val (email, err) = pkceResult
        if (!email.isNullOrBlank()) {
            DropUploadStateBus.clearPkceResult()
            repository.refreshAuthSettings()
            isAuthed = repository.driveService.isAuthenticated()
            hasOfflinePkce = repository.driveService.hasOfflinePkce()
            authedEmail = repository.driveService.getConnectedEmail().ifBlank { email }
            statusMsg = "Offline PKCE ready: $authedEmail"
            busy = false
        } else if (!err.isNullOrBlank()) {
            DropUploadStateBus.clearPkceResult()
            errorMsg = err
            busy = false
        }
    }

    LaunchedEffect(progress.state, progress.statusMessage, progress.error) {
        when (progress.state) {
            DropTransferState.READY -> {
                if (progress.statusMessage.isNotBlank()) statusMsg = progress.statusMessage
                selectedMedia = emptyList()
                fromGalleryShare = false
                busy = false
            }
            DropTransferState.FAILED -> {
                if (progress.error.isNotBlank()) errorMsg = progress.error
                busy = false
            }
            DropTransferState.CANCELLED -> {
                statusMsg = "Transfer cancelled"
                fromGalleryShare = false
                busy = false
            }
            DropTransferState.UPLOADING, DropTransferState.PAUSED -> {
                busy = true
            }
            else -> Unit
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            selectedMedia = uris.map { transferManager.resolveMediaMeta(it) }
        }
    }

    LaunchedEffect(pendingOAuthCode) {
        val code = pendingOAuthCode?.takeIf { it.isNotBlank() } ?: return@LaunchedEffect
        onConsumeOAuthCode()
        busy = true
        errorMsg = ""
        val res = withContext(Dispatchers.IO) { repository.driveService.exchangeAuthCode(code) }
        busy = false
        res.onSuccess { email ->
            repository.refreshAuthSettings()
            isAuthed = repository.driveService.isAuthenticated()
            authedEmail = repository.driveService.getConnectedEmail().ifBlank { email }
            statusMsg = "Connected Google Drive: $email"
            withContext(Dispatchers.IO) { repository.registerSelfAndFetchDevices() }
        }.onFailure { err ->
            errorMsg = err.message ?: "Drop OAuth failed"
        }
    }

    LaunchedEffect(initialSharedUris) {
        if (initialSharedUris.isNotEmpty()) {
            val resolved = withContext(Dispatchers.IO) {
                initialSharedUris.map { transferManager.resolveMediaMeta(it) }
            }
            selectedMedia = resolved
            fromGalleryShare = true
            subTab = DropSubTab.SEND
            statusMsg = ""
            onConsumeSharedUris()
        }
    }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = CloudoraSpacing.sm, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        val minimalGalleryMode = fromGalleryShare && selectedMedia.isNotEmpty() && subTab == DropSubTab.SEND
        if (!minimalGalleryMode) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    CloudoraChip("Send Media", selected = subTab == DropSubTab.SEND, onClick = { subTab = DropSubTab.SEND })
                    CloudoraChip("History (${history.size})", selected = subTab == DropSubTab.HISTORY, onClick = { subTab = DropSubTab.HISTORY })
                    CloudoraChip("Settings", selected = subTab == DropSubTab.SETTINGS, onClick = { subTab = DropSubTab.SETTINGS })
                }
            }
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Quick Send · ${selectedMedia.size} item(s) (${formatDropBytes(selectedMedia.sumOf { it.sizeBytes })})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.text,
                    )
                    Text(
                        "All options",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.muted,
                        modifier = Modifier.clickable { fromGalleryShare = false },
                    )
                }
            }
        }

        if (statusMsg.isNotBlank()) {
            item { Text(statusMsg, style = MaterialTheme.typography.labelSmall, color = palette.ok) }
        }
        if (errorMsg.isNotBlank()) {
            item { Text(errorMsg, style = MaterialTheme.typography.labelSmall, color = palette.danger) }
        }

        when (subTab) {
            DropSubTab.SEND -> {
                if (!settings.enabled) {
                    item {
                        DropDisabledCard(onEnable = {
                            repository.updateSettings { it.copy(enabled = true) }
                        })
                    }
                } else {
                    if (!minimalGalleryMode) {
                        item {
                            DropMediaPickerCard(
                                selected = selectedMedia,
                                onPick = { mediaPicker.launch(arrayOf("*/*")) },
                                onClear = {
                                    selectedMedia = emptyList()
                                    fromGalleryShare = false
                                },
                            )
                        }
                    }
                    if (selectedMedia.isNotEmpty()) {
                        item {
                            DropPreviewCard(
                                selected = selectedMedia,
                                onRemove = { idx -> selectedMedia = selectedMedia.filterIndexed { i, _ -> i != idx } },
                            )
                        }
                    }
                    item {
                        DropDeviceSelectorCard(
                            devices = devices,
                            selected = selectedRecipient,
                            isAuthenticated = isAuthed,
                            onRefreshDevices = {
                                scope.launch {
                                    busy = true
                                    errorMsg = ""
                                    val r = withContext(Dispatchers.IO) { repository.registerSelfAndFetchDevices(registeredDevices) }
                                    busy = false
                                    r.onFailure { errorMsg = it.message ?: "Device sync failed" }
                                }
                            },
                            onSelect = { selectedRecipient = it },
                        )
                    }
                    item {
                        DropTransferCard(
                            progress = progress,
                            canSend = !busy && selectedMedia.isNotEmpty() && selectedRecipient != null && isAuthed,
                            onSend = {
                                val rec = selectedRecipient ?: return@DropTransferCard
                                errorMsg = ""
                                statusMsg = "Starting background upload..."
                                DropUploadService.startUpload(
                                    context = context,
                                    items = selectedMedia,
                                    recipient = rec,
                                    serverUrl = serverUrl,
                                    cookie = cookie,
                                    selectedAccountId = settings.selectedAccountId,
                                )
                            },
                            onPause = { DropUploadService.pause(context) },
                            onResume = { DropUploadService.resume(context) },
                            onCancel = { DropUploadService.cancel(context) },
                        )
                    }
                }
            }
            DropSubTab.HISTORY -> {
                item {
                    DropHistorySection(
                        history = history,
                        onRetry = {
                            subTab = DropSubTab.SEND
                            statusMsg = "Select files and tap Send to retry"
                        },
                        onClear = {
                            repository.clearHistory()
                            statusMsg = "Transfer history cleared"
                        },
                    )
                }
            }
            DropSubTab.SETTINGS -> {
                item {
                    DropSettingsSection(
                        settings = settings,
                        connectedAccounts = connectedAccounts,
                        loadingAccounts = loadingAccounts,
                        isAuthenticated = isAuthed,
                        authedEmail = authedEmail,
                        hasOfflinePkce = hasOfflinePkce,
                        deviceId = repository.getOrCreateDeviceId(),
                        onRefreshAccounts = { refreshConnectedAccounts() },
                        onUpdate = { fn -> repository.updateSettings(fn) },
                        onSelectAccount = { acc -> activateBackendAccount(acc) },
                        onAuthorizePkce = {
                            errorMsg = ""
                            statusMsg = "Opening Google PKCE sign-in..."
                            busy = true
                            DropUploadService.startPkceAuth(context, settings.connectedEmail)
                        },
                        onDisconnectGoogle = {
                            repository.driveService.disconnect()
                            repository.refreshAuthSettings()
                            isAuthed = false
                            hasOfflinePkce = false
                            authedEmail = ""
                            statusMsg = "Cleared Cloudora Drop session"
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun DropDisabledCard(onEnable: () -> Unit) {
    val palette = CloudoraTheme.palette
    CloudoraCard(
        role = CloudoraSemanticRole.DROP,
        emphasis = CloudoraCardEmphasis.HERO,
        contentPadding = PaddingValues(CloudoraSpacing.md),
    ) {
        Text("Cloudora Drop is Disabled", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
        Spacer(Modifier.height(4.dp))
        Text("Enable Cloudora Drop to share encrypted photos and videos via Google Drive.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
        Spacer(Modifier.height(8.dp))
        CloudoraButton(text = "Enable Cloudora Drop", onClick = onEnable)
    }
}

@Composable
private fun DropMediaPickerCard(
    selected: List<DropSelectedMedia>,
    onPick: () -> Unit,
    onClear: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    val totalBytes = selected.sumOf { it.sizeBytes }
    CloudoraCard(
        role = CloudoraSemanticRole.DROP,
        contentPadding = PaddingValues(CloudoraSpacing.md),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("1. Select Files", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                Text(
                    if (selected.isEmpty()) "Pick photos, videos, documents, or any file"
                    else "${selected.size} selected · ${formatDropBytes(totalBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                if (selected.isNotEmpty()) {
                    CloudoraButton(text = "Clear", variant = ButtonVariant.Secondary, role = CloudoraSemanticRole.DROP, height = 36.dp, onClick = onClear)
                }
                CloudoraButton(text = "Pick Files", role = CloudoraSemanticRole.DROP, leadingIcon = Icons.Rounded.AttachFile, height = 38.dp, onClick = onPick)
            }
        }
    }
}

@Composable
private fun DropPreviewCard(
    selected: List<DropSelectedMedia>,
    onRemove: (Int) -> Unit,
) {
    val palette = CloudoraTheme.palette
    CloudoraCard(
        role = CloudoraSemanticRole.DROP,
        emphasis = CloudoraCardEmphasis.HERO,
        contentPadding = PaddingValues(CloudoraSpacing.md),
    ) {
        Text("Preview (${selected.size})", style = MaterialTheme.typography.labelMedium, color = palette.muted)
        Spacer(Modifier.height(8.dp))
        LazyRow(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
            items(selected.indices.toList()) { idx ->
                val item = selected[idx]
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = palette.surface2,
                    modifier = Modifier.width(124.dp),
                ) {
                    Column(modifier = Modifier.padding(6.dp)) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(86.dp)
                                .clip(MaterialTheme.shapes.extraSmall)
                                .background(palette.surface),
                        ) {
                            if (item.mediaKind == "image" || item.mediaKind == "video") {
                                AsyncImage(
                                    model = item.uri,
                                    contentDescription = item.fileName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                val fileIcon = when (item.mediaKind) {
                                    "audio" -> Icons.Rounded.AudioFile
                                    "document" -> Icons.Rounded.Description
                                    "archive" -> Icons.Rounded.FolderZip
                                    "apk" -> Icons.Rounded.Android
                                    else -> Icons.Rounded.InsertDriveFile
                                }
                                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Icon(fileIcon, contentDescription = item.mediaKind, tint = palette.accent2, modifier = Modifier.size(34.dp))
                                }
                            }
                            if (item.mediaKind == "video") {
                                Surface(
                                    color = palette.bg.copy(alpha = 0.78f),
                                    shape = CircleShape,
                                    modifier = Modifier.align(Alignment.Center).size(28.dp),
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = palette.text, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                            Surface(
                                color = palette.bg.copy(alpha = 0.78f),
                                shape = CircleShape,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(4.dp)
                                    .size(22.dp)
                                    .clickable { onRemove(idx) },
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(Icons.Rounded.Close, contentDescription = "Remove", tint = palette.text, modifier = Modifier.size(13.dp))
                                }
                            }
                        }
                        Spacer(Modifier.height(5.dp))
                        Text(item.fileName, style = MaterialTheme.typography.labelSmall, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(formatDropBytes(item.sizeBytes), style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun DropDeviceSelectorCard(
    devices: List<DropDeviceRecord>,
    selected: DropDeviceRecord?,
    isAuthenticated: Boolean,
    onRefreshDevices: () -> Unit,
    onSelect: (DropDeviceRecord) -> Unit,
) {
    val palette = CloudoraTheme.palette
    CloudoraCard(
        role = CloudoraSemanticRole.DROP,
        emphasis = CloudoraCardEmphasis.HERO,
        contentPadding = PaddingValues(CloudoraSpacing.md),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("2. Choose Recipient Device", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
            CloudoraButton(text = "Sync", variant = ButtonVariant.Secondary, height = 34.dp, enabled = isAuthenticated, onClick = onRefreshDevices)
        }
        Spacer(Modifier.height(6.dp))
        if (!isAuthenticated) {
            Text("Connect Google Drive in Drop Settings first.", style = MaterialTheme.typography.bodySmall, color = palette.warn)
        } else if (devices.isEmpty()) {
            Text("No connected Agent device found yet. Ensure Cloudora Agent is paired and has come online once, then tap Sync.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
        } else {
            devices.forEach { dev ->
                val isSel = selected?.deviceId == dev.deviceId
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { onSelect(dev) }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                ) {
                    Surface(shape = CircleShape, color = if (isSel) palette.accent else palette.surface2, modifier = Modifier.size(34.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.Smartphone, contentDescription = null, tint = if (isSel) palette.bg else palette.text, modifier = Modifier.size(18.dp))
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(dev.deviceName, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = palette.text)
                        Text("${dev.platform} · ${dev.deviceId}", style = MaterialTheme.typography.labelSmall, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (isSel) {
                        StatusPill(text = "Selected", tone = StatusTone.Ok)
                    }
                }
            }
        }
    }
}

@Composable
private fun DropTransferCard(
    progress: DropActiveProgress,
    canSend: Boolean,
    onSend: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    CloudoraCard(
        role = CloudoraSemanticRole.DROP,
        emphasis = CloudoraCardEmphasis.HERO,
        contentPadding = PaddingValues(CloudoraSpacing.md),
    ) {
        val isSending = progress.state == DropTransferState.UPLOADING
        val isPaused = progress.state == DropTransferState.PAUSED
        if (isSending || isPaused) {
            val frac = if (progress.totalBytes > 0L) (progress.bytesTransferred.toFloat() / progress.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
            val pct = (frac * 100f).toInt()
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (isPaused) (progress.statusMessage.ifBlank { "Paused" }) else "Sending ${progress.completedFiles + 1}/${progress.totalFiles}",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = palette.text,
                    )
                    if (progress.currentFileName.isNotBlank()) {
                        Text(progress.currentFileName, style = MaterialTheme.typography.labelSmall, color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                StatusPill(
                    text = if (isPaused) "PAUSED · $pct%" else "$pct%",
                    tone = if (isPaused) StatusTone.Warn else StatusTone.Ok,
                )
            }
            Spacer(Modifier.height(8.dp))
            CloudoraAnimatedProgressBar(
                progress = frac,
                role = if (isPaused) CloudoraSemanticRole.WARNING else CloudoraSemanticRole.DROP,
                height = 6.dp,
            )
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${formatDropBytes(progress.bytesTransferred)} / ${formatDropBytes(progress.totalBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.muted,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                    if (isPaused) {
                        CloudoraButton(text = "Resume", variant = ButtonVariant.Primary, height = 34.dp, onClick = onResume)
                    } else {
                        CloudoraButton(text = "Pause", variant = ButtonVariant.Secondary, height = 34.dp, onClick = onPause)
                    }
                    CloudoraButton(text = "Cancel", variant = ButtonVariant.Danger, height = 34.dp, onClick = onCancel)
                }
            }
        } else {
            if (progress.state == DropTransferState.READY) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = CloudoraSpacing.sm),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    CloudoraAnimatedCheckmark(visible = true)
                    Text(
                        progress.statusMessage.ifBlank { "Transfer uploaded & ready for delivery" },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.ok,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            CloudoraButton(
                text = "Encrypt & Send via Cloudora Drop",
                leadingIcon = Icons.AutoMirrored.Rounded.Send,
                role = CloudoraSemanticRole.DROP,
                enabled = canSend,
                height = 58.dp,
                modifier = Modifier.fillMaxWidth(),
                onClick = onSend,
            )
        }
    }
}

@Composable
private fun DropHistorySection(
    history: List<DropTransferManifest>,
    onRetry: () -> Unit,
    onClear: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    if (history.isEmpty()) {
        CloudoraEmptyState(
            icon = Icons.Rounded.SwapHoriz,
            title = "No Cloudora Drop transfers yet",
            subtitle = "Select files above to send securely via Google Drive.",
            role = CloudoraSemanticRole.DROP,
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Recent Transfers (${history.size})",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = palette.text,
            )
            CloudoraButton(
                text = "Clear",
                variant = ButtonVariant.Secondary,
                height = 34.dp,
                onClick = onClear,
            )
        }
        history.forEach { item ->
            CloudoraCard(contentPadding = PaddingValues(CloudoraSpacing.sm)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("${item.files.size} file(s) · ${formatDropBytes(item.totalSize)}", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = palette.text)
                    StatusPill(
                        text = item.uploadStatus.name,
                        tone = when (item.uploadStatus) {
                            DropTransferState.READY, DropTransferState.COMPLETED -> StatusTone.Ok
                            DropTransferState.FAILED, DropTransferState.CANCELLED -> StatusTone.Danger
                            else -> StatusTone.Muted
                        },
                    )
                }
                Text("To: ${item.receiverDeviceId} · Rev ${item.revision}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                if (item.errorMessage.isNotBlank()) {
                    Text(item.errorMessage, style = MaterialTheme.typography.labelSmall, color = palette.danger)
                    Spacer(Modifier.height(4.dp))
                    CloudoraButton(text = "Retry", variant = ButtonVariant.Secondary, height = 32.dp, onClick = onRetry)
                }
            }
        }
    }
}

@Composable
private fun DropSettingsSection(
    settings: DropSettingsState,
    connectedAccounts: List<CloudApiClient.GoogleDriveAccountItem>,
    loadingAccounts: Boolean,
    isAuthenticated: Boolean,
    authedEmail: String,
    hasOfflinePkce: Boolean,
    deviceId: String,
    onRefreshAccounts: () -> Unit,
    onUpdate: ((DropSettingsState) -> DropSettingsState) -> Unit,
    onSelectAccount: (CloudApiClient.GoogleDriveAccountItem) -> Unit,
    onAuthorizePkce: () -> Unit,
    onDisconnectGoogle: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    val selectedAccount = connectedAccounts.firstOrNull {
        it.id == settings.selectedAccountId ||
            (settings.connectedEmail.isNotBlank() && it.email.equals(settings.connectedEmail, ignoreCase = true))
    }
    val targetEmail = selectedAccount?.email ?: settings.connectedEmail
    val sessionMatchesSelected = isAuthenticated && (targetEmail.isBlank() || authedEmail.isBlank() || authedEmail.equals(targetEmail, ignoreCase = true))

    CloudoraCard(contentPadding = PaddingValues(CloudoraSpacing.md)) {
        Text("Cloudora Drop Configuration", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
        Text("Device ID: $deviceId · Uses Drive free space (auto-freed after delivery)", style = MaterialTheme.typography.labelSmall, color = palette.muted)
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Enable Cloudora Drop", style = MaterialTheme.typography.bodyMedium, color = palette.text)
            Switch(checked = settings.enabled, onCheckedChange = { v -> onUpdate { it.copy(enabled = v) } })
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Previously Connected Google Accounts", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = palette.text)
            CloudoraButton(
                text = if (loadingAccounts) "Refreshing..." else "Refresh",
                variant = ButtonVariant.Secondary,
                height = 30.dp,
                enabled = !loadingAccounts,
                onClick = onRefreshAccounts,
            )
        }
        Spacer(Modifier.height(6.dp))
        if (connectedAccounts.isEmpty()) {
            Text(
                "No previously connected Google Drive accounts found in Cloudora. Connect an account in Cloud Services first.",
                style = MaterialTheme.typography.labelSmall,
                color = palette.muted,
            )
        } else {
            val dropOnly = connectedAccounts.filter { it.mode.equals("drop", ignoreCase = true) }
            val poolAccounts = if (dropOnly.isNotEmpty()) dropOnly else connectedAccounts
            val rankIndex = settings.rankedAccountIds.withIndex().associate { it.value to it.index }
            val orderedAccounts = poolAccounts.sortedWith(
                compareBy<CloudApiClient.GoogleDriveAccountItem>(
                    { rankIndex[it.id] ?: Int.MAX_VALUE },
                    { if (it.id == settings.selectedAccountId) 0 else 1 },
                    { -it.freeUsableBytes },
                ),
            )
            if (dropOnly.isEmpty()) {
                Text(
                    "Tip: Assign the 'Cloudora Drop' role in Cloud Services to isolate Drop from thumbnails & cache.",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.warn,
                )
                Spacer(Modifier.height(4.dp))
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                orderedAccounts.forEachIndexed { idx, acc ->
                    val isSelected = selectedAccount?.id == acc.id
                    val isActiveSession = isSelected && sessionMatchesSelected
                    Surface(
                        color = if (isSelected) palette.accentSoft else palette.surface,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectAccount(acc) },
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "#${idx + 1} · ${acc.email.ifBlank { acc.label.ifBlank { acc.id } }}",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${acc.mode} · ${acc.status} · Free ${formatDropBytes(acc.freeUsableBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.muted,
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                                if (idx > 0) {
                                    IconButton(
                                        modifier = Modifier.size(28.dp),
                                        onClick = {
                                            val ids = orderedAccounts.map { it.id }.toMutableList()
                                            val moved = ids.removeAt(idx)
                                            ids.add(idx - 1, moved)
                                            onUpdate { it.copy(rankedAccountIds = ids) }
                                        },
                                    ) {
                                        Icon(Icons.Rounded.KeyboardArrowUp, contentDescription = "Move up", tint = palette.text, modifier = Modifier.size(18.dp))
                                    }
                                }
                                if (idx < orderedAccounts.lastIndex) {
                                    IconButton(
                                        modifier = Modifier.size(28.dp),
                                        onClick = {
                                            val ids = orderedAccounts.map { it.id }.toMutableList()
                                            val moved = ids.removeAt(idx)
                                            ids.add(idx + 1, moved)
                                            onUpdate { it.copy(rankedAccountIds = ids) }
                                        },
                                    ) {
                                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Move down", tint = palette.text, modifier = Modifier.size(18.dp))
                                    }
                                }
                                StatusPill(
                                    text = when {
                                        isActiveSession -> "Active"
                                        isSelected -> "Selected"
                                        else -> "Use"
                                    },
                                    tone = if (isActiveSession) StatusTone.Ok else StatusTone.Muted,
                                )
                            }
                        }
                    }
                }
            }
        }
        if (isAuthenticated) {
            Spacer(Modifier.height(8.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Authorized: ${authedEmail.ifBlank { targetEmail }}", style = MaterialTheme.typography.bodySmall, color = palette.ok)
                CloudoraButton(text = "Clear Session", variant = ButtonVariant.Danger, height = 34.dp, onClick = onDisconnectGoogle)
            }
        }
        if (selectedAccount != null && !sessionMatchesSelected) {
            Spacer(Modifier.height(8.dp))
            CloudoraButton(
                text = "Use $targetEmail",
                onClick = { onSelectAccount(selectedAccount) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(10.dp))
        HorizontalDivider(color = palette.surface2)
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Zero-Render Fallback (PKCE · Optional)", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = palette.text)
            StatusPill(
                text = if (hasOfflinePkce) "Ready" else "Optional",
                tone = if (hasOfflinePkce) StatusTone.Ok else StatusTone.Muted,
            )
        }
        Text(
            "Only used if Render is unreachable after your 50-min token expires. Requires a Google Desktop OAuth Client ID.",
            style = MaterialTheme.typography.labelSmall,
            color = palette.muted,
        )
        Spacer(Modifier.height(6.dp))
        var pkceClientId by remember(settings.oauthClientId) { mutableStateOf(settings.oauthClientId) }
        var pkceClientSecret by remember(settings.oauthClientSecret) { mutableStateOf(settings.oauthClientSecret) }
        OutlinedTextField(
            value = pkceClientId,
            onValueChange = {
                pkceClientId = it
                onUpdate { s -> s.copy(oauthClientId = it.trim()) }
            },
            label = { Text("Desktop OAuth Client ID (for PKCE fallback)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = pkceClientSecret,
            onValueChange = {
                pkceClientSecret = it
                onUpdate { s -> s.copy(oauthClientSecret = it.trim()) }
            },
            label = { Text("Desktop OAuth Client Secret (from Google Console)") },
            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        CloudoraButton(
            text = if (hasOfflinePkce) "Re-authorize Offline PKCE" else "Enable Offline PKCE Fallback",
            variant = ButtonVariant.Secondary,
            enabled = pkceClientId.isNotBlank(),
            onClick = onAuthorizePkce,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Allow duplicates", style = MaterialTheme.typography.bodySmall, color = palette.text)
                Text("Off by default. Skips files already sent or saved on Agent.", style = MaterialTheme.typography.labelSmall, color = palette.muted)
            }
            Switch(
                checked = settings.allowDuplicates,
                onCheckedChange = { v -> onUpdate { it.copy(allowDuplicates = v) } },
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Auto-delete receiver copy after verified backup", style = MaterialTheme.typography.bodySmall, color = palette.text)
                Text("Off by default. Only deletes after Drive backup verification.", style = MaterialTheme.typography.labelSmall, color = palette.muted)
            }
            Switch(
                checked = settings.autoCleanupAfterVerifiedBackup,
                onCheckedChange = { v -> onUpdate { it.copy(autoCleanupAfterVerifiedBackup = v) } },
            )
        }
    }
}

private fun formatDropBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024.0 && i < units.size - 1) {
        v /= 1024.0
        i++
    }
    return if (i == 0) "${v.toInt()} B" else String.format("%.2f %s", v, units[i])
}
