package com.presentplus.app.data.repository

import com.presentplus.app.core.common.IoDispatcher
import com.presentplus.app.core.database.PresentDatabase
import com.presentplus.app.core.database.entity.ExpenseEntity
import com.presentplus.app.core.database.entity.HabitEntity
import com.presentplus.app.core.database.entity.NoteEntity
import com.presentplus.app.core.database.entity.ReminderEntity
import com.presentplus.app.core.database.entity.TaskEntity
import com.presentplus.app.core.security.CryptoManager
import com.presentplus.app.domain.model.Expense
import com.presentplus.app.domain.model.Habit
import com.presentplus.app.domain.model.Note
import com.presentplus.app.domain.model.Reminder
import com.presentplus.app.domain.model.Task
import com.presentplus.app.domain.repository.BackupRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class PresentBackupPayload(
    val version: Int = 1,
    val exportedAt: Long = System.currentTimeMillis(),
    val tasks: List<Task> = emptyList(),
    val habits: List<Habit> = emptyList(),
    val notes: List<Note> = emptyList(),
    val expenses: List<Expense> = emptyList(),
    val reminders: List<Reminder> = emptyList()
)

@Singleton
class BackupRepositoryImpl @Inject constructor(
    private val database: PresentDatabase,
    private val cryptoManager: CryptoManager,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : BackupRepository {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
    }

    override suspend fun exportJsonBackup(): String = withContext(ioDispatcher) {
        val planner = database.plannerDao()
        val kf = database.knowledgeFinanceDao()

        val payload = PresentBackupPayload(
            tasks = planner.observeTasks().first().map {
                Task(it.id, it.title, it.notes, it.priority, it.category, it.dueAt, it.isCompleted, it.completedAt, it.createdAt)
            },
            habits = planner.observeHabits().first().map {
                Habit(it.id, it.title, it.description, it.frequency, it.targetPerDay, it.colorKey, it.currentStreak, it.bestStreak)
            },
            notes = kf.observeNotes().first().map {
                Note(it.id, it.title, it.content, it.noteType, it.folder, it.isPinned, it.isEncrypted, it.createdAt, it.updatedAt)
            },
            expenses = kf.observeExpenses().first().map {
                Expense(it.id, it.title, it.amount, it.type, it.category, it.paymentMethod, it.notes, it.timestamp)
            },
            reminders = planner.observeReminders().first().map {
                Reminder(it.id, it.title, it.description, it.triggerAt, it.repeatInterval, it.isEnabled, it.isAlarmStyle)
            }
        )
        json.encodeToString(payload)
    }

    override suspend fun exportEncryptedBackup(passphrase: String): String = withContext(ioDispatcher) {
        val plainJson = exportJsonBackup()
        cryptoManager.encryptWithPassphrase(plainJson, passphrase)
    }

    override suspend fun importJsonBackup(jsonContent: String): Result<Int> = withContext(ioDispatcher) {
        runCatching {
            val payload = json.decodeFromString<PresentBackupPayload>(jsonContent)
            var count = 0
            val planner = database.plannerDao()
            val kf = database.knowledgeFinanceDao()

            payload.tasks.forEach {
                planner.insertTask(TaskEntity(title = it.title, notes = it.notes, priority = it.priority, category = it.category, dueAt = it.dueAt, isCompleted = it.isCompleted, completedAt = it.completedAt, createdAt = it.createdAt))
                count++
            }
            payload.habits.forEach {
                planner.insertHabit(HabitEntity(title = it.title, description = it.description, frequency = it.frequency, targetPerDay = it.targetPerDay, colorKey = it.colorKey, currentStreak = it.currentStreak, bestStreak = it.bestStreak))
                count++
            }
            payload.notes.forEach {
                kf.insertNote(NoteEntity(title = it.title, content = it.content, noteType = it.noteType, folder = it.folder, isPinned = it.isPinned, isEncrypted = it.isEncrypted, createdAt = it.createdAt, updatedAt = it.updatedAt))
                count++
            }
            payload.expenses.forEach {
                kf.insertExpense(ExpenseEntity(title = it.title, amount = it.amount, type = it.type, category = it.category, paymentMethod = it.paymentMethod, notes = it.notes, timestamp = it.timestamp))
                count++
            }
            payload.reminders.forEach {
                planner.insertReminder(ReminderEntity(title = it.title, description = it.description, triggerAt = it.triggerAt, repeatInterval = it.repeatInterval, isEnabled = it.isEnabled, isAlarmStyle = it.isAlarmStyle))
                count++
            }
            count
        }
    }

    override suspend fun importEncryptedBackup(encryptedContent: String, passphrase: String): Result<Int> =
        withContext(ioDispatcher) {
            runCatching {
                val plainJson = cryptoManager.decryptWithPassphrase(encryptedContent, passphrase)
                importJsonBackup(plainJson).getOrThrow()
            }
        }

    override suspend fun wipeAllLocalData() = withContext(ioDispatcher) {
        database.clearAllTables()
    }
}
