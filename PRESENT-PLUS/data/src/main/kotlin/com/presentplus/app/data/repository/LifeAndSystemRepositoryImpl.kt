package com.presentplus.app.data.repository

import com.presentplus.app.core.database.dao.SystemAndLifeDao
import com.presentplus.app.core.database.entity.AchievementEntity
import com.presentplus.app.core.database.entity.AutomationRuleEntity
import com.presentplus.app.core.database.entity.TravelRecordEntity
import com.presentplus.app.core.database.entity.VaultItemEntity
import com.presentplus.app.core.security.CryptoManager
import com.presentplus.app.domain.model.Achievement
import com.presentplus.app.domain.model.AutomationRule
import com.presentplus.app.domain.model.TravelRecord
import com.presentplus.app.domain.model.VaultItem
import com.presentplus.app.domain.repository.LifeAndSystemRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LifeAndSystemRepositoryImpl @Inject constructor(
    private val dao: SystemAndLifeDao,
    private val cryptoManager: CryptoManager
) : LifeAndSystemRepository {

    private val json = Json { ignoreUnknownKeys = true }

    override fun observeVaultItems(): Flow<List<VaultItem>> =
        dao.observeVaultItems().map { list ->
            list.map { entity ->
                val decrypted = runCatching {
                    cryptoManager.decryptWithKeystore(entity.encryptedPayload)
                }.getOrDefault("[Unable to decrypt]")
                VaultItem(
                    id = entity.id,
                    title = entity.title,
                    itemType = entity.itemType,
                    plainContent = decrypted,
                    createdAt = entity.createdAt,
                    updatedAt = entity.updatedAt
                )
            }
        }

    override suspend fun saveVaultItem(title: String, itemType: String, plainContent: String) {
        val encrypted = cryptoManager.encryptWithKeystore(plainContent)
        dao.insertVaultItem(
            VaultItemEntity(
                title = title,
                itemType = itemType,
                encryptedPayload = encrypted
            )
        )
    }

    override suspend fun deleteVaultItem(id: Long) {
        dao.deleteVaultItem(VaultItemEntity(id = id, title = "", itemType = "", encryptedPayload = ""))
    }

    override fun observeAchievements(): Flow<List<Achievement>> =
        dao.observeAchievements().map { list ->
            list.map {
                Achievement(
                    id = it.id,
                    code = it.code,
                    title = it.title,
                    description = it.description,
                    category = it.category,
                    targetValue = it.targetValue,
                    currentValue = it.currentValue,
                    isUnlocked = it.isUnlocked,
                    unlockedAt = it.unlockedAt
                )
            }
        }

    override suspend fun ensureDefaultAchievements() {
        val defaults = listOf(
            AchievementEntity(code = "FIRST_TASK", title = "First Step", description = "Complete your first task", category = "Planner", targetValue = 1),
            AchievementEntity(code = "FOCUS_SPARK", title = "Deep Presence", description = "Complete 3 focus sessions", category = "Focus", targetValue = 3),
            AchievementEntity(code = "HYDRATION_HERO", title = "Hydration Hero", description = "Log water 5 times", category = "Health", targetValue = 5),
            AchievementEntity(code = "HABIT_STREAK", title = "Steady Rhythm", description = "Check in a habit 7 times", category = "Habits", targetValue = 7),
            AchievementEntity(code = "MONEY_MINDFUL", title = "Money Mindful", description = "Record 5 financial entries", category = "Finance", targetValue = 5),
            AchievementEntity(code = "VAULT_GUARDIAN", title = "Offline Guardian", description = "Secure an item in the encrypted Vault", category = "Security", targetValue = 1),
            AchievementEntity(code = "NOTE_ARCHITECT", title = "Knowledge Builder", description = "Write 5 personal notes", category = "Knowledge", targetValue = 5)
        )
        dao.insertAchievementsIgnore(defaults)
    }

    override suspend fun incrementAchievement(code: String, delta: Int) {
        ensureDefaultAchievements()
        val existing = dao.getAchievementByCode(code) ?: return
        if (existing.isUnlocked) return
        val nextVal = (existing.currentValue + delta).coerceAtMost(existing.targetValue)
        val unlocked = nextVal >= existing.targetValue
        dao.upsertAchievement(
            existing.copy(
                currentValue = nextVal,
                isUnlocked = unlocked,
                unlockedAt = if (unlocked) System.currentTimeMillis() else null
            )
        )
    }

    override fun observeAutomationRules(): Flow<List<AutomationRule>> =
        dao.observeAutomationRules().map { list ->
            list.map {
                AutomationRule(
                    id = it.id,
                    name = it.name,
                    triggerType = it.triggerType,
                    triggerValue = it.triggerValue,
                    actionType = it.actionType,
                    actionValue = it.actionValue,
                    isEnabled = it.isEnabled,
                    lastTriggeredAt = it.lastTriggeredAt
                )
            }
        }

    override suspend fun saveAutomationRule(rule: AutomationRule) {
        dao.upsertAutomationRule(
            AutomationRuleEntity(
                id = rule.id,
                name = rule.name,
                triggerType = rule.triggerType,
                triggerValue = rule.triggerValue,
                actionType = rule.actionType,
                actionValue = rule.actionValue,
                isEnabled = rule.isEnabled,
                lastTriggeredAt = rule.lastTriggeredAt
            )
        )
    }

    override suspend fun toggleAutomationRule(rule: AutomationRule) {
        saveAutomationRule(rule.copy(isEnabled = !rule.isEnabled))
    }

    override suspend fun deleteAutomationRule(rule: AutomationRule) {
        dao.deleteAutomationRule(
            AutomationRuleEntity(
                id = rule.id,
                name = rule.name,
                triggerType = rule.triggerType,
                triggerValue = rule.triggerValue,
                actionType = rule.actionType,
                actionValue = rule.actionValue,
                isEnabled = rule.isEnabled,
                lastTriggeredAt = rule.lastTriggeredAt
            )
        )
    }

    override fun observeTravelRecords(): Flow<List<TravelRecord>> =
        dao.observeTravelRecords().map { list ->
            list.map {
                val packing = runCatching {
                    json.decodeFromString<List<String>>(it.packingListJson)
                }.getOrDefault(emptyList())
                TravelRecord(
                    id = it.id,
                    tripName = it.tripName,
                    destination = it.destination,
                    startDateIso = it.startDateIso,
                    endDateIso = it.endDateIso,
                    packingItems = packing,
                    itineraryNotes = it.itineraryNotes,
                    budgetAmount = it.budgetAmount
                )
            }
        }

    override suspend fun saveTravelRecord(record: TravelRecord) {
        dao.upsertTravelRecord(
            TravelRecordEntity(
                id = record.id,
                tripName = record.tripName,
                destination = record.destination,
                startDateIso = record.startDateIso,
                endDateIso = record.endDateIso,
                packingListJson = json.encodeToString(record.packingItems),
                itineraryNotes = record.itineraryNotes,
                budgetAmount = record.budgetAmount
            )
        )
    }

    override suspend fun deleteTravelRecord(record: TravelRecord) {
        dao.deleteTravelRecord(
            TravelRecordEntity(
                id = record.id,
                tripName = record.tripName,
                destination = record.destination,
                startDateIso = record.startDateIso,
                endDateIso = record.endDateIso
            )
        )
    }
}
