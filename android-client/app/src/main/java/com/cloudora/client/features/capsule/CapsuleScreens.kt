package com.cloudora.client.features.capsule

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudora.client.ClientPrefs
import com.cloudora.client.intelligence.sync.IntelligenceSyncEngine
import com.cloudora.client.ui.components.GlassCard
import com.cloudora.client.ui.components.StatusPill
import com.cloudora.client.ui.components.StatusTone
import com.cloudora.client.ui.theme.LocalCloudoraPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class CapsuleViewTab(val label: String) {
    HOME("Home"),
    AUTOMATIC("Automatic"),
    DAILY("Daily"),
    MONTHLY("Monthly"),
    YEARLY("Yearly"),
    EVENTS("Events"),
    TRAVEL("Travel"),
    FUTURE("Future"),
    UPCOMING("Upcoming"),
    TIMELINE("Timeline"),
    ARCHIVE("Archive"),
    PRIVACY("Privacy"),
    SYNC("Sync"),
    SETTINGS("Settings"),
}

@Composable
fun TimeCapsuleScreen(
    prefs: ClientPrefs,
    serverUrl: String,
    cookie: String,
    onBack: () -> Unit = {},
) {
    val context = LocalContext.current
    val palette = LocalCloudoraPalette.current
    val scope = rememberCoroutineScope()

    var activeTab by remember { mutableStateOf(CapsuleViewTab.HOME) }
    var capsules by remember { mutableStateOf<List<CapsuleUiModel>>(emptyList()) }
    var capsulePrefs by remember { mutableStateOf(CapsulePreferencesUi()) }
    var selectedCapsule by remember { mutableStateOf<CapsuleUiModel?>(null) }
    var openedText by remember { mutableStateOf<Pair<String, String>?>(null) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf("") }
    var renameInput by remember { mutableStateOf("") }

    fun refreshAll() {
        scope.launch {
            loading = true
            errorMsg = ""
            val capRes = withContext(Dispatchers.IO) { CapsuleRepository.listCapsules(context, serverUrl, cookie) }
            val prefRes = withContext(Dispatchers.IO) { CapsuleRepository.getSettings(serverUrl, cookie) }
            loading = false
            capRes.onSuccess { capsules = it }.onFailure { errorMsg = it.message ?: "Failed to load capsules" }
            prefRes.onSuccess { capsulePrefs = it }
        }
    }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isNotBlank() && serverUrl.isNotBlank()) refreshAll()
        else loading = false
    }

    val totalMemories = capsules.sumOf { it.mediaCount }
    val autoCount = capsules.count { it.isAutomatic }
    val upcomingCount = capsules.count { it.state == "SEALED" || it.state == "ELIGIBLE" }

    val filteredCapsules = remember(capsules, activeTab) {
        when (activeTab) {
            CapsuleViewTab.HOME -> capsules.take(15)
            CapsuleViewTab.AUTOMATIC -> capsules.filter { it.isAutomatic }
            CapsuleViewTab.DAILY -> capsules.filter { it.capsuleType == "DAILY" }
            CapsuleViewTab.MONTHLY -> capsules.filter { it.capsuleType == "MONTHLY" }
            CapsuleViewTab.YEARLY -> capsules.filter { it.capsuleType == "YEARLY" }
            CapsuleViewTab.EVENTS -> capsules.filter { it.capsuleType == "EVENT" }
            CapsuleViewTab.TRAVEL -> capsules.filter { it.capsuleType == "TRAVEL" }
            CapsuleViewTab.FUTURE -> capsules.filter { it.capsuleType in setOf("FUTURE", "FUTURE_SELF", "YEARLY") }
            CapsuleViewTab.UPCOMING -> capsules.filter { it.state == "SEALED" || it.state == "ELIGIBLE" }
            CapsuleViewTab.ARCHIVE -> capsules
            else -> capsules
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text("Time Capsule", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = palette.text)
                Text("Your life happens. Cloudora remembers.", style = MaterialTheme.typography.labelSmall, color = palette.muted)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        statusMsg = "Discovering & syncing memories..."
                        scope.launch {
                            val dRes = withContext(Dispatchers.IO) {
                                CapsuleRepository.triggerDiscoverySync(serverUrl, cookie)
                            }
                            withContext(Dispatchers.IO) {
                                IntelligenceSyncEngine.syncWithServer(context, serverUrl, cookie)
                            }
                            busy = false
                            dRes.onSuccess { count ->
                                statusMsg = if (count > 0) "Preserved $count new capsule(s)" else "All memories up to date"
                                refreshAll()
                            }.onFailure { errorMsg = it.message ?: "Discovery failed" }
                        }
                    },
                ) {
                    Text(if (busy) "Scanning..." else "Sync Now")
                }
                TextButton(onClick = onBack) { Text("Back") }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CapsuleViewTab.entries.forEach { tab ->
                FilterChip(
                    selected = activeTab == tab,
                    onClick = {
                        activeTab = tab
                        selectedCapsule = null
                    },
                    label = { Text(tab.label, style = MaterialTheme.typography.labelSmall) },
                )
            }
        }

        if (statusMsg.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = palette.accent)
        }
        if (errorMsg.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
        }

        Spacer(Modifier.height(8.dp))

        if (!capsulePrefs.setupCompleted && activeTab == CapsuleViewTab.HOME) {
            GlassCard(contentPadding = PaddingValues(14.dp)) {
                Text("One-Time Automatic Time Capsule Setup", style = MaterialTheme.typography.titleSmall, color = palette.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Enable background discovery so Cloudora automatically groups meaningful moments, monthly/yearly recaps, and future memories using E2EE.",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.muted,
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch {
                            val updated = capsulePrefs.copy(setupCompleted = true, autoDiscoveryEnabled = true)
                            withContext(Dispatchers.IO) {
                                CapsuleRepository.updateSettings(serverUrl, cookie, updated)
                                CapsuleRepository.triggerDiscoverySync(serverUrl, cookie)
                            }
                            busy = false
                            capsulePrefs = updated
                            refreshAll()
                        }
                    },
                ) {
                    Text("Enable Automatic Preservation")
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        selectedCapsule?.let { detail ->
            GlassCard(contentPadding = PaddingValues(14.dp)) {
                Text("Capsule Detail: ${detail.title}", style = MaterialTheme.typography.titleSmall, color = palette.text)
                Spacer(Modifier.height(4.dp))
                Text(
                    "${detail.capsuleType} · ${detail.state} · ${detail.mediaCount} memories · Score ${"%.2f".format(detail.relevanceScore)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.muted,
                )
                if (detail.summary.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(detail.summary, style = MaterialTheme.typography.bodySmall, color = palette.text)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text("Correct Capsule Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = !busy && renameInput.isNotBlank(),
                        onClick = {
                            busy = true
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    CapsuleRepository.correctCapsuleTitle(serverUrl, cookie, detail.id, renameInput.trim())
                                }
                                busy = false
                                res.onSuccess {
                                    statusMsg = "Capsule title updated"
                                    selectedCapsule = null
                                    refreshAll()
                                }.onFailure { errorMsg = it.message ?: "Correction failed" }
                            }
                        },
                    ) { Text("Save Correction") }
                    if (detail.state == "ELIGIBLE" || detail.state == "OPENED") {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        CapsuleRepository.openAndDecryptCapsule(prefs, serverUrl, cookie, detail)
                                    }
                                    res.onSuccess { msg -> openedText = detail.title to msg }
                                        .onFailure { errorMsg = it.message ?: "Decrypt failed" }
                                }
                            },
                        ) { Text("Open & Decrypt") }
                    }
                    TextButton(onClick = { selectedCapsule = null }) { Text("Close") }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        openedText?.let { (t, msg) ->
            GlassCard(contentPadding = PaddingValues(14.dp)) {
                Text("Decrypted Memory: $t", style = MaterialTheme.typography.titleSmall, color = palette.text)
                Spacer(Modifier.height(4.dp))
                Text(msg, style = MaterialTheme.typography.bodyMedium, color = palette.text)
                TextButton(onClick = { openedText = null }) { Text("Dismiss") }
            }
            Spacer(Modifier.height(8.dp))
        }

        when (activeTab) {
            CapsuleViewTab.PRIVACY -> {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("Privacy & Zero-Knowledge Security", style = MaterialTheme.typography.titleSmall, color = palette.text)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "• XChaCha20-Poly1305 E2EE with 256-bit Capsule Keys wrapped under your VRK.\n" +
                            "• Backend never stores plaintext media or raw decryption keys.\n" +
                            "• Server-side date release gates control envelope delivery; local processing runs on-device without external AI unless explicitly enabled.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                }
            }
            CapsuleViewTab.SYNC -> {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("Processing & Sync Status", style = MaterialTheme.typography.titleSmall, color = palette.text)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Total Preserved Memories: $totalMemories\nAutomatic Capsules: $autoCount\nUpcoming Unlocks: $upcomingCount",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.text,
                    )
                }
            }
            CapsuleViewTab.SETTINGS -> {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("Automation Preferences", style = MaterialTheme.typography.titleSmall, color = palette.text)
                    Spacer(Modifier.height(6.dp))
                    listOf(
                        Triple("Automatic Discovery", capsulePrefs.autoDiscoveryEnabled) { v: Boolean -> capsulePrefs = capsulePrefs.copy(autoDiscoveryEnabled = v) },
                        Triple("Daily Highlights", capsulePrefs.dailyEnabled) { v: Boolean -> capsulePrefs = capsulePrefs.copy(dailyEnabled = v) },
                        Triple("Monthly Recaps", capsulePrefs.monthlyEnabled) { v: Boolean -> capsulePrefs = capsulePrefs.copy(monthlyEnabled = v) },
                        Triple("Yearly Archives", capsulePrefs.yearlyEnabled) { v: Boolean -> capsulePrefs = capsulePrefs.copy(yearlyEnabled = v) },
                        Triple("Travel Capsules", capsulePrefs.travelEnabled) { v: Boolean -> capsulePrefs = capsulePrefs.copy(travelEnabled = v) },
                        Triple("People Grouping (Opt-In)", capsulePrefs.peopleOptInEnabled) { v: Boolean -> capsulePrefs = capsulePrefs.copy(peopleOptInEnabled = v) },
                        Triple("Wi-Fi Only Sync", capsulePrefs.wifiOnly) { v: Boolean -> capsulePrefs = capsulePrefs.copy(wifiOnly = v) },
                        Triple("Cloud AI Consent (Optional)", capsulePrefs.cloudAiConsent) { v: Boolean -> capsulePrefs = capsulePrefs.copy(cloudAiConsent = v) },
                        Triple("Capsule Notifications", capsulePrefs.notificationsEnabled) { v: Boolean -> capsulePrefs = capsulePrefs.copy(notificationsEnabled = v) },
                    ).forEach { (label, checked, onToggle) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(label, style = MaterialTheme.typography.bodySmall, color = palette.text)
                            Switch(checked = checked, onCheckedChange = onToggle)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    CapsuleRepository.updateSettings(serverUrl, cookie, capsulePrefs.copy(setupCompleted = true))
                                }
                                busy = false
                                res.onSuccess { statusMsg = "Preferences saved" }
                                    .onFailure { errorMsg = it.message ?: "Failed to save" }
                            }
                        },
                    ) { Text("Save Preferences") }
                }
            }
            else -> {
                if (activeTab == CapsuleViewTab.HOME) {
                    GlassCard(contentPadding = PaddingValues(12.dp)) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column {
                                Text("$totalMemories", style = MaterialTheme.typography.titleMedium, color = palette.text)
                                Text("Memories", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            }
                            Column {
                                Text("${capsules.size}", style = MaterialTheme.typography.titleMedium, color = palette.text)
                                Text("Capsules", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            }
                            Column {
                                Text("$upcomingCount", style = MaterialTheme.typography.titleMedium, color = palette.text)
                                Text("Upcoming", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            }
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                }
                if (loading) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(filteredCapsules, key = { it.id }) { cap ->
                            GlassCard(contentPadding = PaddingValues(12.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(cap.title, style = MaterialTheme.typography.titleSmall, color = palette.text)
                                        Text(
                                            "${cap.capsuleType} · ${cap.mediaCount} items · ${cap.unlockSummary}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = palette.muted,
                                        )
                                    }
                                    StatusPill(
                                        text = cap.state,
                                        tone = when (cap.state) {
                                            "OPENED", "ELIGIBLE" -> StatusTone.Ok
                                            "SEALED", "GENERATED" -> StatusTone.Warn
                                            else -> StatusTone.Muted
                                        },
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                TextButton(
                                    onClick = {
                                        selectedCapsule = cap
                                        renameInput = cap.title
                                    },
                                ) { Text("Inspect / Correct") }
                            }
                        }
                    }
                }
            }
        }
    }
}
