package com.presentplus.app.core.datastore

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.presentDataStore: DataStore<Preferences> by preferencesDataStore(name = "present_plus_prefs")

data class AppPreferences(
    val themeMode: String = "SYSTEM",
    val displayName: String = "Friend",
    val currencyCode: String = "USD",
    val batteryOptimizationEnabled: Boolean = true,
    val biometricLockEnabled: Boolean = false,
    val vaultPinHash: String = "",
    val onboardingCompleted: Boolean = false,
    val showScreenTimeCard: Boolean = true,
    val showFocusCard: Boolean = true,
    val showRemindersCard: Boolean = true,
    val showQuickActionsCard: Boolean = true,
    val showRecentActivityCard: Boolean = true,
    val dailyWaterGoalMl: Int = 2500,
    val dailyStepGoal: Int = 8000,
    val activeFocusEndMillis: Long = 0L,
    val activeFocusLabel: String = "",
    // Update Center preferences
    val updateChannel: String = "STABLE",
    val updateNotificationsEnabled: Boolean = true,
    val notifyStableUpdates: Boolean = true,
    val notifySecurityUpdates: Boolean = true,
    val notifyCriticalFixes: Boolean = true,
    val notifyAfterUpdate: Boolean = true,
    val scheduledUpdateChecksEnabled: Boolean = false,
    val lastUpdateCheckMillis: Long = 0L,
    val cachedReleaseManifestJson: String = "",
    val lastNotifiedVersion: String = "",
    val lastSeenAppVersionCode: Int = 0
)

@Singleton
class PresentPreferencesDataSource @Inject constructor(
    private val dataStore: DataStore<Preferences>
) {
    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val DISPLAY_NAME = stringPreferencesKey("display_name")
        val CURRENCY_CODE = stringPreferencesKey("currency_code")
        val BATTERY_OPT = booleanPreferencesKey("battery_optimization")
        val BIOMETRIC_LOCK = booleanPreferencesKey("biometric_lock")
        val VAULT_PIN_HASH = stringPreferencesKey("vault_pin_hash")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding_done")
        val SHOW_SCREEN_TIME = booleanPreferencesKey("show_screen_time")
        val SHOW_FOCUS = booleanPreferencesKey("show_focus")
        val SHOW_REMINDERS = booleanPreferencesKey("show_reminders")
        val SHOW_QUICK_ACTIONS = booleanPreferencesKey("show_quick_actions")
        val SHOW_RECENT = booleanPreferencesKey("show_recent")
        val WATER_GOAL_ML = intPreferencesKey("water_goal_ml")
        val STEP_GOAL = intPreferencesKey("step_goal")
        val ACTIVE_FOCUS_END = longPreferencesKey("active_focus_end")
        val ACTIVE_FOCUS_LABEL = stringPreferencesKey("active_focus_label")

        val UPDATE_CHANNEL = stringPreferencesKey("update_channel")
        val UPDATE_NOTIFS_ENABLED = booleanPreferencesKey("update_notifs_enabled")
        val NOTIFY_STABLE = booleanPreferencesKey("notify_stable")
        val NOTIFY_SECURITY = booleanPreferencesKey("notify_security")
        val NOTIFY_CRITICAL = booleanPreferencesKey("notify_critical")
        val NOTIFY_AFTER_UPDATE = booleanPreferencesKey("notify_after_update")
        val SCHEDULED_UPDATE_CHECKS = booleanPreferencesKey("scheduled_update_checks")
        val LAST_UPDATE_CHECK = longPreferencesKey("last_update_check")
        val CACHED_RELEASE_JSON = stringPreferencesKey("cached_release_json")
        val LAST_NOTIFIED_VERSION = stringPreferencesKey("last_notified_version")
        val LAST_SEEN_VERSION_CODE = intPreferencesKey("last_seen_version_code")
    }

    val preferences: Flow<AppPreferences> = dataStore.data.map { prefs ->
        AppPreferences(
            themeMode = prefs[Keys.THEME_MODE] ?: "SYSTEM",
            displayName = prefs[Keys.DISPLAY_NAME] ?: "Friend",
            currencyCode = prefs[Keys.CURRENCY_CODE] ?: "USD",
            batteryOptimizationEnabled = prefs[Keys.BATTERY_OPT] ?: true,
            biometricLockEnabled = prefs[Keys.BIOMETRIC_LOCK] ?: false,
            vaultPinHash = prefs[Keys.VAULT_PIN_HASH] ?: "",
            onboardingCompleted = prefs[Keys.ONBOARDING_DONE] ?: false,
            showScreenTimeCard = prefs[Keys.SHOW_SCREEN_TIME] ?: true,
            showFocusCard = prefs[Keys.SHOW_FOCUS] ?: true,
            showRemindersCard = prefs[Keys.SHOW_REMINDERS] ?: true,
            showQuickActionsCard = prefs[Keys.SHOW_QUICK_ACTIONS] ?: true,
            showRecentActivityCard = prefs[Keys.SHOW_RECENT] ?: true,
            dailyWaterGoalMl = prefs[Keys.WATER_GOAL_ML] ?: 2500,
            dailyStepGoal = prefs[Keys.STEP_GOAL] ?: 8000,
            activeFocusEndMillis = prefs[Keys.ACTIVE_FOCUS_END] ?: 0L,
            activeFocusLabel = prefs[Keys.ACTIVE_FOCUS_LABEL] ?: "",
            updateChannel = prefs[Keys.UPDATE_CHANNEL] ?: "STABLE",
            updateNotificationsEnabled = prefs[Keys.UPDATE_NOTIFS_ENABLED] ?: true,
            notifyStableUpdates = prefs[Keys.NOTIFY_STABLE] ?: true,
            notifySecurityUpdates = prefs[Keys.NOTIFY_SECURITY] ?: true,
            notifyCriticalFixes = prefs[Keys.NOTIFY_CRITICAL] ?: true,
            notifyAfterUpdate = prefs[Keys.NOTIFY_AFTER_UPDATE] ?: true,
            scheduledUpdateChecksEnabled = prefs[Keys.SCHEDULED_UPDATE_CHECKS] ?: false,
            lastUpdateCheckMillis = prefs[Keys.LAST_UPDATE_CHECK] ?: 0L,
            cachedReleaseManifestJson = prefs[Keys.CACHED_RELEASE_JSON] ?: "",
            lastNotifiedVersion = prefs[Keys.LAST_NOTIFIED_VERSION] ?: "",
            lastSeenAppVersionCode = prefs[Keys.LAST_SEEN_VERSION_CODE] ?: 0
        )
    }

    suspend fun setThemeMode(mode: String) { dataStore.edit { it[Keys.THEME_MODE] = mode } }
    suspend fun setDisplayName(name: String) { dataStore.edit { it[Keys.DISPLAY_NAME] = name } }
    suspend fun setCurrencyCode(code: String) { dataStore.edit { it[Keys.CURRENCY_CODE] = code } }
    suspend fun setBatteryOptimization(enabled: Boolean) { dataStore.edit { it[Keys.BATTERY_OPT] = enabled } }
    suspend fun setBiometricLock(enabled: Boolean) { dataStore.edit { it[Keys.BIOMETRIC_LOCK] = enabled } }
    suspend fun setVaultPinHash(hash: String) { dataStore.edit { it[Keys.VAULT_PIN_HASH] = hash } }
    suspend fun setOnboardingCompleted(done: Boolean) { dataStore.edit { it[Keys.ONBOARDING_DONE] = done } }

    suspend fun setDashboardCardVisibility(
        screenTime: Boolean? = null,
        focus: Boolean? = null,
        reminders: Boolean? = null,
        quickActions: Boolean? = null,
        recent: Boolean? = null
    ) {
        dataStore.edit { prefs ->
            screenTime?.let { prefs[Keys.SHOW_SCREEN_TIME] = it }
            focus?.let { prefs[Keys.SHOW_FOCUS] = it }
            reminders?.let { prefs[Keys.SHOW_REMINDERS] = it }
            quickActions?.let { prefs[Keys.SHOW_QUICK_ACTIONS] = it }
            recent?.let { prefs[Keys.SHOW_RECENT] = it }
        }
    }

    suspend fun setHealthGoals(waterMl: Int, steps: Int) {
        dataStore.edit {
            it[Keys.WATER_GOAL_ML] = waterMl
            it[Keys.STEP_GOAL] = steps
        }
    }

    suspend fun setActiveFocus(endMillis: Long, label: String) {
        dataStore.edit {
            it[Keys.ACTIVE_FOCUS_END] = endMillis
            it[Keys.ACTIVE_FOCUS_LABEL] = label
        }
    }

    suspend fun setUpdateChannel(channel: String) { dataStore.edit { it[Keys.UPDATE_CHANNEL] = channel } }

    suspend fun setUpdateNotificationPrefs(
        masterEnabled: Boolean? = null,
        stable: Boolean? = null,
        security: Boolean? = null,
        critical: Boolean? = null,
        afterUpdate: Boolean? = null,
        scheduledChecks: Boolean? = null
    ) {
        dataStore.edit { prefs ->
            masterEnabled?.let { prefs[Keys.UPDATE_NOTIFS_ENABLED] = it }
            stable?.let { prefs[Keys.NOTIFY_STABLE] = it }
            security?.let { prefs[Keys.NOTIFY_SECURITY] = it }
            critical?.let { prefs[Keys.NOTIFY_CRITICAL] = it }
            afterUpdate?.let { prefs[Keys.NOTIFY_AFTER_UPDATE] = it }
            scheduledChecks?.let { prefs[Keys.SCHEDULED_UPDATE_CHECKS] = it }
        }
    }

    suspend fun cacheLatestRelease(manifestJson: String, checkedAtMillis: Long) {
        dataStore.edit {
            it[Keys.CACHED_RELEASE_JSON] = manifestJson
            it[Keys.LAST_UPDATE_CHECK] = checkedAtMillis
        }
    }

    suspend fun setLastNotifiedVersion(version: String) { dataStore.edit { it[Keys.LAST_NOTIFIED_VERSION] = version } }
    suspend fun setLastSeenAppVersionCode(code: Int) { dataStore.edit { it[Keys.LAST_SEEN_VERSION_CODE] = code } }
}

@Module
@InstallIn(SingletonComponent::class)
object DataStoreModule {
    @Provides
    @Singleton
    fun providePreferencesDataStore(@ApplicationContext context: Context): DataStore<Preferences> =
        context.presentDataStore
}
