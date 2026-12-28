package com.presentplus.app.data.repository

import com.presentplus.app.core.database.dao.KnowledgeFinanceDao
import com.presentplus.app.core.database.dao.SystemAndLifeDao
import com.presentplus.app.core.database.entity.CareerApplicationEntity
import com.presentplus.app.core.database.entity.NoteEntity
import com.presentplus.app.core.database.entity.StudyProgressEntity
import com.presentplus.app.domain.model.CareerApplication
import com.presentplus.app.domain.model.Note
import com.presentplus.app.domain.model.StudyProgress
import com.presentplus.app.domain.repository.KnowledgeRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class KnowledgeRepositoryImpl @Inject constructor(
    private val kfDao: KnowledgeFinanceDao,
    private val sysDao: SystemAndLifeDao
) : KnowledgeRepository {

    override fun observeNotes(): Flow<List<Note>> =
        kfDao.observeNotes().map { list -> list.map { it.toDomain() } }

    override fun searchNotes(query: String): Flow<List<Note>> =
        kfDao.searchNotes(query).map { list -> list.map { it.toDomain() } }

    override suspend fun saveNote(note: Note): Long =
        kfDao.insertNote(
            NoteEntity(
                id = note.id,
                title = note.title,
                content = note.content,
                noteType = note.noteType,
                folder = note.folder,
                isPinned = note.isPinned,
                isEncrypted = note.isEncrypted,
                createdAt = note.createdAt,
                updatedAt = System.currentTimeMillis()
            )
        )

    override suspend fun togglePin(note: Note) {
        saveNote(note.copy(isPinned = !note.isPinned))
    }

    override suspend fun deleteNote(note: Note) {
        kfDao.deleteNote(
            NoteEntity(
                id = note.id,
                title = note.title,
                content = note.content,
                noteType = note.noteType,
                folder = note.folder,
                isPinned = note.isPinned,
                isEncrypted = note.isEncrypted,
                createdAt = note.createdAt,
                updatedAt = note.updatedAt
            )
        )
    }

    override fun observeStudyProgress(): Flow<List<StudyProgress>> =
        sysDao.observeStudyProgress().map { list ->
            list.map {
                StudyProgress(
                    id = it.id,
                    subject = it.subject,
                    topic = it.topic,
                    totalMinutes = it.totalMinutes,
                    flashcardsCount = it.flashcardsCount,
                    masteryPercent = it.masteryPercent,
                    lastStudiedAt = it.lastStudiedAt
                )
            }
        }

    override suspend fun saveStudyProgress(progress: StudyProgress) {
        sysDao.upsertStudyProgress(
            StudyProgressEntity(
                id = progress.id,
                subject = progress.subject,
                topic = progress.topic,
                totalMinutes = progress.totalMinutes,
                flashcardsCount = progress.flashcardsCount,
                masteryPercent = progress.masteryPercent,
                lastStudiedAt = System.currentTimeMillis()
            )
        )
    }

    override suspend fun deleteStudyProgress(progress: StudyProgress) {
        sysDao.deleteStudyProgress(
            StudyProgressEntity(
                id = progress.id,
                subject = progress.subject,
                topic = progress.topic,
                totalMinutes = progress.totalMinutes,
                flashcardsCount = progress.flashcardsCount,
                masteryPercent = progress.masteryPercent,
                lastStudiedAt = progress.lastStudiedAt
            )
        )
    }

    override fun observeCareerApplications(): Flow<List<CareerApplication>> =
        sysDao.observeCareerApplications().map { list ->
            list.map {
                CareerApplication(
                    id = it.id,
                    company = it.company,
                    role = it.role,
                    status = it.status,
                    appliedDateIso = it.appliedDateIso,
                    notes = it.notes,
                    nextFollowUpIso = it.nextFollowUpIso
                )
            }
        }

    override suspend fun saveCareerApplication(app: CareerApplication) {
        sysDao.upsertCareerApplication(
            CareerApplicationEntity(
                id = app.id,
                company = app.company,
                role = app.role,
                status = app.status,
                appliedDateIso = app.appliedDateIso,
                notes = app.notes,
                nextFollowUpIso = app.nextFollowUpIso
            )
        )
    }

    override suspend fun deleteCareerApplication(app: CareerApplication) {
        sysDao.deleteCareerApplication(
            CareerApplicationEntity(
                id = app.id,
                company = app.company,
                role = app.role,
                status = app.status,
                appliedDateIso = app.appliedDateIso,
                notes = app.notes,
                nextFollowUpIso = app.nextFollowUpIso
            )
        )
    }

    private fun NoteEntity.toDomain() = Note(
        id = id,
        title = title,
        content = content,
        noteType = noteType,
        folder = folder,
        isPinned = isPinned,
        isEncrypted = isEncrypted,
        createdAt = createdAt,
        updatedAt = updatedAt
    )
}
