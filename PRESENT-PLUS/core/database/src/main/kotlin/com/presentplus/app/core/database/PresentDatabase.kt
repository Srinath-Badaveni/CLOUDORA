package com.presentplus.app.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import com.presentplus.app.core.database.dao.HealthDao
import com.presentplus.app.core.database.dao.KnowledgeFinanceDao
import com.presentplus.app.core.database.dao.PlannerDao
import com.presentplus.app.core.database.dao.SystemAndLifeDao
import com.presentplus.app.core.database.dao.WellbeingDao
import com.presentplus.app.core.database.entity.AchievementEntity
import com.presentplus.app.core.database.entity.AppLimitEntity
import com.presentplus.app.core.database.entity.AppUsageEntity
import com.presentplus.app.core.database.entity.AutomationRuleEntity
import com.presentplus.app.core.database.entity.BlockRuleEntity
import com.presentplus.app.core.database.entity.BudgetEntity
import com.presentplus.app.core.database.entity.CareerApplicationEntity
import com.presentplus.app.core.database.entity.EventEntity
import com.presentplus.app.core.database.entity.ExerciseLogEntity
import com.presentplus.app.core.database.entity.ExpenseEntity
import com.presentplus.app.core.database.entity.FocusSessionEntity
import com.presentplus.app.core.database.entity.HabitEntity
import com.presentplus.app.core.database.entity.HabitLogEntity
import com.presentplus.app.core.database.entity.HealthLogEntity
import com.presentplus.app.core.database.entity.MediaAlbumEntity
import com.presentplus.app.core.database.entity.NoteEntity
import com.presentplus.app.core.database.entity.NoteTagEntity
import com.presentplus.app.core.database.entity.ReminderEntity
import com.presentplus.app.core.database.entity.SavingsGoalEntity
import com.presentplus.app.core.database.entity.SleepLogEntity
import com.presentplus.app.core.database.entity.StudyProgressEntity
import com.presentplus.app.core.database.entity.SubtaskEntity
import com.presentplus.app.core.database.entity.TaskEntity
import com.presentplus.app.core.database.entity.TravelRecordEntity
import com.presentplus.app.core.database.entity.UserSettingsEntity
import com.presentplus.app.core.database.entity.VaultItemEntity
import com.presentplus.app.core.database.entity.WaterLogEntity

@Database(
    entities = [
        AppUsageEntity::class,
        AppLimitEntity::class,
        BlockRuleEntity::class,
        FocusSessionEntity::class,
        HabitEntity::class,
        HabitLogEntity::class,
        TaskEntity::class,
        SubtaskEntity::class,
        NoteEntity::class,
        NoteTagEntity::class,
        ReminderEntity::class,
        EventEntity::class,
        ExpenseEntity::class,
        BudgetEntity::class,
        SavingsGoalEntity::class,
        HealthLogEntity::class,
        SleepLogEntity::class,
        WaterLogEntity::class,
        ExerciseLogEntity::class,
        MediaAlbumEntity::class,
        VaultItemEntity::class,
        AchievementEntity::class,
        UserSettingsEntity::class,
        AutomationRuleEntity::class,
        TravelRecordEntity::class,
        StudyProgressEntity::class,
        CareerApplicationEntity::class
    ],
    version = 1,
    exportSchema = true
)
abstract class PresentDatabase : RoomDatabase() {
    abstract fun wellbeingDao(): WellbeingDao
    abstract fun plannerDao(): PlannerDao
    abstract fun knowledgeFinanceDao(): KnowledgeFinanceDao
    abstract fun healthDao(): HealthDao
    abstract fun systemAndLifeDao(): SystemAndLifeDao
}
