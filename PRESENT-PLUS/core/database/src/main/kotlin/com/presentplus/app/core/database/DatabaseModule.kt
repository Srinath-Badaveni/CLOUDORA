package com.presentplus.app.core.database

import android.content.Context
import androidx.room.Room
import com.presentplus.app.core.database.dao.HealthDao
import com.presentplus.app.core.database.dao.KnowledgeFinanceDao
import com.presentplus.app.core.database.dao.PlannerDao
import com.presentplus.app.core.database.dao.SystemAndLifeDao
import com.presentplus.app.core.database.dao.WellbeingDao
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object DatabaseModule {

    @Provides
    @Singleton
    fun provideDatabase(@ApplicationContext context: Context): PresentDatabase {
        return Room.databaseBuilder(
            context,
            PresentDatabase::class.java,
            "present_plus.db"
        ).build()
    }

    @Provides
    fun provideWellbeingDao(db: PresentDatabase): WellbeingDao = db.wellbeingDao()

    @Provides
    fun providePlannerDao(db: PresentDatabase): PlannerDao = db.plannerDao()

    @Provides
    fun provideKnowledgeFinanceDao(db: PresentDatabase): KnowledgeFinanceDao = db.knowledgeFinanceDao()

    @Provides
    fun provideHealthDao(db: PresentDatabase): HealthDao = db.healthDao()

    @Provides
    fun provideSystemAndLifeDao(db: PresentDatabase): SystemAndLifeDao = db.systemAndLifeDao()
}
