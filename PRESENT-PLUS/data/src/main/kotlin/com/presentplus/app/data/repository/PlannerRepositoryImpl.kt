package com.presentplus.app.data.repository

import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.database.dao.PlannerDao
import com.presentplus.app.core.database.entity.EventEntity
import com.presentplus.app.core.database.entity.HabitEntity
import com.presentplus.app.core.database.entity.HabitLogEntity
import com.presentplus.app.core.database.entity.ReminderEntity
import com.presentplus.app.core.database.entity.TaskEntity
import com.presentplus.app.core.notifications.ReminderScheduler
import com.presentplus.app.domain.model.Habit
import com.presentplus.app.domain.model.PlannerEvent
import com.presentplus.app.domain.model.Reminder
import com.presentplus.app.domain.model.Task
import com.presentplus.app.domain.repository.PlannerRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PlannerRepositoryImpl @Inject constructor(
    private val dao: PlannerDao,
    private val reminderScheduler: ReminderScheduler
) : PlannerRepository {

    override fun observeTasks(): Flow<List<Task>> =
        dao.observeTasks().map { list ->
            list.map {
                Task(
                    id = it.id,
                    title = it.title,
                    notes = it.notes,
                    priority = it.priority,
                    category = it.category,
                    dueAt = it.dueAt,
                    isCompleted = it.isCompleted,
                    completedAt = it.completedAt,
                    createdAt = it.createdAt
                )
            }
        }

    override suspend fun saveTask(task: Task): Long =
        dao.insertTask(
            TaskEntity(
                id = task.id,
                title = task.title,
                notes = task.notes,
                priority = task.priority,
                category = task.category,
                dueAt = task.dueAt,
                isCompleted = task.isCompleted,
                completedAt = task.completedAt,
                createdAt = task.createdAt
            )
        )

    override suspend fun toggleTaskCompleted(task: Task) {
        val nextDone = !task.isCompleted
        dao.updateTask(
            TaskEntity(
                id = task.id,
                title = task.title,
                notes = task.notes,
                priority = task.priority,
                category = task.category,
                dueAt = task.dueAt,
                isCompleted = nextDone,
                completedAt = if (nextDone) System.currentTimeMillis() else null,
                createdAt = task.createdAt
            )
        )
    }

    override suspend fun deleteTask(task: Task) {
        dao.deleteTask(
            TaskEntity(
                id = task.id,
                title = task.title,
                notes = task.notes,
                priority = task.priority,
                category = task.category,
                dueAt = task.dueAt,
                isCompleted = task.isCompleted,
                completedAt = task.completedAt,
                createdAt = task.createdAt
            )
        )
    }

    override fun observeHabitsToday(): Flow<List<Habit>> {
        val today = DateTimeUtils.todayIsoDate()
        return combine(
            dao.observeHabits(),
            dao.observeHabitLogsForDate(today)
        ) { habits, logs ->
            val loggedIds = logs.map { it.habitId }.toSet()
            habits.map { h ->
                Habit(
                    id = h.id,
                    title = h.title,
                    description = h.description,
                    frequency = h.frequency,
                    targetPerDay = h.targetPerDay,
                    colorKey = h.colorKey,
                    currentStreak = h.currentStreak,
                    bestStreak = h.bestStreak,
                    completedToday = h.id in loggedIds
                )
            }
        }
    }

    override suspend fun saveHabit(habit: Habit): Long =
        dao.insertHabit(
            HabitEntity(
                id = habit.id,
                title = habit.title,
                description = habit.description,
                frequency = habit.frequency,
                targetPerDay = habit.targetPerDay,
                colorKey = habit.colorKey,
                currentStreak = habit.currentStreak,
                bestStreak = habit.bestStreak
            )
        )

    override suspend fun toggleHabitToday(habit: Habit) {
        val today = DateTimeUtils.todayIsoDate()
        val existing = dao.getHabitLog(habit.id, today)
        if (existing != null) {
            dao.deleteHabitLog(existing)
            val nextStreak = (habit.currentStreak - 1).coerceAtLeast(0)
            dao.updateHabit(
                HabitEntity(
                    id = habit.id,
                    title = habit.title,
                    description = habit.description,
                    frequency = habit.frequency,
                    targetPerDay = habit.targetPerDay,
                    colorKey = habit.colorKey,
                    currentStreak = nextStreak,
                    bestStreak = habit.bestStreak
                )
            )
        } else {
            dao.upsertHabitLog(HabitLogEntity(habitId = habit.id, dateIso = today))
            val nextStreak = habit.currentStreak + 1
            val nextBest = maxOf(habit.bestStreak, nextStreak)
            dao.updateHabit(
                HabitEntity(
                    id = habit.id,
                    title = habit.title,
                    description = habit.description,
                    frequency = habit.frequency,
                    targetPerDay = habit.targetPerDay,
                    colorKey = habit.colorKey,
                    currentStreak = nextStreak,
                    bestStreak = nextBest
                )
            )
        }
    }

    override suspend fun deleteHabit(habit: Habit) {
        dao.deleteHabit(
            HabitEntity(
                id = habit.id,
                title = habit.title,
                description = habit.description,
                frequency = habit.frequency,
                targetPerDay = habit.targetPerDay,
                colorKey = habit.colorKey,
                currentStreak = habit.currentStreak,
                bestStreak = habit.bestStreak
            )
        )
    }

    override fun observeReminders(): Flow<List<Reminder>> =
        dao.observeReminders().map { list ->
            list.map {
                Reminder(
                    id = it.id,
                    title = it.title,
                    description = it.description,
                    triggerAt = it.triggerAt,
                    repeatInterval = it.repeatInterval,
                    isEnabled = it.isEnabled,
                    isAlarmStyle = it.isAlarmStyle
                )
            }
        }

    override fun observeUpcomingReminders(): Flow<List<Reminder>> =
        dao.observeUpcomingReminders(System.currentTimeMillis()).map { list ->
            list.map {
                Reminder(
                    id = it.id,
                    title = it.title,
                    description = it.description,
                    triggerAt = it.triggerAt,
                    repeatInterval = it.repeatInterval,
                    isEnabled = it.isEnabled,
                    isAlarmStyle = it.isAlarmStyle
                )
            }
        }

    override suspend fun saveReminder(reminder: Reminder): Long {
        val id = dao.insertReminder(
            ReminderEntity(
                id = reminder.id,
                title = reminder.title,
                description = reminder.description,
                triggerAt = reminder.triggerAt,
                repeatInterval = reminder.repeatInterval,
                isEnabled = reminder.isEnabled,
                isAlarmStyle = reminder.isAlarmStyle
            )
        )
        if (reminder.isEnabled && reminder.triggerAt > System.currentTimeMillis()) {
            reminderScheduler.scheduleReminder(
                reminderId = id,
                title = reminder.title,
                body = reminder.description.ifBlank { "PRESENT+ Reminder" },
                triggerAtMillis = reminder.triggerAt
            )
        } else {
            reminderScheduler.cancelReminder(id)
        }
        return id
    }

    override suspend fun toggleReminder(reminder: Reminder) {
        saveReminder(reminder.copy(isEnabled = !reminder.isEnabled))
    }

    override suspend fun deleteReminder(reminder: Reminder) {
        reminderScheduler.cancelReminder(reminder.id)
        dao.deleteReminder(
            ReminderEntity(
                id = reminder.id,
                title = reminder.title,
                description = reminder.description,
                triggerAt = reminder.triggerAt,
                repeatInterval = reminder.repeatInterval,
                isEnabled = reminder.isEnabled,
                isAlarmStyle = reminder.isAlarmStyle
            )
        )
    }

    override fun observeEvents(): Flow<List<PlannerEvent>> =
        dao.observeEvents().map { list ->
            list.map {
                PlannerEvent(
                    id = it.id,
                    title = it.title,
                    location = it.location,
                    description = it.description,
                    startAt = it.startAt,
                    endAt = it.endAt,
                    isAllDay = it.isAllDay
                )
            }
        }

    override suspend fun saveEvent(event: PlannerEvent): Long =
        dao.insertEvent(
            EventEntity(
                id = event.id,
                title = event.title,
                location = event.location,
                description = event.description,
                startAt = event.startAt,
                endAt = event.endAt,
                isAllDay = event.isAllDay
            )
        )

    override suspend fun deleteEvent(event: PlannerEvent) {
        dao.deleteEvent(
            EventEntity(
                id = event.id,
                title = event.title,
                location = event.location,
                description = event.description,
                startAt = event.startAt,
                endAt = event.endAt,
                isAllDay = event.isAllDay
            )
        )
    }
}
