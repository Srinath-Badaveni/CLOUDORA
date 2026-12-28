package com.presentplus.app.core.database.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "media_albums")
data class MediaAlbumEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val bucketId: String,
    val itemCount: Int = 0,
    val isPinned: Boolean = false
)

@Entity(
    tableName = "vault_items",
    indices = [Index(value = ["itemType"])]
)
data class VaultItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val itemType: String, // SECRET_NOTE, PASSWORD, DOCUMENT_REF
    val encryptedPayload: String, // Base64 AES-GCM ciphertext + IV
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "achievements",
    indices = [Index(value = ["code"], unique = true)]
)
data class AchievementEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val code: String,
    val title: String,
    val description: String,
    val category: String,
    val targetValue: Int,
    val currentValue: Int = 0,
    val isUnlocked: Boolean = false,
    val unlockedAt: Long? = null
)

@Entity(tableName = "user_settings")
data class UserSettingsEntity(
    @PrimaryKey val id: Int = 1,
    val displayName: String = "Friend",
    val themeMode: String = "SYSTEM",
    val currencyCode: String = "USD",
    val dailyWaterGoalMl: Int = 2500,
    val dailyStepGoal: Int = 8000,
    val batteryOptimizationMode: Boolean = true,
    val biometricLockEnabled: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "automation_rules")
data class AutomationRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val triggerType: String, // TIME, BATTERY_LOW, FOCUS_START, MORNING_ROUTINE
    val triggerValue: String,
    val actionType: String, // ENABLE_FOCUS, REMIND, LOG_HABIT, MUTE_APPS
    val actionValue: String,
    val isEnabled: Boolean = true,
    val lastTriggeredAt: Long? = null
)

@Entity(tableName = "travel_records")
data class TravelRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val tripName: String,
    val destination: String,
    val startDateIso: String,
    val endDateIso: String,
    val packingListJson: String = "[]",
    val itineraryNotes: String = "",
    val budgetAmount: Double = 0.0
)

@Entity(tableName = "study_progress")
data class StudyProgressEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val subject: String,
    val topic: String,
    val totalMinutes: Int = 0,
    val flashcardsCount: Int = 0,
    val masteryPercent: Int = 0,
    val lastStudiedAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "career_applications")
data class CareerApplicationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val company: String,
    val role: String,
    val status: String = "APPLIED", // SAVED, APPLIED, INTERVIEW, OFFER, REJECTED
    val appliedDateIso: String,
    val notes: String = "",
    val nextFollowUpIso: String? = null
)
