package com.presentplus.app.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Verified
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.presentplus.app.core.common.DateTimeUtils
import com.presentplus.app.core.common.Formatters
import com.presentplus.app.core.datastore.AppPreferences
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.designsystem.components.PresentCard
import com.presentplus.app.core.designsystem.components.PresentPrimaryButton
import com.presentplus.app.core.designsystem.components.PresentProgressBar
import com.presentplus.app.core.designsystem.components.PresentSecondaryButton
import com.presentplus.app.core.designsystem.components.PresentSectionHeader
import com.presentplus.app.core.designsystem.components.PresentStatusBadge
import com.presentplus.app.core.designsystem.components.PresentTopBar
import com.presentplus.app.core.designsystem.theme.PresentSpacing
import com.presentplus.app.core.designsystem.theme.PresentTheme
import com.presentplus.app.core.notifications.UpdateCheckWorker
import com.presentplus.app.domain.model.ReleaseManifest
import com.presentplus.app.domain.model.SemVer
import com.presentplus.app.domain.model.UpdateChannel
import com.presentplus.app.domain.repository.UpdateRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

enum class VerificationStatus {
    NONE, VERIFYING, VERIFIED, FAILED
}

data class UpdateCenterUiState(
    val installedVersion: String = "1.0.0",
    val installedVersionCode: Int = 1,
    val dbSchemaVersion: Int = 1,
    val preferences: AppPreferences = AppPreferences(),
    val latestRelease: ReleaseManifest? = null,
    val versionHistory: List<ReleaseManifest> = emptyList(),
    val isChecking: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadProgress: Float = 0f,
    val verificationStatus: VerificationStatus = VerificationStatus.NONE,
    val downloadedApk: File? = null,
    val statusMessage: String? = null
) {
    val isUpdateAvailable: Boolean
        get() = latestRelease?.let { SemVer.isNewer(it.version, installedVersion) } == true
}

@HiltViewModel
class UpdateCenterViewModel @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val updateRepository: UpdateRepository,
    private val prefsDataSource: PresentPreferencesDataSource
) : ViewModel() {

    private val latestRelease = MutableStateFlow<ReleaseManifest?>(null)
    private val isChecking = MutableStateFlow(false)
    private val isDownloading = MutableStateFlow(false)
    private val downloadProgress = MutableStateFlow(0f)
    private val verificationStatus = MutableStateFlow(VerificationStatus.NONE)
    private val downloadedApk = MutableStateFlow<File?>(null)
    private val statusMessage = MutableStateFlow<String?>(null)

    val uiState: StateFlow<UpdateCenterUiState> = combine(
        prefsDataSource.preferences,
        latestRelease,
        isChecking,
        isDownloading,
        downloadProgress,
        verificationStatus,
        downloadedApk,
        statusMessage
    ) { values ->
        val prefs = values[0] as AppPreferences
        UpdateCenterUiState(
            installedVersion = updateRepository.getInstalledVersionName(),
            installedVersionCode = updateRepository.getInstalledVersionCode(),
            dbSchemaVersion = updateRepository.getDatabaseSchemaVersion(),
            preferences = prefs,
            latestRelease = values[1] as ReleaseManifest?,
            versionHistory = updateRepository.getVersionHistory(),
            isChecking = values[2] as Boolean,
            isDownloading = values[3] as Boolean,
            downloadProgress = values[4] as Float,
            verificationStatus = values[5] as VerificationStatus,
            downloadedApk = values[6] as File?,
            statusMessage = values[7] as String?
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UpdateCenterUiState())

    init {
        viewModelScope.launch {
            latestRelease.value = updateRepository.getCachedRelease()
        }
    }

    fun checkForUpdates() {
        if (isChecking.value) return
        viewModelScope.launch {
            isChecking.value = true
            statusMessage.value = null
            val channel = runCatching {
                UpdateChannel.valueOf(uiState.value.preferences.updateChannel)
            }.getOrDefault(UpdateChannel.STABLE)

            updateRepository.checkForUpdates(channel).fold(
                onSuccess = { release ->
                    latestRelease.value = release
                    statusMessage.value = if (release != null && SemVer.isNewer(release.version, uiState.value.installedVersion)) {
                        "Update v${release.version} is available."
                    } else {
                        "You are on the latest ${channel.label} version."
                    }
                },
                onFailure = { err ->
                    statusMessage.value = "Check failed (offline or no releases published yet): ${err.message}"
                }
            )
            isChecking.value = false
        }
    }

    fun downloadAndVerify() {
        val release = latestRelease.value ?: return
        if (isDownloading.value) return
        viewModelScope.launch {
            isDownloading.value = true
            downloadProgress.value = 0f
            verificationStatus.value = VerificationStatus.VERIFYING
            statusMessage.value = "Downloading and verifying SHA-256..."
            updateRepository.downloadAndVerifyApk(release) { p ->
                downloadProgress.value = p
            }.fold(
                onSuccess = { file ->
                    downloadedApk.value = file
                    verificationStatus.value = VerificationStatus.VERIFIED
                    statusMessage.value = "APK verified with SHA-256. Ready to install."
                },
                onFailure = { err ->
                    downloadedApk.value = null
                    verificationStatus.value = VerificationStatus.FAILED
                    statusMessage.value = err.message ?: "Download or verification failed."
                }
            )
            isDownloading.value = false
        }
    }

    fun selectChannel(channel: UpdateChannel) {
        viewModelScope.launch { prefsDataSource.setUpdateChannel(channel.name) }
    }

    fun updateNotificationPref(
        master: Boolean? = null,
        stable: Boolean? = null,
        security: Boolean? = null,
        critical: Boolean? = null,
        afterUpdate: Boolean? = null,
        scheduled: Boolean? = null
    ) {
        viewModelScope.launch {
            prefsDataSource.setUpdateNotificationPrefs(
                masterEnabled = master,
                stable = stable,
                security = security,
                critical = critical,
                afterUpdate = afterUpdate,
                scheduledChecks = scheduled
            )
            if (scheduled != null) {
                UpdateCheckWorker.scheduleIfEnabled(appContext, scheduled)
            }
        }
    }
}

@Composable
fun UpdateCenterScreen(
    onNavigateBack: () -> Unit,
    viewModel: UpdateCenterViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = PresentTheme.colors
    val context = LocalContext.current
    var pendingChannelConfirm by remember { mutableStateOf<UpdateChannel?>(null) }
    var showInstallPermissionDialog by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = colors.background,
        topBar = { PresentTopBar(title = "Update Center", onNavigateBack = onNavigateBack) }
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(PresentSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(PresentSpacing.md)
        ) {
            // Installed Version Card
            item {
                PresentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text("Installed Version", style = MaterialTheme.typography.labelMedium, color = colors.secondaryText)
                            Text(
                                "v${state.installedVersion} (Build ${state.installedVersionCode})",
                                style = MaterialTheme.typography.titleLarge,
                                color = colors.primaryText
                            )
                            Text(
                                "Database Schema v${state.dbSchemaVersion} • Channel: ${state.preferences.updateChannel}",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.secondaryText
                            )
                        }
                        PresentStatusBadge(
                            text = if (state.isUpdateAvailable) "Update Ready" else "Up to Date",
                            color = if (state.isUpdateAvailable) colors.accent else colors.success
                        )
                    }
                    if (state.preferences.lastUpdateCheckMillis > 0L) {
                        Spacer(modifier = Modifier.height(PresentSpacing.xs))
                        Text(
                            "Last checked: ${DateTimeUtils.formatDateTime(state.preferences.lastUpdateCheckMillis)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.secondaryText
                        )
                    }
                    Spacer(modifier = Modifier.height(PresentSpacing.md))
                    PresentPrimaryButton(
                        text = if (state.isChecking) "Checking GitHub Releases..." else "Check for Updates",
                        icon = Icons.Rounded.Refresh,
                        enabled = !state.isChecking && !state.isDownloading,
                        onClick = { viewModel.checkForUpdates() },
                        modifier = Modifier.fillMaxWidth()
                    )
                    state.statusMessage?.let { msg ->
                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                    }
                }
            }

            // Latest Release Card (if available or cached)
            state.latestRelease?.let { release ->
                item {
                    PresentSectionHeader(title = "Latest Release (v${release.version})")
                    Spacer(modifier = Modifier.height(PresentSpacing.sm))
                    PresentCard {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("v${release.version} • ${release.releaseChannel}", style = MaterialTheme.typography.titleMedium, color = colors.primaryText)
                                Text(
                                    "Released ${release.releaseDate}${if (release.apkSizeBytes > 0) " • ${Formatters.formatBytes(release.apkSizeBytes)}" else ""}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.secondaryText
                                )
                            }
                            if (state.verificationStatus == VerificationStatus.VERIFIED) {
                                PresentStatusBadge(text = "SHA-256 Verified", color = colors.success)
                            } else if (state.verificationStatus == VerificationStatus.FAILED) {
                                PresentStatusBadge(text = "Checksum Failed", color = colors.error)
                            }
                        }

                        if (release.includesDbMigration) {
                            Spacer(modifier = Modifier.height(PresentSpacing.sm))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                androidx.compose.material3.Icon(Icons.Rounded.Warning, contentDescription = null, tint = colors.warning)
                                Text(
                                    "  Includes database migration. Export a backup in You → Backup & Restore first.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.warning
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(PresentSpacing.sm))
                        Text(release.whatsNew, style = MaterialTheme.typography.bodyMedium, color = colors.primaryText)

                        if (release.newFeatures.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(PresentSpacing.sm))
                            Text("New Features", style = MaterialTheme.typography.labelLarge, color = colors.primary)
                            release.newFeatures.forEach { f ->
                                Text("• $f", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                        }
                        if (release.bugFixes.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(PresentSpacing.xs))
                            Text("Bug Fixes", style = MaterialTheme.typography.labelLarge, color = colors.secondary)
                            release.bugFixes.forEach { b ->
                                Text("• $b", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                        }
                        if (release.performanceImprovements.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(PresentSpacing.xs))
                            Text("Performance", style = MaterialTheme.typography.labelLarge, color = colors.accent)
                            release.performanceImprovements.forEach { p ->
                                Text("• $p", style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                            }
                        }

                        if (state.isDownloading) {
                            Spacer(modifier = Modifier.height(PresentSpacing.md))
                            PresentProgressBar(progress = state.downloadProgress)
                        }

                        if (state.isUpdateAvailable && release.apkDownloadUrl.isNotBlank()) {
                            Spacer(modifier = Modifier.height(PresentSpacing.md))
                            if (state.downloadedApk == null) {
                                PresentPrimaryButton(
                                    text = if (state.isDownloading) "Downloading..." else "Download & Verify APK",
                                    icon = Icons.Rounded.Download,
                                    enabled = !state.isDownloading,
                                    onClick = { viewModel.downloadAndVerify() },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            } else {
                                PresentPrimaryButton(
                                    text = "Install Verified Update",
                                    icon = Icons.Rounded.InstallMobile,
                                    onClick = {
                                        val apk = state.downloadedApk ?: return@PresentPrimaryButton
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                                            showInstallPermissionDialog = true
                                        } else {
                                            launchOfficialApkInstaller(context, apk)
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
            }

            // Update Channels
            item {
                PresentSectionHeader(title = "Release Channel")
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                PresentCard {
                    Row(horizontalArrangement = Arrangement.spacedBy(PresentSpacing.sm)) {
                        UpdateChannel.entries.forEach { ch ->
                            val selected = state.preferences.updateChannel == ch.name
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    if (ch == UpdateChannel.STABLE) {
                                        viewModel.selectChannel(ch)
                                    } else if (!selected) {
                                        pendingChannelConfirm = ch
                                    }
                                },
                                label = { Text(ch.label) }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(PresentSpacing.xs))
                    val active = runCatching { UpdateChannel.valueOf(state.preferences.updateChannel) }
                        .getOrDefault(UpdateChannel.STABLE)
                    Text(active.description, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                }
            }

            // Update Notification Preferences
            item {
                PresentSectionHeader(title = "Update Preferences")
                Spacer(modifier = Modifier.height(PresentSpacing.sm))
                PresentCard {
                    UpdateToggleRow(
                        title = "Scheduled Background Checks (24h)",
                        subtitle = "Optional WorkManager check; off by default",
                        checked = state.preferences.scheduledUpdateChecksEnabled,
                        onCheckedChange = { viewModel.updateNotificationPref(scheduled = it) }
                    )
                    UpdateToggleRow(
                        title = "Update Notifications",
                        subtitle = "Master switch for update alerts",
                        checked = state.preferences.updateNotificationsEnabled,
                        onCheckedChange = { viewModel.updateNotificationPref(master = it) }
                    )
                    if (state.preferences.updateNotificationsEnabled) {
                        UpdateToggleRow(
                            title = "New Stable Releases",
                            subtitle = "Notify once per new stable version",
                            checked = state.preferences.notifyStableUpdates,
                            onCheckedChange = { viewModel.updateNotificationPref(stable = it) }
                        )
                        UpdateToggleRow(
                            title = "Security Updates",
                            subtitle = "Important offline security patches",
                            checked = state.preferences.notifySecurityUpdates,
                            onCheckedChange = { viewModel.updateNotificationPref(security = it) }
                        )
                        UpdateToggleRow(
                            title = "Critical Bug Fixes",
                            subtitle = "High-priority stability fixes",
                            checked = state.preferences.notifyCriticalFixes,
                            onCheckedChange = { viewModel.updateNotificationPref(critical = it) }
                        )
                        UpdateToggleRow(
                            title = "Post-Update Confirmation",
                            subtitle = "Notify after a successful update",
                            checked = state.preferences.notifyAfterUpdate,
                            onCheckedChange = { viewModel.updateNotificationPref(afterUpdate = it) }
                        )
                    }
                }
            }

            // Version History
            item { PresentSectionHeader(title = "Version History") }
            items(state.versionHistory, key = { it.version }) { item ->
                PresentCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("v${item.version} (Build ${item.versionCode})", style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
                        Text(item.releaseDate, style = MaterialTheme.typography.labelSmall, color = colors.secondaryText)
                    }
                    Spacer(modifier = Modifier.height(PresentSpacing.xs))
                    Text(item.whatsNew, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
                }
            }

            item { Spacer(modifier = Modifier.height(PresentSpacing.xxl)) }
        }
    }

    pendingChannelConfirm?.let { channel ->
        AlertDialog(
            onDismissRequest = { pendingChannelConfirm = null },
            title = { Text("Switch to ${channel.label} Channel?") },
            text = { Text("${channel.description}. Pre-release builds may contain experimental changes. Your local data remains preserved.") },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.selectChannel(channel)
                    pendingChannelConfirm = null
                }) { Text("Switch") }
            },
            dismissButton = {
                TextButton(onClick = { pendingChannelConfirm = null }) { Text("Cancel") }
            }
        )
    }

    if (showInstallPermissionDialog) {
        AlertDialog(
            onDismissRequest = { showInstallPermissionDialog = false },
            title = { Text("Authorize App Installation") },
            text = { Text("Android requires your permission to install verified APK updates from PRESENT+. Tap Open Settings to allow installs from this source.") },
            confirmButton = {
                TextButton(onClick = {
                    showInstallPermissionDialog = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        context.startActivity(intent)
                    }
                }) { Text("Open Settings") }
            },
            dismissButton = {
                TextButton(onClick = { showInstallPermissionDialog = false }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun UpdateToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val colors = PresentTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = PresentSpacing.xs),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.primaryText)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.secondaryText)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

private fun launchOfficialApkInstaller(context: Context, apkFile: File) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}
