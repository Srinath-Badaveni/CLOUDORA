package com.presentplus.app.core.database.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.presentplus.app.core.database.entity.ExerciseLogEntity
import com.presentplus.app.core.database.entity.HealthLogEntity
import com.presentplus.app.core.database.entity.SleepLogEntity
import com.presentplus.app.core.database.entity.WaterLogEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface HealthDao {
    @Query("SELECT * FROM health_logs WHERE dateIso = :dateIso LIMIT 1")
    fun observeHealthLog(dateIso: String): Flow<HealthLogEntity?>

    @Query("SELECT * FROM health_logs ORDER BY dateIso DESC LIMIT 30")
    fun observeRecentHealthLogs(): Flow<List<HealthLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertHealthLog(log: HealthLogEntity): Long

    @Query("SELECT * FROM sleep_logs ORDER BY dateIso DESC LIMIT 30")
    fun observeSleepLogs(): Flow<List<SleepLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSleepLog(log: SleepLogEntity): Long

    @Delete
    suspend fun deleteSleepLog(log: SleepLogEntity)

    @Query("SELECT * FROM water_logs WHERE dateIso = :dateIso ORDER BY loggedAt DESC")
    fun observeWaterLogs(dateIso: String): Flow<List<WaterLogEntity>>

    @Query("SELECT SUM(amountMl) FROM water_logs WHERE dateIso = :dateIso")
    fun observeTotalWaterForDate(dateIso: String): Flow<Int?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertWaterLog(log: WaterLogEntity): Long

    @Query("SELECT * FROM exercise_logs ORDER BY loggedAt DESC LIMIT 50")
    fun observeExerciseLogs(): Flow<List<ExerciseLogEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertExerciseLog(log: ExerciseLogEntity): Long

    @Delete
    suspend fun deleteExerciseLog(log: ExerciseLogEntity)
}
