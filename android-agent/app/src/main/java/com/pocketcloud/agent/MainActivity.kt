package com.pocketcloud.agent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.pocketcloud.agent.network.AgentStateStore
import com.pocketcloud.agent.network.PocketCloudClient
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.service.AgentForegroundService
import com.pocketcloud.agent.service.BackupWorker
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.transfer.TransferEngine
import com.pocketcloud.agent.ui.*
import com.pocketcloud.agent.ui.components.CloudoraBottomNav
import com.pocketcloud.agent.ui.components.CloudoraBottomSheet
import com.pocketcloud.agent.ui.components.DockWheelItem
import com.pocketcloud.agent.ui.components.SegmentedControl
import com.pocketcloud.agent.ui.components.SegmentedOption
import com.pocketcloud.agent.ui.theme.CloudoraTheme
import com.pocketcloud.agent.ui.theme.ThemePreference
import com.pocketcloud.agent.ui.theme.ThemePreset
import com.pocketcloud.agent.update.AppUpdateDialog
import com.pocketcloud.agent.update.AppUpdateEngine
import com.pocketcloud.agent.update.AppUpdateInstaller
import com.pocketcloud.agent.update.AppUpdatePrefs
import com.pocketcloud.agent.update.UpdateCheckResult
import com.pocketcloud.agent.update.UpdateConfig
import com.pocketcloud.agent.update.UpdateUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private lateinit var credentialStore: CredentialStore
    private lateinit var adapters: Map<String, SafStorageAdapter>
    private lateinit var pairingClient: PocketCloudClient
    private var pendingVolumeKey: String = "internal"

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            if (pendingVolumeKey == "backup_source") {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, flags)
                credentialStore.saveBackupConfig(
                    uri,
                    credentialStore.getBackupTargetVolume(),
                    credentialStore.isBackupEnabled(),
                )
            } else if (pendingVolumeKey == "client_sync_source") {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                contentResolver.takePersistableUriPermission(uri, flags)
                credentialStore.addClientSourceUri(uri)
            } else {
                adapters[pendingVolumeKey]?.persistUri(uri)
            }
            refreshStorageStatuses()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val updateEngine by lazy { AppUpdateEngine(UpdateConfig.fromBuildConfig()) }
    private var updateUiState by mutableStateOf(UpdateUiState())
    private var updateDownloadJob: Job? = null

    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = updateUiState.verifiedApk
        if (apk != null && AppUpdateInstaller.canInstallPackages(this)) {
            updateUiState = updateUiState.copy(needsInstallPermission = false, errorMessage = null)
            installOrRequestPermission(apk)
        }
    }

    private fun checkForAppUpdates(manual: Boolean) {
        if (updateUiState.isChecking) return
        updateUiState = updateUiState.copy(
            isChecking = true,
            statusMessage = if (manual) "Checking GitHub Releases..." else updateUiState.statusMessage,
            errorMessage = null,
        )
        lifecycleScope.launch(Dispatchers.IO) {
            val res = updateEngine.fetchLatestRelease(BuildConfig.VERSION_CODE)
            withContext(Dispatchers.Main) {
                when (res) {
                    is UpdateCheckResult.UpdateAvailable -> {
                        val dismissedVc = AppUpdatePrefs.getDismissedVersionCode(this@MainActivity)
                        val shouldShow = manual || res.release.mandatory || res.release.versionCode != dismissedVc
                        updateUiState = updateUiState.copy(
                            isChecking = false,
                            availableRelease = res.release,
                            showDialog = shouldShow,
                            statusMessage = "Update available: v${res.release.versionName} (${res.release.versionCode})",
                        )
                    }
                    is UpdateCheckResult.UpToDate -> {
                        updateUiState = updateUiState.copy(
                            isChecking = false,
                            availableRelease = null,
                            statusMessage = if (manual) "You are on the latest version (v${BuildConfig.VERSION_NAME})." else updateUiState.statusMessage,
                        )
                    }
                    is UpdateCheckResult.Error -> {
                        updateUiState = updateUiState.copy(
                            isChecking = false,
                            statusMessage = if (manual) res.message else updateUiState.statusMessage,
                        )
                    }
                }
            }
        }
    }

    private fun startUpdateDownload() {
        val release = updateUiState.availableRelease ?: return
        if (updateUiState.isDownloading || updateUiState.isVerifying) return
        updateDownloadJob?.cancel()
        updateUiState = updateUiState.copy(
            isDownloading = true,
            isVerifying = false,
            downloadedBytes = 0L,
            totalBytes = release.apkSizeBytes,
            errorMessage = null,
            installerLaunched = false,
            needsInstallPermission = false,
        )
        val cacheDir = File(cacheDir, "updates")
        updateDownloadJob = lifecycleScope.launch(Dispatchers.IO) {
            val res = updateEngine.downloadAndVerifyApk(
                release = release,
                targetDir = cacheDir,
                onProgress = { dl, total ->
                    val verifyingNow = total > 0 && dl >= total
                    launch(Dispatchers.Main) {
                        updateUiState = updateUiState.copy(
                            downloadedBytes = dl,
                            totalBytes = total,
                            isVerifying = verifyingNow,
                        )
                    }
                },
                isCancelled = { !isActive },
            )
            withContext(Dispatchers.Main) {
                res.onSuccess { apkFile ->
                    updateUiState = updateUiState.copy(
                        isDownloading = false,
                        isVerifying = false,
                        verifiedApk = apkFile,
                    )
                    installOrRequestPermission(apkFile)
                }.onFailure { err ->
                    updateUiState = updateUiState.copy(
                        isDownloading = false,
                        isVerifying = false,
                        verifiedApk = null,
                        errorMessage = err.message ?: "Download or verification failed.",
                    )
                }
            }
        }
    }

    private fun cancelUpdateDownload() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        updateUiState = updateUiState.copy(
            isDownloading = false,
            isVerifying = false,
            downloadedBytes = 0L,
            errorMessage = "Download cancelled.",
        )
    }

    private fun installOrRequestPermission(apkFile: File) {
        if (!AppUpdateInstaller.canInstallPackages(this)) {
            updateUiState = updateUiState.copy(needsInstallPermission = true)
            return
        }
        val launchRes = AppUpdateInstaller.launchApkInstaller(this, apkFile)
        launchRes.onSuccess {
            updateUiState = updateUiState.copy(
                needsInstallPermission = false,
                installerLaunched = true,
                errorMessage = null,
            )
        }.onFailure { err ->
            updateUiState = updateUiState.copy(
                errorMessage = "Unable to open installer: ${err.message}",
            )
        }
    }

    private fun dismissUpdateDialog() {
        val release = updateUiState.availableRelease
        if (release != null && !release.mandatory) {
            AppUpdatePrefs.setDismissedVersionCode(this, release.versionCode)
        }
        updateUiState = updateUiState.copy(showDialog = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        credentialStore = CredentialStore(this)
        credentialStore.loadV3Hierarchy()
        (com.pocketcloud.agent.security.LocalVaultCrypto.activeVrk ?: credentialStore.getRawVrk())?.let {
            com.pocketcloud.agent.security.LocalVaultCrypto.activeVrk = it
            com.pocketcloud.agent.ui.AgentVaultSession.vrk = it
        }
        adapters = mapOf(
            "internal" to SafStorageAdapter(this, credentialStore, "internal", "Internal Storage"),
            "microsd" to SafStorageAdapter(this, credentialStore, "microsd", "Portable microSD"),
        )
        val tempEngine = TransferEngine(this, adapters)
        pairingClient = PocketCloudClient(this, credentialStore, adapters, tempEngine, lifecycleScope)

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val saved = credentialStore.getCredentials()
        if (saved != null) {
            AgentStateStore.update {
                it.copy(
                    isPaired = true,
                    serverUrl = saved.serverUrl,
                    deviceId = saved.deviceId,
                    deviceName = saved.deviceName,
                )
            }
            AgentForegroundService.start(this)
        }
        refreshStorageStatuses()

        setContent {
            var themePref by remember {
                mutableStateOf(
                    runCatching { ThemePreference.valueOf(credentialStore.getThemePreference()) }
                        .getOrDefault(ThemePreference.SYSTEM)
                )
            }
            var themePreset by remember {
                mutableStateOf(
                    runCatching { ThemePreset.valueOf(credentialStore.getThemePreset()) }
                        .getOrDefault(ThemePreset.AURORA_CLOUD)
                )
            }
            var reduceMotion by remember { mutableStateOf(credentialStore.isReduceMotion()) }
            var hapticsEnabled by remember { mutableStateOf(credentialStore.isHapticsEnabled()) }

            CloudoraTheme(
                preference = themePref,
                preset = themePreset,
                reduceMotion = reduceMotion,
                hapticsEnabled = hapticsEnabled,
            ) {
                val palette = CloudoraTheme.palette
                val haptics = LocalHapticFeedback.current

                LaunchedEffect(Unit) {
                    checkForAppUpdates(manual = false)
                }

                AppUpdateDialog(
                    state = updateUiState,
                    currentVersionName = BuildConfig.VERSION_NAME,
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    onStartDownload = { startUpdateDownload() },
                    onCancelDownload = { cancelUpdateDownload() },
                    onInstallVerified = { updateUiState.verifiedApk?.let { installOrRequestPermission(it) } },
                    onOpenInstallPermission = {
                        installPermissionLauncher.launch(AppUpdateInstaller.buildInstallPermissionIntent(this@MainActivity))
                    },
                    onDismissLater = { dismissUpdateDialog() },
                )

                val uiState by AgentStateStore.state.collectAsStateWithLifecycle()
                val transfers by (AgentForegroundService.sharedClient?.transferEngine?.records ?: tempEngine.records)
                    .collectAsStateWithLifecycle()
                var selectedTab by remember { mutableIntStateOf(if (uiState.isPaired) 0 else 2) }
                var dashSubTab by remember { mutableIntStateOf(0) }
                var settingsSubTab by remember { mutableIntStateOf(if (uiState.isPaired) 0 else 1) }
                val tabStateHolder = rememberSaveableStateHolder()

                BackHandler(enabled = selectedTab != 0) {
                    selectedTab = 0
                }

                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(palette.bg),
                ) {
                Scaffold(
                    containerColor = Color.Transparent,
                    contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                ) { padding ->
                    AnimatedContent(
                        targetState = selectedTab,
                        transitionSpec = {
                            (fadeIn(tween(220)) + slideInVertically(tween(220)) { it / 28 })
                                .togetherWith(fadeOut(tween(150)))
                        },
                        modifier = Modifier.padding(padding).fillMaxSize(),
                        label = "agentTabTransition",
                    ) { tab ->
                        tabStateHolder.SaveableStateProvider(tab) {
                            when (tab) {
                            0 -> Column(modifier = Modifier.fillMaxSize()) {
                                SegmentedControl(
                                    selected = dashSubTab,
                                    options = listOf(
                                        SegmentedOption(0, "Overview"),
                                        SegmentedOption(1, "Transfers (${transfers.size})"),
                                    ),
                                    onSelect = { dashSubTab = it },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                                if (dashSubTab == 0) {
                                    DashboardScreen(
                                        state = uiState,
                                        activeTransfers = transfers.count { it.status == "transferring" },
                                        onStartService = { AgentForegroundService.start(this@MainActivity) },
                                        onStopService = { AgentForegroundService.stop(this@MainActivity) },
                                        onReconnect = { AgentForegroundService.sharedClient?.reconnectNow() ?: AgentForegroundService.start(this@MainActivity) },
                                        onRefreshStorage = { refreshStorageStatuses() },
                                        onOpenStorage = { selectedTab = 1 },
                                        onOpenService = { selectedTab = 2; settingsSubTab = 0 },
                                        onOpenTransfers = { dashSubTab = 1 },
                                    )
                                } else {
                                    TransfersScreen(
                                        records = transfers,
                                        onCancel = { tid ->
                                            AgentForegroundService.sharedClient?.transferEngine?.cancelTransfer(tid)
                                        },
                                    )
                                }
                            }
                            1 -> {
                                var backupEnabled by remember { mutableStateOf(credentialStore.isBackupEnabled()) }
                                var backupTarget by remember { mutableStateOf(credentialStore.getBackupTargetVolume()) }
                                var backupVersion by remember { mutableIntStateOf(0) }
                                val srcUri = remember(backupVersion) { credentialStore.getBackupSourceUri() }
                                val srcName = srcUri?.let { DocumentFile.fromTreeUri(this@MainActivity, it)?.name ?: it.lastPathSegment }
                                val hasInternalUri = remember(uiState.volumes, backupVersion) { credentialStore.getVolumeUri("internal") != null }
                                val hasSdUri = remember(uiState.volumes, backupVersion) { credentialStore.getVolumeUri("microsd") != null }
                                StorageScreen(
                                    volumes = uiState.volumes,
                                    hasInternalAccess = hasInternalUri,
                                    hasMicroSdAccess = hasSdUri,
                                    backupSourceName = srcName,
                                    backupTargetVolume = backupTarget,
                                    backupEnabled = backupEnabled,
                                    backupSummary = credentialStore.getBackupSummary(),
                                    onPickFolder = { volumeKey ->
                                        pendingVolumeKey = volumeKey
                                        folderPickerLauncher.launch(null)
                                    },
                                    onRemoveFolder = { volumeKey ->
                                        credentialStore.getVolumeUri(volumeKey)?.let { uri ->
                                            runCatching {
                                                contentResolver.releasePersistableUriPermission(
                                                    uri,
                                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                                )
                                            }
                                        }
                                        credentialStore.clearVolumeUri(volumeKey)
                                        backupVersion++
                                        refreshStorageStatuses()
                                    },
                                    onPickBackupSource = {
                                        pendingVolumeKey = "backup_source"
                                        folderPickerLauncher.launch(null)
                                    },
                                    onRemoveBackupSource = {
                                        credentialStore.getBackupSourceUri()?.let { uri ->
                                            runCatching {
                                                contentResolver.releasePersistableUriPermission(
                                                    uri,
                                                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                                                )
                                            }
                                        }
                                        credentialStore.clearBackupSourceUri()
                                        backupEnabled = false
                                        WorkManager.getInstance(this@MainActivity).cancelUniqueWork("cloudora_autobackup")
                                        backupVersion++
                                    },
                                    onToggleBackup = { enabled, targetVol ->
                                        backupEnabled = enabled
                                        backupTarget = targetVol
                                        credentialStore.saveBackupConfig(null, targetVol, enabled)
                                        val wm = WorkManager.getInstance(this@MainActivity)
                                        if (enabled) {
                                            val req = PeriodicWorkRequestBuilder<BackupWorker>(15, TimeUnit.MINUTES).build()
                                            wm.enqueueUniquePeriodicWork("cloudora_autobackup", ExistingPeriodicWorkPolicy.UPDATE, req)
                                        } else {
                                            wm.cancelUniqueWork("cloudora_autobackup")
                                        }
                                    },
                                    onRunBackupNow = {
                                        WorkManager.getInstance(this@MainActivity)
                                            .enqueue(OneTimeWorkRequestBuilder<BackupWorker>().build())
                                    },
                                    onRefresh = { refreshStorageStatuses() },
                                )
                            }
                            2 -> Column(modifier = Modifier.fillMaxSize()) {
                                SegmentedControl(
                                    selected = settingsSubTab,
                                    options = listOf(
                                        SegmentedOption(0, "Service & App"),
                                        SegmentedOption(1, "Device Pairing"),
                                    ),
                                    onSelect = { settingsSubTab = it },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 10.dp),
                                )
                                if (settingsSubTab == 0) {
                                    ServiceScreen(
                                        state = uiState,
                                        onStartService = { AgentForegroundService.start(this@MainActivity) },
                                        onStopService = { AgentForegroundService.stop(this@MainActivity) },
                                        onOpenBatterySettings = {
                                            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                                data = Uri.parse("package:$packageName")
                                            }
                                            runCatching { startActivity(intent) }
                                        },
                                        updateState = updateUiState,
                                        installedVersionText = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                                        onCheckForUpdates = { checkForAppUpdates(manual = true) },
                                        onOpenUpdateDialog = { updateUiState = updateUiState.copy(showDialog = true) },
                                        themePref = themePref,
                                        onSelectTheme = { next ->
                                            themePref = next
                                            credentialStore.setThemePreference(next.name)
                                        },
                                        themePreset = themePreset,
                                        onSelectPreset = { next ->
                                            themePreset = next
                                            credentialStore.setThemePreset(next.name)
                                        },
                                        reduceMotion = reduceMotion,
                                        onToggleReduceMotion = { next ->
                                            reduceMotion = next
                                            credentialStore.setReduceMotion(next)
                                        },
                                        hapticsEnabled = hapticsEnabled,
                                        onToggleHaptics = { next ->
                                            hapticsEnabled = next
                                            credentialStore.setHapticsEnabled(next)
                                        },
                                    )
                                } else {
                                    PairingScreen(
                                        initialServerUrl = uiState.serverUrl,
                                        isPaired = uiState.isPaired,
                                        onPair = { url, code, name, cb ->
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                val res = pairingClient.pairDevice(url, code, name)
                                                withContext(Dispatchers.Main) {
                                                    if (res.isSuccess) {
                                                        val creds = res.getOrThrow()
                                                        AgentStateStore.update {
                                                            it.copy(
                                                                isPaired = true,
                                                                serverUrl = creds.serverUrl,
                                                                deviceId = creds.deviceId,
                                                                deviceName = creds.deviceName,
                                                            )
                                                        }
                                                        AgentForegroundService.start(this@MainActivity)
                                                        cb(Result.success(Unit))
                                                    } else {
                                                        cb(Result.failure(res.exceptionOrNull()!!))
                                                    }
                                                }
                                            }
                                        },
                                        onLoginLink = { url, email, pass, totp, name, cb ->
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                val res = pairingClient.loginAndLinkDevice(url, email, pass, totp, name)
                                                withContext(Dispatchers.Main) {
                                                    if (res.isSuccess) {
                                                        val creds = res.getOrThrow()
                                                        AgentStateStore.update {
                                                            it.copy(
                                                                isPaired = true,
                                                                serverUrl = creds.serverUrl,
                                                                deviceId = creds.deviceId,
                                                                deviceName = creds.deviceName,
                                                            )
                                                        }
                                                        AgentForegroundService.start(this@MainActivity)
                                                        cb(Result.success(Unit))
                                                    } else {
                                                        cb(Result.failure(res.exceptionOrNull()!!))
                                                    }
                                                }
                                            }
                                        },
                                        onResetPairing = {
                                            AgentForegroundService.stop(this@MainActivity)
                                            credentialStore.clearPairing()
                                            AgentStateStore.update {
                                                it.copy(isPaired = false, deviceId = "", connectionState = "Not Paired")
                                            }
                                        },
                                    )
                                }
                            }
                            3 -> CloudServicesScreen(
                                client = AgentForegroundService.sharedClient ?: pairingClient,
                                isPaired = uiState.isPaired,
                            )
                        }
                    }
                }
                }
                CloudoraBottomNav(
                    items = listOf(
                        DockWheelItem(0, "Dash", Icons.Rounded.Home),
                        DockWheelItem(1, "Storage", Icons.Rounded.Folder),
                        DockWheelItem(2, "Service", Icons.Rounded.Settings),
                        DockWheelItem(3, "Clouds", Icons.Rounded.Cloud),
                    ),
                    selectedId = selectedTab,
                    onSelect = { tabId -> selectedTab = tabId },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
                }
            }
        }
    }

    private fun refreshStorageStatuses() {
        lifecycleScope.launch(Dispatchers.IO) {
            val list = adapters.values.map { it.probeStatus() }
            AgentStateStore.update { it.copy(volumes = list) }
            AgentForegroundService.sharedClient?.sendStorageStatus()
            AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
        }
    }
}
