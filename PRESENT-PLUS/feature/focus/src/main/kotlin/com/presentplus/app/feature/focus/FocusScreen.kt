package com.presentplus.app.feature.focus

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentCircularTimer
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.BlockRule
import com.presentplus.app.domain.model.FocusSession
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import com.presentplus.app.domain.repository.WellbeingRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class FocusUiState(
    val plannedMinutes: Int = 25,
    val remainingSeconds: Long = 25 * 60L,
    val isRunning: Boolean = false,
    val mode: String = "POMODORO",
    val label: String = "Deep Focus",
    val sessions: List<FocusSession> = emptyList(),
    val blockRules: List<BlockRule> = emptyList()
) {
    val progress: Float
        get() {
            val total = (plannedMinutes * 60L).coerceAtLeast(1L)
            return 1f - (remainingSeconds.toFloat() / total.toFloat())
        }
}

@HiltViewModel
class FocusViewModel @Inject constructor(
    private val wellbeingRepository: WellbeingRepository,
    private val prefsDataSource: PresentPreferencesDataSource,
    private val lifeRepository: LifeAndSystemRepository
) : ViewModel() {

    private val plannedMinutes = MutableStateFlow(25)
    private val remainingSeconds = MutableStateFlow(25 * 60L)
    private val isRunning = MutableStateFlow(false)
    private val mode = MutableStateFlow("POMODORO")
    private val label = MutableStateFlow("Deep Focus")

    private var timerJob: Job? = null
    private var sessionStartedAt: Long = 0L

    val uiState: StateFlow<FocusUiState> = combine(
        plannedMinutes,
        remainingSeconds,
        isRunning,
        mode,
        label,
        wellbeingRepository.observeFocusSessions(),
        wellbeingRepository.observeBlockRules()
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        FocusUiState(
            plannedMinutes = values[0] as Int,
            remainingSeconds = values[1] as Long,
            isRunning = values[2] as Boolean,
            mode = values[3] as String,
            label = values[4] as String,
            sessions = values[5] as List<FocusSession>,
            blockRules = values[6] as List<BlockRule>
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FocusUiState())

    fun selectPreset(minutes: Int, presetMode: String, presetLabel: String) {
        if (isRunning.value) return
        plannedMinutes.value = minutes
        remainingSeconds.value = minutes * 60L
        mode.value = presetMode
        label.value = presetLabel
    }

    fun startOrPause() {
        if (isRunning.value) {
            timerJob?.cancel()
            isRunning.value = false
            viewModelScope.launch { prefsDataSource.setActiveFocus(0L, "") }
        } else {
            if (sessionStartedAt == 0L) sessionStartedAt = System.currentTimeMillis()
            isRunning.value = true
            val endMillis = System.currentTimeMillis() + remainingSeconds.value * 1000L
            viewModelScope.launch { prefsDataSource.setActiveFocus(endMillis, label.value) }
            timerJob = viewModelScope.launch {
                while (remainingSeconds.value > 0 && isRunning.value) {
                    delay(1000L)
                    remainingSeconds.value = (remainingSeconds.value - 1).coerceAtLeast(0L)
                }
                if (remainingSeconds.value == 0L) {
                    completeSession(completed = true)
                }
            }
        }
    }

    fun resetTimer() {
        timerJob?.cancel()
        isRunning.value = false
        sessionStartedAt = 0L
        remainingSeconds.value = plannedMinutes.value * 60L
        viewModelScope.launch { prefsDataSource.setActiveFocus(0L, "") }
    }

    fun completeSession(completed: Boolean) {
        timerJob?.cancel()
        isRunning.value = false
        val totalSec = plannedMinutes.value * 60L
        val elapsedMin = ((totalSec - remainingSeconds.value) / 60L).toInt().coerceAtLeast(1)
        val started = if (sessionStartedAt > 0L) sessionStartedAt else System.currentTimeMillis() - elapsedMin * 60_000L
        sessionStartedAt = 0L
        remainingSeconds.value = plannedMinutes.value * 60L

        viewModelScope.launch {
            prefsDataSource.setActiveFocus(0L, "")
            wellbeingRepository.saveFocusSession(
                FocusSession(
                    mode = mode.value,
                    label = label.value,
                    plannedMinutes = plannedMinutes.value,
                    actualMinutes = if (completed) plannedMinutes.value else elapsedMin,
                    startedAt = started,
                    endedAt = System.currentTimeMillis(),
                    completed = completed
                )
            )
            if (completed) {
                lifeRepository.incrementAchievement("FOCUS_SPARK")
            }
        }
    }

    fun addBlockRule(appName: String, packageName: String, ruleType: String) {
        viewModelScope.launch {
            wellbeingRepository.saveBlockRule(
                BlockRule(
                    packageName = packageName.ifBlank { "com.example.${appName.lowercase().replace(" ", "")}" },
                    appName = appName,
                    ruleType = ruleType
                )
            )
        }
    }

    fun toggleBlockRule(rule: BlockRule) {
        viewModelScope.launch { wellbeingRepository.toggleBlockRule(rule) }
    }

    fun deleteBlockRule(rule: BlockRule) {
        viewModelScope.launch { wellbeingRepository.deleteBlockRule(rule) }
    }
}

@Composable
fun FocusScreen(
    onNavigateBack: () -> Unit,
    viewModel: FocusViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var showAddRule by remember { mutableStateOf(false) }
    var ruleAppName by remember { mutableStateOf("") }
    var rulePkg by remember { mutableStateOf("") }
    var ruleType by remember { mutableStateOf("FOCUS_ONLY") }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            PresentTopBar(title = "Focus & App Blocker", onNavigateBack = onNavigateBack)
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            item {
                PresentCard {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                            FilterChip(
                                selected = state.plannedMinutes == 25,
                                onClick = { viewModel.selectPreset(25, "POMODORO", "Pomodoro 25m") },
                                label = { Text("25m") }
                            )
                            FilterChip(
                                selected = state.plannedMinutes == 45,
                                onClick = { viewModel.selectPreset(45, "DEEP_WORK", "Deep Work 45m") },
                                label = { Text("45m") }
                            )
                            FilterChip(
                                selected = state.plannedMinutes == 60,
                                onClick = { viewModel.selectPreset(60, "CUSTOM", "Hour Sprint") },
                                label = { Text("60m") }
                            )
                        }
                        Spacer(modifier = Modifier.height(PresentSpacing.lg))
                        PresentCircularTimer(
                            progress = state.progress,
                            centerText = Formatters.formatTimerSeconds(state.remainingSeconds),
                            subtitle = state.label
                        )
                        Spacer(modifier = Modifier.height(PresentSpacing.lg))
                        Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.md)) {
                            PresentPrimaryButton(
                                text = if (state.isRunning) "Pause" else "Start Focus",
                                icon = if (state.isRunning) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                onClick = { viewModel.startOrPause() }
                            )
                            PresentSecondaryButton(
                                text = "Reset",
                                icon = Icons.Rounded.Refresh,
                                onClick = { viewModel.resetTimer() }
                            )
                        }
                    }
                }
            }

            item {
                PresentSectionHeader(
                    title = "App Block Rules",
                    actionLabel = "Add Rule",
                    onActionClick = { showAddRule = true }
                )
            }

            if (state.blockRules.isEmpty()) {
                item {
                    PresentCard(onClick = { showAddRule = true }) {
                        Text(
                            "No block rules yet. Add distracting apps to block during Focus sessions.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.secondaryText
                        )
                    }
                }
            } else {
                items(state.blockRules, key = { it.id }) { rule ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(rule.appName, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text("${rule.ruleType} • ${rule.packageName}", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Switch(
                                    checked = rule.isEnabled,
                                    onCheckedChange = { viewModel.toggleBlockRule(rule) }
                                )
                                IconButton(onClick = { viewModel.deleteBlockRule(rule) }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Delete rule", tint = colors.secondaryText)
                                }
                            }
                        }
                    }
                }
            }

            if (state.sessions.isNotEmpty()) {
                item { PresentSectionHeader(title = "Recent Focus Sessions") }
                items(state.sessions.take(10), key = { "session_${it.id}" }) { session ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column {
                                Text(session.label, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                                Text(DateTimeUtils.formatDateTime(session.startedAt), style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                            Text(
                                "${session.actualMinutes} min",
                                style = MaterialTheme.typography.titleSmall,
                                color = colors.primary
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddRule) {
        AlertDialog(
            onDismissRequest = { showAddRule = false },
            title = { Text("New App Block Rule") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(
                        value = ruleAppName,
                        onValueChange = { ruleAppName = it },
                        label = { Text("App Name (e.g. Instagram)") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = rulePkg,
                        onValueChange = { rulePkg = it },
                        label = { Text("Package Name (optional)") },
                        singleLine = true
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        listOf("FOCUS_ONLY", "ALWAYS", "SCHEDULED").forEach { t ->
                            FilterChip(
                                selected = ruleType == t,
                                onClick = { ruleType = t },
                                label = { Text(t.replace("_", " ")) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = ruleAppName.isNotBlank(),
                    onClick = {
                        viewModel.addBlockRule(ruleAppName.trim(), rulePkg.trim(), ruleType)
                        ruleAppName = ""
                        rulePkg = ""
                        showAddRule = false
                    }
                ) { Text("Add") }
            },
            dismissButton = {
                TextButton(onClick = { showAddRule = false }) { Text("Cancel") }
            }
        )
    }
}
