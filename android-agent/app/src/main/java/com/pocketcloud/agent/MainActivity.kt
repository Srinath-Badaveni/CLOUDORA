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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import com.pocketcloud.agent.ui.components.CloudoraBottomSheet
import com.pocketcloud.agent.ui.components.CloudoraCurvedDock
import com.pocketcloud.agent.ui.theme.CloudoraTheme
import com.pocketcloud.agent.ui.theme.ThemePreference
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

            CloudoraTheme(preference = themePref) {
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
                var selectedTab by remember { mutableIntStateOf(if (uiState.isPaired) 0 else 3) }
                var dashSubTab by remember { mutableIntStateOf(0) }
                var settingsSubTab by remember { mutableIntStateOf(if (uiState.isPaired) 0 else 1) }
                var showDockMenu by remember { mutableStateOf(false) }
                val tabStateHolder = rememberSaveableStateHolder()

                BackHandler(enabled = showDockMenu || selectedTab != 0) {
                    if (showDockMenu) {
                        showDockMenu = false
                    } else {
                        selectedTab = 0
                    }
                }

                Scaffold(
                    containerColor = palette.bg,
                    bottomBar = {
                        CloudoraCurvedDock(
                            leftIcon = Icons.Rounded.Home,
                            leftLabel = "Dashboard",
                            leftActive = selectedTab == 0,
                            onLeftClick = { selectedTab = 0 },
                            centerIcon = Icons.Rounded.Lock,
                            centerLabel = "Vault",
                            centerActive = selectedTab == 2,
                            onCenterClick = { selectedTab = 2 },
                            rightIcon = Icons.Rounded.GridView,
                            rightLabel = "Navigation Menu",
                            rightActive = selectedTab == 1 || selectedTab == 3 || showDockMenu,
                            onRightClick = { showDockMenu = true },
                        )
                    },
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
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    FilterChip(
                                        selected = dashSubTab == 0,
                                        onClick = { dashSubTab = 0 },
                                        label = { Text("Overview") },
                                    )
                                    FilterChip(
                                        selected = dashSubTab == 1,
                                        onClick = { dashSubTab = 1 },
                                        label = { Text("Transfers (${transfers.size})") },
                                    )
                                }
                                if (dashSubTab == 0) {
                                    DashboardScreen(
                                        state = uiState,
                                        activeTransfers = transfers.count { it.status == "transferring" },
                                        onStartService = { AgentForegroundService.start(this@MainActivity) },
                                        onStopService = { AgentForegroundService.stop(this@MainActivity) },
                                        onReconnect = { AgentForegroundService.sharedClient?.reconnectNow() ?: AgentForegroundService.start(this@MainActivity) },
                                        onRefreshStorage = { refreshStorageStatuses() },
                                        onOpenStorage = { selectedTab = 1 },
                                        onOpenService = { selectedTab = 3; settingsSubTab = 0 },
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
                                val srcUri = credentialStore.getBackupSourceUri()
                                val srcName = srcUri?.let { DocumentFile.fromTreeUri(this@MainActivity, it)?.name ?: it.lastPathSegment }
                                StorageScreen(
                                    volumes = uiState.volumes,
                                    backupSourceName = srcName,
                                    backupTargetVolume = backupTarget,
                                    backupEnabled = backupEnabled,
                                    backupSummary = credentialStore.getBackupSummary(),
                                    onPickFolder = { volumeKey ->
                                        pendingVolumeKey = volumeKey
                                        folderPickerLauncher.launch(null)
                                    },
                                    onPickBackupSource = {
                                        pendingVolumeKey = "backup_source"
                                        folderPickerLauncher.launch(null)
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
                            2 -> LocalVaultScreen(
                                credentialStore = credentialStore,
                                adapters = adapters,
                                serverUrl = uiState.serverUrl,
                                deviceId = uiState.deviceId,
                            )
                            3 -> Column(modifier = Modifier.fillMaxSize()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    FilterChip(
                                        selected = settingsSubTab == 0,
                                        onClick = { settingsSubTab = 0 },
                                        label = { Text("Service & App") },
                                    )
                                    FilterChip(
                                        selected = settingsSubTab == 1,
                                        onClick = { settingsSubTab = 1 },
                                        label = { Text("Device Pairing") },
                                    )
                                }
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
                        }
                    }
                }
                }

                if (showDockMenu) {
                    CloudoraBottomSheet(
                        onDismiss = { showDockMenu = false },
                        title = "Agent Navigation",
                    ) {
                        data class AgentDest(val tabIdx: Int, val subIdx: Int, val title: String, val sub: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)
                        val items = listOf(
                            AgentDest(0, 0, "Dashboard", "Node health & telemetry", Icons.Rounded.Dashboard),
                            AgentDest(0, 1, "Transfers", "Live uploads & staging", Icons.Rounded.SwapVert),
                            AgentDest(1, 0, "Storage", "Internal & SD volumes", Icons.Rounded.Folder),
                            AgentDest(2, 0, "Vault", "Encrypted blobs", Icons.Rounded.Lock),
                            AgentDest(3, 0, "Service", "Daemon & pairing", Icons.Rounded.Settings),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            items.chunked(2).forEach { rowItems ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    rowItems.forEach { dest ->
                                        val isCur = selectedTab == dest.tabIdx && (dest.tabIdx != 0 || dashSubTab == dest.subIdx)
                                        Surface(
                                            shape = RoundedCornerShape(16.dp),
                                            color = if (isCur) palette.accentSoft else palette.surface2,
                                            border = BorderStroke(1.dp, if (isCur) palette.accent else palette.border),
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(16.dp))
                                                .clickable {
                                                    showDockMenu = false
                                                    selectedTab = dest.tabIdx
                                                    if (dest.tabIdx == 0) dashSubTab = dest.subIdx
                                                    if (dest.tabIdx == 3 && !uiState.isPaired) settingsSubTab = 1
                                                },
                                        ) {
                                            Column(
                                                modifier = Modifier.padding(14.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(34.dp)
                                                        .clip(RoundedCornerShape(10.dp))
                                                        .background(if (isCur) palette.accent else palette.surface3),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Icon(
                                                        imageVector = dest.icon,
                                                        contentDescription = null,
                                                        tint = if (isCur) Color.White else palette.accent,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                }
                                                Text(
                                                    text = dest.title,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    color = palette.text,
                                                    fontWeight = FontWeight.SemiBold,
                                                )
                                                Text(
                                                    text = dest.sub,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = palette.muted,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                            }
                                        }
                                    }
                                    if (rowItems.size == 1) {
                                        Spacer(modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun refreshStorageStatuses() {
        lifecycleScope.launch(Dispatchers.IO) {
            val list = adapters.values.map { it.probeStatus() }
            AgentStateStore.update { it.copy(volumes = list) }
            AgentForegroundService.sharedClient?.sendStorageStatus()
        }
    }
}
