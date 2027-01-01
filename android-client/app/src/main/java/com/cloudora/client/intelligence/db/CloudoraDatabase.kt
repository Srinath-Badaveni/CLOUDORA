package com.cloudora.client.intelligence.db

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Entity(tableName = "capsule_local")
data class CapsuleLocalEntity(
    @PrimaryKey val id: String,
    val ownerUserId: String,
    val title: String,
    val capsuleType: String, // DAILY | MONTHLY | YEARLY | EVENT | TRAVEL | PEOPLE | FUTURE | LIFE_ARCHIVE | PERSONAL | FUTURE_SELF | FAMILY | FRIENDS | COLLABORATIVE
    val state: String,       // DISCOVERED | GROUPED | GENERATED | DRAFT | SEALED | ELIGIBLE | OPENED | REVOKED | EXPIRED
    val encryptedPayload: String,
    val wrappedCapsuleKey: String,
    val periodKey: String = "",
    val dedupKey: String = "",
    val relevanceScore: Double = 0.0,
    val mediaCount: Int = 0,
    val isAutomatic: Boolean = false,
    val version: Long = 1L,
    val isDeleted: Boolean = false,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(tableName = "capsule_attachments")
data class CapsuleAttachmentEntity(
    @PrimaryKey val id: String,
    val capsuleId: String,
    val fileId: String,
    val mimeType: String,
    val attachmentKind: String, // PHOTO | VIDEO | VOICE_NOTE | DOCUMENT
    val encryptedSize: Long,
    val wrappedAttachmentKey: String,
    val localUri: String = "",
    val createdAtMs: Long,
)

@Entity(tableName = "capsule_unlock_conditions")
data class CapsuleUnlockConditionEntity(
    @PrimaryKey val id: String,
    val capsuleId: String,
    val conditionType: String, // DATE | LOCATION | MILESTONE
    val unlockAtMs: Long = 0L,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val radiusMeters: Double = 150.0,
    val milestoneKey: String = "",
    val satisfied: Boolean = false,
    val satisfiedAtMs: Long = 0L,
)

@Entity(tableName = "life_places")
data class LifePlaceEntity(
    @PrimaryKey val id: String,
    val name: String,
    val latitude: Double,
    val longitude: Double,
    val mediaCount: Int = 0,
    val encryptedJournal: String = "",
    val version: Long = 1L,
    val isDeleted: Boolean = false,
    val updatedAtMs: Long,
)

@Entity(tableName = "life_trips")
data class LifeTripEntity(
    @PrimaryKey val id: String,
    val title: String,
    val startMs: Long,
    val endMs: Long,
    val placeIdsJson: String = "[]",
    val confirmed: Boolean = false,
    val suggestedBySystem: Boolean = true,
    val version: Long = 1L,
    val isDeleted: Boolean = false,
    val updatedAtMs: Long,
)

@Entity(tableName = "media_geo_index")
data class MediaGeoIndexEntity(
    @PrimaryKey val mediaId: String,
    val latitude: Double,
    val longitude: Double,
    val capturedAtMs: Long,
    val placeId: String = "",
    val tripId: String = "",
    val indexedAtMs: Long,
)

@Entity(tableName = "timeline_events")
data class TimelineEventEntity(
    @PrimaryKey val eventId: String,
    val entityId: String,
    val entityType: String,
    val module: String,
    val eventType: String,
    val occurredAtMs: Long,
    val version: Long = 1L,
    val isDeleted: Boolean = false,
    val encryptedPayload: String = "",
    val publicSummary: String = "",
)

@Entity(tableName = "agent_sessions")
data class AgentSessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(tableName = "agent_action_queue")
data class AgentActionQueueEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val namespace: String,
    val actionName: String,
    val paramsJson: String,
    val requiresApproval: Boolean,
    val status: String, // PROPOSED | APPROVED | REJECTED | EXECUTED | FAILED
    val idempotencyKey: String,
    val resultJson: String = "",
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Entity(tableName = "agent_memory_index")
data class AgentMemoryIndexEntity(
    @PrimaryKey val id: String,
    val entityId: String,
    val entityType: String,
    val relation: String,
    val targetId: String,
    val encryptedSummary: String,
    val embeddingLocalJson: String = "[]",
    val updatedAtMs: Long,
)

@Entity(tableName = "sync_outbox")
data class SyncOutboxEntity(
    @PrimaryKey val eventId: String,
    val entityId: String,
    val entityType: String,
    val module: String,
    val eventType: String,
    val occurredAtMs: Long,
    val version: Long,
    val isDeleted: Boolean,
    val idempotencyKey: String,
    val encryptedPayload: String,
    val publicSummary: String,
    val synced: Boolean = false,
    val createdAtMs: Long,
)

@Entity(tableName = "sync_inbox")
data class SyncInboxEntity(
    @PrimaryKey val eventId: String,
    val entityId: String,
    val entityType: String,
    val module: String,
    val eventType: String,
    val occurredAtMs: Long,
    val version: Long,
    val isDeleted: Boolean,
    val encryptedPayload: String,
    val publicSummary: String,
    val receivedAtMs: Long,
)

@Dao
interface CapsuleDao {
    @Query("SELECT * FROM capsule_local WHERE isDeleted = 0 ORDER BY updatedAtMs DESC")
    suspend fun listActive(): List<CapsuleLocalEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCapsule(item: CapsuleLocalEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAttachment(att: CapsuleAttachmentEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCondition(cond: CapsuleUnlockConditionEntity)

    @Query("SELECT * FROM capsule_attachments WHERE capsuleId = :capsuleId")
    suspend fun attachmentsFor(capsuleId: String): List<CapsuleAttachmentEntity>

    @Query("SELECT * FROM capsule_unlock_conditions WHERE capsuleId = :capsuleId")
    suspend fun conditionsFor(capsuleId: String): List<CapsuleUnlockConditionEntity>
}

@Dao
interface LifeMapDao {
    @Query("SELECT * FROM life_places WHERE isDeleted = 0 ORDER BY updatedAtMs DESC")
    suspend fun listPlaces(): List<LifePlaceEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertPlace(place: LifePlaceEntity)

    @Query("SELECT * FROM life_trips WHERE isDeleted = 0 ORDER BY startMs DESC")
    suspend fun listTrips(): List<LifeTripEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTrip(trip: LifeTripEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMediaGeo(item: MediaGeoIndexEntity)

    @Query("SELECT * FROM media_geo_index ORDER BY capturedAtMs DESC LIMIT :limit")
    suspend fun listRecentGeo(limit: Int = 500): List<MediaGeoIndexEntity>
}

@Dao
interface TimelineSyncDao {
    @Query("SELECT * FROM timeline_events WHERE isDeleted = 0 ORDER BY occurredAtMs DESC LIMIT :limit")
    suspend fun listEvents(limit: Int = 200): List<TimelineEventEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTimelineEvent(ev: TimelineEventEntity)

    @Query("SELECT * FROM sync_outbox WHERE synced = 0 ORDER BY createdAtMs ASC LIMIT 100")
    suspend fun pendingOutbox(): List<SyncOutboxEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun enqueueOutbox(ev: SyncOutboxEntity)

    @Query("UPDATE sync_outbox SET synced = 1 WHERE eventId IN (:ids)")
    suspend fun markOutboxSynced(ids: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertInbox(ev: SyncInboxEntity)
}

@Dao
interface PersonalAgentDao {
    @Query("SELECT * FROM agent_sessions ORDER BY updatedAtMs DESC")
    suspend fun listSessions(): List<AgentSessionEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertSession(session: AgentSessionEntity)

    @Query("SELECT * FROM agent_action_queue WHERE status = 'PROPOSED' ORDER BY createdAtMs DESC")
    suspend fun pendingActions(): List<AgentActionQueueEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAction(action: AgentActionQueueEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMemory(memory: AgentMemoryIndexEntity)

    @Query("SELECT * FROM agent_memory_index WHERE entityId = :entityId OR targetId = :entityId ORDER BY updatedAtMs DESC")
    suspend fun memoriesForEntity(entityId: String): List<AgentMemoryIndexEntity>
}

@Database(
    entities = [
        CapsuleLocalEntity::class,
        CapsuleAttachmentEntity::class,
        CapsuleUnlockConditionEntity::class,
        LifePlaceEntity::class,
        LifeTripEntity::class,
        MediaGeoIndexEntity::class,
        TimelineEventEntity::class,
        AgentSessionEntity::class,
        AgentActionQueueEntity::class,
        AgentMemoryIndexEntity::class,
        SyncOutboxEntity::class,
        SyncInboxEntity::class,
    ],
    version = 2,
    exportSchema = false,
)
abstract class CloudoraDatabase : RoomDatabase() {
    abstract fun capsuleDao(): CapsuleDao
    abstract fun lifeMapDao(): LifeMapDao
    abstract fun timelineSyncDao(): TimelineSyncDao
    abstract fun personalAgentDao(): PersonalAgentDao

    companion object {
        @Volatile
        private var INSTANCE: CloudoraDatabase? = null

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE capsule_local ADD COLUMN periodKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE capsule_local ADD COLUMN dedupKey TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE capsule_local ADD COLUMN relevanceScore REAL NOT NULL DEFAULT 0.0")
                db.execSQL("ALTER TABLE capsule_local ADD COLUMN mediaCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE capsule_local ADD COLUMN isAutomatic INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun getInstance(context: Context): CloudoraDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CloudoraDatabase::class.java,
                    "cloudora_3.db",
                )
                    .addMigrations(MIGRATION_1_2)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
