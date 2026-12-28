package com.presentplus.app.feature.insights

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.domain.model.Expense
import com.presentplus.app.domain.model.FocusSession
import com.presentplus.app.domain.model.Habit
import com.presentplus.app.domain.model.SleepLog
import com.presentplus.app.domain.model.Task
import com.presentplus.app.domain.repository.FinanceRepository
import com.presentplus.app.domain.repository.HealthRepository
import com.presentplus.app.domain.repository.PlannerRepository
import com.presentplus.app.domain.repository.WellbeingRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class InsightsUiState(
    val totalScreenTimeMs: Long = 0L,
    val totalFocusMinutes: Int = 0,
    val completedFocusSessions: Int = 0,
    val completedTasks: Int = 0,
    val totalTasks: Int = 0,
    val habitCompletionRate: Float = 0f,
    val bestStreak: Int = 0,
    val totalExpenses: Double = 0.0,
    val totalIncome: Double = 0.0,
    val avgSleepMinutes: Int = 0,
    val todayWaterMl: Int = 0
)

@HiltViewModel
class InsightsViewModel @Inject constructor(
    wellbeingRepository: WellbeingRepository,
    plannerRepository: PlannerRepository,
    financeRepository: FinanceRepository,
    healthRepository: HealthRepository
) : ViewModel() {

    val uiState: StateFlow<InsightsUiState> = combine(
        wellbeingRepository.observeTotalScreenTimeToday(),
        wellbeingRepository.observeFocusSessions(),
        plannerRepository.observeTasks(),
        plannerRepository.observeHabitsToday(),
        financeRepository.observeExpenses(),
        healthRepository.observeSleepLogs(),
        healthRepository.observeTodayWaterTotalMl()
    ) { values ->
        val screenTime = values[0] as Long
        @Suppress("UNCHECKED_CAST")
        val focusSessions = values[1] as List<FocusSession>
        @Suppress("UNCHECKED_CAST")
        val tasks = values[2] as List<Task>
        @Suppress("UNCHECKED_CAST")
        val habits = values[3] as List<Habit>
        @Suppress("UNCHECKED_CAST")
        val expenses = values[4] as List<Expense>
        @Suppress("UNCHECKED_CAST")
        val sleepLogs = values[5] as List<SleepLog>
        val waterMl = values[6] as Int

        val completedHabits = habits.count { it.completedToday }
        val habitRate = if (habits.isEmpty()) 0f else completedHabits.toFloat() / habits.size

        InsightsUiState(
            totalScreenTimeMs = screenTime,
            totalFocusMinutes = focusSessions.sumOf { it.actualMinutes },
            completedFocusSessions = focusSessions.count { it.completed },
            completedTasks = tasks.count { it.isCompleted },
            totalTasks = tasks.size,
            habitCompletionRate = habitRate,
            bestStreak = habits.maxOfOrNull { it.bestStreak } ?: 0,
            totalExpenses = expenses.filter { it.type == "EXPENSE" }.sumOf { it.amount },
            totalIncome = expenses.filter { it.type == "INCOME" }.sumOf { it.amount },
            avgSleepMinutes = if (sleepLogs.isEmpty()) 0 else sleepLogs.map { it.durationMinutes }.average().toInt(),
            todayWaterMl = waterMl
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = InsightsUiState()
    )
}

@Composable
fun InsightsScreen(
    viewModel: InsightsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background),
        contentPadding = PaddingValues(PresentSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
    ) {
        item {
            Text(
                text = "Insights",
                style = MaterialTheme.typography.headlineMedium,
                color = colors.primaryText
            )
            Text(
                text = "All analytics computed 100% locally on your device.",
                style = MaterialTheme.typography.bodySmall,
                color = colors.secondaryText
            )
        }

        item {
            PresentSectionHeader(title = "Wellbeing & Focus")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(PresentSpacing.md)
            ) {
                PresentCard(modifier = Modifier.weight(1f)) {
                    Text("Screen Time Today", style = MaterialTheme.typography.labelMedium, color = colors.secondaryText)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = Formatters.formatDurationMillis(state.totalScreenTimeMs),
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primaryText
                    )
                }
                PresentCard(modifier = Modifier.weight(1f)) {
                    Text("Focus Time", style = MaterialTheme.typography.labelMedium, color = colors.secondaryText)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "${state.totalFocusMinutes} min",
                        style = MaterialTheme.typography.titleLarge,
                        color = colors.primary
                    )
                    Text(
                        text = "${state.completedFocusSessions} completed",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.secondaryText
                    )
                }
            }
        }

        item {
            PresentSectionHeader(title = "Habits & Tasks")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard {
                Text(
                    text = "Today's Habit Completion: ${(state.habitCompletionRate * 100).toInt()}%",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.primaryText
                )
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                PresentProgressBar(progress = state.habitCompletionRate)
                Spacer(modifier = Modifier.height(PresentSpacing.md))
                Text(
                    text = "Tasks completed: ${state.completedTasks}/${state.totalTasks} • Best streak: ${state.bestStreak} days",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondaryText
                )
            }
        }

        item {
            PresentSectionHeader(title = "Finance Summary")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard {
                val maxVal = maxOf(state.totalIncome, state.totalExpenses, 1.0)
                val incomeFrac = (state.totalIncome / maxVal).toFloat()
                val expenseFrac = (state.totalExpenses / maxVal).toFloat()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text("Income", style = MaterialTheme.typography.labelMedium, color = colors.secondaryText)
                        Text(Formatters.formatCurrency(state.totalIncome), style = MaterialTheme.typography.titleMedium, color = colors.success)
                    }
                    Column {
                        Text("Expenses", style = MaterialTheme.typography.labelMedium, color = colors.secondaryText)
                        Text(Formatters.formatCurrency(state.totalExpenses), style = MaterialTheme.typography.titleMedium, color = colors.error)
                    }
                }
                Spacer(modifier = Modifier.height(PresentSpacing.md))
                Canvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                ) {
                    val barHeight = 10.dp.toPx()
                    drawRoundRect(
                        color = colors.success,
                        topLeft = Offset.Zero,
                        size = Size(size.width * incomeFrac, barHeight),
                        cornerRadius = CornerRadius(barHeight / 2f)
                    )
                    drawRoundRect(
                        color = colors.error,
                        topLeft = Offset(0f, barHeight + 8.dp.toPx()),
                        size = Size(size.width * expenseFrac, barHeight),
                        cornerRadius = CornerRadius(barHeight / 2f)
                    )
                }
            }
        }

        item {
            PresentSectionHeader(title = "Health History")
            Spacer(modifier = Modifier.height(PresentSpacing.sm))
            PresentCard {
                Text(
                    text = "Hydration today: ${state.todayWaterMl} ml",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.primaryText
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = if (state.avgSleepMinutes > 0) {
                        "Average logged sleep: ${state.avgSleepMinutes / 60}h ${state.avgSleepMinutes % 60}m"
                    } else {
                        "No sleep logs recorded yet."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.secondaryText
                )
            }
        }

        item { Spacer(modifier = Modifier.height(PresentSpacing.xxl)) }
    }
}
