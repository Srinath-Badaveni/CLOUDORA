package com.presentplus.app.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "health_logs",
    indices = [Index(value = ["dateIso"], unique = true)]
)
data class HealthLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateIso: String,
    val steps: Int = 0,
    val weightKg: Float? = null,
    val moodScore: Int = 3, // 1..5
    val energyScore: Int = 3, // 1..5
    val notes: String = ""
)

@Entity(
    tableName = "sleep_logs",
    indices = [Index(value = ["dateIso"])]
)
data class SleepLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateIso: String,
    val bedtimeMillis: Long,
    val wakeMillis: Long,
    val durationMinutes: Int,
    val qualityRating: Int = 3 // 1..5
)

@Entity(
    tableName = "water_logs",
    indices = [Index(value = ["dateIso"])]
)
data class WaterLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateIso: String,
    val amountMl: Int,
    val loggedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "exercise_logs",
    indices = [Index(value = ["dateIso"])]
)
data class ExerciseLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val dateIso: String,
    val activityType: String,
    val durationMinutes: Int,
    val caloriesBurned: Int = 0,
    val intensity: String = "Moderate",
    val loggedAt: Long = System.currentTimeMillis()
)
