package com.presentplus.app.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.presentplus.app.core.database.entity.AppLimitEntity
import com.presentplus.app.core.database.entity.AppUsageEntity
import com.presentplus.app.core.database.entity.BlockRuleEntity
import com.presentplus.app.core.database.entity.FocusSessionEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface WellbeingDao {
    @Query("SELECT * FROM app_usage WHERE dateIso = :dateIso ORDER BY foregroundTimeMs DESC")
    fun observeUsageForDate(dateIso: String): Flow<List<AppUsageEntity>>

    @Query("SELECT SUM(foregroundTimeMs) FROM app_usage WHERE dateIso = :dateIso")
    fun observeTotalScreenTimeForDate(dateIso: String): Flow<Long?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertUsage(items: List<AppUsageEntity>)

    @Query("SELECT * FROM app_limits ORDER BY appName ASC")
    fun observeAppLimits(): Flow<List<AppLimitEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAppLimit(limit: AppLimitEntity): Long

    @Delete
    suspend fun deleteAppLimit(limit: AppLimitEntity)

    @Query("SELECT * FROM block_rules ORDER BY id DESC")
    fun observeBlockRules(): Flow<List<BlockRuleEntity>>

    @Query("SELECT * FROM block_rules WHERE isEnabled = 1")
    suspend fun getEnabledBlockRules(): List<BlockRuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertBlockRule(rule: BlockRuleEntity): Long

    @Update
    suspend fun updateBlockRule(rule: BlockRuleEntity)

    @Delete
    suspend fun deleteBlockRule(rule: BlockRuleEntity)

    @Query("SELECT * FROM focus_sessions ORDER BY startedAt DESC")
    fun observeFocusSessions(): Flow<List<FocusSessionEntity>>

    @Query("SELECT * FROM focus_sessions WHERE startedAt >= :sinceMillis ORDER BY startedAt DESC")
    fun observeFocusSessionsSince(sinceMillis: Long): Flow<List<FocusSessionEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertFocusSession(session: FocusSessionEntity): Long

    @Update
    suspend fun updateFocusSession(session: FocusSessionEntity)
}
