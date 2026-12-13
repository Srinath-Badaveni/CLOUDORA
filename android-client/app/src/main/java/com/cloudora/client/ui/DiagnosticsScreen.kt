package com.cloudora.client.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cloudora.client.DiscoveredLanDevice
import com.cloudora.client.LanDirectClient
import com.cloudora.client.TransferDiagnosticsLog
import com.cloudora.client.ui.components.*
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DiagnosticsScreen(
    nsdDevices: List<DiscoveredLanDevice>,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val palette = CloudoraTheme.palette
    val events by TransferDiagnosticsLog.events.collectAsState()
    val scope = rememberCoroutineScope()
    var statusMsg by remember { mutableStateOf("") }
    var manualIp by remember { mutableStateOf("") }

    val speedEvents = remember(events) { events.filter { it.ok && it.speedMBps > 0.0 } }
    val lastSpeed = speedEvents.firstOrNull()?.speedMBps ?: 0.0
    val errorCount = remember(events) { events.count { !it.ok } }
    val avgMs = remember(events) {
        val timed = events.filter { it.durationMs > 0L }.take(20)
        if (timed.isEmpty()) 0L else timed.sumOf { it.durationMs } / timed.size
    }
    val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    val bottomInset = rememberCloudoraBottomBarInset()

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = CloudoraSpacing.sm, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
            ) {
                CloudoraCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(CloudoraSpacing.sm)) {
                    Text("Last Speed", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Text(
                        if (lastSpeed > 0.0) String.format(Locale.US, "%.2f MB/s", lastSpeed) else "--",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.accent2,
                    )
                }
                CloudoraCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(CloudoraSpacing.sm)) {
                    Text("Avg Latency", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Text(
                        if (avgMs > 0L) "${avgMs} ms" else "--",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = palette.text,
                    )
                }
                CloudoraCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(CloudoraSpacing.sm)) {
                    Text("Errors", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Text(
                        "$errorCount",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (errorCount > 0) palette.danger else palette.ok,
                    )
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
            ) {
                CloudoraButton(
                    text = "Copy Logs",
                    leadingIcon = Icons.Rounded.ContentCopy,
                    variant = ButtonVariant.Primary,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(
                            ClipData.newPlainText("Cloudora Diagnostics", TransferDiagnosticsLog.formatReport(nsdDevices))
                        )
                        statusMsg = "Copied diagnostics report to clipboard"
                    },
                )
                CloudoraButton(
                    text = "Clear",
                    leadingIcon = Icons.Rounded.DeleteSweep,
                    variant = ButtonVariant.Secondary,
                    onClick = {
                        TransferDiagnosticsLog.clear()
                        statusMsg = "Cleared logs"
                    },
                )
            }
        }

        if (statusMsg.isNotBlank()) {
            item {
                Text(statusMsg, style = MaterialTheme.typography.labelSmall, color = palette.accent2)
            }
        }

        item {
            CloudoraCard(contentPadding = PaddingValues(CloudoraSpacing.md)) {
                Text("NSD Discovered Peers (${nsdDevices.size})", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                Spacer(Modifier.height(6.dp))
                if (nsdDevices.isEmpty()) {
                    Text("No _cloudora._tcp peers discovered yet on this Wi-Fi.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                } else {
                    nsdDevices.forEach { peer ->
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(peer.serviceName, style = MaterialTheme.typography.labelMedium, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${peer.baseUrl} · v${peer.protocolVersion}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            }
                            CloudoraButton(
                                text = "Ping",
                                variant = ButtonVariant.Secondary,
                                height = 34.dp,
                                onClick = {
                                    scope.launch {
                                        val t0 = System.currentTimeMillis()
                                        val res = withContext(Dispatchers.IO) { LanDirectClient.ping(peer.baseUrl) }
                                        val dt = System.currentTimeMillis() - t0
                                        statusMsg = if (res.isSuccess) "Ping ${peer.host}:${peer.port} OK in ${dt}ms" else "Ping failed: ${res.exceptionOrNull()?.message}"
                                    }
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    OutlinedTextField(
                        value = manualIp,
                        onValueChange = { manualIp = it },
                        label = { Text("Test IP:Port (e.g. 192.168.1.21:8765)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    CloudoraButton(
                        text = "Ping",
                        height = 44.dp,
                        onClick = {
                            val target = manualIp.trim().let { if (it.startsWith("http")) it else "http://$it" }
                            scope.launch {
                                val t0 = System.currentTimeMillis()
                                val res = withContext(Dispatchers.IO) { LanDirectClient.ping(target) }
                                val dt = System.currentTimeMillis() - t0
                                statusMsg = if (res.isSuccess) "Ping OK in ${dt}ms" else "Ping failed: ${res.exceptionOrNull()?.message}"
                            }
                        },
                    )
                }
            }
        }

        items(events, key = { it.id }) { ev ->
            CloudoraCard(contentPadding = PaddingValues(CloudoraSpacing.sm)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    StatusPill(
                        text = if (ev.ok) ev.mode else "${ev.mode} ERR",
                        tone = if (ev.ok) StatusTone.Ok else StatusTone.Danger,
                    )
                    Text(
                        "${timeFmt.format(Date(ev.timestampMs))} · ${ev.durationMs}ms" +
                            if (ev.speedMBps > 0.0) String.format(Locale.US, " · %.2f MB/s", ev.speedMBps) else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.muted,
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(ev.target, style = MaterialTheme.typography.bodySmall, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (ev.detail.isNotBlank()) {
                    Text(
                        ev.detail,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (ev.ok) palette.muted else palette.danger,
                    )
                }
            }
        }
    }
}
