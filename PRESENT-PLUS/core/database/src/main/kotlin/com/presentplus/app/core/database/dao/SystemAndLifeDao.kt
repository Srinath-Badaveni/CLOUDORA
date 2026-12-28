package com.presentplus.app.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.presentplus.app.core.database.entity.AchievementEntity
import com.presentplus.app.core.database.entity.AutomationRuleEntity
import com.presentplus.app.core.database.entity.CareerApplicationEntity
import com.presentplus.app.core.database.entity.MediaAlbumEntity
import com.presentplus.app.core.database.entity.StudyProgressEntity
import com.presentplus.app.core.database.entity.TravelRecordEntity
import com.presentplus.app.core.database.entity.UserSettingsEntity
import com.presentplus.app.core.database.entity.VaultItemEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface SystemAndLifeDao {
    // Vault
    @Query("SELECT * FROM vault_items ORDER BY updatedAt DESC")
    fun observeVaultItems(): Flow<List<VaultItemEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertVaultItem(item: VaultItemEntity): Long

    @Delete
    suspend fun deleteVaultItem(item: VaultItemEntity)

    // Media Albums
    @Query("SELECT * FROM media_albums ORDER BY isPinned DESC, name ASC")
    fun observeMediaAlbums(): Flow<List<MediaAlbumEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMediaAlbum(album: MediaAlbumEntity): Long

    // Achievements
    @Query("SELECT * FROM achievements ORDER BY isUnlocked DESC, id ASC")
    fun observeAchievements(): Flow<List<AchievementEntity>>

    @Query("SELECT * FROM achievements WHERE code = :code LIMIT 1")
    suspend fun getAchievementByCode(code: String): AchievementEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAchievement(achievement: AchievementEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAchievementsIgnore(achievements: List<AchievementEntity>)

    // User Settings
    @Query("SELECT * FROM user_settings WHERE id = 1")
    fun observeUserSettings(): Flow<UserSettingsEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUserSettings(settings: UserSettingsEntity)

    // Automation Rules
    @Query("SELECT * FROM automation_rules ORDER BY id DESC")
    fun observeAutomationRules(): Flow<List<AutomationRuleEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAutomationRule(rule: AutomationRuleEntity): Long

    @Update
    suspend fun updateAutomationRule(rule: AutomationRuleEntity)

    @Delete
    suspend fun deleteAutomationRule(rule: AutomationRuleEntity)

    // Travel
    @Query("SELECT * FROM travel_records ORDER BY startDateIso DESC")
    fun observeTravelRecords(): Flow<List<TravelRecordEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTravelRecord(record: TravelRecordEntity): Long

    @Delete
    suspend fun deleteTravelRecord(record: TravelRecordEntity)

    // Study
    @Query("SELECT * FROM study_progress ORDER BY lastStudiedAt DESC")
    fun observeStudyProgress(): Flow<List<StudyProgressEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertStudyProgress(progress: StudyProgressEntity): Long

    @Delete
    suspend fun deleteStudyProgress(progress: StudyProgressEntity)

    // Career
    @Query("SELECT * FROM career_applications ORDER BY appliedDateIso DESC")
    fun observeCareerApplications(): Flow<List<CareerApplicationEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCareerApplication(app: CareerApplicationEntity): Long

    @Delete
    suspend fun deleteCareerApplication(app: CareerApplicationEntity)
}
