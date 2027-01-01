package com.cloudora.client.features.agent

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.cloudora.client.ClientPrefs
import com.cloudora.client.ui.components.GlassCard
import com.cloudora.client.ui.components.StatusPill
import com.cloudora.client.ui.components.StatusTone
import com.cloudora.client.ui.theme.LocalCloudoraPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class AgentTab(val label: String) {
    CHAT("Assistant"),
    HISTORY("History"),
    KNOWLEDGE("Knowledge"),
    ACTIONS("Actions"),
    AUTOMATIONS("Automations"),
    SETTINGS("Permissions & Audit"),
}

@Composable
fun PersonalAgentScreen(
    prefs: ClientPrefs,
    serverUrl: String,
    cookie: String,
    onBack: () -> Unit = {},
) {
    val context = LocalContext.current
    val palette = LocalCloudoraPalette.current
    val scope = rememberCoroutineScope()

    var activeTab by remember { mutableStateOf(AgentTab.CHAT) }
    var sessions by remember { mutableStateOf<List<AgentSessionUi>>(emptyList()) }
    var activeSessionId by remember { mutableStateOf("") }
    var messages by remember { mutableStateOf<List<AgentMessageUi>>(emptyList()) }
    var actions by remember { mutableStateOf<List<AgentActionUi>>(emptyList()) }
    var memories by remember { mutableStateOf<List<AgentMemoryUi>>(emptyList()) }
    var knowledgeHits by remember { mutableStateOf<List<AgentRefUi>>(emptyList()) }
    var automations by remember { mutableStateOf<List<AgentAutomationUi>>(emptyList()) }
    var permissions by remember { mutableStateOf<List<AgentPermissionUi>>(emptyList()) }
    var auditLogs by remember { mutableStateOf<List<AgentAuditUi>>(emptyList()) }

    var inputText by remember { mutableStateOf("") }
    var searchQuery by remember { mutableStateOf("") }
    var automationInput by remember { mutableStateOf("") }
    var cloudAiConsent by remember { mutableStateOf(false) }
    var autoSpeakReplies by remember { mutableStateOf(false) }
    var isListening by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf("") }

    fun sendQuery(text: String, isVoice: Boolean) {
        val clean = text.trim()
        if (clean.isEmpty() || busy) return
        scope.launch {
            busy = true
            errorMsg = ""
            var sid = activeSessionId
            if (sid.isBlank()) {
                val created = withContext(Dispatchers.IO) {
                    AgentRepository.createSession(context, serverUrl, cookie, clean.take(48))
                }
                created.onSuccess {
                    sid = it.id
                    activeSessionId = it.id
                    sessions = listOf(it) + sessions
                }.onFailure {
                    errorMsg = it.message ?: "Failed to start session"
                }
            }
            if (sid.isNotBlank()) {
                val userMsg = AgentMessageUi(
                    id = "u_${System.currentTimeMillis()}",
                    role = "user",
                    text = clean,
                    isVoice = isVoice,
                )
                messages = messages + userMsg
                if (!isVoice) inputText = ""
                val res = withContext(Dispatchers.IO) {
                    AgentRepository.sendMessage(serverUrl, cookie, sid, clean, isVoice, cloudAiConsent)
                }
                res.onSuccess { reply ->
                    messages = messages + reply
                    if (isVoice || autoSpeakReplies) {
                        // Spoken via voiceManager below
                    }
                }.onFailure {
                    errorMsg = it.message ?: "Agent request failed"
                }
            }
            busy = false
        }
    }

    val voiceManager = remember {
        VoiceAssistantManager(
            context = context,
            onTranscript = { spoken -> sendQuery(spoken, isVoice = true) },
            onListeningChanged = { isListening = it },
            onError = { errorMsg = it },
        )
    }

    DisposableEffect(Unit) {
        onDispose { voiceManager.release() }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) voiceManager.startListening()
        else errorMsg = "Microphone permission is required for voice assistant."
    }

    fun startVoiceInput() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) voiceManager.startListening()
        else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    LaunchedEffect(serverUrl, cookie) {
        if (cookie.isBlank() || !serverUrl.startsWith("http")) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            AgentRepository.listSessions(context, serverUrl, cookie).onSuccess {
                sessions = it
                if (activeSessionId.isBlank() && it.isNotEmpty()) {
                    activeSessionId = it.first().id
                    AgentRepository.loadSessionMessages(serverUrl, cookie, activeSessionId).onSuccess { msgs ->
                        messages = msgs
                    }
                }
            }
        }
    }

    LaunchedEffect(activeTab, serverUrl, cookie) {
        if (cookie.isBlank() || !serverUrl.startsWith("http")) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            when (activeTab) {
                AgentTab.KNOWLEDGE -> AgentRepository.listMemories(context, serverUrl, cookie).onSuccess { memories = it }
                AgentTab.ACTIONS -> AgentRepository.listActions(serverUrl, cookie).onSuccess { actions = it }
                AgentTab.AUTOMATIONS -> AgentRepository.listAutomations(serverUrl, cookie).onSuccess { automations = it }
                AgentTab.SETTINGS -> {
                    AgentRepository.listPermissions(serverUrl, cookie).onSuccess { permissions = it }
                    AgentRepository.listAuditLogs(serverUrl, cookie).onSuccess { auditLogs = it }
                }
                else -> Unit
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column {
                Text("Cloudora Personal Agent", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(
                    if (cloudAiConsent) "Hybrid Mode (Local-First + Cloud Opt-In)" else "Local-First Mode (Private)",
                    style = MaterialTheme.typography.bodySmall,
                    color = palette.textMuted,
                )
            }
            StatusPill(
                text = if (isListening) "Listening..." else if (busy) "Thinking..." else "Ready",
                tone = if (isListening) StatusTone.INFO else if (busy) StatusTone.WARNING else StatusTone.SUCCESS,
            )
        }

        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AgentTab.entries.forEach { tab ->
                FilterChip(
                    selected = activeTab == tab,
                    onClick = { activeTab = tab },
                    label = { Text(tab.label) },
                )
            }
        }

        if (errorMsg.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            GlassCard(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(errorMsg, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                    TextButton(onClick = { errorMsg = "" }) { Text("Dismiss") }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        when (activeTab) {
            AgentTab.CHAT -> {
                LazyColumn(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (messages.isEmpty()) {
                        item {
                            GlassCard(modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text("Ask anything about your digital life", fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "Try: \"Find all my photos from Tirupati\", \"Find duplicate videos\", \"Check my phone backup\", or \"Create a future memory capsule\".",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.textMuted,
                                    )
                                }
                            }
                        }
                    }
                    items(messages, key = { it.id }) { msg ->
                        GlassCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        if (msg.role == "user") (if (msg.isVoice) "You (Voice)" else "You") else "Cloudora Agent",
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (msg.role == "user") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.secondary,
                                    )
                                    if (msg.role != "user") {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            IconButton(onClick = { voiceManager.speak(msg.text) }, modifier = Modifier.size(28.dp)) {
                                                Icon(Icons.Rounded.VolumeUp, contentDescription = "Speak")
                                            }
                                            IconButton(onClick = { voiceManager.stopSpeaking() }, modifier = Modifier.size(28.dp)) {
                                                Icon(Icons.Rounded.Stop, contentDescription = "Stop")
                                            }
                                        }
                                    }
                                }
                                Text(msg.text)
                                if (msg.refs.isNotEmpty()) {
                                    msg.refs.take(5).forEach { r ->
                                        Surface(
                                            tonalElevation = 2.dp,
                                            shape = MaterialTheme.shapes.small,
                                            modifier = Modifier.fillMaxWidth(),
                                        ) {
                                            Column(Modifier.padding(8.dp)) {
                                                Text("[${r.sourceType}] ${r.title}", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                                                if (r.subtitle.isNotBlank()) {
                                                    Text(r.subtitle, style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                                                }
                                            }
                                        }
                                    }
                                }
                                msg.actions.filter { it.status == "WAITING_FOR_APPROVAL" }.forEach { act ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    AgentRepository.approveOrRejectAction(serverUrl, cookie, act.id, true)
                                                }.onSuccess { updated ->
                                                    messages = messages + AgentMessageUi(
                                                        id = "act_${System.currentTimeMillis()}",
                                                        role = "assistant",
                                                        text = "Action ${updated.toolName} -> ${updated.status}",
                                                    )
                                                }
                                            }
                                        }) { Text("Approve ${act.toolName}") }
                                        OutlinedButton(onClick = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    AgentRepository.approveOrRejectAction(serverUrl, cookie, act.id, false)
                                                }
                                            }
                                        }) { Text("Reject") }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        placeholder = { Text("Ask Cloudora anything...") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    FilledTonalIconButton(onClick = {
                        if (isListening) voiceManager.stopListening() else startVoiceInput()
                    }) {
                        Icon(
                            if (isListening) Icons.Rounded.Stop else Icons.Rounded.Mic,
                            contentDescription = "Voice",
                        )
                    }
                    Button(
                        onClick = { sendQuery(inputText, isVoice = false) },
                        enabled = inputText.isNotBlank() && !busy,
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send")
                    }
                }
            }

            AgentTab.HISTORY -> {
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                AgentRepository.createSession(context, serverUrl, cookie, "New Session")
                            }.onSuccess { s ->
                                activeSessionId = s.id
                                sessions = listOf(s) + sessions
                                messages = emptyList()
                                activeTab = AgentTab.CHAT
                            }
                        }
                    }) { Text("New Conversation") }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(sessions, key = { it.id }) { s ->
                            GlassCard(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(s.title, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                                    TextButton(onClick = {
                                        activeSessionId = s.id
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                AgentRepository.loadSessionMessages(serverUrl, cookie, s.id)
                                            }.onSuccess { messages = it }
                                            activeTab = AgentTab.CHAT
                                        }
                                    }) { Text("Open") }
                                }
                            }
                        }
                    }
                }
            }

            AgentTab.KNOWLEDGE -> {
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Search knowledge & memories...") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                        Button(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    AgentRepository.searchKnowledge(serverUrl, cookie, searchQuery).onSuccess { knowledgeHits = it }
                                    AgentRepository.listMemories(context, serverUrl, cookie, searchQuery).onSuccess { memories = it }
                                }
                            }
                        }) { Text("Search") }
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(knowledgeHits, key = { "k_${it.sourceType}_${it.id}" }) { k ->
                            GlassCard(modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(10.dp)) {
                                    Text("[${k.sourceType}] ${k.title}", fontWeight = FontWeight.SemiBold)
                                    if (k.subtitle.isNotBlank()) Text(k.subtitle, style = MaterialTheme.typography.bodySmall, color = palette.textMuted)
                                }
                            }
                        }
                        items(memories, key = { "m_${it.id}" }) { m ->
                            GlassCard(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text("${m.category} · Score ${String.format("%.2f", m.importance)}", style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                                        Text(m.summary)
                                    }
                                    TextButton(onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                AgentRepository.deleteMemory(serverUrl, cookie, m.id)
                                            }.onSuccess { memories = memories.filterNot { it.id == m.id } }
                                        }
                                    }) { Text("Delete") }
                                }
                            }
                        }
                    }
                }
            }

            AgentTab.ACTIONS -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(actions, key = { it.id }) { a ->
                        GlassCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                    Text(a.toolName, fontWeight = FontWeight.SemiBold)
                                    StatusPill(
                                        text = a.status,
                                        tone = when (a.status) {
                                            "COMPLETED" -> StatusTone.SUCCESS
                                            "WAITING_FOR_APPROVAL" -> StatusTone.WARNING
                                            "FAILED" -> StatusTone.ERROR
                                            else -> StatusTone.INFO
                                        },
                                    )
                                }
                                if (a.error.isNotBlank()) Text(a.error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                                if (a.status == "WAITING_FOR_APPROVAL") {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(onClick = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    AgentRepository.approveOrRejectAction(serverUrl, cookie, a.id, true)
                                                    AgentRepository.listActions(serverUrl, cookie).onSuccess { actions = it }
                                                }
                                            }
                                        }) { Text("Approve") }
                                        OutlinedButton(onClick = {
                                            scope.launch {
                                                withContext(Dispatchers.IO) {
                                                    AgentRepository.approveOrRejectAction(serverUrl, cookie, a.id, false)
                                                    AgentRepository.listActions(serverUrl, cookie).onSuccess { actions = it }
                                                }
                                            }
                                        }) { Text("Cancel") }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            AgentTab.AUTOMATIONS -> {
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = automationInput,
                            onValueChange = { automationInput = it },
                            placeholder = { Text("e.g. Every Sunday, summarize my weekly activity") },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                        )
                        Button(onClick = {
                            if (automationInput.isBlank()) return@Button
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    AgentRepository.createAutomation(serverUrl, cookie, automationInput)
                                }.onSuccess {
                                    automationInput = ""
                                    automations = listOf(it) + automations
                                }
                            }
                        }) { Text("Add") }
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(automations, key = { it.id }) { auto ->
                            GlassCard(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(auto.name, fontWeight = FontWeight.SemiBold)
                                        Text("${auto.triggerType} -> ${auto.actionName}", style = MaterialTheme.typography.bodySmall, color = palette.textMuted)
                                    }
                                    val isPaused = auto.status == "PAUSED"
                                    OutlinedButton(onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                AgentRepository.toggleAutomation(serverUrl, cookie, auto.id, pause = !isPaused)
                                                AgentRepository.listAutomations(serverUrl, cookie).onSuccess { automations = it }
                                            }
                                        }
                                    }) { Text(if (isPaused) "Resume" else "Pause") }
                                }
                            }
                        }
                    }
                }
            }

            AgentTab.SETTINGS -> {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        GlassCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("AI Provider & Voice Settings", fontWeight = FontWeight.SemiBold)
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Allow Optional Cloud AI (keys redacted)")
                                    Switch(checked = cloudAiConsent, onCheckedChange = { cloudAiConsent = it })
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("Auto-speak assistant replies")
                                    Switch(checked = autoSpeakReplies, onCheckedChange = { autoSpeakReplies = it })
                                }
                            }
                        }
                    }
                    item { Text("Tool Permissions", fontWeight = FontWeight.SemiBold) }
                    items(permissions, key = { it.namespace }) { p ->
                        GlassCard(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column {
                                    Text(p.namespace.uppercase(), fontWeight = FontWeight.Medium)
                                    Text(
                                        if (p.requireApproval) "Requires Approval" else "Auto-permitted",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.textMuted,
                                    )
                                }
                                Switch(
                                    checked = p.allowed,
                                    onCheckedChange = { newAllowed ->
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                AgentRepository.updatePermission(serverUrl, cookie, p.namespace, newAllowed, p.requireApproval)
                                                AgentRepository.listPermissions(serverUrl, cookie).onSuccess { permissions = it }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                    item { Text("Activity & Audit History", fontWeight = FontWeight.SemiBold) }
                    items(auditLogs.take(20), key = { it.id }) { log ->
                        GlassCard(modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(10.dp)) {
                                Text(log.eventType, fontWeight = FontWeight.Medium)
                                Text(log.details, style = MaterialTheme.typography.labelSmall, color = palette.textMuted)
                            }
                        }
                    }
                }
            }
        }
    }
}
