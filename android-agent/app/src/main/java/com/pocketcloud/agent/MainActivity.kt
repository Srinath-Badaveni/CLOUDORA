package com.pocketcloud.agent

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.ValueCallback
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.pocketcloud.agent.network.AgentStateStore
import com.pocketcloud.agent.network.PocketCloudClient
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.service.AgentForegroundService
import com.pocketcloud.agent.service.BackupWorker
import com.pocketcloud.agent.service.ClientSyncWorker
import com.pocketcloud.agent.service.RemoteFileItem
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.transfer.TransferEngine
import com.pocketcloud.agent.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private lateinit var credentialStore: CredentialStore
    private lateinit var adapters: Map<String, SafStorageAdapter>
    private lateinit var pairingClient: PocketCloudClient
    private var pendingVolumeKey: String = "internal"
    private var pendingDownload: Triple<String, String, RemoteFileItem>? = null
    private var webFileCallback: ValueCallback<Array<Uri>>? = null

    private val webFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        webFileCallback?.onReceiveValue(uris.toTypedArray())
        webFileCallback = null
    }

    private val saveFileLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri: Uri? ->
        val dl = pendingDownload ?: return@registerForActivityResult
        pendingDownload = null
        if (destUri != null) {
            val cookie = credentialStore.getClientCookie() ?: return@registerForActivityResult
            val serverUrl = credentialStore.getServerUrl()
            lifecycleScope.launch(Dispatchers.IO) {
                ClientSyncWorker.downloadRemoteFile(
                    this@MainActivity,
                    serverUrl,
                    cookie,
                    dl.first,
                    dl.second,
                    dl.third.relativePath,
                    destUri,
                )
            }
        }
    }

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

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
            MaterialTheme(colorScheme = darkColorScheme()) {
                val uiState by AgentStateStore.state.collectAsState()
                val transfers by (AgentForegroundService.sharedClient?.transferEngine?.records ?: tempEngine.records).collectAsState()
                var selectedTab by remember { mutableIntStateOf(if (uiState.isPaired) 1 else 0) }

                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Default.Cloud, contentDescription = "Pair") },
                                label = { Text("Pair") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Default.Dashboard, contentDescription = "Dash") },
                                label = { Text("Dash") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Default.Folder, contentDescription = "Storage") },
                                label = { Text("Storage") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 3,
                                onClick = { selectedTab = 3 },
                                icon = { Icon(Icons.Default.PlayArrow, contentDescription = "Service") },
                                label = { Text("Service") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 4,
                                onClick = { selectedTab = 4 },
                                icon = { Icon(Icons.Default.SwapVert, contentDescription = "Transfers") },
                                label = { Text("Transfers") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 5,
                                onClick = { selectedTab = 5 },
                                icon = { Icon(Icons.Default.CloudUpload, contentDescription = "Sync") },
                                label = { Text("Sync") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 6,
                                onClick = { selectedTab = 6 },
                                icon = { Icon(Icons.Default.Language, contentDescription = "Cloud") },
                                label = { Text("Cloud") },
                            )
                        }
                    },
                ) { padding ->
                    Box(modifier = Modifier.padding(padding)) {
                        when (selectedTab) {
                            0 -> PairingScreen(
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
                                onResetPairing = {
                                    AgentForegroundService.stop(this@MainActivity)
                                    credentialStore.clearPairing()
                                    AgentStateStore.update {
                                        it.copy(isPaired = false, deviceId = "", connectionState = "Not Paired")
                                    }
                                },
                            )
                            1 -> DashboardScreen(uiState)
                            2 -> {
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
                            3 -> ServiceScreen(
                                state = uiState,
                                onStartService = { AgentForegroundService.start(this@MainActivity) },
                                onStopService = { AgentForegroundService.stop(this@MainActivity) },
                                onOpenBatterySettings = {
                                    val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                        data = Uri.parse("package:$packageName")
                                    }
                                    runCatching { startActivity(intent) }
                                },
                            )
                            4 -> TransfersScreen(
                                records = transfers,
                                onCancel = { tid ->
                                    AgentForegroundService.sharedClient?.transferEngine?.cancelTransfer(tid)
                                },
                            )
                            5 -> {
                                var clientVersion by remember { mutableIntStateOf(0) }
                                val sourceNames = remember(clientVersion) {
                                    credentialStore.getClientSourceUris().map { u ->
                                        DocumentFile.fromTreeUri(this@MainActivity, u)?.name ?: u.lastPathSegment ?: "Folder"
                                    }
                                }
                                ClientSyncScreen(
                                    initialServerUrl = credentialStore.getServerUrl(),
                                    initialEmail = credentialStore.getClientEmail(),
                                    isLoggedIn = credentialStore.getClientCookie() != null,
                                    sourceFolderNames = sourceNames,
                                    targetDeviceId = credentialStore.getClientTargetDevice(),
                                    targetVolume = credentialStore.getClientTargetVolume(),
                                    targetDir = credentialStore.getClientTargetDir(),
                                    syncEnabled = credentialStore.isClientSyncEnabled(),
                                    syncSummary = credentialStore.getClientSyncSummary(),
                                    onLogin = { url, email, pass, totp, cb ->
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val res = ClientSyncWorker.loginAndFetchDevices(url, email, pass, totp)
                                            withContext(Dispatchers.Main) {
                                                res.onSuccess { (cookie, list) ->
                                                    credentialStore.saveClientSession(url, email, cookie)
                                                    clientVersion++
                                                    cb(Result.success(list))
                                                }.onFailure { err ->
                                                    cb(Result.failure(err))
                                                }
                                            }
                                        }
                                    },
                                    onPickSourceFolder = {
                                        pendingVolumeKey = "client_sync_source"
                                        folderPickerLauncher.launch(null)
                                        clientVersion++
                                    },
                                    onClearSources = {
                                        credentialStore.clearClientSourceUris()
                                        clientVersion++
                                    },
                                    onSaveConfig = { devId, vol, dir, en ->
                                        credentialStore.saveClientTarget(devId, vol, dir, en)
                                        val wm = WorkManager.getInstance(this@MainActivity)
                                        if (en) {
                                            val constraints = Constraints.Builder()
                                                .setRequiredNetworkType(NetworkType.CONNECTED)
                                                .build()
                                            val req = PeriodicWorkRequestBuilder<ClientSyncWorker>(15, TimeUnit.MINUTES)
                                                .setConstraints(constraints)
                                                .build()
                                            wm.enqueueUniquePeriodicWork("cloudora_client_sync", ExistingPeriodicWorkPolicy.UPDATE, req)
                                        } else {
                                            wm.cancelUniqueWork("cloudora_client_sync")
                                        }
                                    },
                                    onSyncNow = {
                                        val constraints = Constraints.Builder()
                                            .setRequiredNetworkType(NetworkType.CONNECTED)
                                            .build()
                                        WorkManager.getInstance(this@MainActivity)
                                            .enqueue(OneTimeWorkRequestBuilder<ClientSyncWorker>().setConstraints(constraints).build())
                                    },
                                    onBrowseFiles = { devId, vol, path, cb ->
                                        val cookie = credentialStore.getClientCookie()
                                        if (cookie == null) {
                                            cb(Result.failure(IllegalStateException("Sign in first")))
                                        } else {
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                val res = ClientSyncWorker.listRemoteFiles(
                                                    credentialStore.getServerUrl(),
                                                    cookie,
                                                    devId,
                                                    vol,
                                                    path,
                                                )
                                                withContext(Dispatchers.Main) { cb(res) }
                                            }
                                        }
                                    },
                                    onDownloadFile = { devId, vol, item ->
                                        pendingDownload = Triple(devId, vol, item)
                                        saveFileLauncher.launch(item.name)
                                    },
                                )
                            }
                            6 -> CloudWebScreen(
                                serverUrl = credentialStore.getServerUrl(),
                                onOpenFileChooser = { cb ->
                                    webFileCallback?.onReceiveValue(null)
                                    webFileCallback = cb
                                    webFilePickerLauncher.launch(arrayOf("*/*"))
                                },
                            )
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
