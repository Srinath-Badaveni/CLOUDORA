package com.presentplus.app.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class AppUsageRecord(
    val id: Long = 0,
    val packageName: String,
    val appName: String,
    val category: String,
    val dateIso: String,
    val foregroundTimeMs: Long,
    val launchCount: Int,
    val lastUsedTimestamp: Long
)

@Serializable
data class AppLimit(
    val id: Long = 0,
    val packageName: String,
    val appName: String,
    val dailyLimitMinutes: Int,
    val isEnabled: Boolean = true
)

@Serializable
data class BlockRule(
    val id: Long = 0,
    val packageName: String,
    val appName: String,
    val ruleType: String,
    val startHour: Int = 0,
    val startMinute: Int = 0,
    val endHour: Int = 23,
    val endMinute: Int = 59,
    val isEnabled: Boolean = true
)

@Serializable
data class FocusSession(
    val id: Long = 0,
    val mode: String,
    val label: String,
    val plannedMinutes: Int,
    val actualMinutes: Int,
    val startedAt: Long,
    val endedAt: Long? = null,
    val completed: Boolean = false
)

@Serializable
data class Habit(
    val id: Long = 0,
    val title: String,
    val description: String = "",
    val frequency: String = "DAILY",
    val targetPerDay: Int = 1,
    val colorKey: String = "primary",
    val currentStreak: Int = 0,
    val bestStreak: Int = 0,
    val completedToday: Boolean = false
)

@Serializable
data class Task(
    val id: Long = 0,
    val title: String,
    val notes: String = "",
    val priority: Int = 1,
    val category: String = "General",
    val dueAt: Long? = null,
    val isCompleted: Boolean = false,
    val completedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Serializable
data class Reminder(
    val id: Long = 0,
    val title: String,
    val description: String = "",
    val triggerAt: Long,
    val repeatInterval: String = "NONE",
    val isEnabled: Boolean = true,
    val isAlarmStyle: Boolean = false
)

@Serializable
data class PlannerEvent(
    val id: Long = 0,
    val title: String,
    val location: String = "",
    val description: String = "",
    val startAt: Long,
    val endAt: Long,
    val isAllDay: Boolean = false
)

@Serializable
data class Note(
    val id: Long = 0,
    val title: String,
    val content: String,
    val noteType: String = "NOTE",
    val folder: String = "Inbox",
    val isPinned: Boolean = false,
    val isEncrypted: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
data class Expense(
    val id: Long = 0,
    val title: String,
    val amount: Double,
    val type: String = "EXPENSE",
    val category: String,
    val paymentMethod: String = "Cash",
    val notes: String = "",
    val timestamp: Long = System.currentTimeMillis()
)

@Serializable
data class Budget(
    val id: Long = 0,
    val category: String,
    val limitAmount: Double,
    val monthKey: String
)

@Serializable
data class SavingsGoal(
    val id: Long = 0,
    val name: String,
    val targetAmount: Double,
    val currentAmount: Double = 0.0,
    val targetDateIso: String? = null
)

@Serializable
data class HealthLog(
    val id: Long = 0,
    val dateIso: String,
    val steps: Int = 0,
    val weightKg: Float? = null,
    val moodScore: Int = 3,
    val energyScore: Int = 3,
    val notes: String = ""
)

@Serializable
data class SleepLog(
    val id: Long = 0,
    val dateIso: String,
    val bedtimeMillis: Long,
    val wakeMillis: Long,
    val durationMinutes: Int,
    val qualityRating: Int = 3
)

@Serializable
data class WaterLog(
    val id: Long = 0,
    val dateIso: String,
    val amountMl: Int,
    val loggedAt: Long = System.currentTimeMillis()
)

@Serializable
data class ExerciseLog(
    val id: Long = 0,
    val dateIso: String,
    val activityType: String,
    val durationMinutes: Int,
    val caloriesBurned: Int = 0,
    val intensity: String = "Moderate",
    val loggedAt: Long = System.currentTimeMillis()
)

@Serializable
data class VaultItem(
    val id: Long = 0,
    val title: String,
    val itemType: String,
    val plainContent: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Serializable
data class Achievement(
    val id: Long = 0,
    val code: String,
    val title: String,
    val description: String,
    val category: String,
    val targetValue: Int,
    val currentValue: Int = 0,
    val isUnlocked: Boolean = false,
    val unlockedAt: Long? = null
)

@Serializable
data class AutomationRule(
    val id: Long = 0,
    val name: String,
    val triggerType: String,
    val triggerValue: String,
    val actionType: String,
    val actionValue: String,
    val isEnabled: Boolean = true,
    val lastTriggeredAt: Long? = null
)

@Serializable
data class TravelRecord(
    val id: Long = 0,
    val tripName: String,
    val destination: String,
    val startDateIso: String,
    val endDateIso: String,
    val packingItems: List<String> = emptyList(),
    val itineraryNotes: String = "",
    val budgetAmount: Double = 0.0
)

@Serializable
data class StudyProgress(
    val id: Long = 0,
    val subject: String,
    val topic: String,
    val totalMinutes: Int = 0,
    val flashcardsCount: Int = 0,
    val masteryPercent: Int = 0,
    val lastStudiedAt: Long = System.currentTimeMillis()
)

@Serializable
data class CareerApplication(
    val id: Long = 0,
    val company: String,
    val role: String,
    val status: String = "APPLIED",
    val appliedDateIso: String,
    val notes: String = "",
    val nextFollowUpIso: String? = null
)
