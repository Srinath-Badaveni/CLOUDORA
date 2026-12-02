package com.pocketcloud.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.pocketcloud.agent.BuildConfig
import com.pocketcloud.agent.network.AgentUiState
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
    onPickFolder: (volumeKey: String) -> Unit,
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
                Text("Storage Volumes", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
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
