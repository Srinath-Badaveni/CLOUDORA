package com.pocketcloud.agent.ui

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.pocketcloud.agent.BuildConfig
import com.pocketcloud.agent.network.AgentUiState
import com.pocketcloud.agent.service.RemoteFileItem
import com.pocketcloud.agent.storage.VolumeStatus
import com.pocketcloud.agent.transfer.TransferRecordUi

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

@Composable
fun PairingScreen(
    initialServerUrl: String,
    isPaired: Boolean,
    onPair: (serverUrl: String, code: String, deviceName: String, onResult: (Result<Unit>) -> Unit) -> Unit,
    onResetPairing: () -> Unit,
) {
    var serverUrl by remember(initialServerUrl) { mutableStateOf(initialServerUrl.ifBlank { "https://" }) }
    var code by remember { mutableStateOf("") }
    var deviceName by remember { mutableStateOf("Redmi 9 Power") }
    var loading by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Cloudora Agent", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "Connect your Redmi 9 Power to your Render PocketCloud relay using HTTPS/WSS.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        OutlinedTextField(
            value = serverUrl,
            onValueChange = { serverUrl = it },
            label = { Text("Render Server URL") },
            placeholder = { Text("https://your-app.onrender.com") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = code,
            onValueChange = { code = it.uppercase() },
            label = { Text("Pairing Code") },
            placeholder = { Text("PC-XXXX-YYYY") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = deviceName,
            onValueChange = { deviceName = it },
            label = { Text("Device Name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Button(
            onClick = {
                loading = true
                statusMsg = null
                onPair(serverUrl, code, deviceName) { res ->
                    loading = false
                    res.onSuccess {
                        isError = false
                        statusMsg = "Paired successfully! Starting background agent..."
                    }.onFailure { err ->
                        isError = true
                        statusMsg = err.message ?: "Pairing failed"
                    }
                }
            },
            enabled = !loading && serverUrl.startsWith("http") && code.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (loading) "Connecting..." else "Connect & Pair Device")
        }

        if (isPaired) {
            OutlinedButton(onClick = onResetPairing, modifier = Modifier.fillMaxWidth()) {
                Text("Clear Saved Device Credentials")
            }
        }

        statusMsg?.let { msg ->
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.primaryContainer
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(msg, modifier = Modifier.padding(12.dp))
            }
        }
    }
}

@Composable
fun DashboardScreen(state: AgentUiState) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Device Dashboard", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(state.deviceName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Connection: ${state.connectionState}")
                    Text("Service: ${if (state.isServiceRunning) "Running" else "Stopped"}")
                    Text("Server: ${state.serverUrl.ifBlank { "Not configured" }}")
                    Text("Device ID: ${state.deviceId.ifBlank { "Not paired" }}")
                    Text("Last Heartbeat: ${state.lastHeartbeat}")
                    Text("Agent Version: ${BuildConfig.VERSION_NAME}")
                    Text("Battery: ${state.batteryPercent?.let { "$it%" } ?: "—"} | Temp: ${state.batteryTempC?.let { "$it °C" } ?: "—"}")
                    state.lastError?.let {
                        Text("Last Error: $it", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
}

@Composable
fun StorageScreen(
    volumes: List<VolumeStatus>,
    backupSourceName: String?,
    backupTargetVolume: String,
    backupEnabled: Boolean,
    backupSummary: String,
    onPickFolder: (volumeKey: String) -> Unit,
    onPickBackupSource: () -> Unit,
    onToggleBackup: (enabled: Boolean, targetVolume: String) -> Unit,
    onRunBackupNow: () -> Unit,
    onRefresh: () -> Unit,
) {
    val internalVol = volumes.firstOrNull { it.volumeKey == "internal" }
    val microSdVol = volumes.firstOrNull { it.volumeKey == "microsd" }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text("Storage & Auto-Backup", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                OutlinedButton(onClick = onRefresh) { Text("Verify") }
            }
        }
        item {
            VolumeCard(
                title = "Internal Storage",
                volume = internalVol,
                onSelectFolder = { onPickFolder("internal") },
            )
        }
        item {
            VolumeCard(
                title = "Portable microSD",
                volume = microSdVol,
                onSelectFolder = { onPickFolder("microsd") },
            )
        }
        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Auto-Backup Phone Folder", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "Automatically copy new photos/files from a device folder (e.g. DCIM/Camera) into Cloudora's AutoBackup folder.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text("Source: ${backupSourceName ?: "Not selected"}")
                    Text("Last status: $backupSummary", style = MaterialTheme.typography.bodySmall)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = onPickBackupSource) {
                            Text("Select Source Folder")
                        }
                        OutlinedButton(onClick = {
                            val next = if (backupTargetVolume == "microsd") "internal" else "microsd"
                            onToggleBackup(backupEnabled, next)
                        }) {
                            Text("Target: ${if (backupTargetVolume == "microsd") "SD Card" else "Internal"}")
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Switch(
                                checked = backupEnabled,
                                onCheckedChange = { onToggleBackup(it, backupTargetVolume) },
                            )
                            Text("Auto-backup (15m)", modifier = Modifier.padding(top = 12.dp))
                        }
                        Button(onClick = onRunBackupNow, enabled = backupSourceName != null) {
                            Text("Backup Now")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VolumeCard(
    title: String,
    volume: VolumeStatus?,
    onSelectFolder: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (volume == null) {
                Text("Not probed yet. Tap Verify or select a folder.")
            } else {
                Text("Status: ${volume.status} | Readable: ${volume.readable} | Writable: ${volume.writable}")
                Text("Folder: ${volume.mountPath ?: "Not selected"}")
                Text("Total: ${formatBytes(volume.totalBytes)} | Used: ${formatBytes(volume.usedBytes)} | Free: ${formatBytes(volume.availableBytes)}")
                volume.message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Button(onClick = onSelectFolder, modifier = Modifier.padding(top = 4.dp)) {
                Text("Select $title Folder (SAF)")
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
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Agent Service", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Service State: ${if (state.isServiceRunning) "Running (Foreground)" else "Stopped"}")
                Text("WebSocket: ${state.connectionState}")
                Text("Reconnect Attempt: ${state.reconnectAttempt}")
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(onClick = onStartService, enabled = state.isPaired && !state.isServiceRunning, modifier = Modifier.weight(1f)) {
                Text("Start Service")
            }
            OutlinedButton(onClick = onStopService, enabled = state.isServiceRunning, modifier = Modifier.weight(1f)) {
                Text("Stop Service")
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("MIUI & Android Background Reliability", fontWeight = FontWeight.SemiBold)
                Text(
                    "Android/MIUI may kill background WebSockets when the screen is off. " +
                        "Set Battery Saver to 'No restrictions' and enable 'Autostart' for PocketCloud Agent.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(onClick = onOpenBatterySettings) {
                    Text("Disable Battery Optimization")
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("App Updates", fontWeight = FontWeight.SemiBold)
                if (installedVersionText.isNotBlank()) {
                    Text(
                        "Installed version: $installedVersionText",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                updateState.statusMessage?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onCheckForUpdates, enabled = !updateState.isChecking) {
                        Text(if (updateState.isChecking) "Checking..." else "Check for Updates")
                    }
                    if (updateState.availableRelease != null && !updateState.showDialog) {
                        OutlinedButton(onClick = onOpenUpdateDialog) {
                            Text("View Update")
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TransfersScreen(
    records: List<TransferRecordUi>,
    onCancel: (String) -> Unit,
) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text("Transfer Activity", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
        if (records.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "No file transfers yet.",
                        modifier = Modifier.padding(16.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(records, key = { it.transferId }) { rec ->
                val pct = if (rec.totalSize > 0) ((rec.bytesTransferred * 100) / rec.totalSize).toInt().coerceIn(0, 100) else 0
                val isFailed = rec.status == "failed" || rec.status == "cancelled"
                val isDone = rec.status == "completed"
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                rec.fileName,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            AssistChip(
                                onClick = {},
                                label = { Text(rec.status.uppercase()) },
                                colors = AssistChipDefaults.assistChipColors(
                                    labelColor = when {
                                        isDone -> MaterialTheme.colorScheme.primary
                                        isFailed -> MaterialTheme.colorScheme.error
                                        else -> MaterialTheme.colorScheme.tertiary
                                    }
                                ),
                            )
                        }
                        Text(
                            "${rec.direction.uppercase()} • ${if (rec.volumeKey == "microsd") "SD Card" else "Internal"} • ${formatBytes(rec.bytesTransferred)} / ${formatBytes(rec.totalSize)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (rec.totalSize > 0 && rec.status == "transferring") {
                            LinearProgressIndicator(
                                progress = { (pct / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        rec.sha256?.let {
                            Text("SHA-256: ${it.take(16)}…", style = MaterialTheme.typography.bodySmall)
                        }
                        rec.error?.let {
                            Text("Error: $it", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        if (rec.status == "transferring") {
                            OutlinedButton(onClick = { onCancel(rec.transferId) }) {
                                Text("Cancel")
                            }
                        }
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

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("Sync This Phone -> Redmi", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text(
                "Use this tab on your Samsung phone to automatically upload new photos & files not yet on your Redmi.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (isLoggedIn) "1. Cloudora Account (Signed In)" else "1. Sign In to Cloudora", fontWeight = FontWeight.SemiBold)
                    OutlinedTextField(value = serverUrl, onValueChange = { serverUrl = it }, label = { Text("Render URL") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = email, onValueChange = { email = it }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = totp, onValueChange = { totp = it }, label = { Text("2FA Code (if enabled)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    Button(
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
                    ) {
                        Text(if (loading) "Signing in..." else "Sign In & Load Redmi Devices")
                    }
                    statusMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            }
        }

        item {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("2. Folders & Destination on Redmi", fontWeight = FontWeight.SemiBold)
                    if (devices.isNotEmpty()) {
                        devices.forEach { (id, label) ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                RadioButton(selected = selectedDevice == id, onClick = {
                                    selectedDevice = id
                                    onSaveConfig(id, volume, dirName, enabled)
                                })
                                Text(label, modifier = Modifier.padding(top = 12.dp))
                            }
                        }
                    } else if (selectedDevice.isNotBlank()) {
                        Text("Target Device ID: $selectedDevice", style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(
                        value = dirName,
                        onValueChange = {
                            dirName = it
                            onSaveConfig(selectedDevice, volume, it, enabled)
                        },
                        label = { Text("Folder on Redmi") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val next = if (volume == "microsd") "internal" else "microsd"
                            volume = next
                            onSaveConfig(selectedDevice, next, dirName, enabled)
                        }) {
                            Text("Volume: ${if (volume == "microsd") "SD Card" else "Internal"}")
                        }
                        OutlinedButton(onClick = onPickSourceFolder) {
                            Text("+ Add Folder")
                        }
                        if (sourceFolderNames.isNotEmpty()) {
                            OutlinedButton(onClick = onClearSources) { Text("Clear") }
                        }
                    }
                    Text(
                        "Watching folders: ${if (sourceFolderNames.isEmpty()) "None" else sourceFolderNames.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text("Last sync: $syncSummary", style = MaterialTheme.typography.bodySmall)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Switch(checked = enabled, onCheckedChange = {
                                enabled = it
                                onSaveConfig(selectedDevice, volume, dirName, it)
                            })
                            Text("Auto-sync (15m)", modifier = Modifier.padding(top = 12.dp))
                        }
                        Button(
                            onClick = onSyncNow,
                            enabled = isLoggedIn && selectedDevice.isNotBlank() && sourceFolderNames.isNotEmpty(),
                        ) {
                            Text("Sync Now")
                        }
                    }
                }
            }
        }

        if (isLoggedIn && selectedDevice.isNotBlank()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("3. Browse Redmi Files", fontWeight = FontWeight.SemiBold)
                            Button(
                                enabled = !loadingBrowse,
                                onClick = {
                                    loadingBrowse = true
                                    browseError = null
                                    onBrowseFiles(selectedDevice, volume, browsePath) { res ->
                                        loadingBrowse = false
                                        res.onSuccess { remoteItems = it }
                                            .onFailure { browseError = it.message }
                                    }
                                },
                            ) {
                                Text(if (loadingBrowse) "Loading..." else "Load Files")
                            }
                        }
                        if (browsePath.isNotEmpty()) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    val parent = browsePath.substringBeforeLast('/', "")
                                    browsePath = parent
                                    loadingBrowse = true
                                    onBrowseFiles(selectedDevice, volume, parent) { res ->
                                        loadingBrowse = false
                                        res.onSuccess { remoteItems = it }
                                            .onFailure { browseError = it.message }
                                    }
                                }) {
                                    Text("Up")
                                }
                                Text("/$browsePath", modifier = Modifier.padding(top = 12.dp), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        browseError?.let {
                            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        remoteItems.forEach { item ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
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
                                    Text(if (item.isDir) "📁 ${item.name}" else "📄 ${item.name} (${formatBytes(item.size)})")
                                }
                                if (!item.isDir) {
                                    OutlinedButton(onClick = { onDownloadFile(selectedDevice, volume, item) }) {
                                        Text("Save")
                                    }
                                }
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
    val context = LocalContext.current
    if (serverUrl.isBlank() || !serverUrl.startsWith("http")) {
        Column(modifier = Modifier.fillMaxSize().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Cloudora Web", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("Configure your Render URL in the Pair or Sync tab first to open the full Cloudora interface here.")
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
