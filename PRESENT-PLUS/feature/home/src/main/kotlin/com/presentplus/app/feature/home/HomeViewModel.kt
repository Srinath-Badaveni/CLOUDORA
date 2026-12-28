package com.presentplus.app.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.datastore.AppPreferences
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.domain.model.AppUsageRecord
import com.presentplus.app.domain.model.Habit
import com.presentplus.app.domain.model.Reminder
import com.presentplus.app.domain.model.Task
import com.presentplus.app.domain.repository.HealthRepository
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import com.presentplus.app.domain.repository.PlannerRepository
import com.presentplus.app.domain.repository.WellbeingRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class HomeUiState(
    val greeting: String = DateTimeUtils.formatGreeting(),
    val dateLabel: String = DateTimeUtils.formatTodayHeader(),
    val preferences: AppPreferences = AppPreferences(),
    val totalTasks: Int = 0,
    val completedTasks: Int = 0,
    val habits: List<Habit> = emptyList(),
    val upcomingReminders: List<Reminder> = emptyList(),
    val totalScreenTimeMs: Long = 0L,
    val topApps: List<AppUsageRecord> = emptyList(),
    val hasUsagePermission: Boolean = false,
    val waterMl: Int = 0,
    val recentTasks: List<Task> = emptyList()
) {
    val dailyProgress: Float
        get() {
            val totalItems = totalTasks + habits.size
            if (totalItems == 0) return 0f
            val doneItems = completedTasks + habits.count { it.completedToday }
            return (doneItems.toFloat() / totalItems.toFloat()).coerceIn(0f, 1f)
        }
}

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val prefsDataSource: PresentPreferencesDataSource,
    private val plannerRepository: PlannerRepository,
    private val wellbeingRepository: WellbeingRepository,
    private val healthRepository: HealthRepository,
    private val lifeRepository: LifeAndSystemRepository
) : ViewModel() {

    val uiState: StateFlow<HomeUiState> = combine(
        prefsDataSource.preferences,
        plannerRepository.observeTasks(),
        plannerRepository.observeHabitsToday(),
        plannerRepository.observeUpcomingReminders(),
        wellbeingRepository.observeTotalScreenTimeToday(),
        wellbeingRepository.observeUsageToday(),
        healthRepository.observeTodayWaterTotalMl()
    ) { values ->
        val prefs = values[0] as AppPreferences
        @Suppress("UNCHECKED_CAST")
        val tasks = values[1] as List<Task>
        @Suppress("UNCHECKED_CAST")
        val habits = values[2] as List<Habit>
        @Suppress("UNCHECKED_CAST")
        val reminders = values[3] as List<Reminder>
        val screenTimeMs = values[4] as Long
        @Suppress("UNCHECKED_CAST")
        val usage = values[5] as List<AppUsageRecord>
        val water = values[6] as Int

        HomeUiState(
            greeting = DateTimeUtils.formatGreeting(),
            dateLabel = DateTimeUtils.formatTodayHeader(),
            preferences = prefs,
            totalTasks = tasks.size,
            completedTasks = tasks.count { it.isCompleted },
            habits = habits,
            upcomingReminders = reminders,
            totalScreenTimeMs = screenTimeMs,
            topApps = usage.take(3),
            hasUsagePermission = wellbeingRepository.hasUsageStatsPermission(),
            waterMl = water,
            recentTasks = tasks.take(4)
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = HomeUiState()
    )

    init {
        viewModelScope.launch {
            lifeRepository.ensureDefaultAchievements()
            if (wellbeingRepository.hasUsageStatsPermission()) {
                wellbeingRepository.syncTodayUsageFromSystem()
            }
        }
    }

    fun quickLogWater(amountMl: Int = 250) {
        viewModelScope.launch {
            healthRepository.logWater(amountMl)
            lifeRepository.incrementAchievement("HYDRATION_HERO")
        }
    }

    fun toggleHabit(habit: Habit) {
        viewModelScope.launch {
            plannerRepository.toggleHabitToday(habit)
            if (!habit.completedToday) {
                lifeRepository.incrementAchievement("HABIT_STREAK")
            }
        }
    }

    fun toggleTask(task: Task) {
        viewModelScope.launch {
            plannerRepository.toggleTaskCompleted(task)
            if (!task.isCompleted) {
                lifeRepository.incrementAchievement("FIRST_TASK")
            }
        }
    }

    fun updateCardVisibility(
        screenTime: Boolean? = null,
        focus: Boolean? = null,
        reminders: Boolean? = null,
        quickActions: Boolean? = null,
        recent: Boolean? = null
    ) {
        viewModelScope.launch {
            prefsDataSource.setDashboardCardVisibility(
                screenTime = screenTime,
                focus = focus,
                reminders = reminders,
                quickActions = quickActions,
                recent = recent
            )
        }
    }
}
