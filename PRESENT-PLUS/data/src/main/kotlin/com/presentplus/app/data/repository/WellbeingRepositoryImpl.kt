package com.presentplus.app.data.repository

import android.app.AppOpsManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Process
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.common.IoDispatcher
import com.presentplus.app.core.database.dao.WellbeingDao
import com.presentplus.app.core.database.entity.AppLimitEntity
import com.presentplus.app.core.database.entity.AppUsageEntity
import com.presentplus.app.core.database.entity.BlockRuleEntity
import com.presentplus.app.core.database.entity.FocusSessionEntity
import com.presentplus.app.domain.model.AppLimit
import com.presentplus.app.domain.model.AppUsageRecord
import com.presentplus.app.domain.model.BlockRule
import com.presentplus.app.domain.model.FocusSession
import com.presentplus.app.domain.repository.WellbeingRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WellbeingRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: WellbeingDao,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : WellbeingRepository {

    override fun observeUsageToday(): Flow<List<AppUsageRecord>> {
        val today = DateTimeUtils.todayIsoDate()
        return dao.observeUsageForDate(today).map { list ->
            list.map {
                AppUsageRecord(
                    id = it.id,
                    packageName = it.packageName,
                    appName = it.appName,
                    category = it.category,
                    dateIso = it.dateIso,
                    foregroundTimeMs = it.foregroundTimeMs,
                    launchCount = it.launchCount,
                    lastUsedTimestamp = it.lastUsedTimestamp
                )
            }
        }
    }

    override fun observeTotalScreenTimeToday(): Flow<Long> {
        val today = DateTimeUtils.todayIsoDate()
        return dao.observeTotalScreenTimeForDate(today).map { it ?: 0L }
    }

    override fun hasUsageStatsPermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    override suspend fun syncTodayUsageFromSystem(): Int = withContext(ioDispatcher) {
        if (!hasUsageStatsPermission()) return@withContext 0
        val usageStatsManager = context.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val start = DateTimeUtils.startOfTodayMillis()
        val end = System.currentTimeMillis()
        val stats = usageStatsManager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end)
            ?: return@withContext 0
        val pm = context.packageManager
        val today = DateTimeUtils.todayIsoDate()

        val entities = stats
            .filter { it.totalTimeInForeground > 0 }
            .groupBy { it.packageName }
            .map { (pkg, entries) ->
                val totalTime = entries.maxOf { it.totalTimeInForeground }
                val lastUsed = entries.maxOf { it.lastTimeUsed }
                val appName = runCatching {
                    val info = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(info).toString()
                }.getOrDefault(pkg.substringAfterLast('.'))
                AppUsageEntity(
                    packageName = pkg,
                    appName = appName,
                    category = "Installed App",
                    dateIso = today,
                    foregroundTimeMs = totalTime,
                    launchCount = entries.size,
                    lastUsedTimestamp = lastUsed
                )
            }
            .sortedByDescending { it.foregroundTimeMs }

        if (entities.isNotEmpty()) {
            dao.upsertUsage(entities)
        }
        entities.size
    }

    override fun observeAppLimits(): Flow<List<AppLimit>> =
        dao.observeAppLimits().map { list ->
            list.map {
                AppLimit(
                    id = it.id,
                    packageName = it.packageName,
                    appName = it.appName,
                    dailyLimitMinutes = it.dailyLimitMinutes,
                    isEnabled = it.isEnabled
                )
            }
        }

    override suspend fun saveAppLimit(limit: AppLimit) {
        dao.upsertAppLimit(
            AppLimitEntity(
                id = limit.id,
                packageName = limit.packageName,
                appName = limit.appName,
                dailyLimitMinutes = limit.dailyLimitMinutes,
                isEnabled = limit.isEnabled
            )
        )
    }

    override suspend fun deleteAppLimit(limit: AppLimit) {
        dao.deleteAppLimit(
            AppLimitEntity(
                id = limit.id,
                packageName = limit.packageName,
                appName = limit.appName,
                dailyLimitMinutes = limit.dailyLimitMinutes,
                isEnabled = limit.isEnabled
            )
        )
    }

    override fun observeBlockRules(): Flow<List<BlockRule>> =
        dao.observeBlockRules().map { list ->
            list.map {
                BlockRule(
                    id = it.id,
                    packageName = it.packageName,
                    appName = it.appName,
                    ruleType = it.ruleType,
                    startHour = it.startHour,
                    startMinute = it.startMinute,
                    endHour = it.endHour,
                    endMinute = it.endMinute,
                    isEnabled = it.isEnabled
                )
            }
        }

    override suspend fun saveBlockRule(rule: BlockRule) {
        dao.upsertBlockRule(
            BlockRuleEntity(
                id = rule.id,
                packageName = rule.packageName,
                appName = rule.appName,
                ruleType = rule.ruleType,
                startHour = rule.startHour,
                startMinute = rule.startMinute,
                endHour = rule.endHour,
                endMinute = rule.endMinute,
                isEnabled = rule.isEnabled
            )
        )
    }

    override suspend fun toggleBlockRule(rule: BlockRule) {
        saveBlockRule(rule.copy(isEnabled = !rule.isEnabled))
    }

    override suspend fun deleteBlockRule(rule: BlockRule) {
        dao.deleteBlockRule(
            BlockRuleEntity(
                id = rule.id,
                packageName = rule.packageName,
                appName = rule.appName,
                ruleType = rule.ruleType,
                startHour = rule.startHour,
                startMinute = rule.startMinute,
                endHour = rule.endHour,
                endMinute = rule.endMinute,
                isEnabled = rule.isEnabled
            )
        )
    }

    override fun observeFocusSessions(): Flow<List<FocusSession>> =
        dao.observeFocusSessions().map { list ->
            list.map {
                FocusSession(
                    id = it.id,
                    mode = it.mode,
                    label = it.label,
                    plannedMinutes = it.plannedMinutes,
                    actualMinutes = it.actualMinutes,
                    startedAt = it.startedAt,
                    endedAt = it.endedAt,
                    completed = it.completed
                )
            }
        }

    override suspend fun saveFocusSession(session: FocusSession): Long {
        return dao.insertFocusSession(
            FocusSessionEntity(
                id = session.id,
                mode = session.mode,
                label = session.label,
                plannedMinutes = session.plannedMinutes,
                actualMinutes = session.actualMinutes,
                startedAt = session.startedAt,
                endedAt = session.endedAt,
                completed = session.completed
            )
        )
    }
}
