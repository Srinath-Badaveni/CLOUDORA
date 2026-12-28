package com.presentplus.app.domain.repository

import com.presentplus.app.domain.model.Achievement
import com.presentplus.app.domain.model.AppLimit
import com.presentplus.app.domain.model.AppUsageRecord
import com.presentplus.app.domain.model.AutomationRule
import com.presentplus.app.domain.model.BlockRule
import com.presentplus.app.domain.model.Budget
import com.presentplus.app.domain.model.CareerApplication
import com.presentplus.app.domain.model.ExerciseLog
import com.presentplus.app.domain.model.Expense
import com.presentplus.app.domain.model.FocusSession
import com.presentplus.app.domain.model.Habit
import com.presentplus.app.domain.model.HealthLog
import com.presentplus.app.domain.model.Note
import com.presentplus.app.domain.model.PlannerEvent
import com.presentplus.app.domain.model.Reminder
import com.presentplus.app.domain.model.SavingsGoal
import com.presentplus.app.domain.model.SleepLog
import com.presentplus.app.domain.model.StudyProgress
import com.presentplus.app.domain.model.Task
import com.presentplus.app.domain.model.TravelRecord
import com.presentplus.app.domain.model.VaultItem
import com.presentplus.app.domain.model.WaterLog
import kotlinx.coroutines.flow.Flow

interface WellbeingRepository {
    fun observeUsageToday(): Flow<List<AppUsageRecord>>
    fun observeTotalScreenTimeToday(): Flow<Long>
    fun hasUsageStatsPermission(): Boolean
    suspend fun syncTodayUsageFromSystem(): Int
    fun observeAppLimits(): Flow<List<AppLimit>>
    suspend fun saveAppLimit(limit: AppLimit)
    suspend fun deleteAppLimit(limit: AppLimit)
    fun observeBlockRules(): Flow<List<BlockRule>>
    suspend fun saveBlockRule(rule: BlockRule)
    suspend fun toggleBlockRule(rule: BlockRule)
    suspend fun deleteBlockRule(rule: BlockRule)
    fun observeFocusSessions(): Flow<List<FocusSession>>
    suspend fun saveFocusSession(session: FocusSession): Long
}

interface PlannerRepository {
    fun observeTasks(): Flow<List<Task>>
    suspend fun saveTask(task: Task): Long
    suspend fun toggleTaskCompleted(task: Task)
    suspend fun deleteTask(task: Task)
    fun observeHabitsToday(): Flow<List<Habit>>
    suspend fun saveHabit(habit: Habit): Long
    suspend fun toggleHabitToday(habit: Habit)
    suspend fun deleteHabit(habit: Habit)
    fun observeReminders(): Flow<List<Reminder>>
    fun observeUpcomingReminders(): Flow<List<Reminder>>
    suspend fun saveReminder(reminder: Reminder): Long
    suspend fun toggleReminder(reminder: Reminder)
    suspend fun deleteReminder(reminder: Reminder)
    fun observeEvents(): Flow<List<PlannerEvent>>
    suspend fun saveEvent(event: PlannerEvent): Long
    suspend fun deleteEvent(event: PlannerEvent)
}

interface FinanceRepository {
    fun observeExpenses(): Flow<List<Expense>>
    suspend fun saveExpense(expense: Expense): Long
    suspend fun deleteExpense(expense: Expense)
    fun observeBudgets(monthKey: String): Flow<List<Budget>>
    suspend fun saveBudget(budget: Budget)
    suspend fun deleteBudget(budget: Budget)
    fun observeSavingsGoals(): Flow<List<SavingsGoal>>
    suspend fun saveSavingsGoal(goal: SavingsGoal)
    suspend fun deleteSavingsGoal(goal: SavingsGoal)
    suspend fun exportExpensesCsv(): String
}

interface HealthRepository {
    fun observeTodayHealthLog(): Flow<HealthLog?>
    fun observeRecentHealthLogs(): Flow<List<HealthLog>>
    suspend fun saveHealthLog(log: HealthLog)
    fun observeTodayWaterTotalMl(): Flow<Int>
    fun observeTodayWaterLogs(): Flow<List<WaterLog>>
    suspend fun logWater(amountMl: Int)
    fun observeSleepLogs(): Flow<List<SleepLog>>
    suspend fun logSleep(sleepLog: SleepLog)
    fun observeExerciseLogs(): Flow<List<ExerciseLog>>
    suspend fun logExercise(exerciseLog: ExerciseLog)
}

interface KnowledgeRepository {
    fun observeNotes(): Flow<List<Note>>
    fun searchNotes(query: String): Flow<List<Note>>
    suspend fun saveNote(note: Note): Long
    suspend fun togglePin(note: Note)
    suspend fun deleteNote(note: Note)
    fun observeStudyProgress(): Flow<List<StudyProgress>>
    suspend fun saveStudyProgress(progress: StudyProgress)
    suspend fun deleteStudyProgress(progress: StudyProgress)
    fun observeCareerApplications(): Flow<List<CareerApplication>>
    suspend fun saveCareerApplication(app: CareerApplication)
    suspend fun deleteCareerApplication(app: CareerApplication)
}

interface LifeAndSystemRepository {
    fun observeVaultItems(): Flow<List<VaultItem>>
    suspend fun saveVaultItem(title: String, itemType: String, plainContent: String)
    suspend fun deleteVaultItem(id: Long)
    fun observeAchievements(): Flow<List<Achievement>>
    suspend fun ensureDefaultAchievements()
    suspend fun incrementAchievement(code: String, delta: Int = 1)
    fun observeAutomationRules(): Flow<List<AutomationRule>>
    suspend fun saveAutomationRule(rule: AutomationRule)
    suspend fun toggleAutomationRule(rule: AutomationRule)
    suspend fun deleteAutomationRule(rule: AutomationRule)
    fun observeTravelRecords(): Flow<List<TravelRecord>>
    suspend fun saveTravelRecord(record: TravelRecord)
    suspend fun deleteTravelRecord(record: TravelRecord)
}

interface BackupRepository {
    suspend fun exportJsonBackup(): String
    suspend fun exportEncryptedBackup(passphrase: String): String
    suspend fun importJsonBackup(jsonContent: String): Result<Int>
    suspend fun importEncryptedBackup(encryptedContent: String, passphrase: String): Result<Int>
    suspend fun wipeAllLocalData()
}
