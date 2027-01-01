package com.pocketcloud.agent.ui

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.pocketcloud.agent.BuildConfig
import com.pocketcloud.agent.R
import com.pocketcloud.agent.network.AgentUiState
import com.pocketcloud.agent.network.PocketCloudClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.pocketcloud.agent.service.RemoteFileItem
import com.pocketcloud.agent.storage.VolumeStatus
import com.pocketcloud.agent.transfer.TransferRecordUi
import com.pocketcloud.agent.ui.components.*
import com.pocketcloud.agent.ui.theme.CloudoraSemanticRole
import com.pocketcloud.agent.ui.theme.CloudoraSpacing
import com.pocketcloud.agent.ui.theme.CloudoraTheme
import com.pocketcloud.agent.ui.theme.ControlShape
import com.pocketcloud.agent.ui.theme.TabularStyle
import com.pocketcloud.agent.ui.theme.ThemePreference
import com.pocketcloud.agent.ui.theme.ThemePreset
import java.util.concurrent.ConcurrentHashMap

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = bytes.toDouble()
    var i = 0
    while (v >= 1024.0 && i < units.size - 1) {
        v /= 1024.0
        i++
    }
    return if (i == 0) "${v.toInt()} B" else String.format("%.2f %s", v, units[i])
}

private fun formatDurationSec(seconds: Long): String {
    if (seconds <= 0L) return "< 1s"
    val mins = seconds / 60
    val secs = seconds % 60
    return if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
}

@Composable
fun PairingScreen(
    initialServerUrl: String,
    isPaired: Boolean,
    onPair: (serverUrl: String, code: String, deviceName: String, onResult: (Result<Unit>) -> Unit) -> Unit,
    onLoginLink: (serverUrl: String, email: String, password: String, totpCode: String, deviceName: String, onResult: (Result<Unit>) -> Unit) -> Unit = { _, _, _, _, _, cb -> cb(Result.failure(IllegalStateException("Not supported"))) },
    onResetPairing: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    var serverUrl by remember(initialServerUrl) { mutableStateOf(initialServerUrl.ifBlank { "https://" }) }
    var useAccountLogin by remember { mutableStateOf(true) }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var totpCode by remember { mutableStateOf("") }
    var code by remember { mutableStateOf("") }
    var deviceName by remember { mutableStateOf(android.os.Build.MODEL ?: "Redmi 9 Power") }
    var loading by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    val bottomInset = rememberCloudoraBottomBarInset()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = CloudoraSpacing.md, end = CloudoraSpacing.md, top = CloudoraSpacing.md, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        CloudoraCard {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.ic_cloudora_logo),
                    contentDescription = "Cloudora logo",
                    modifier = Modifier.size(38.dp).clip(RoundedCornerShape(10.dp)),
                )
                Column {
                    Text(
                        text = "Cloudora Agent",
                        style = MaterialTheme.typography.headlineSmall.copy(brush = palette.accentGradient),
                    )
                    Text(
                        text = "Turn your Redmi 9 Power into encrypted personal cloud storage.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                }
            }

            Spacer(Modifier.height(CloudoraSpacing.md))

            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text("Render Server URL") },
                placeholder = { Text("https://your-app.onrender.com") },
                singleLine = true,
                shape = ControlShape,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(CloudoraSpacing.sm))
            SegmentedControl(
                selected = useAccountLogin,
                options = listOf(
                    SegmentedOption(true, "Account Login"),
                    SegmentedOption(false, "Pairing Code"),
                ),
                onSelect = { useAccountLogin = it },
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(CloudoraSpacing.sm))
            if (useAccountLogin) {
                OutlinedTextField(
                    value = email,
                    onValueChange = { email = it },
                    label = { Text("Cloudora Email") },
                    singleLine = true,
                    shape = ControlShape,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(CloudoraSpacing.sm))
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Password") },
                    singleLine = true,
                    shape = ControlShape,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(CloudoraSpacing.sm))
                OutlinedTextField(
                    value = totpCode,
                    onValueChange = { totpCode = it },
                    label = { Text("2FA Code (if enabled)") },
                    singleLine = true,
                    shape = ControlShape,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.uppercase() },
                    label = { Text("Pairing Code") },
                    placeholder = { Text("PC-XXXX-YYYY") },
                    singleLine = true,
                    shape = ControlShape,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Spacer(Modifier.height(CloudoraSpacing.sm))
            OutlinedTextField(
                value = deviceName,
                onValueChange = { deviceName = it },
                label = { Text("Device Name") },
                singleLine = true,
                shape = ControlShape,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(CloudoraSpacing.md))
            CloudoraButton(
                text = if (loading) "Connecting..." else if (useAccountLogin) "Sign In & Link Device" else "Connect & Pair Device",
                enabled = !loading && serverUrl.startsWith("http") && (if (useAccountLogin) email.isNotBlank() && password.isNotBlank() else code.isNotBlank()),
                leadingIcon = Icons.Rounded.Link,
                height = 52.dp,
                onClick = {
                    loading = true
                    statusMsg = null
                    val handleResult: (Result<Unit>) -> Unit = { res ->
                        loading = false
                        res.onSuccess {
                            isError = false
                            statusMsg = "Linked successfully! Starting background agent..."
                        }.onFailure { err ->
                            isError = true
                            statusMsg = err.message ?: "Linking failed"
                        }
                    }
                    if (useAccountLogin) {
                        onLoginLink(serverUrl, email, password, totpCode, deviceName, handleResult)
                    } else {
                        onPair(serverUrl, code, deviceName, handleResult)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            )

            if (isPaired) {
                Spacer(Modifier.height(CloudoraSpacing.sm))
                CloudoraButton(
                    text = "Clear Saved Device Credentials",
                    variant = ButtonVariant.Danger,
                    leadingIcon = Icons.Rounded.LinkOff,
                    onClick = onResetPairing,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        statusMsg?.let { msg ->
            CloudoraCard(elevated = true) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    Icon(
                        if (isError) Icons.Rounded.ErrorOutline else Icons.Rounded.CheckCircle,
                        contentDescription = null,
                        tint = if (isError) palette.danger else palette.ok,
                    )
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isError) palette.danger else palette.ok,
                    )
                }
            }
        }
    }
}

@Composable
fun DashboardScreen(
    state: AgentUiState,
    activeTransfers: Int = 0,
    onStartService: () -> Unit = {},
    onStopService: () -> Unit = {},
    onReconnect: () -> Unit = {},
    onRefreshStorage: () -> Unit = {},
    onOpenStorage: () -> Unit = {},
    onOpenService: () -> Unit = {},
    onOpenTransfers: () -> Unit = {},
) {
    val palette = CloudoraTheme.palette
    val isConnected = state.connectionState.contains("Connected", ignoreCase = true) ||
        state.connectionState.contains("Online", ignoreCase = true)
    val internalVol = state.volumes.firstOrNull { it.volumeKey == "internal" }
    val microSdVol = state.volumes.firstOrNull { it.volumeKey == "microsd" }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Agent Command Center", style = MaterialTheme.typography.headlineSmall, color = palette.text)
                StatusPill(
                    text = if (isConnected) "Online" else "Offline",
                    tone = if (isConnected) StatusTone.Ok else StatusTone.Danger,
                    showDot = true,
                )
            }
        }

        // Hero Connection, Metrics & Controlling Actions Card
        item {
            CloudoraCard(
                role = CloudoraSemanticRole.AGENT,
                emphasis = CloudoraCardEmphasis.HERO,
                contentPadding = PaddingValues(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                ) {
                    CloudoraConnectionPulse(connected = isConnected)
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(state.deviceName, style = MaterialTheme.typography.titleMedium, color = palette.text)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            StatusPill(
                                text = state.connectionState,
                                tone = if (isConnected) StatusTone.Ok else StatusTone.Danger,
                            )
                            StatusPill(
                                text = if (state.isServiceRunning) "Service Running" else "Stopped",
                                tone = if (state.isServiceRunning) StatusTone.Accent else StatusTone.Muted,
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = palette.border)
                Spacer(Modifier.height(8.dp))

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    DashMetric(label = "Heartbeat", value = state.lastHeartbeat, modifier = Modifier.weight(1f))
                    DashMetric(
                        label = "Battery",
                        value = state.batteryPercent?.let { "$it%" } ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                    DashMetric(
                        label = "Temp",
                        value = state.batteryTempC?.let { "$it °C" } ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                    DashMetric(
                        label = "Transfers",
                        value = activeTransfers.toString(),
                        modifier = Modifier.weight(0.8f),
                    )
                }

                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Server: ${state.serverUrl.ifBlank { "Not configured" }}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "ID: ${state.deviceId.ifBlank { "Not paired" }} · v${BuildConfig.VERSION_NAME} · Retries: ${state.reconnectAttempt}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )

                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CloudoraButton(
                        text = if (state.isServiceRunning) "Stop" else "Start",
                        variant = if (state.isServiceRunning) ButtonVariant.Secondary else ButtonVariant.Primary,
                        onClick = if (state.isServiceRunning) onStopService else onStartService,
                        enabled = state.isPaired,
                        height = 38.dp,
                        modifier = Modifier.weight(1f),
                    )
                    CloudoraButton(
                        text = "Reconnect",
                        variant = ButtonVariant.Secondary,
                        onClick = onReconnect,
                        enabled = state.isPaired,
                        height = 38.dp,
                        modifier = Modifier.weight(1f),
                    )
                    CloudoraButton(
                        text = "Sync Disk",
                        variant = ButtonVariant.Secondary,
                        onClick = onRefreshStorage,
                        height = 38.dp,
                        modifier = Modifier.weight(1f),
                    )
                }

                state.lastError?.let { err ->
                    Spacer(Modifier.height(6.dp))
                    Surface(
                        shape = ControlShape,
                        color = palette.dangerSoft,
                        border = BorderStroke(1.dp, palette.danger.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Error: $err",
                            color = palette.danger,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                }
            }
        }

        // Storage Rings for Internal & microSD + Quick Tab Shortcuts
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
            ) {
                VolumeRingMiniCard(
                    title = "Internal",
                    volume = internalVol,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenStorage,
                )
                VolumeRingMiniCard(
                    title = "microSD",
                    volume = microSdVol,
                    modifier = Modifier.weight(1f),
                    onClick = onOpenStorage,
                )
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                CloudoraButton(
                    text = "Storage & Backup",
                    variant = ButtonVariant.Secondary,
                    onClick = onOpenStorage,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                )
                CloudoraButton(
                    text = "Service & Updates",
                    variant = ButtonVariant.Secondary,
                    onClick = onOpenService,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                )
                CloudoraButton(
                    text = "Transfers",
                    variant = ButtonVariant.Secondary,
                    onClick = onOpenTransfers,
                    height = 40.dp,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun DashMetric(label: String, value: String, modifier: Modifier = Modifier) {
    val palette = CloudoraTheme.palette
    Column(modifier = modifier) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = palette.muted)
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium.merge(TabularStyle),
            fontWeight = FontWeight.SemiBold,
            color = palette.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VolumeRingMiniCard(
    title: String,
    volume: VolumeStatus?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit = {},
) {
    val palette = CloudoraTheme.palette
    val pct = if (volume != null && volume.totalBytes > 0) {
        ((volume.usedBytes * 100) / volume.totalBytes).toInt().coerceIn(0, 100)
    } else {
        0
    }
    CloudoraCard(modifier = modifier.clickable(onClick = onClick), contentPadding = PaddingValues(12.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = palette.text)
            StorageRing(percent = pct, size = 68.dp, strokeWidth = 6.dp, label = "$title $pct% used")
            if (volume != null && volume.totalBytes > 0) {
                Text(
                    "${formatBytes(volume.availableBytes)} free",
                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                    color = palette.ok,
                )
                Text(
                    "of ${formatBytes(volume.totalBytes)}",
                    style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                    color = palette.muted,
                )
            } else {
                Text(volume?.status ?: "Not probed", style = MaterialTheme.typography.bodySmall, color = palette.muted)
            }
        }
    }
}

@Composable
fun StorageScreen(
    volumes: List<VolumeStatus>,
    hasInternalAccess: Boolean = false,
    hasMicroSdAccess: Boolean = false,
    backupSourceName: String?,
    backupTargetVolume: String,
    backupEnabled: Boolean,
    backupSummary: String,
    onPickFolder: (volumeKey: String) -> Unit,
    onRemoveFolder: (volumeKey: String) -> Unit = {},
    onPickBackupSource: () -> Unit,
    onRemoveBackupSource: () -> Unit = {},
    onToggleBackup: (enabled: Boolean, targetVolume: String) -> Unit,
    onRunBackupNow: () -> Unit,
    onRefresh: () -> Unit,
) {
    val palette = CloudoraTheme.palette
    val internalVol = volumes.firstOrNull { it.volumeKey == "internal" }
    val microSdVol = volumes.firstOrNull { it.volumeKey == "microsd" }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Storage & Auto-Backup", style = MaterialTheme.typography.headlineSmall, color = palette.text)
                CloudoraButton(
                    text = "Verify",
                    onClick = onRefresh,
                    variant = ButtonVariant.Secondary,
                    leadingIcon = Icons.Rounded.Refresh,
                    height = 42.dp,
                )
            }
        }
        item {
            VolumeCard(
                title = "Internal Storage",
                volume = internalVol,
                hasAccess = hasInternalAccess,
                onSelectFolder = { onPickFolder("internal") },
                onRemoveAccess = { onRemoveFolder("internal") },
            )
        }
        item {
            VolumeCard(
                title = "Portable microSD",
                volume = microSdVol,
                hasAccess = hasMicroSdAccess,
                onSelectFolder = { onPickFolder("microsd") },
                onRemoveAccess = { onRemoveFolder("microsd") },
            )
        }
        item {
            CloudoraCard(role = CloudoraSemanticRole.BACKUP) {
                Text("Auto-Backup Phone Folder", style = MaterialTheme.typography.titleMedium, color = palette.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Automatically copy new photos or files from a device folder (e.g. DCIM/Camera) into Cloudora's AutoBackup folder.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
                Spacer(Modifier.height(CloudoraSpacing.sm))
                Text("Source: ${backupSourceName ?: "Not selected"}", style = MaterialTheme.typography.bodyMedium, color = palette.text)
                Text("Last status: $backupSummary", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.sm))

                Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                    CloudoraButton(
                        text = "Source Folder",
                        variant = ButtonVariant.Secondary,
                        leadingIcon = Icons.Rounded.FolderOpen,
                        onClick = onPickBackupSource,
                        height = 44.dp,
                        modifier = Modifier.weight(1f),
                    )
                    CloudoraButton(
                        text = "Target: ${if (backupTargetVolume == "microsd") "SD Card" else "Internal"}",
                        variant = ButtonVariant.Secondary,
                        onClick = {
                            val next = if (backupTargetVolume == "microsd") "internal" else "microsd"
                            onToggleBackup(backupEnabled, next)
                        },
                        height = 44.dp,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (backupSourceName != null) {
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    CloudoraButton(
                        text = "Remove Backup Source Access",
                        variant = ButtonVariant.Danger,
                        onClick = onRemoveBackupSource,
                        height = 40.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(CloudoraSpacing.sm))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                    ) {
                        Switch(
                            checked = backupEnabled,
                            onCheckedChange = { onToggleBackup(it, backupTargetVolume) },
                        )
                        Text("Auto-backup (15m)", style = MaterialTheme.typography.bodyMedium, color = palette.text)
                    }
                    CloudoraButton(
                        text = "Backup Now",
                        onClick = onRunBackupNow,
                        enabled = backupSourceName != null,
                        height = 44.dp,
                    )
                }
            }
        }
    }
}

@Composable
private fun VolumeCard(
    title: String,
    volume: VolumeStatus?,
    hasAccess: Boolean = false,
    onSelectFolder: () -> Unit,
    onRemoveAccess: (() -> Unit)? = null,
) {
    val palette = CloudoraTheme.palette
    val pct = if (volume != null && volume.totalBytes > 0) {
        ((volume.usedBytes * 100) / volume.totalBytes).toInt().coerceIn(0, 100)
    } else {
        0
    }
    CloudoraCard(role = CloudoraSemanticRole.STORAGE) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
        ) {
            StorageRing(percent = pct, size = 76.dp, strokeWidth = 7.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    Text(title, style = MaterialTheme.typography.titleMedium, color = palette.text)
                    if (volume != null) {
                        StatusPill(
                            text = volume.status,
                            tone = if (volume.writable) StatusTone.Ok else if (volume.readable) StatusTone.Warn else StatusTone.Danger,
                        )
                    }
                }
                if (volume == null) {
                    Text("Not probed yet. Tap Verify or select a folder.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                } else {
                    Text(
                        volume.mountPath ?: "Not selected",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        "Free ${formatBytes(volume.availableBytes)} of ${formatBytes(volume.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        color = palette.text,
                    )
                    Spacer(Modifier.height(2.dp))
                    CloudoraAnimatedProgressBar(
                        progress = pct / 100f,
                        role = if (pct >= 90) CloudoraSemanticRole.WARNING else CloudoraSemanticRole.STORAGE,
                        height = 5.dp,
                    )
                    volume.message?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = palette.warn)
                    }
                }
            }
        }
        Spacer(Modifier.height(CloudoraSpacing.sm))
        Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs), modifier = Modifier.fillMaxWidth()) {
            CloudoraButton(
                text = if (hasAccess) "Change Folder" else "Select $title Folder (SAF)",
                variant = ButtonVariant.Secondary,
                onClick = onSelectFolder,
                modifier = Modifier.weight(1f),
                height = 44.dp,
            )
            if (hasAccess && onRemoveAccess != null) {
                CloudoraButton(
                    text = "Remove Access",
                    variant = ButtonVariant.Danger,
                    onClick = onRemoveAccess,
                    height = 44.dp,
                )
            }
        }
    }
}

@Composable
fun ServiceScreen(
    state: AgentUiState,
    onStartService: () -> Unit,
    onStopService: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    updateState: com.pocketcloud.agent.update.UpdateUiState = com.pocketcloud.agent.update.UpdateUiState(),
    installedVersionText: String = "",
    onCheckForUpdates: () -> Unit = {},
    onOpenUpdateDialog: () -> Unit = {},
    themePref: ThemePreference = ThemePreference.SYSTEM,
    onSelectTheme: (ThemePreference) -> Unit = {},
    themePreset: ThemePreset = ThemePreset.AURORA_CLOUD,
    onSelectPreset: (ThemePreset) -> Unit = {},
    reduceMotion: Boolean = false,
    onToggleReduceMotion: (Boolean) -> Unit = {},
    hapticsEnabled: Boolean = true,
    onToggleHaptics: (Boolean) -> Unit = {},
) {
    val palette = CloudoraTheme.palette
    val context = LocalContext.current
    val batteryUnrestricted = remember(state.isServiceRunning) {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isIgnoringBatteryOptimizations(context.packageName) ?: false
    }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        item {
            Text("Agent Service", style = MaterialTheme.typography.headlineSmall, color = palette.text)
        }

        // Big Start / Stop Toggle Card
        item {
            CloudoraCard(
                role = CloudoraSemanticRole.AGENT,
                emphasis = CloudoraCardEmphasis.HERO,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            if (state.isServiceRunning) "Foreground Agent Active" else "Foreground Agent Stopped",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.text,
                        )
                        Text(
                            "WebSocket: ${state.connectionState} · Reconnects: ${state.reconnectAttempt}",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            color = palette.muted,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                    ) {
                        CloudoraConnectionPulse(connected = state.isServiceRunning)
                        StatusPill(
                            text = if (state.isServiceRunning) "Running" else "Stopped",
                            tone = if (state.isServiceRunning) StatusTone.Ok else StatusTone.Danger,
                            showDot = true,
                        )
                    }
                }

                Spacer(Modifier.height(CloudoraSpacing.md))

                CloudoraButton(
                    text = if (state.isServiceRunning) "Stop Service" else "Start Service",
                    variant = if (state.isServiceRunning) ButtonVariant.Danger else ButtonVariant.Primary,
                    leadingIcon = if (state.isServiceRunning) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    enabled = if (state.isServiceRunning) true else state.isPaired,
                    height = 54.dp,
                    onClick = { if (state.isServiceRunning) onStopService() else onStartService() },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // Cloudora Master RSA-2048 + ARK + VRK Key Management (used to decrypt incoming files & re-encrypt outbound transfers)
        item {
            val credStore = remember { com.pocketcloud.agent.security.CredentialStore(context) }
            var keySaved by remember { mutableStateOf(credStore.hasV3Hierarchy() && credStore.hasSavedEncryptionKey()) }
            var syncStatus by remember { mutableStateOf(if (keySaved) "SYNCED" else "CHECKING") } // CHECKING | NEED_LOGIN | PENDING_APPROVAL | AWAITING_MASTER_PASSWORD | NOT_INITIALIZED | SYNCED
            var deviceFp by remember { mutableStateOf("") }
            var masterPwInput by remember { mutableStateOf("") }
            var keyBusy by remember { mutableStateOf(false) }
            var keyMsg by remember { mutableStateOf("") }
            var keyErr by remember { mutableStateOf("") }
            val keyScope = rememberCoroutineScope()

            LaunchedEffect(state.serverUrl, keySaved) {
                val id = withContext(Dispatchers.IO) {
                    credStore.getOrCreateAgentV3DeviceIdentity().also { it.boxSecretKey.fill(0) }
                }
                deviceFp = id.fingerprint
                val cookie = credStore.getClientCookie().orEmpty()
                if (cookie.isBlank() || !state.serverUrl.startsWith("http")) {
                    syncStatus = if (keySaved) "SYNCED" else "NEED_LOGIN"
                    if (keySaved) withContext(Dispatchers.IO) { credStore.loadV3Hierarchy() }
                    return@LaunchedEffect
                }
                val res = withContext(Dispatchers.IO) {
                    com.pocketcloud.agent.security.AgentKeySyncManager.enrollAndSyncWithWebApproval(
                        credStore,
                        state.serverUrl,
                        cookie,
                    )
                }
                res.onSuccess { st ->
                    syncStatus = st
                    if (st == "SYNCED") {
                        keySaved = true
                        AgentVaultSession.vrk = com.pocketcloud.agent.security.LocalVaultCrypto.activeVrk
                        com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                    } else {
                        keySaved = false
                    }
                }.onFailure { err ->
                    syncStatus = if (err.message == "SESSION_EXPIRED") "NEED_LOGIN" else "PENDING_APPROVAL"
                    if (err.message != "SESSION_EXPIRED") keyErr = err.message ?: ""
                }
            }

            CloudoraCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            when {
                                keySaved -> "Master RSA-2048 · ARK + VRK Active"
                                syncStatus == "AWAITING_MASTER_PASSWORD" -> "Encrypted Packet Ready"
                                syncStatus == "PENDING_APPROVAL" -> "Device Pending Web Approval"
                                syncStatus == "NEED_LOGIN" -> "Sign In Needed for Key Sync"
                                else -> "Master RSA-2048 Vault"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.text,
                        )
                        Text(
                            if (keySaved) {
                                "Hardware-sealed keys (${com.pocketcloud.agent.security.KeystoreManager.hardwareSecurityLevel()}), ${com.pocketcloud.agent.security.LocalVaultCrypto.activeVaultKeys.size} compartment(s). Incoming files decrypt & re-encrypt automatically."
                            } else {
                                "Enroll Agent with Web approval, then enter your Long Master Password to unlock ARK + VRK locally."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                    StatusPill(
                        text = when {
                            keySaved -> "Unlocked"
                            syncStatus == "AWAITING_MASTER_PASSWORD" -> "Enter Password"
                            syncStatus == "PENDING_APPROVAL" -> "Pending Approval"
                            else -> "Locked"
                        },
                        tone = if (keySaved) StatusTone.Ok else StatusTone.Warn,
                    )
                }

                if (deviceFp.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text("Agent Fingerprint: $deviceFp", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                }

                Spacer(Modifier.height(CloudoraSpacing.sm))
                if (keySaved) {
                    if (keyMsg.isNotBlank()) {
                        Text(keyMsg, style = MaterialTheme.typography.bodySmall, color = palette.ok)
                        Spacer(Modifier.height(6.dp))
                    }
                    CloudoraButton(
                        text = "Clear Saved Encryption Keys",
                        variant = ButtonVariant.Danger,
                        onClick = {
                            credStore.clearOfflineWrappedVrk()
                            AgentVaultSession.lock(context.cacheDir)
                            keySaved = false
                            syncStatus = "AWAITING_MASTER_PASSWORD"
                            keyMsg = "Saved keys cleared."
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (syncStatus == "NEED_LOGIN") {
                    Text(
                        "Open the Vault tab and sign in to your Cloudora account first, or check approval after signing in.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    CloudoraButton(
                        text = if (keyBusy) "Checking..." else "Enroll & Check Approval",
                        enabled = !keyBusy && state.serverUrl.startsWith("http"),
                        onClick = {
                            val cookie = credStore.getClientCookie().orEmpty()
                            if (cookie.isBlank()) {
                                keyErr = "Sign in on the Vault tab first."
                                return@CloudoraButton
                            }
                            keyBusy = true
                            keyErr = ""
                            keyScope.launch(Dispatchers.IO) {
                                val res = com.pocketcloud.agent.security.AgentKeySyncManager.enrollAndSyncWithWebApproval(
                                    credStore,
                                    state.serverUrl,
                                    cookie,
                                )
                                withContext(Dispatchers.Main) {
                                    keyBusy = false
                                    res.onSuccess { st ->
                                        syncStatus = st
                                        if (st == "SYNCED") {
                                            keySaved = true
                                            AgentVaultSession.vrk = com.pocketcloud.agent.security.LocalVaultCrypto.activeVrk
                                            com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                                        }
                                    }.onFailure { err ->
                                        keyErr = err.message ?: "Check failed"
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else if (syncStatus == "PENDING_APPROVAL" || syncStatus == "NOT_INITIALIZED" || syncStatus == "CHECKING") {
                    Text(
                        if (syncStatus == "NOT_INITIALIZED") {
                            "Initialize your Master RSA-2048 Vault on Web first, then tap Check Approval."
                        } else {
                            "Approve this Agent device on Web (Devices -> Approve & Send Encrypted Packet), then tap Check Approval."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    if (keyErr.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(keyErr, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                    }
                    if (keyMsg.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(keyMsg, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CloudoraButton(
                            text = if (keyBusy) "Checking..." else "Check Approval",
                            enabled = !keyBusy && state.serverUrl.startsWith("http"),
                            onClick = {
                                val cookie = credStore.getClientCookie().orEmpty()
                                if (cookie.isBlank()) {
                                    syncStatus = "NEED_LOGIN"
                                    return@CloudoraButton
                                }
                                keyBusy = true
                                keyErr = ""
                                keyMsg = ""
                                keyScope.launch(Dispatchers.IO) {
                                    val res = com.pocketcloud.agent.security.AgentKeySyncManager.enrollAndSyncWithWebApproval(
                                        credStore,
                                        state.serverUrl,
                                        cookie,
                                    )
                                    withContext(Dispatchers.Main) {
                                        keyBusy = false
                                        res.onSuccess { st ->
                                            syncStatus = st
                                            if (st == "SYNCED") {
                                                keySaved = true
                                                AgentVaultSession.vrk = com.pocketcloud.agent.security.LocalVaultCrypto.activeVrk
                                                com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                                            } else if (st == "PENDING_APPROVAL") {
                                                keyMsg = "Still awaiting approval on Web."
                                            }
                                        }.onFailure { err ->
                                            keyErr = err.message ?: "Approval check failed"
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.weight(1f),
                        )
                        CloudoraButton(
                            text = "Enter Key",
                            variant = ButtonVariant.Secondary,
                            enabled = !keyBusy,
                            onClick = {
                                syncStatus = "AWAITING_MASTER_PASSWORD"
                                keyErr = ""
                                keyMsg = ""
                            },
                        )
                    }
                } else {
                    Text(
                        "Enter your Long Master Password (or Recovery Secret / Account Key) to decrypt ARK + VRK + Vault Keys and save them encrypted locally.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = masterPwInput,
                        onValueChange = { masterPwInput = it },
                        label = { Text("Long Master Password or Recovery Key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (keyErr.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(keyErr, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                    }
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    CloudoraButton(
                        text = if (keyBusy) "Decrypting Packet..." else "Open Packet & Save Locally",
                        enabled = !keyBusy && masterPwInput.isNotEmpty() && state.serverUrl.startsWith("http"),
                        onClick = {
                            val cookie = credStore.getClientCookie().orEmpty()
                            if (cookie.isBlank()) {
                                syncStatus = "NEED_LOGIN"
                                return@CloudoraButton
                            }
                            keyBusy = true
                            keyErr = ""
                            keyScope.launch(Dispatchers.IO) {
                                val res = com.pocketcloud.agent.security.AgentKeySyncManager.unlockWithMasterPassword(
                                    credStore,
                                    state.serverUrl,
                                    cookie,
                                    masterPwInput,
                                )
                                withContext(Dispatchers.Main) {
                                    keyBusy = false
                                    res.onSuccess { secLevel ->
                                        keySaved = true
                                        syncStatus = "SYNCED"
                                        AgentVaultSession.vrk = com.pocketcloud.agent.security.LocalVaultCrypto.activeVrk
                                        masterPwInput = ""
                                        keyMsg = "ARK + VRK + Vault Keys saved ($secLevel)"
                                        com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                                    }.onFailure { err ->
                                        keyErr = err.message ?: "Invalid Long Master Password"
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // MIUI Reliability Checklist with Status Ticks + Single "Fix" Action
        item {
            CloudoraCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("MIUI Reliability Checklist", style = MaterialTheme.typography.titleMedium, color = palette.text)
                    CloudoraButton(
                        text = "Fix",
                        variant = ButtonVariant.Secondary,
                        onClick = onOpenBatterySettings,
                        height = 40.dp,
                    )
                }
                Spacer(Modifier.height(CloudoraSpacing.xs))
                Text(
                    "Keep WebSocket alive when screen is off by allowing unrestricted battery and MIUI Autostart.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
                Spacer(Modifier.height(CloudoraSpacing.sm))
                ChecklistRow(label = "Device paired with relay", ok = state.isPaired)
                ChecklistRow(label = "Foreground service running", ok = state.isServiceRunning)
                ChecklistRow(label = "Battery optimization disabled", ok = batteryUnrestricted)
            }
        }

        // Cloudora Drop Save Location (Auto / Internal / SD Card)
        item {
            val dropIdentity = remember { com.pocketcloud.agent.drop.DropDeviceIdentityManager(context) }
            var dropVol by remember { mutableStateOf(dropIdentity.getDestinationVolume()) }
            val hasSd = remember {
                com.pocketcloud.agent.security.CredentialStore(context).getVolumeUri("microsd") != null
            }
            CloudoraCard {
                Text("Cloudora Drop Save Location", style = MaterialTheme.typography.titleMedium, color = palette.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (hasSd) "SD Card authorized. Files save directly inside your chosen folder (Photos-Videos/, Documents/, Audio/, Archives/, APKs/, Others/)."
                    else "Authorize Internal or SD Card in Storage tab to save directly into your chosen folder, or fallback to DCIM/Download.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
                Spacer(Modifier.height(CloudoraSpacing.xs))
                SegmentedControl(
                    selected = dropVol,
                    options = listOf(
                        SegmentedOption("auto", "Auto"),
                        SegmentedOption("internal", "Internal"),
                        SegmentedOption("microsd", "SD Card"),
                    ),
                    onSelect = { next ->
                        dropVol = next
                        dropIdentity.setDestinationVolume(next)
                    },
                )
            }
        }

        // Appearance & Personalization
        item {
            CloudoraCard {
                Text("APPEARANCE & PERSONALIZATION", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                Text("Theme", style = MaterialTheme.typography.titleMedium, color = palette.text)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                SegmentedControl(
                    selected = themePref,
                    options = listOf(
                        SegmentedOption(ThemePreference.SYSTEM, "System"),
                        SegmentedOption(ThemePreference.DARK, "Dark"),
                        SegmentedOption(ThemePreference.LIGHT, "Light"),
                    ),
                    onSelect = onSelectTheme,
                )
                Spacer(Modifier.height(CloudoraSpacing.sm))
                Text("Theme Preset", style = MaterialTheme.typography.titleMedium, color = palette.text)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                CloudoraThemePresetSelector(
                    selected = themePreset,
                    onSelect = onSelectPreset,
                )
            }
        }

        // Animations & Haptics
        item {
            CloudoraCard {
                Text("ANIMATIONS & HAPTICS", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                CloudoraSwitchRow(
                    title = "Reduce Motion",
                    subtitle = "Minimize spring transitions and pulsing animations",
                    checked = reduceMotion,
                    onCheckedChange = onToggleReduceMotion,
                )
                HorizontalDivider(color = palette.border)
                CloudoraSwitchRow(
                    title = "Haptic Feedback",
                    subtitle = "Subtle tactile confirmation on key actions",
                    checked = hapticsEnabled,
                    onCheckedChange = onToggleHaptics,
                )
            }
        }

        // App Updates
        item {
            CloudoraCard {
                Text("App Updates", style = MaterialTheme.typography.titleMedium, color = palette.text)
                if (installedVersionText.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text("Installed: $installedVersionText", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
                updateState.statusMessage?.let { msg ->
                    Spacer(Modifier.height(4.dp))
                    Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.accent2)
                }
                Spacer(Modifier.height(CloudoraSpacing.sm))
                Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                    CloudoraButton(
                        text = if (updateState.isChecking) "Checking..." else "Check for Updates",
                        variant = ButtonVariant.Secondary,
                        onClick = onCheckForUpdates,
                        enabled = !updateState.isChecking,
                        height = 44.dp,
                    )
                    if (updateState.availableRelease != null && !updateState.showDialog) {
                        CloudoraButton(
                            text = "View Update",
                            onClick = onOpenUpdateDialog,
                            height = 44.dp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChecklistRow(label: String, ok: Boolean) {
    val palette = CloudoraTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        Icon(
            imageVector = if (ok) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            contentDescription = if (ok) "Complete" else "Needs attention",
            tint = if (ok) palette.ok else palette.warn,
            modifier = Modifier.size(18.dp),
        )
        Text(label, style = MaterialTheme.typography.bodySmall, color = palette.text)
    }
}

@Composable
fun TransfersScreen(
    records: List<TransferRecordUi>,
    onCancel: (String) -> Unit,
) {
    val palette = CloudoraTheme.palette
    val speedTrackers = remember { ConcurrentHashMap<String, Triple<Long, Long, Double>>() }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        item {
            Text("Transfer Activity", style = MaterialTheme.typography.headlineSmall, color = palette.text)
        }
        if (records.isEmpty()) {
            item {
                CloudoraCard {
                    EmptyState(
                        icon = Icons.Rounded.SwapVert,
                        title = "No Transfers Yet",
                        description = "Uploads and downloads between your clients and this device appear here.",
                    )
                }
            }
        } else {
            items(records, key = { it.transferId }, contentType = { it.status }) { rec ->
                val pct = if (rec.totalSize > 0) ((rec.bytesTransferred * 100) / rec.totalSize).toInt().coerceIn(0, 100) else 0
                val isFailed = rec.status == "failed" || rec.status == "cancelled"
                val isDone = rec.status == "completed"
                val tone = when {
                    isDone -> StatusTone.Ok
                    isFailed -> StatusTone.Danger
                    else -> StatusTone.Accent
                }

                // Compute smooth instantaneous speed & ETA for active transfers
                val (speedText, etaText) = remember(rec.transferId, rec.bytesTransferred, rec.status) {
                    if (rec.status != "transferring") {
                        "" to ""
                    } else {
                        val now = System.currentTimeMillis()
                        val prev = speedTrackers[rec.transferId]
                        val bps = if (prev != null && now - prev.first >= 250L) {
                            val dt = (now - prev.first) / 1000.0
                            val db = (rec.bytesTransferred - prev.second).coerceAtLeast(0L)
                            val raw = db / dt
                            val smoothed = if (prev.third > 0) prev.third * 0.6 + raw * 0.4 else raw
                            speedTrackers[rec.transferId] = Triple(now, rec.bytesTransferred, smoothed)
                            smoothed
                        } else if (prev == null) {
                            speedTrackers[rec.transferId] = Triple(now, rec.bytesTransferred, 0.0)
                            0.0
                        } else {
                            prev.third
                        }
                        if (bps > 1024.0) {
                            val remaining = (rec.totalSize - rec.bytesTransferred).coerceAtLeast(0L)
                            val etaSec = if (remaining > 0) (remaining / bps).toLong() else 0L
                            "${formatBytes(bps.toLong())}/s" to "ETA ${formatDurationSec(etaSec)}"
                        } else {
                            "Calculating..." to ""
                        }
                    }
                }

                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                if (rec.direction == "upload") Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
                                contentDescription = rec.direction,
                                tint = if (rec.direction == "upload") palette.accent else palette.ok,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                rec.fileName,
                                style = MaterialTheme.typography.titleMedium,
                                color = palette.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(CloudoraSpacing.xs))
                        StatusPill(text = rec.status.uppercase(), tone = tone)
                    }

                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Text(
                        "${if (rec.volumeKey == "microsd") "SD Card" else "Internal"} · ${formatBytes(rec.bytesTransferred)} / ${formatBytes(rec.totalSize)}",
                        style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                        color = palette.muted,
                    )

                    if (rec.totalSize > 0 && rec.status == "transferring") {
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        CloudoraProgressBar(progress = (pct / 100f).coerceIn(0f, 1f))
                        Spacer(Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(speedText, style = MaterialTheme.typography.bodySmall.merge(TabularStyle), color = palette.accent2)
                            if (etaText.isNotEmpty()) {
                                Text(etaText, style = MaterialTheme.typography.bodySmall.merge(TabularStyle), color = palette.muted)
                            }
                        }
                    }

                    rec.sha256?.let {
                        Spacer(Modifier.height(4.dp))
                        Text("SHA-256: ${it.take(16)}…", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }

                    rec.error?.let {
                        Spacer(Modifier.height(4.dp))
                        Text("Error: $it", color = palette.danger, style = MaterialTheme.typography.bodySmall)
                    }

                    if (rec.status == "transferring") {
                        Spacer(Modifier.height(CloudoraSpacing.sm))
                        CloudoraButton(
                            text = "Cancel",
                            variant = ButtonVariant.Danger,
                            onClick = { onCancel(rec.transferId) },
                            height = 42.dp,
                            modifier = Modifier.align(Alignment.End),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ClientSyncScreen(
    initialServerUrl: String,
    initialEmail: String,
    isLoggedIn: Boolean,
    sourceFolderNames: List<String>,
    targetDeviceId: String,
    targetVolume: String,
    targetDir: String,
    syncEnabled: Boolean,
    syncSummary: String,
    onLogin: (serverUrl: String, email: String, password: String, totp: String, cb: (Result<List<Pair<String, String>>>) -> Unit) -> Unit,
    onPickSourceFolder: () -> Unit,
    onClearSources: () -> Unit,
    onSaveConfig: (deviceId: String, volume: String, dir: String, enabled: Boolean) -> Unit,
    onSyncNow: () -> Unit,
    onBrowseFiles: (deviceId: String, volume: String, path: String, cb: (Result<List<RemoteFileItem>>) -> Unit) -> Unit,
    onDownloadFile: (deviceId: String, volume: String, item: RemoteFileItem) -> Unit,
) {
    val palette = CloudoraTheme.palette
    var serverUrl by remember(initialServerUrl) { mutableStateOf(initialServerUrl.ifBlank { "https://" }) }
    var email by remember(initialEmail) { mutableStateOf(initialEmail) }
    var password by remember { mutableStateOf("") }
    var totp by remember { mutableStateOf("") }
    var devices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    var selectedDevice by remember(targetDeviceId) { mutableStateOf(targetDeviceId) }
    var volume by remember(targetVolume) { mutableStateOf(targetVolume) }
    var dirName by remember(targetDir) { mutableStateOf(targetDir) }
    var enabled by remember(syncEnabled) { mutableStateOf(syncEnabled) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var browsePath by remember { mutableStateOf("") }
    var remoteItems by remember { mutableStateOf<List<RemoteFileItem>>(emptyList()) }
    var browseError by remember { mutableStateOf<String?>(null) }
    var loadingBrowse by remember { mutableStateOf(false) }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        item {
            Text("Sync This Phone -> Redmi", style = MaterialTheme.typography.headlineSmall, color = palette.text)
            Text(
                "Automatically upload new photos and files not yet on your Redmi.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )
        }

        item {
            CloudoraCard {
                Text(if (isLoggedIn) "1. Cloudora Account (Signed In)" else "1. Sign In to Cloudora", style = MaterialTheme.typography.titleMedium, color = palette.text)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                OutlinedTextField(value = serverUrl, onValueChange = { serverUrl = it }, label = { Text("Render URL") }, singleLine = true, shape = ControlShape, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(CloudoraSpacing.xs))
                OutlinedTextField(value = email, onValueChange = { email = it }, label = { Text("Email") }, singleLine = true, shape = ControlShape, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(CloudoraSpacing.xs))
                OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Password") }, singleLine = true, shape = ControlShape, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(CloudoraSpacing.xs))
                OutlinedTextField(value = totp, onValueChange = { totp = it }, label = { Text("2FA Code (if enabled)") }, singleLine = true, shape = ControlShape, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(CloudoraSpacing.sm))
                CloudoraButton(
                    text = if (loading) "Signing in..." else "Sign In & Load Redmi Devices",
                    enabled = !loading && serverUrl.startsWith("http") && email.isNotBlank() && password.isNotBlank(),
                    onClick = {
                        loading = true
                        statusMsg = null
                        onLogin(serverUrl, email, password, totp) { res ->
                            loading = false
                            res.onSuccess { list ->
                                devices = list
                                if (selectedDevice.isBlank() && list.isNotEmpty()) {
                                    selectedDevice = list.first().first
                                    onSaveConfig(selectedDevice, volume, dirName, enabled)
                                }
                                statusMsg = "Signed in! Found ${list.size} device(s)."
                            }.onFailure { err ->
                                statusMsg = "Error: ${err.message}"
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                statusMsg?.let {
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
            }
        }

        item {
            CloudoraCard {
                Text("2. Folders & Destination on Redmi", style = MaterialTheme.typography.titleMedium, color = palette.text)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                if (devices.isNotEmpty()) {
                    devices.forEach { (id, label) ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            RadioButton(selected = selectedDevice == id, onClick = {
                                selectedDevice = id
                                onSaveConfig(id, volume, dirName, enabled)
                            })
                            Text(label, style = MaterialTheme.typography.bodyMedium, color = palette.text)
                        }
                    }
                } else if (selectedDevice.isNotBlank()) {
                    Text("Target Device ID: $selectedDevice", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
                OutlinedTextField(
                    value = dirName,
                    onValueChange = {
                        dirName = it
                        onSaveConfig(selectedDevice, volume, it, enabled)
                    },
                    label = { Text("Folder on Redmi") },
                    singleLine = true,
                    shape = ControlShape,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(CloudoraSpacing.xs))
                Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                    CloudoraButton(
                        text = "Volume: ${if (volume == "microsd") "SD Card" else "Internal"}",
                        variant = ButtonVariant.Secondary,
                        height = 42.dp,
                        onClick = {
                            val next = if (volume == "microsd") "internal" else "microsd"
                            volume = next
                            onSaveConfig(selectedDevice, next, dirName, enabled)
                        },
                    )
                    CloudoraButton(text = "+ Add Folder", variant = ButtonVariant.Secondary, height = 42.dp, onClick = onPickSourceFolder)
                    if (sourceFolderNames.isNotEmpty()) {
                        CloudoraButton(text = "Clear", variant = ButtonVariant.Ghost, height = 42.dp, onClick = onClearSources)
                    }
                }
                Spacer(Modifier.height(CloudoraSpacing.xs))
                Text(
                    "Watching folders: ${if (sourceFolderNames.isEmpty()) "None" else sourceFolderNames.joinToString(", ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
                Text("Last sync: $syncSummary", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(checked = enabled, onCheckedChange = {
                            enabled = it
                            onSaveConfig(selectedDevice, volume, dirName, it)
                        })
                        Text("Auto-sync (15m)", style = MaterialTheme.typography.bodyMedium, color = palette.text)
                    }
                    CloudoraButton(
                        text = "Sync Now",
                        onClick = onSyncNow,
                        enabled = isLoggedIn && selectedDevice.isNotBlank() && sourceFolderNames.isNotEmpty(),
                        height = 44.dp,
                    )
                }
            }
        }

        if (isLoggedIn && selectedDevice.isNotBlank()) {
            item {
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("3. Browse Redmi Files", style = MaterialTheme.typography.titleMedium, color = palette.text)
                        CloudoraButton(
                            text = if (loadingBrowse) "Loading..." else "Load Files",
                            enabled = !loadingBrowse,
                            height = 40.dp,
                            onClick = {
                                loadingBrowse = true
                                browseError = null
                                onBrowseFiles(selectedDevice, volume, browsePath) { res ->
                                    loadingBrowse = false
                                    res.onSuccess { remoteItems = it }
                                        .onFailure { browseError = it.message }
                                }
                            },
                        )
                    }
                    if (browsePath.isNotEmpty()) {
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CloudoraButton(
                                text = "Up",
                                variant = ButtonVariant.Secondary,
                                height = 38.dp,
                                onClick = {
                                    val parent = browsePath.substringBeforeLast('/', "")
                                    browsePath = parent
                                    loadingBrowse = true
                                    onBrowseFiles(selectedDevice, volume, parent) { res ->
                                        loadingBrowse = false
                                        res.onSuccess { remoteItems = it }
                                            .onFailure { browseError = it.message }
                                    }
                                },
                            )
                            Text("/$browsePath", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        }
                    }
                    browseError?.let {
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        Text(it, color = palette.danger, style = MaterialTheme.typography.bodySmall)
                    }
                    remoteItems.forEach { item ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = {
                                    if (item.isDir) {
                                        browsePath = item.relativePath
                                        loadingBrowse = true
                                        onBrowseFiles(selectedDevice, volume, item.relativePath) { res ->
                                            loadingBrowse = false
                                            res.onSuccess { remoteItems = it }
                                                .onFailure { browseError = it.message }
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(
                                    if (item.isDir) item.name else "${item.name} (${formatBytes(item.size)})",
                                    color = palette.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (!item.isDir) {
                                CloudoraButton(
                                    text = "Save",
                                    variant = ButtonVariant.Secondary,
                                    height = 38.dp,
                                    onClick = { onDownloadFile(selectedDevice, volume, item) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CloudWebScreen(
    serverUrl: String,
    onOpenFileChooser: (ValueCallback<Array<Uri>>) -> Unit,
) {
    val palette = CloudoraTheme.palette
    if (serverUrl.isBlank() || !serverUrl.startsWith("http")) {
        Column(modifier = Modifier.fillMaxSize().padding(CloudoraSpacing.lg), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Cloudora Web", style = MaterialTheme.typography.headlineSmall, color = palette.text)
            Text(
                "Configure your Render URL in the Pair or Sync tab first to open the full Cloudora interface here.",
                style = MaterialTheme.typography.bodySmall,
                color = palette.muted,
            )
        }
        return
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            WebView(ctx).apply {
                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = true
                webViewClient = WebViewClient()
                webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(
                        webView: WebView?,
                        filePathCallback: ValueCallback<Array<Uri>>?,
                        fileChooserParams: FileChooserParams?,
                    ): Boolean {
                        if (filePathCallback != null) {
                            onOpenFileChooser(filePathCallback)
                            return true
                        }
                        return false
                    }
                }
                setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                    val req = DownloadManager.Request(Uri.parse(url)).apply {
                        setMimeType(mimetype)
                        val cookies = CookieManager.getInstance().getCookie(url)
                        if (!cookies.isNullOrBlank()) addRequestHeader("Cookie", cookies)
                        addRequestHeader("User-Agent", userAgent)
                        val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                        setTitle(fileName)
                        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                    }
                    val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                    dm.enqueue(req)
                }
                loadUrl(serverUrl)
            }
        },
    )
}

@Composable
fun CloudServicesScreen(
    client: PocketCloudClient,
    isPaired: Boolean,
) {
    val palette = CloudoraTheme.palette
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<PocketCloudClient.CloudServicesSnapshot?>(null) }
    var loading by remember { mutableStateOf(false) }
    var actionMsg by remember { mutableStateOf<String?>(null) }
    var activeTab by remember { mutableIntStateOf(0) } // 0 = Clouds, 1 = Drive Pool, 2 = Activity
    var livePolling by remember { mutableStateOf(true) }
    var menuExpanded by remember { mutableStateOf(false) }
    var managingProvider by remember { mutableStateOf<PocketCloudClient.CloudProviderUsage?>(null) }
    var managingDrive by remember { mutableStateOf<PocketCloudClient.GoogleDriveAccountItem?>(null) }
    var confirmPurgeProvider by remember { mutableStateOf<PocketCloudClient.CloudProviderUsage?>(null) }
    var confirmPurgeDrive by remember { mutableStateOf<PocketCloudClient.GoogleDriveAccountItem?>(null) }
    var flowLogs by remember { mutableStateOf<List<PocketCloudClient.FlowLogItem>>(emptyList()) }

    fun modeLabel(mode: String): String = when (mode) {
        "drop" -> "Cloudora Drop Only (Direct Sharing)"
        "staging" -> "Staging Only (Delete After Sync)"
        "lru_cache" -> "Cache & Thumbnails (Auto LRU)"
        "important_only" -> "Save Important / Pinned Only"
        "video_cache" -> "Video Cache (Fast-Start & Streaming)"
        "agent_retrieve" -> "Retrieve from Mobile Agent (Auto LRU)"
        "emergency" -> "Emergency Fallback Only"
        "disabled" -> "Blocked / Disabled (Never Use)"
        else -> mode
    }

    fun modeShort(mode: String): String = when (mode) {
        "drop" -> "Cloudora Drop"
        "staging" -> "Staging"
        "lru_cache" -> "Cache & Thumbs"
        "important_only" -> "Pinned Safe"
        "video_cache" -> "Video Cache"
        "agent_retrieve" -> "Agent Retrieve"
        "emergency" -> "Emergency"
        "disabled" -> "Blocked"
        else -> mode
    }

    fun refresh(silent: Boolean = false) {
        if (!isPaired) return
        scope.launch {
            if (!silent) loading = true
            val res = withContext(Dispatchers.IO) { client.fetchCloudServicesState() }
            val logsRes = withContext(Dispatchers.IO) { client.fetchFlowLogs(80) }
            if (res.isSuccess) {
                snapshot = res.getOrNull()
            } else if (!silent) {
                actionMsg = res.exceptionOrNull()?.message ?: "Failed to load cloud telemetry"
            }
            if (logsRes.isSuccess) {
                flowLogs = logsRes.getOrDefault(emptyList())
            }
            loading = false
        }
    }

    LaunchedEffect(isPaired) {
        if (isPaired) refresh(silent = false)
    }

    LaunchedEffect(isPaired, livePolling) {
        while (isPaired && livePolling) {
            delay(5000)
            refresh(silent = true)
        }
    }

    managingProvider?.let { p ->
        AlertDialog(
            onDismissRequest = { managingProvider = null },
            title = { Text("Manage ${p.label}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "Priority #${p.priority} · ${formatBytes(p.remainingBytes)} free / ${formatBytes(p.budgetBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text("Behavior Role", style = MaterialTheme.typography.labelMedium, color = palette.text)
                    listOf("staging", "lru_cache", "agent_retrieve", "important_only", "disabled").forEach { m ->
                        val selected = p.mode == m
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    managingProvider = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) {
                                            client.updateProviderControl(p.controlKey, mode = m)
                                        }
                                        actionMsg = if (r.isSuccess) "${p.label}: ${modeShort(m)}" else (r.exceptionOrNull()?.message ?: "Update failed")
                                        refresh(silent = true)
                                    }
                                }
                                .padding(vertical = 6.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(modeLabel(m), style = MaterialTheme.typography.bodySmall, color = palette.text)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                managingProvider = null
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) {
                                        client.updateProviderControl(p.controlKey, enabled = !p.enabled)
                                    }
                                    actionMsg = if (r.isSuccess) {
                                        if (p.enabled) "Paused ${p.label}" else "Resumed ${p.label}"
                                    } else (r.exceptionOrNull()?.message ?: "Toggle failed")
                                    refresh(silent = true)
                                }
                            },
                        ) {
                            Text(if (p.enabled) "Pause" else "Resume")
                        }
                        if (p.configured) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    managingProvider = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { client.testProviderConnection(p.controlKey) }
                                        actionMsg = r.getOrElse { it.message ?: "Test failed" }
                                    }
                                },
                            ) {
                                Text("Test")
                            }
                        }
                    }
                    if (p.configured) {
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                managingProvider = null
                                confirmPurgeProvider = p
                            },
                        ) {
                            Text("Delete All Data", color = palette.danger)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { managingProvider = null }) { Text("Done") }
            },
        )
    }

    managingDrive?.let { acc ->
        AlertDialog(
            onDismissRequest = { managingDrive = null },
            title = { Text(acc.label.ifBlank { acc.email }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "${acc.email}\n${formatBytes(acc.freeUsableBytes)} free / ${formatBytes(acc.limitBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    Text("Account Role", style = MaterialTheme.typography.labelMedium, color = palette.text)
                    listOf("drop", "lru_cache", "staging", "agent_retrieve", "important_only", "disabled").forEach { m ->
                        val selected = acc.mode == m
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    managingDrive = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { client.updateDriveAccount(acc.id, mode = m) }
                                        actionMsg = if (r.isSuccess) "Drive role: ${modeShort(m)}" else (r.exceptionOrNull()?.message ?: "Update failed")
                                        refresh(silent = true)
                                    }
                                }
                                .padding(vertical = 5.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = selected, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(modeLabel(m), style = MaterialTheme.typography.bodySmall, color = palette.text)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                managingDrive = null
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { client.refreshDriveQuota(acc.id) }
                                    actionMsg = if (r.isSuccess) "Refreshed Drive quota" else (r.exceptionOrNull()?.message ?: "Quota refresh failed")
                                    refresh(silent = true)
                                }
                            },
                        ) {
                            Text("Quota")
                        }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                managingDrive = null
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { client.evictDriveLru(acc.id) }
                                    actionMsg = r.getOrElse { it.message ?: "Evict failed" }
                                    refresh(silent = true)
                                }
                            },
                        ) {
                            Text("Evict LRU")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                managingDrive = null
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { client.updateDriveAccount(acc.id, enabled = !acc.enabled) }
                                    actionMsg = if (r.isSuccess) (if (acc.enabled) "Paused Drive" else "Resumed Drive") else (r.exceptionOrNull()?.message ?: "Failed")
                                    refresh(silent = true)
                                }
                            },
                        ) {
                            Text(if (acc.enabled) "Pause" else "Resume")
                        }
                        OutlinedButton(
                            modifier = Modifier.weight(1f),
                            onClick = {
                                managingDrive = null
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { client.disconnectDriveAccount(acc.id) }
                                    actionMsg = if (r.isSuccess) "Disconnected Drive account" else (r.exceptionOrNull()?.message ?: "Disconnect failed")
                                    refresh(silent = true)
                                }
                            },
                        ) {
                            Text("Disconnect", color = palette.danger)
                        }
                    }
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            managingDrive = null
                            confirmPurgeDrive = acc
                        },
                    ) {
                        Text("Delete All Data", color = palette.danger)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { managingDrive = null }) { Text("Close") }
            },
        )
    }

    confirmPurgeProvider?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmPurgeProvider = null },
            title = { Text("Delete all data in ${p.label}?") },
            text = { Text("Removes all encrypted files, caches, and staging jobs stored inside ${p.label}. Phone originals remain safe.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPurgeProvider = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { client.purgeProviderData(p.controlKey) }
                        actionMsg = r.getOrElse { it.message ?: "Delete failed" }
                        refresh(silent = true)
                    }
                }) { Text("Delete All", color = palette.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmPurgeProvider = null }) { Text("Cancel") }
            },
        )
    }

    confirmPurgeDrive?.let { acc ->
        AlertDialog(
            onDismissRequest = { confirmPurgeDrive = null },
            title = { Text("Delete all data in Drive?") },
            text = { Text("Deletes all Cloudora files saved inside ${acc.email}. Phone originals remain safe.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmPurgeDrive = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { client.purgeDriveAccountData(acc.id) }
                        actionMsg = r.getOrElse { it.message ?: "Delete failed" }
                        refresh(silent = true)
                    }
                }) { Text("Delete All", color = palette.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmPurgeDrive = null }) { Text("Cancel") }
            },
        )
    }

    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = 4.dp, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
    ) {
        // Slim Header + Overflow Cleanup Menu
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Cloud Services", style = MaterialTheme.typography.headlineSmall, color = palette.text)
                    Text(
                        if (snapshot != null) "Next: ${snapshot!!.nextOfflineProvider.ifBlank { "None" }} · ${snapshot!!.totalIndexedFiles} indexed"
                        else "Multi-cloud routing & Drive pool",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                    StatusPill(
                        text = if (livePolling) "Live" else "Paused",
                        tone = if (livePolling) StatusTone.Ok else StatusTone.Warn,
                        showDot = livePolling,
                    )
                    IconButton(onClick = { livePolling = !livePolling }) {
                        Icon(
                            if (livePolling) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = "Toggle Live",
                            tint = palette.text,
                        )
                    }
                    IconButton(onClick = { refresh(silent = false) }, enabled = !loading) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Refresh", tint = palette.text)
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "More Actions", tint = palette.text)
                        }
                        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(
                                text = { Text("Run Staging Cleanup") },
                                onClick = {
                                    menuExpanded = false
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { client.runCloudCleanup(purgeFailed = false) }
                                        actionMsg = r.getOrElse { it.message ?: "Cleanup failed" }
                                        refresh(silent = true)
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Clear Failed Jobs") },
                                onClick = {
                                    menuExpanded = false
                                    val prev = snapshot
                                    if (prev != null) {
                                        val failedSet = setOf("FAILED_PERMANENT", "FAILED_RETRYABLE", "WAITING_FOR_STORAGE", "UPLOADING_TO_STAGING", "EXPIRED")
                                        snapshot = prev.copy(jobs = prev.jobs.filterNot { it.status in failedSet })
                                    }
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { client.runCloudCleanup(purgeFailed = true) }
                                        if (r.isSuccess) {
                                            actionMsg = r.getOrNull()
                                            refresh(silent = true)
                                        } else {
                                            snapshot = prev
                                            actionMsg = r.exceptionOrNull()?.message ?: "Clear failed"
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        if (!isPaired) {
            item {
                CloudoraCard {
                    Text(
                        "Pair this device first in Service → Device Pairing to manage Cloud Services.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                }
            }
            return@LazyColumn
        }

        actionMsg?.let { msg ->
            item {
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.accent, modifier = Modifier.weight(1f))
                        TextButton(onClick = { actionMsg = null }) { Text("OK") }
                    }
                }
            }
        }

        // Compact Primary Target Selector + Zero-Render Online Upload Toggle
        item {
            val activePrimary = snapshot?.primaryProvider ?: "tigris"
            val zeroRender = snapshot?.zeroRenderOnlineUploads ?: true
            CloudoraCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Primary Staging Target", style = MaterialTheme.typography.labelLarge, color = palette.text)
                    CloudoraChip(
                        selected = zeroRender,
                        onClick = {
                            val prev = snapshot
                            val next = !zeroRender
                            if (prev != null) snapshot = prev.copy(zeroRenderOnlineUploads = next)
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { client.setZeroRenderOnlineUploads(next) }
                                if (r.isSuccess) {
                                    actionMsg = if (next) "Online uploads: 0-Render Cloud Direct" else "Online uploads: Render WS Relay"
                                    refresh(silent = true)
                                } else {
                                    snapshot = prev
                                    actionMsg = r.exceptionOrNull()?.message ?: "Update failed"
                                }
                            }
                        },
                        label = if (zeroRender) "0-Render: ON" else "0-Render: OFF",
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val hasGDrive = (snapshot?.gdrive?.activeAccountCount ?: 0) > 0
                    val targets = listOf(
                        Triple("gdrive", "GDrive", hasGDrive),
                        Triple("tigris", "Tigris", snapshot?.providers?.firstOrNull { it.key == "tigris" }?.configured == true),
                        Triple("dbbyte", "DBByte", snapshot?.providers?.firstOrNull { it.key == "dbbyte" }?.configured == true),
                        Triple("filebase", "Filebase", snapshot?.providers?.firstOrNull { it.key == "filebase" }?.configured == true),
                    )
                    targets.forEach { (key, label, isEnabled) ->
                        CloudoraChip(
                            selected = activePrimary == key,
                            enabled = isEnabled || activePrimary == key,
                            onClick = {
                                val prev = snapshot
                                if (prev != null) {
                                    snapshot = prev.copy(primaryProvider = key, nextOfflineProvider = key)
                                }
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) { client.switchPrimaryCloudProvider(key) }
                                    if (r.isSuccess) {
                                        actionMsg = "Primary set to $label"
                                        refresh(silent = true)
                                    } else {
                                        snapshot = prev
                                        actionMsg = r.exceptionOrNull()?.message ?: "Switch failed"
                                    }
                                }
                            },
                            label = label,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }

        // Clean 3-Tab Strip
        item {
            val gdCount = snapshot?.gdrive?.accountCount ?: 0
            val actCount = (snapshot?.jobs?.size ?: 0) + (snapshot?.fbItems?.size ?: 0)
            SegmentedControl(
                selected = activeTab,
                options = listOf(
                    SegmentedOption(0, "Clouds"),
                    SegmentedOption(1, "Drive ($gdCount)"),
                    SegmentedOption(2, "Activity ($actCount)"),
                ),
                onSelect = { activeTab = it },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        if (activeTab == 0) {
            // Google Drive Pool Summary Card
            item {
                val gd = snapshot?.gdrive
                val gdUsed = (gd?.totalPinnedBytes ?: 0L) + (gd?.totalLruBytes ?: 0L)
                val gdRatio = if ((gd?.totalLimitBytes ?: 0L) > 0L) {
                    (gdUsed.toFloat() / gd!!.totalLimitBytes.toFloat()).coerceIn(0f, 1f)
                } else 0f
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Google Drive Pool", style = MaterialTheme.typography.titleSmall, color = palette.text)
                            Text(
                                "${gd?.activeAccountCount ?: 0}/${gd?.accountCount ?: 0} active · ${formatBytes(gd?.totalFreeBytes ?: 0L)} free",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                color = palette.muted,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            StatusPill(
                                text = if ((gd?.activeAccountCount ?: 0) > 0) {
                                    if (snapshot?.primaryProvider == "gdrive") "Primary" else "Active"
                                } else "Unlinked",
                                tone = if ((gd?.activeAccountCount ?: 0) > 0) StatusTone.Ok else StatusTone.Warn,
                            )
                            TextButton(onClick = { activeTab = 1 }) { Text("Accounts") }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { gdRatio },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                        color = if (gdRatio > 0.85f) palette.danger else palette.accent,
                        trackColor = palette.border,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Pinned Important: ${formatBytes(gd?.totalPinnedBytes ?: 0L)} · Auto-LRU: ${formatBytes(gd?.totalLruBytes ?: 0L)}",
                        style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                        color = palette.muted,
                    )
                }
            }

            // Full-width Clean Cards for S3 Clouds
            val providers = snapshot?.providers.orEmpty()
            items(providers, key = { it.key }) { p ->
                val ratio = if (p.budgetBytes > 0L) (p.activeBytes.toFloat() / p.budgetBytes.toFloat()).coerceIn(0f, 1f) else 0f
                val isTarget = snapshot?.nextOfflineProvider == p.key
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(p.label, style = MaterialTheme.typography.titleSmall, color = palette.text)
                                StatusPill(
                                    text = if (!p.enabled) "Paused" else if (!p.configured) "Off" else if (isTarget) "Active" else "Ready",
                                    tone = if (!p.configured || !p.enabled) StatusTone.Danger else if (isTarget) StatusTone.Accent else StatusTone.Ok,
                                )
                            }
                            Text(
                                "${formatBytes(p.remainingBytes)} left of ${formatBytes(p.budgetBytes)} · ${modeShort(p.mode)}",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                color = palette.muted,
                            )
                        }
                        TextButton(onClick = { managingProvider = p }) { Text("Manage") }
                    }
                    Spacer(Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { ratio },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                        color = if (ratio > 0.85f) palette.danger else palette.accent,
                        trackColor = palette.border,
                    )
                    Spacer(Modifier.height(4.dp))
                    val reqText = if (p.classALimit > 0L) {
                        "Used ${formatBytes(p.activeBytes)} · A: ${p.classARequests}/${p.classALimit} · B: ${p.classBRequests}"
                    } else if (p.key == "filebase") {
                        "Used ${formatBytes(p.activeBytes)} · ${p.cachedObjects} cached · ${p.activeJobs} active job(s)"
                    } else {
                        "Used ${formatBytes(p.activeBytes)} · Priority #${p.priority}"
                    }
                    Text(reqText, style = MaterialTheme.typography.labelSmall.merge(TabularStyle), color = palette.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else if (activeTab == 1) {
            val gd = snapshot?.gdrive
            val accounts = gd?.accounts.orEmpty()
            if (accounts.isEmpty()) {
                item {
                    CloudoraCard {
                        Text(
                            "No Google Drive accounts connected yet. Open Cloudora Web → Cloud Services → Google Drive to sign in with any Google account (15 GB free, no card).",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            } else {
                items(accounts, key = { it.id }) { acc ->
                    val accUsed = acc.pinnedBytes + acc.lruBytes
                    val accRatio = if (acc.limitBytes > 0L) (accUsed.toFloat() / acc.limitBytes.toFloat()).coerceIn(0f, 1f) else 0f
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        acc.label.ifBlank { acc.email },
                                        style = MaterialTheme.typography.titleSmall,
                                        color = palette.text,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    StatusPill(
                                        text = if (!acc.enabled) "Paused" else acc.status,
                                        tone = if (acc.enabled && acc.status == "connected") StatusTone.Ok else StatusTone.Warn,
                                    )
                                }
                                Text(
                                    "${acc.email} · ${modeShort(acc.mode)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { managingDrive = acc }) { Text("Manage") }
                        }
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { accRatio },
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                            color = if (accRatio > 0.85f) palette.danger else palette.accent,
                            trackColor = palette.border,
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "${formatBytes(acc.freeUsableBytes)} free / ${formatBytes(acc.limitBytes)} · Pinned ${acc.pinnedCount} · LRU ${acc.lruCount}",
                            style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                            color = palette.muted,
                        )
                    }
                }
            }
        } else {
            val jobs = snapshot?.jobs.orEmpty()
            item {
                Text("Recent Staging Jobs (${jobs.size})", style = MaterialTheme.typography.labelLarge, color = palette.text)
            }
            if (jobs.isEmpty()) {
                item {
                    CloudoraCard {
                        Text("No cloud staging jobs yet.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                }
            } else {
                items(jobs.take(20), key = { it.id }) { job ->
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    job.provider.ifBlank { "direct" }.uppercase(),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.text,
                                )
                                Text(
                                    formatBytes(job.encryptedSize),
                                    style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                    color = palette.muted,
                                )
                            }
                            StatusPill(
                                text = job.status,
                                tone = when (job.status) {
                                    "DELIVERED", "COMPLETED" -> StatusTone.Ok
                                    "FAILED_PERMANENT" -> StatusTone.Danger
                                    "FAILED_RETRYABLE", "WAITING_FOR_STORAGE" -> StatusTone.Warn
                                    else -> StatusTone.Accent
                                },
                            )
                        }
                        if (job.lastError.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(job.lastError, style = MaterialTheme.typography.bodySmall, color = palette.danger, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }

            val fbItems = snapshot?.fbItems.orEmpty()
            item {
                Spacer(Modifier.height(4.dp))
                Text("Filebase LRU & Pinned (${fbItems.size})", style = MaterialTheme.typography.labelLarge, color = palette.text)
            }
            if (fbItems.isEmpty()) {
                item {
                    CloudoraCard {
                        Text("No files cached in Filebase yet.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                }
            } else {
                items(fbItems, key = { it.id }) { item ->
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.name, style = MaterialTheme.typography.labelLarge, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${formatBytes(item.size)} · ${if (item.objectKey.isNotBlank()) "Verified" else "Pending"}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (item.objectKey.isNotBlank()) palette.ok else palette.warn,
                                )
                            }
                            TextButton(
                                onClick = {
                                    val prev = snapshot
                                    if (prev != null) {
                                        snapshot = prev.copy(fbItems = prev.fbItems.filterNot { it.id == item.id })
                                    }
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) {
                                            client.evictFilebaseItem(item.deviceId, item.volumeKey, item.fileId)
                                        }
                                        if (r.isSuccess) {
                                            actionMsg = "Removed ${item.name} from Filebase"
                                            refresh(silent = true)
                                        } else {
                                            snapshot = prev
                                            actionMsg = r.exceptionOrNull()?.message ?: "Evict failed"
                                        }
                                    }
                                },
                            ) {
                                Text(if (item.objectKey.isNotBlank()) "Evict" else "Unpin", color = palette.danger)
                            }
                        }
                    }
                }
            }
            item {
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Two-Way Data Flow Logs (${flowLogs.size})", style = MaterialTheme.typography.labelLarge, color = palette.text)
                    TextButton(
                        enabled = flowLogs.isNotEmpty(),
                        onClick = {
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { client.clearFlowLogs() }
                                if (r.isSuccess) {
                                    flowLogs = emptyList()
                                    actionMsg = "Cleared flow logs"
                                } else {
                                    actionMsg = r.exceptionOrNull()?.message ?: "Clear failed"
                                }
                            }
                        },
                    ) {
                        Text("Clear Logs", color = palette.danger)
                    }
                }
            }
            if (flowLogs.isEmpty()) {
                item {
                    CloudoraCard {
                        Text(
                            "No flow events yet. Uploads and photo/video retrievals show here with exact cloud account & direction.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            } else {
                items(flowLogs, key = { "flow_${it.id}" }) { log ->
                    val dirLabel = when (log.direction) {
                        "agent_to_cloud" -> "Agent → Cloud"
                        "cloud_to_client" -> "Cloud → Client"
                        "cloud_to_agent" -> "Cloud → Agent"
                        "client_to_cloud" -> "Client → Cloud"
                        "agent_to_client_ws" -> "Agent → WS Relay"
                        else -> log.direction
                    }
                    CloudoraCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    "$dirLabel · ${log.accountLabel.ifBlank { log.provider }}",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = palette.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${modeShort(log.role)} · ${if (log.sizeBytes > 0L) formatBytes(log.sizeBytes) else "—"} · ${log.detail}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            StatusPill(
                                text = log.status.uppercase(),
                                tone = if (log.status == "ok") StatusTone.Ok else StatusTone.Danger,
                            )
                        }
                    }
                }
            }
        }
    }
}
