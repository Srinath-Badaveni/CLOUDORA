package com.presentplus.app.data.di

import com.presentplus.app.data.repository.BackupRepositoryImpl
import com.presentplus.app.data.repository.FinanceRepositoryImpl
import com.presentplus.app.data.repository.HealthRepositoryImpl
import com.presentplus.app.data.repository.KnowledgeRepositoryImpl
import com.presentplus.app.data.repository.LifeAndSystemRepositoryImpl
import com.presentplus.app.data.repository.PlannerRepositoryImpl
import com.presentplus.app.data.repository.UpdateRepositoryImpl
import com.presentplus.app.data.repository.WellbeingRepositoryImpl
import com.presentplus.app.domain.repository.BackupRepository
import com.presentplus.app.domain.repository.FinanceRepository
import com.presentplus.app.domain.repository.HealthRepository
import com.presentplus.app.domain.repository.KnowledgeRepository
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import com.presentplus.app.domain.repository.PlannerRepository
import com.presentplus.app.domain.repository.UpdateRepository
import com.presentplus.app.domain.repository.WellbeingRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class DataModule {

    @Binds
    @Singleton
    abstract fun bindWellbeingRepository(impl: WellbeingRepositoryImpl): WellbeingRepository

    @Binds
    @Singleton
    abstract fun bindPlannerRepository(impl: PlannerRepositoryImpl): PlannerRepository

    @Binds
    @Singleton
    abstract fun bindFinanceRepository(impl: FinanceRepositoryImpl): FinanceRepository

    @Binds
    @Singleton
    abstract fun bindHealthRepository(impl: HealthRepositoryImpl): HealthRepository

    @Binds
    @Singleton
    abstract fun bindKnowledgeRepository(impl: KnowledgeRepositoryImpl): KnowledgeRepository

    @Binds
    @Singleton
    abstract fun bindLifeAndSystemRepository(impl: LifeAndSystemRepositoryImpl): LifeAndSystemRepository

    @Binds
    @Singleton
    abstract fun bindBackupRepository(impl: BackupRepositoryImpl): BackupRepository

    @Binds
    @Singleton
    abstract fun bindUpdateRepository(impl: UpdateRepositoryImpl): UpdateRepository
}
