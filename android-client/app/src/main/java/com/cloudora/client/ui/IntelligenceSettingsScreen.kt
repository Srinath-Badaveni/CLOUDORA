package com.cloudora.client.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.cloudora.client.intelligence.*
import com.cloudora.client.ui.components.*
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
fun IntelligenceSettingsScreen(
    serverUrl: String,
    cookie: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val palette = CloudoraTheme.palette
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val bottomInset = rememberCloudoraBottomBarInset()

    var settings by remember { mutableStateOf<IntelligencePrefsDto?>(null) }
    var prefsProfile by remember { mutableStateOf<PreferenceProfileDto?>(null) }
    var loading by remember { mutableStateOf(true) }
    var showWipeConfirm by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf<String?>(null) }

    fun load() {
        scope.launch {
            loading = true
            withContext(Dispatchers.IO) { IntelligenceApi.getSettings(serverUrl, cookie) }.onSuccess { settings = it }
            withContext(Dispatchers.IO) { IntelligenceApi.getPreferences(serverUrl, cookie) }.onSuccess { prefsProfile = it }
            loading = false
        }
    }

    LaunchedEffect(serverUrl, cookie) { if (cookie.isNotBlank()) load() }

    fun patch(key: String, value: Any) {
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                IntelligenceApi.updateSettings(serverUrl, cookie, JSONObject().put(key, value))
            }
            res.onSuccess {
                settings = it
                statusMsg = "Saved"
            }
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
        contentPadding = PaddingValues(top = CloudoraSpacing.sm, bottom = bottomInset),
        verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
    ) {
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Intelligence & Privacy", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = palette.text)
                TextButton(onClick = onBack) { Text("Done") }
            }
            if (statusMsg != null) {
                Text(statusMsg!!, style = MaterialTheme.typography.labelSmall, color = palette.ok)
            }
        }

        if (loading && settings == null) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
            }
            return@LazyColumn
        }

        val s = settings ?: return@LazyColumn

        item { IntelligenceToggleRow("Personal Intelligence", "Master toggle. Core Cloudora storage works regardless.", s.enabled) { patch("enabled", it) } }
        item { IntelligenceToggleRow("Daily Briefing", "Generate one daily morning summary at ${s.briefingTime} (${s.timezone}).", s.dailyBriefingEnabled) { patch("briefingEnabled", it) } }
        item { IntelligenceToggleRow("Important Storage Alerts", "Warn at ${s.storageWarnPct}%, critical at ${s.storageCriticalPct}% or on auth/backup failure.", s.importantAlertsEnabled) { patch("importantAlertsEnabled", it) } }
        item { IntelligenceToggleRow("Quiet Hours (${s.quietStart}–${s.quietEnd})", "Silence non-critical alerts during quiet hours.", s.quietHoursEnabled) { patch("quietHoursEnabled", it) } }
        item { IntelligenceToggleRow("Automatic Memories", "On This Day and monthly/yearly highlights.", s.memoriesEnabled) { patch("memoriesEnabled", it) } }
        item { IntelligenceToggleRow("Automatic Trip Detection", "Cluster travel periods from timestamps without fabricating destinations.", s.tripsEnabled) { patch("tripsEnabled", it) } }
        item { IntelligenceToggleRow("Location-Based Grouping (Opt-In)", "Uses on-device EXIF GPS only; GPS coordinates never sent unencrypted.", s.locationGroupingEnabled) { patch("locationGroupingEnabled", it) } }
        item { IntelligenceToggleRow("Personalization", "Bounded recency-weighted Cloudora ranking adjustments.", s.personalizationEnabled) { patch("personalizationEnabled", it) } }
        item { IntelligenceToggleRow("On-Device NLP Engine (100% Local)", "Typo correction, follow-ups & semantic ranking on-device without external AI.", s.onDeviceNlpEnabled) { patch("onDeviceNlpEnabled", it) } }
        item { IntelligenceToggleRow("Visual Category Analysis", "On-device scene classification without uploading plaintext images.", s.localVisualTaggingEnabled) { patch("localVisualTaggingEnabled", it) } }
        item { IntelligenceToggleRow("Local-Only Search", "Restrict queries exclusively to local device index.", s.localOnlySearch) { patch("localOnlySearch", it) } }
        item { IntelligenceToggleRow("Save Search History", "Store recent natural-language queries locally.", s.searchHistoryEnabled) { patch("searchHistoryEnabled", it) } }

        item {
            val mStatus = LocalModelRuntime.getStatus()
            val idxStatus = LocalIndexManager.getStatus()
            CloudoraCard {
                Text("On-Device Model & Index", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                Text(
                    "Model: ${mStatus.modelId} (${mStatus.backend}) · Index: ${idxStatus.state} (${idxStatus.indexedEntries}/${idxStatus.totalEntries})",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.muted,
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CloudoraButton(
                        text = "Clear Model",
                        variant = ButtonVariant.Secondary,
                        onClick = {
                            LocalModelRuntime.clearModel()
                            statusMsg = "Model cache cleared"
                        },
                    )
                    CloudoraButton(
                        text = "Rebuild Index",
                        variant = ButtonVariant.Secondary,
                        onClick = {
                            LocalIndexManager.rebuild(context, emptyList())
                            statusMsg = "Local index reset"
                        },
                    )
                }
            }
        }

        item {
            CloudoraCard {
                Text("Learned Preferences", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.text)
                Text(
                    "${prefsProfile?.learned?.size ?: 0} signal(s), ${prefsProfile?.explicitInterests?.size ?: 0} interest(s)",
                    style = MaterialTheme.typography.labelSmall,
                    color = palette.muted,
                )
                Spacer(Modifier.height(8.dp))
                CloudoraButton(
                    text = "Reset Personalization",
                    variant = ButtonVariant.Secondary,
                    leadingIcon = Icons.Rounded.Refresh,
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { IntelligenceApi.resetPreferences(serverUrl, cookie) }
                            load()
                            statusMsg = "Personalization reset"
                        }
                    },
                )
            }
        }

        item {
            CloudoraCard {
                Text("Delete All Intelligence Data", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = palette.danger)
                Text("Clears briefings, detected trips, notifications, activity history, and learned weights. Core photos and encrypted files stay safe.", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(8.dp))
                CloudoraButton(
                    text = "Delete All Intelligence Data",
                    variant = ButtonVariant.Danger,
                    leadingIcon = Icons.Rounded.Delete,
                    onClick = { showWipeConfirm = true },
                )
            }
        }
    }

    if (showWipeConfirm) {
        AlertDialog(
            onDismissRequest = { showWipeConfirm = false },
            title = { Text("Delete All Intelligence Data?") },
            text = { Text("This clears all generated intelligence records while leaving your encrypted files, vault, and albums intact.") },
            confirmButton = {
                TextButton(onClick = {
                    showWipeConfirm = false
                    scope.launch {
                        withContext(Dispatchers.IO) { IntelligenceApi.wipeAllData(serverUrl, cookie) }
                        load()
                        statusMsg = "Intelligence data wiped"
                    }
                }) { Text("Delete", color = palette.danger) }
            },
            dismissButton = { TextButton(onClick = { showWipeConfirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun IntelligenceToggleRow(
    title: String,
    hint: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val palette = CloudoraTheme.palette
    CloudoraCard(contentPadding = PaddingValues(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = palette.text)
                Text(hint, style = MaterialTheme.typography.labelSmall, color = palette.muted)
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }
}
