package com.presentplus.app.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "app_usage",
    indices = [Index(value = ["packageName", "dateIso"], unique = true), Index(value = ["dateIso"])]
)
data class AppUsageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val appName: String,
    val category: String,
    val dateIso: String,
    val foregroundTimeMs: Long,
    val launchCount: Int,
    val lastUsedTimestamp: Long
)

@Entity(
    tableName = "app_limits",
    indices = [Index(value = ["packageName"], unique = true)]
)
data class AppLimitEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val appName: String,
    val dailyLimitMinutes: Int,
    val isEnabled: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "block_rules",
    indices = [Index(value = ["packageName"])]
)
data class BlockRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val packageName: String,
    val appName: String,
    val ruleType: String, // ALWAYS, SCHEDULED, FOCUS_ONLY, LIMIT_REACHED
    val startHour: Int = 0,
    val startMinute: Int = 0,
    val endHour: Int = 23,
    val endMinute: Int = 59,
    val isEnabled: Boolean = true
)

@Entity(
    tableName = "focus_sessions",
    indices = [Index(value = ["startedAt"])]
)
data class FocusSessionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val mode: String, // POMODORO, DEEP_WORK, CUSTOM
    val label: String,
    val plannedMinutes: Int,
    val actualMinutes: Int,
    val startedAt: Long,
    val endedAt: Long?,
    val completed: Boolean
)
