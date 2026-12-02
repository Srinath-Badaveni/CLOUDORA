package com.cloudora.client

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private lateinit var prefs: ClientPrefs
    private var folderVersion by mutableIntStateOf(0)
    private var pendingDownloadEntry: RemoteEntryDto? = null
    private var pendingUploadTarget: Triple<String, String, String>? = null // deviceId, volume, path
    private var onUploadCompleteCallback: (() -> Unit)? = null
    private var uploadBannerState by mutableStateOf<String?>(null)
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

    private val nativeUploadPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        val target = pendingUploadTarget ?: return@registerForActivityResult
        val cookie = prefs.getCookie() ?: return@registerForActivityResult
        if (uris.isEmpty()) return@registerForActivityResult

        lifecycleScope.launch(Dispatchers.IO) {
            for ((idx, uri) in uris.withIndex()) {
                val (name, size) = queryUriMeta(uri)
                withContext(Dispatchers.Main) {
                    uploadBannerState = "Uploading ${idx + 1}/${uris.size}: $name..."
                }
                CloudApiClient.uploadUriInChunks(
                    context = this@MainActivity,
                    serverUrl = prefs.getServerUrl(),
                    cookie = cookie,
                    deviceId = target.first,
                    volumeKey = target.second,
                    targetDir = target.third,
                    fileName = name,
                    totalSize = size,
                    sourceUri = uri,
                )
            }
            withContext(Dispatchers.Main) {
                uploadBannerState = null
                onUploadCompleteCallback?.invoke()
            }
        }
    }

    private val saveDownloadPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri: Uri? ->
        val entry = pendingDownloadEntry ?: return@registerForActivityResult
        pendingDownloadEntry = null
        val cookie = prefs.getCookie() ?: return@registerForActivityResult
        val devId = prefs.getTargetDevice()
        if (destUri != null && devId.isNotBlank()) {
            lifecycleScope.launch(Dispatchers.IO) {
                CloudApiClient.downloadToUri(
                    this@MainActivity,
                    prefs.getServerUrl(),
                    cookie,
                    devId,
                    entry.volumeKey,
                    entry.relativePath,
                    destUri,
                )
            }
        }
    }

    private val backupFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            prefs.addSourceUri(uri)
            folderVersion++
        }
    }

    private val downloadFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, flags)
            prefs.setDownloadFolderUri(uri)
            folderVersion++
        }
    }

    private fun queryUriMeta(uri: Uri): Pair<String, Long> {
        var name = "upload.bin"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (nIdx >= 0) name = c.getString(nIdx) ?: name
                if (sIdx >= 0) size = c.getLong(sIdx)
            }
        }
        return Pair(name, size)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = ClientPrefs(this)

        val darkColors = darkColorScheme(
            background = Color(0xFF0D1117),
            surface = Color(0xFF161B22),
            primary = Color(0xFF2F81F7),
            onBackground = Color(0xFFF0F6FC),
            onSurface = Color(0xFFF0F6FC),
        )

        setContent {
            MaterialTheme(colorScheme = darkColors) {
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

                var serverUrl by remember { mutableStateOf(prefs.getServerUrl()) }
                var cookie by remember { mutableStateOf(prefs.getCookie()?.takeIf { it.isNotBlank() }) }
                var selectedTab by remember { mutableIntStateOf(0) }

                if (cookie == null || !serverUrl.startsWith("http")) {
                    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        SingleSignInScreen(
                            initialServerUrl = serverUrl,
                            initialEmail = prefs.getEmail(),
                            onSignedIn = { url, newCookie, email ->
                                prefs.setServerUrl(url)
                                prefs.saveSession(email, newCookie)
                                serverUrl = prefs.getServerUrl()
                                cookie = newCookie
                            },
                        )
                    }
                    return@MaterialTheme
                }

                var devices by remember { mutableStateOf<List<DeviceDto>>(emptyList()) }
                var activeDevId by remember { mutableStateOf(prefs.getTargetDevice()) }
                var activeVolume by remember { mutableStateOf("internal") }
                var currentPath by remember { mutableStateOf("") }
                var activeCategory by remember { mutableStateOf("all") }
                var entries by remember { mutableStateOf<List<RemoteEntryDto>>(emptyList()) }
                var stale by remember { mutableStateOf(false) }
                var loadingFiles by remember { mutableStateOf(false) }
                var filesError by remember { mutableStateOf<String?>(null) }

                var previewEntry by remember { mutableStateOf<RemoteEntryDto?>(null) }
                var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
                var previewLoading by remember { mutableStateOf(false) }
                var previewError by remember { mutableStateOf<String?>(null) }
                var downloadPrompt by remember { mutableStateOf<RemoteEntryDto?>(null) }

                fun reloadCloud(forceRefresh: Boolean = false) {
                    val ck = cookie ?: return
                    if (!serverUrl.startsWith("http")) return
                    loadingFiles = true
                    filesError = null
                    lifecycleScope.launch(Dispatchers.IO) {
                        val devs = CloudApiClient.getDevices(serverUrl, ck).getOrElse { emptyList() }
                        val devId = if (devs.any { it.id == activeDevId }) {
                            activeDevId
                        } else {
                            devs.firstOrNull { it.status == "online" }?.id ?: devs.firstOrNull()?.id ?: ""
                        }
                        val isCategoryFiltered = activeCategory != "all"
                        val listRes = if (devId.isNotBlank()) {
                            CloudApiClient.listFiles(
                                serverUrl = serverUrl,
                                cookie = ck,
                                deviceId = devId,
                                volumeKey = activeVolume,
                                path = if (isCategoryFiltered) "" else currentPath,
                                recursive = isCategoryFiltered,
                                category = activeCategory,
                                forceRefresh = forceRefresh,
                            )
                        } else {
                            Result.failure(IllegalStateException("No Redmi device paired yet"))
                        }
                        withContext(Dispatchers.Main) {
                            loadingFiles = false
                            devices = devs
                            if (devId != activeDevId) {
                                activeDevId = devId
                                currentPath = ""
                                prefs.saveBackupTarget(devId, prefs.getTargetVolume(), prefs.getTargetDir(), prefs.isBackupEnabled())
                            }
                            listRes.onSuccess { (list, isStale) ->
                                entries = list
                                stale = isStale
                            }.onFailure { err ->
                                filesError = err.message
                            }
                        }
                    }
                }

                LaunchedEffect(cookie, serverUrl, activeVolume, currentPath, activeCategory) {
                    if (cookie != null && serverUrl.startsWith("http")) {
                        reloadCloud()
                    }
                }

                Scaffold(
                    bottomBar = {
                        NavigationBar(containerColor = Color(0xFF161B22)) {
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Default.Cloud, contentDescription = "Cloud") },
                                label = { Text("Cloud") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Default.CloudUpload, contentDescription = "Auto-Backup") },
                                label = { Text("Auto-Backup") },
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Default.Settings, contentDescription = "Server") },
                                label = { Text("Server") },
                            )
                        }
                    },
                ) { padding ->
                    Box(modifier = Modifier.padding(padding).fillMaxSize()) {
                        when (selectedTab) {
                            0 -> {
                                NativeCloudBrowserScreen(
                                    serverUrl = serverUrl,
                                    cookie = cookie ?: "",
                                    devices = devices,
                                    selectedDeviceId = activeDevId,
                                    onSelectDevice = { activeDevId = it; currentPath = ""; reloadCloud() },
                                    volumeKey = activeVolume,
                                    onSelectVolume = { activeVolume = it; currentPath = "" },
                                    currentPath = currentPath,
                                    onNavigatePath = { currentPath = it },
                                    category = activeCategory,
                                    onSelectCategory = { activeCategory = it },
                                    entries = entries,
                                    stale = stale,
                                    loading = loadingFiles,
                                    error = filesError,
                                    uploadStatus = uploadBannerState,
                                    onRefresh = { reloadCloud(forceRefresh = true) },
                                    onUploadClick = {
                                        pendingUploadTarget = Triple(activeDevId, activeVolume, currentPath)
                                        onUploadCompleteCallback = { reloadCloud() }
                                        nativeUploadPicker.launch(arrayOf("*/*"))
                                    },
                                    onCreateFolder = { name ->
                                        val ck = cookie ?: return@NativeCloudBrowserScreen
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            CloudApiClient.createFolder(serverUrl, ck, activeDevId, activeVolume, currentPath, name)
                                            withContext(Dispatchers.Main) { reloadCloud() }
                                        }
                                    },
                                    onPreview = { item ->
                                        previewEntry = item
                                        previewBytes = null
                                        previewError = null
                                        if (item.mimeCategory == "image" || item.mimeCategory == "text") {
                                            previewLoading = true
                                            val ck = cookie ?: return@NativeCloudBrowserScreen
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                val res = CloudApiClient.fetchPreviewBytes(serverUrl, ck, activeDevId, activeVolume, item.relativePath)
                                                withContext(Dispatchers.Main) {
                                                    previewLoading = false
                                                    res.onSuccess { previewBytes = it }.onFailure { previewError = it.message }
                                                }
                                            }
                                        }
                                    },
                                    onDownload = { item -> downloadPrompt = item },
                                    onShare = { item ->
                                        val ck = cookie ?: return@NativeCloudBrowserScreen
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val res = CloudApiClient.createEncryptedShare(serverUrl, ck, activeDevId, activeVolume, item.relativePath, item.name)
                                            withContext(Dispatchers.Main) {
                                                res.onSuccess { (url, pass) ->
                                                    val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                                        type = "text/plain"
                                                        putExtra(Intent.EXTRA_TEXT, "Cloudora Encrypted Share\nFile: ${item.name}\nLink: $url\nPasscode: $pass")
                                                    }
                                                    startActivity(Intent.createChooser(sendIntent, "Share Encrypted Link"))
                                                }
                                            }
                                        }
                                    },
                                    onRename = { item, newName ->
                                        val ck = cookie ?: return@NativeCloudBrowserScreen
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            CloudApiClient.renameEntry(serverUrl, ck, activeDevId, activeVolume, item.relativePath, newName)
                                            withContext(Dispatchers.Main) { reloadCloud() }
                                        }
                                    },
                                    onDelete = { item ->
                                        val ck = cookie ?: return@NativeCloudBrowserScreen
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            CloudApiClient.deleteEntry(serverUrl, ck, activeDevId, activeVolume, item.relativePath)
                                            withContext(Dispatchers.Main) { reloadCloud() }
                                        }
                                    },
                                )
                            }
                            1 -> AutoBackupTab(
                                prefs = prefs,
                                devices = devices,
                                isSignedIn = cookie != null,
                                folderVersion = folderVersion,
                                onDevicesLoaded = { list, newCookie ->
                                    devices = list
                                    cookie = newCookie
                                    if (activeDevId.isBlank() && list.isNotEmpty()) activeDevId = list.first().id
                                },
                                onPickFolder = { backupFolderPicker.launch(null) },
                                onClearFolders = {
                                    prefs.clearSourceUris()
                                    folderVersion++
                                },
                                onSchedule = { enabled ->
                                    val wm = WorkManager.getInstance(this@MainActivity)
                                    if (enabled) {
                                        val c = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                                        val req = PeriodicWorkRequestBuilder<FolderBackupWorker>(15, TimeUnit.MINUTES)
                                            .setConstraints(c)
                                            .addTag("cloudora_backup_now")
                                            .build()
                                        wm.enqueueUniquePeriodicWork("cloudora_client_backup", ExistingPeriodicWorkPolicy.UPDATE, req)
                                    } else {
                                        wm.cancelUniqueWork("cloudora_client_backup")
                                    }
                                },
                                onBackupNow = {
                                    val c = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                                    val req = OneTimeWorkRequestBuilder<FolderBackupWorker>()
                                        .setConstraints(c)
                                        .addTag("cloudora_backup_now")
                                        .build()
                                    WorkManager.getInstance(this@MainActivity).enqueue(req)
                                },
                            )
                            2 -> ServerSetupTab(
                                currentUrl = serverUrl,
                                isSignedIn = cookie != null,
                                updateState = updateUiState,
                                onCheckForUpdates = { checkForAppUpdates(manual = true) },
                                onOpenUpdateDialog = { updateUiState = updateUiState.copy(showDialog = true) },
                                onSave = { url ->
                                    prefs.setServerUrl(url)
                                    serverUrl = prefs.getServerUrl()
                                    selectedTab = 0
                                },
                                onSignOut = {
                                    prefs.saveSession(prefs.getEmail(), "")
                                    cookie = null
                                },
                            )
                        }
                    }
                }

                previewEntry?.let { entry ->
                    NativePreviewDialog(
                        entry = entry,
                        bytes = previewBytes,
                        loading = previewLoading,
                        error = previewError,
                        onDownload = {
                            previewEntry = null
                            downloadPrompt = entry
                        },
                        onDismiss = { previewEntry = null },
                    )
                }

                downloadPrompt?.let { entry ->
                    val savedDirUri = prefs.getDownloadFolderUri()
                    val savedDirName = savedDirUri?.let { DocumentFile.fromTreeUri(this@MainActivity, it)?.name }
                    AlertDialog(
                        onDismissRequest = { downloadPrompt = null },
                        title = { Text("Save File") },
                        text = {
                            Text(
                                if (savedDirName != null) "Save \"${entry.name}\" into \"$savedDirName\"?"
                                else "Choose where to save \"${entry.name}\" on your phone."
                            )
                        },
                        confirmButton = {
                            Button(onClick = {
                                downloadPrompt = null
                                val ck = cookie ?: return@Button
                                if (savedDirUri != null) {
                                    val dir = DocumentFile.fromTreeUri(this@MainActivity, savedDirUri)
                                    val doc = dir?.createFile("application/octet-stream", entry.name)
                                    if (doc != null) {
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            CloudApiClient.downloadToUri(this@MainActivity, serverUrl, ck, activeDevId, entry.volumeKey, entry.relativePath, doc.uri)
                                        }
                                        return@Button
                                    }
                                }
                                pendingDownloadEntry = entry
                                saveDownloadPicker.launch(entry.name)
                            }) {
                                Text(if (savedDirName != null) "Save to $savedDirName" else "Choose Folder...")
                            }
                        },
                        dismissButton = { TextButton(onClick = { downloadPrompt = null }) { Text("Cancel") } },
                    )
                }
            }
        }
    }

    @Composable
    private fun AutoBackupTab(
        prefs: ClientPrefs,
        devices: List<DeviceDto>,
        isSignedIn: Boolean,
        folderVersion: Int,
        onDevicesLoaded: (List<DeviceDto>, String) -> Unit,
        onPickFolder: () -> Unit,
        onClearFolders: () -> Unit,
        onSchedule: (Boolean) -> Unit,
        onBackupNow: () -> Unit,
    ) {
        var email by remember { mutableStateOf(prefs.getEmail()) }
        var password by remember { mutableStateOf("") }
        var totp by remember { mutableStateOf("") }
        var selectedDev by remember { mutableStateOf(prefs.getTargetDevice()) }
        var volume by remember { mutableStateOf(prefs.getTargetVolume()) }
        var targetDir by remember { mutableStateOf(prefs.getTargetDir()) }
        var enabled by remember { mutableStateOf(prefs.isBackupEnabled()) }
        var authMsg by remember { mutableStateOf<String?>(null) }
        var loading by remember { mutableStateOf(false) }
        var liveSummary by remember { mutableStateOf(prefs.getSummary()) }
        var workerStateText by remember { mutableStateOf("Idle") }

        // Poll WorkManager state & summary while tab is visible
        LaunchedEffect(Unit) {
            while (true) {
                val infos = withContext(Dispatchers.IO) {
                    WorkManager.getInstance(this@MainActivity).getWorkInfosByTag("cloudora_backup_now").get()
                }
                val latest = infos.lastOrNull()
                workerStateText = when (latest?.state) {
                    WorkInfo.State.RUNNING -> "Backing up..."
                    WorkInfo.State.ENQUEUED -> "Queued (waiting for network)"
                    WorkInfo.State.SUCCEEDED -> "Completed"
                    WorkInfo.State.FAILED -> "Failed"
                    else -> "Idle"
                }
                liveSummary = prefs.getSummary()
                delay(2000)
            }
        }

        val folderNames = remember(folderVersion) {
            prefs.getSourceUris().map { u ->
                DocumentFile.fromTreeUri(this@MainActivity, u)?.name ?: u.lastPathSegment ?: "Folder"
            }
        }

        val targetDeviceName = devices.firstOrNull { it.id == selectedDev }?.deviceName ?: selectedDev.ifBlank { "Not selected" }
        val volLabel = if (volume == "microsd") "SD Card" else "Internal Storage"

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("Auto-Backup to Redmi", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "New files in selected Samsung folders are backed up automatically while keeping their exact subfolder structure.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (!isSignedIn || devices.isEmpty()) {
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("1. Sign In & Load Redmi", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(value = email, onValueChange = { email = it }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(value = totp, onValueChange = { totp = it }, label = { Text("2FA Code (if enabled)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                            Button(
                                enabled = !loading && prefs.getServerUrl().startsWith("http") && email.isNotBlank() && password.isNotBlank(),
                                onClick = {
                                    loading = true
                                    authMsg = null
                                    lifecycleScope.launch(Dispatchers.IO) {
                                        val loginRes = CloudApiClient.login(prefs.getServerUrl(), email, password, totp)
                                        val devs = loginRes.getOrNull()?.let { ck ->
                                            CloudApiClient.getDevices(prefs.getServerUrl(), ck).getOrNull()?.let { Pair(ck, it) }
                                        }
                                        withContext(Dispatchers.Main) {
                                            loading = false
                                            if (devs != null) {
                                                prefs.saveSession(email, devs.first)
                                                if (selectedDev.isBlank() && devs.second.isNotEmpty()) {
                                                    selectedDev = devs.second.first().id
                                                    prefs.saveBackupTarget(selectedDev, volume, targetDir, enabled)
                                                }
                                                onDevicesLoaded(devs.second, devs.first)
                                                authMsg = "Connected! Found ${devs.second.size} Redmi device(s)."
                                            } else {
                                                authMsg = "Error: ${loginRes.exceptionOrNull()?.message}"
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(if (loading) "Connecting..." else "Sign In & Load Redmi")
                            }
                            authMsg?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        LaunchedEffect(devices) {
                            if (devices.isNotEmpty() && devices.none { it.id == selectedDev }) {
                                val next = devices.firstOrNull { it.status == "online" } ?: devices.first()
                                selectedDev = next.id
                                prefs.saveBackupTarget(next.id, volume, targetDir, enabled)
                            }
                        }
                        Text("Destination on Redmi", fontWeight = FontWeight.SemiBold)
                        devices.forEach { d ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                RadioButton(selected = selectedDev == d.id, onClick = {
                                    selectedDev = d.id
                                    prefs.saveBackupTarget(d.id, volume, targetDir, enabled)
                                })
                                Text("${d.deviceName} (${d.status})", modifier = Modifier.padding(top = 12.dp))
                            }
                        }

                        val selectedDeviceObj = devices.firstOrNull { it.id == selectedDev }
                        val intVol = selectedDeviceObj?.volumes?.firstOrNull { it.volumeKey == "internal" }
                        val sdVol = selectedDeviceObj?.volumes?.firstOrNull { it.volumeKey == "microsd" }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(
                                selected = volume == "internal",
                                onClick = {
                                    volume = "internal"
                                    prefs.saveBackupTarget(selectedDev, "internal", targetDir, enabled)
                                },
                                label = {
                                    Text(
                                        if (intVol != null) "Internal (${intVol.status})"
                                        else "Internal Storage"
                                    )
                                },
                            )
                            FilterChip(
                                selected = volume == "microsd",
                                onClick = {
                                    volume = "microsd"
                                    prefs.saveBackupTarget(selectedDev, "microsd", targetDir, enabled)
                                },
                                label = {
                                    Text(
                                        if (sdVol != null) "SD Card (${sdVol.status})"
                                        else "SD Card"
                                    )
                                },
                            )
                        }

                        OutlinedTextField(
                            value = targetDir,
                            onValueChange = {
                                targetDir = it
                                prefs.saveBackupTarget(selectedDev, volume, it, enabled)
                            },
                            label = { Text("Base Folder in Cloud (blank = Cloud root)") },
                            placeholder = { Text("Leave blank for Cloud base folder") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                            val cleanTarget = targetDir.trim('/')
                            val pathPreview = if (cleanTarget.isNotEmpty()) "$volLabel / $cleanTarget / <FolderName>" else "$volLabel / <FolderName>"
                            Text(
                                "Uploads into Redmi's writable folder:\n$targetDeviceName -> $pathPreview",
                                modifier = Modifier.padding(10.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Source Folders on This Phone", fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = onPickFolder) { Text("+ Add Folder") }
                            if (folderNames.isNotEmpty()) {
                                OutlinedButton(onClick = onClearFolders) { Text("Clear") }
                            }
                        }
                        Text("Watching: ${if (folderNames.isEmpty()) "None selected" else folderNames.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                        Text("Status: $workerStateText", fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
                        Text("Last run: $liveSummary", style = MaterialTheme.typography.bodySmall)
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Switch(checked = enabled, onCheckedChange = {
                                    enabled = it
                                    prefs.saveBackupTarget(selectedDev, volume, targetDir, it)
                                    onSchedule(it)
                                })
                                Text("Auto-backup (15m)", modifier = Modifier.padding(top = 12.dp))
                            }
                            Button(
                                onClick = onBackupNow,
                                enabled = isSignedIn && selectedDev.isNotBlank() && folderNames.isNotEmpty(),
                            ) {
                                Text("Backup Now")
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ServerSetupTab(
        currentUrl: String,
        isSignedIn: Boolean,
        updateState: UpdateUiState,
        onCheckForUpdates: () -> Unit,
        onOpenUpdateDialog: () -> Unit,
        onSave: (String) -> Unit,
        onSignOut: () -> Unit,
    ) {
        var url by remember(currentUrl) { mutableStateOf(currentUrl.ifBlank { "https://" }) }
        val dlUri = prefs.getDownloadFolderUri()
        val dlName = remember(folderVersion, dlUri) {
            dlUri?.let { DocumentFile.fromTreeUri(this@MainActivity, it)?.name ?: it.lastPathSegment }
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Server & Folder Settings", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Render Server URL") },
                placeholder = { Text("https://your-app.onrender.com") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(enabled = url.startsWith("http"), onClick = { onSave(url) }, modifier = Modifier.fillMaxWidth()) {
                Text("Save & Open Cloud")
            }

            if (isSignedIn) {
                OutlinedButton(onClick = onSignOut, modifier = Modifier.fillMaxWidth()) {
                    Text("Sign Out")
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            Text("Download Folder on This Phone", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "Configured folder: ${dlName ?: "Ask where to save every time"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { downloadFolderPicker.launch(null) }) {
                    Text("Select Download Folder")
                }
                if (dlUri != null) {
                    OutlinedButton(onClick = {
                        prefs.setDownloadFolderUri(null)
                        folderVersion++
                    }) {
                        Text("Always Ask")
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            Text("App Updates", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(
                "Installed version: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            updateState.statusMessage?.let { msg ->
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = onCheckForUpdates,
                    enabled = !updateState.isChecking,
                ) {
                    Text(if (updateState.isChecking) "Checking..." else "Check for Updates")
                }
                if (updateState.availableRelease != null && !updateState.showDialog) {
                    OutlinedButton(onClick = onOpenUpdateDialog) {
                        Text("View Update")
                    }
                }
            }
        }
    }
}
