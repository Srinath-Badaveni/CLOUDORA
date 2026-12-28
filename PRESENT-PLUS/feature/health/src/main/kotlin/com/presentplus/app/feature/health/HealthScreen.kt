package com.presentplus.app.feature.health

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DirectionsRun
import androidx.compose.material.icons.rounded.Hotel
import androidx.compose.material.icons.rounded.LocalDrink
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.ExerciseLog
import com.presentplus.app.domain.model.HealthLog
import com.presentplus.app.domain.model.SleepLog
import com.presentplus.app.domain.repository.HealthRepository
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HealthUiState(
    val waterMl: Int = 0,
    val waterGoalMl: Int = 2500,
    val todayLog: HealthLog? = null,
    val sleepLogs: List<SleepLog> = emptyList(),
    val exerciseLogs: List<ExerciseLog> = emptyList()
)

@HiltViewModel
class HealthViewModel @Inject constructor(
    private val healthRepository: HealthRepository,
    private val lifeRepository: LifeAndSystemRepository,
    prefsDataSource: PresentPreferencesDataSource
) : ViewModel() {

    val uiState: StateFlow<HealthUiState> = combine(
        healthRepository.observeTodayWaterTotalMl(),
        prefsDataSource.preferences,
        healthRepository.observeTodayHealthLog(),
        healthRepository.observeSleepLogs(),
        healthRepository.observeExerciseLogs()
    ) { water, prefs, todayLog, sleep, exercise ->
        HealthUiState(
            waterMl = water,
            waterGoalMl = prefs.dailyWaterGoalMl,
            todayLog = todayLog,
            sleepLogs = sleep,
            exerciseLogs = exercise
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HealthUiState())

    fun logWater(ml: Int) {
        viewModelScope.launch {
            healthRepository.logWater(ml)
            lifeRepository.incrementAchievement("HYDRATION_HERO")
        }
    }

    fun updateMoodAndSteps(mood: Int, steps: Int) {
        viewModelScope.launch {
            val existing = uiState.value.todayLog
            healthRepository.saveHealthLog(
                HealthLog(
                    id = existing?.id ?: 0L,
                    dateIso = DateTimeUtils.todayIsoDate(),
                    steps = steps,
                    moodScore = mood,
                    energyScore = mood
                )
            )
        }
    }

    fun logSleep(hours: Float, quality: Int) {
        viewModelScope.launch {
            val mins = (hours * 60).toInt().coerceIn(30, 960)
            val now = System.currentTimeMillis()
            healthRepository.logSleep(
                SleepLog(
                    dateIso = DateTimeUtils.todayIsoDate(),
                    bedtimeMillis = now - mins * 60_000L,
                    wakeMillis = now,
                    durationMinutes = mins,
                    qualityRating = quality
                )
            )
        }
    }

    fun logExercise(type: String, minutes: Int, calories: Int) {
        viewModelScope.launch {
            healthRepository.logExercise(
                ExerciseLog(
                    dateIso = DateTimeUtils.todayIsoDate(),
                    activityType = type,
                    durationMinutes = minutes,
                    caloriesBurned = calories
                )
            )
        }
    }
}

@Composable
fun HealthScreen(
    onNavigateBack: () -> Unit,
    viewModel: HealthViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    var showSleepDialog by remember { mutableStateOf(false) }
    var showExerciseDialog by remember { mutableStateOf(false) }
    var sleepHours by remember { mutableStateOf("7.5") }
    var exerciseType by remember { mutableStateOf("Walking") }
    var exerciseMinutes by remember { mutableStateOf("30") }
    var selectedMood by remember(state.todayLog) { mutableIntStateOf(state.todayLog?.moodScore ?: 3) }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Health & Routines", onNavigateBack = onNavigateBack) }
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
                    Text("Hydration", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text("${state.waterMl} / ${state.waterGoalMl} ml", style = MaterialTheme.typography.titleLarge, color = colors.primary)
                    Spacer(modifier = Modifier.height(PresentSpacing.sm))
                    PresentProgressBar(progress = state.waterMl.toFloat() / state.waterGoalMl.coerceAtLeast(1))
                    Spacer(modifier = Modifier.height(PresentSpacing.md))
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        PresentPrimaryButton(
                            text = "+250ml",
                            icon = Icons.Rounded.LocalDrink,
                            onClick = { viewModel.logWater(250) },
                            modifier = Modifier.weight(1f)
                        )
                        PresentSecondaryButton(
                            text = "+500ml",
                            onClick = { viewModel.logWater(500) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            item {
                PresentCard {
                    Text("Mood & Energy Check-in", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                    Spacer(modifier = Modifier.height(PresentSpacing.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        listOf(1 to "Low", 2 to "Tired", 3 to "Okay", 4 to "Good", 5 to "Great").forEach { (score, label) ->
                            FilterChip(
                                selected = selectedMood == score,
                                onClick = {
                                    selectedMood = score
                                    viewModel.updateMoodAndSteps(score, state.todayLog?.steps ?: 0)
                                },
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(PresentSpacing.md)
                ) {
                    PresentSecondaryButton(
                        text = "Log Sleep",
                        icon = Icons.Rounded.Hotel,
                        onClick = { showSleepDialog = true },
                        modifier = Modifier.weight(1f)
                    )
                    PresentSecondaryButton(
                        text = "Log Exercise",
                        icon = Icons.Rounded.DirectionsRun,
                        onClick = { showExerciseDialog = true },
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            if (state.sleepLogs.isNotEmpty()) {
                item { PresentSectionHeader(title = "Recent Sleep") }
                items(state.sleepLogs.take(5), key = { "sleep_${it.id}" }) { log ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(log.dateIso, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                            Text("${log.durationMinutes / 60}h ${log.durationMinutes % 60}m", style = MaterialTheme.typography.titleSmall, color = colors.secondary)
                        }
                    }
                }
            }

            if (state.exerciseLogs.isNotEmpty()) {
                item { PresentSectionHeader(title = "Recent Exercise") }
                items(state.exerciseLogs.take(5), key = { "ex_${it.id}" }) { log ->
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text("${log.activityType} (${log.dateIso})", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                            Text("${log.durationMinutes} min", style = MaterialTheme.typography.titleSmall, color = colors.primary)
                        }
                    }
                }
            }
        }
    }

    if (showSleepDialog) {
        AlertDialog(
            onDismissRequest = { showSleepDialog = false },
            title = { Text("Log Sleep") },
            text = {
                OutlinedTextField(
                    value = sleepHours,
                    onValueChange = { sleepHours = it },
                    label = { Text("Hours slept (e.g. 7.5)") },
                    singleLine = true
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val hrs = sleepHours.toFloatOrNull() ?: 7.5f
                    viewModel.logSleep(hrs, 4)
                    showSleepDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showSleepDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showExerciseDialog) {
        AlertDialog(
            onDismissRequest = { showExerciseDialog = false },
            title = { Text("Log Exercise") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                    OutlinedTextField(
                        value = exerciseType,
                        onValueChange = { exerciseType = it },
                        label = { Text("Activity (e.g. Running, Yoga)") },
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = exerciseMinutes,
                        onValueChange = { exerciseMinutes = it.filter { ch -> ch.isDigit() } },
                        label = { Text("Duration (minutes)") },
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val mins = exerciseMinutes.toIntOrNull() ?: 30
                    viewModel.logExercise(exerciseType.ifBlank { "Workout" }, mins, mins * 6)
                    showExerciseDialog = false
                }) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { showExerciseDialog = false }) { Text("Cancel") }
            }
        )
    }
}
