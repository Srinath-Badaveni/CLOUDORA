package com.presentplus.app.data.repository

import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.database.dao.HealthDao
import com.presentplus.app.core.database.entity.ExerciseLogEntity
import com.presentplus.app.core.database.entity.HealthLogEntity
import com.presentplus.app.core.database.entity.SleepLogEntity
import com.presentplus.app.core.database.entity.WaterLogEntity
import com.presentplus.app.domain.model.ExerciseLog
import com.presentplus.app.domain.model.HealthLog
import com.presentplus.app.domain.model.SleepLog
import com.presentplus.app.domain.model.WaterLog
import com.presentplus.app.domain.repository.HealthRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class HealthRepositoryImpl @Inject constructor(
    private val dao: HealthDao
) : HealthRepository {

    override fun observeTodayHealthLog(): Flow<HealthLog?> =
        dao.observeHealthLog(DateTimeUtils.todayIsoDate()).map { it?.toDomain() }

    override fun observeRecentHealthLogs(): Flow<List<HealthLog>> =
        dao.observeRecentHealthLogs().map { list -> list.map { it.toDomain() } }

    override suspend fun saveHealthLog(log: HealthLog) {
        dao.upsertHealthLog(
            HealthLogEntity(
                id = log.id,
                dateIso = log.dateIso,
                steps = log.steps,
                weightKg = log.weightKg,
                moodScore = log.moodScore,
                energyScore = log.energyScore,
                notes = log.notes
            )
        )
    }

    override fun observeTodayWaterTotalMl(): Flow<Int> =
        dao.observeTotalWaterForDate(DateTimeUtils.todayIsoDate()).map { it ?: 0 }

    override fun observeTodayWaterLogs(): Flow<List<WaterLog>> =
        dao.observeWaterLogs(DateTimeUtils.todayIsoDate()).map { list ->
            list.map { WaterLog(it.id, it.dateIso, it.amountMl, it.loggedAt) }
        }

    override suspend fun logWater(amountMl: Int) {
        dao.insertWaterLog(
            WaterLogEntity(
                dateIso = DateTimeUtils.todayIsoDate(),
                amountMl = amountMl
            )
        )
    }

    override fun observeSleepLogs(): Flow<List<SleepLog>> =
        dao.observeSleepLogs().map { list ->
            list.map {
                SleepLog(
                    id = it.id,
                    dateIso = it.dateIso,
                    bedtimeMillis = it.bedtimeMillis,
                    wakeMillis = it.wakeMillis,
                    durationMinutes = it.durationMinutes,
                    qualityRating = it.qualityRating
                )
            }
        }

    override suspend fun logSleep(sleepLog: SleepLog) {
        dao.insertSleepLog(
            SleepLogEntity(
                id = sleepLog.id,
                dateIso = sleepLog.dateIso,
                bedtimeMillis = sleepLog.bedtimeMillis,
                wakeMillis = sleepLog.wakeMillis,
                durationMinutes = sleepLog.durationMinutes,
                qualityRating = sleepLog.qualityRating
            )
        )
    }

    override fun observeExerciseLogs(): Flow<List<ExerciseLog>> =
        dao.observeExerciseLogs().map { list ->
            list.map {
                ExerciseLog(
                    id = it.id,
                    dateIso = it.dateIso,
                    activityType = it.activityType,
                    durationMinutes = it.durationMinutes,
                    caloriesBurned = it.caloriesBurned,
                    intensity = it.intensity,
                    loggedAt = it.loggedAt
                )
            }
        }

    override suspend fun logExercise(exerciseLog: ExerciseLog) {
        dao.insertExerciseLog(
            ExerciseLogEntity(
                id = exerciseLog.id,
                dateIso = exerciseLog.dateIso,
                activityType = exerciseLog.activityType,
                durationMinutes = exerciseLog.durationMinutes,
                caloriesBurned = exerciseLog.caloriesBurned,
                intensity = exerciseLog.intensity,
                loggedAt = exerciseLog.loggedAt
            )
        )
    }

    private fun HealthLogEntity.toDomain() = HealthLog(
        id = id,
        dateIso = dateIso,
        steps = steps,
        weightKg = weightKg,
        moodScore = moodScore,
        energyScore = energyScore,
        notes = notes
    )
}
