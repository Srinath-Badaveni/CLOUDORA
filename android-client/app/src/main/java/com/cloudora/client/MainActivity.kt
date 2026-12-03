package com.cloudora.client

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.cloudora.client.ui.CloudViewModel
import com.cloudora.client.ui.components.*
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import com.cloudora.client.ui.theme.TabularStyle
import com.cloudora.client.ui.theme.ThemePreference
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
    private var pendingUploadTarget: Triple<String, String, String>? = null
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
        enableEdgeToEdge()
        prefs = ClientPrefs(this)

        setContent {
            var themePref by remember {
                mutableStateOf(
                    runCatching { ThemePreference.valueOf(prefs.getThemePreference()) }
                        .getOrDefault(ThemePreference.SYSTEM)
                )
            }

            CloudoraTheme(preference = themePref) {
                val palette = CloudoraTheme.palette
                val haptics = LocalHapticFeedback.current
                val cloudViewModel: CloudViewModel = viewModel()
                val cloudState by cloudViewModel.uiState.collectAsStateWithLifecycle()

                LaunchedEffect(Unit) {
                    cloudViewModel.initTargetDevice(prefs.getTargetDevice())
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
                    AuroraBackground(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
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
                    }
                    return@CloudoraTheme
                }

                var previewEntry by remember { mutableStateOf<RemoteEntryDto?>(null) }
                var previewBytes by remember { mutableStateOf<ByteArray?>(null) }
                var previewLoading by remember { mutableStateOf(false) }
                var previewError by remember { mutableStateOf<String?>(null) }
                var downloadPrompt by remember { mutableStateOf<RemoteEntryDto?>(null) }

                fun openPreviewItem(item: RemoteEntryDto) {
                    previewEntry = item
                    previewBytes = null
                    previewError = null
                    if (item.mimeCategory == "image" || item.mimeCategory == "text") {
                        previewLoading = true
                        val ck = cookie ?: return
                        lifecycleScope.launch(Dispatchers.IO) {
                            val res = CloudApiClient.fetchPreviewBytes(serverUrl, ck, cloudState.activeDeviceId, cloudState.activeVolume, item.relativePath)
                            withContext(Dispatchers.Main) {
                                previewLoading = false
                                res.onSuccess { previewBytes = it }.onFailure { previewError = it.message }
                            }
                        }
                    } else {
                        previewLoading = false
                    }
                }

                LaunchedEffect(cookie, serverUrl) {
                    if (cookie != null && serverUrl.startsWith("http")) {
                        cloudViewModel.reloadCloud(serverUrl, cookie, prefs)
                    }
                }

                BackHandler(enabled = selectedTab != 0 || cloudState.currentPath.isNotEmpty()) {
                    if (selectedTab == 1 && cloudState.currentPath.isNotEmpty()) {
                        cloudViewModel.navigatePath(
                            cloudState.currentPath.substringBeforeLast('/', ""),
                            serverUrl,
                            cookie ?: "",
                            prefs,
                        )
                    } else if (selectedTab != 0) {
                        selectedTab = 0
                    }
                }

                AuroraBackground(modifier = Modifier.fillMaxSize()) {
                Scaffold(
                    containerColor = Color.Transparent,
                    bottomBar = {
                        GlassNavigationBar(
                            items = listOf(
                                GlassNavItem(0, "Home", Icons.Rounded.Home),
                                GlassNavItem(1, "Files", Icons.Rounded.FolderOpen),
                                GlassNavItem(99, "Upload", Icons.Rounded.Add, isCenterAction = true),
                                GlassNavItem(2, "Backup", Icons.Rounded.CloudUpload),
                                GlassNavItem(3, "Profile", Icons.Rounded.Person),
                            ),
                            selectedId = selectedTab,
                            onSelect = { id ->
                                if (id == 99) {
                                    if (cloudState.activeDeviceId.isNotBlank()) {
                                        pendingUploadTarget = Triple(cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath)
                                        onUploadCompleteCallback = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs) }
                                        nativeUploadPicker.launch(arrayOf("*/*"))
                                    } else {
                                        selectedTab = 1
                                    }
                                } else {
                                    selectedTab = id
                                }
                            },
                        )
                    },
                ) { padding ->
                    Box(modifier = Modifier.padding(top = padding.calculateTopPadding()).fillMaxSize()) {
                        when (selectedTab) {
                            0 -> {
                                HomeDashboardScreen(
                                    userEmail = prefs.getEmail(),
                                    devices = cloudState.devices,
                                    selectedDeviceId = cloudState.activeDeviceId,
                                    entries = cloudState.entries,
                                    backupEnabled = prefs.isBackupEnabled(),
                                    backupSummary = prefs.getSummary(),
                                    uploadStatus = uploadBannerState,
                                    onOpenFiles = { cat, vol ->
                                        if (vol != cloudState.activeVolume) {
                                            cloudViewModel.selectVolume(vol, serverUrl, cookie ?: "", prefs)
                                        }
                                        if (cat != cloudState.activeCategory) {
                                            cloudViewModel.selectCategory(cat, serverUrl, cookie ?: "", prefs)
                                        }
                                        selectedTab = 1
                                    },
                                    onUploadClick = {
                                        pendingUploadTarget = Triple(cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath)
                                        onUploadCompleteCallback = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs) }
                                        nativeUploadPicker.launch(arrayOf("*/*"))
                                    },
                                    onOpenBackup = { selectedTab = 2 },
                                    onOpenProfile = { selectedTab = 3 },
                                    onRefresh = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs, forceRefresh = true) },
                                )
                            }
                            1 -> {
                                NativeCloudBrowserScreen(
                                    serverUrl = serverUrl,
                                    cookie = cookie ?: "",
                                    devices = cloudState.devices,
                                    selectedDeviceId = cloudState.activeDeviceId,
                                    onSelectDevice = { cloudViewModel.selectDevice(it, serverUrl, cookie ?: "", prefs) },
                                    volumeKey = cloudState.activeVolume,
                                    onSelectVolume = { cloudViewModel.selectVolume(it, serverUrl, cookie ?: "", prefs) },
                                    currentPath = cloudState.currentPath,
                                    onNavigatePath = { cloudViewModel.navigatePath(it, serverUrl, cookie ?: "", prefs) },
                                    category = cloudState.activeCategory,
                                    onSelectCategory = { cloudViewModel.selectCategory(it, serverUrl, cookie ?: "", prefs) },
                                    entries = cloudState.entries,
                                    stale = cloudState.stale,
                                    loading = cloudState.loading,
                                    error = cloudState.error,
                                    uploadStatus = uploadBannerState,
                                    onRefresh = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs, forceRefresh = true) },
                                    onUploadClick = {
                                        pendingUploadTarget = Triple(cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath)
                                        onUploadCompleteCallback = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs) }
                                        nativeUploadPicker.launch(arrayOf("*/*"))
                                    },
                                    onCreateFolder = { name ->
                                        val ck = cookie ?: return@NativeCloudBrowserScreen
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            CloudApiClient.createFolder(serverUrl, ck, cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath, name)
                                            withContext(Dispatchers.Main) { cloudViewModel.reloadCloud(serverUrl, ck, prefs) }
                                        }
                                    },
                                    onPreview = { item -> openPreviewItem(item) },
                                    onDownload = { item -> downloadPrompt = item },
                                    onShare = { item ->
                                        val ck = cookie ?: return@NativeCloudBrowserScreen
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val res = CloudApiClient.createEncryptedShare(serverUrl, ck, cloudState.activeDeviceId, cloudState.activeVolume, item.relativePath, item.name)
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
                                            CloudApiClient.renameEntry(serverUrl, ck, cloudState.activeDeviceId, cloudState.activeVolume, item.relativePath, newName)
                                            withContext(Dispatchers.Main) { cloudViewModel.reloadCloud(serverUrl, ck, prefs) }
                                        }
                                    },
                                    onDelete = { item ->
                                        val ck = cookie ?: return@NativeCloudBrowserScreen
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            CloudApiClient.deleteEntry(serverUrl, ck, cloudState.activeDeviceId, cloudState.activeVolume, item.relativePath)
                                            withContext(Dispatchers.Main) { cloudViewModel.reloadCloud(serverUrl, ck, prefs) }
                                        }
                                    },
                                )
                            }
                            2 -> AutoBackupTab(
                                prefs = prefs,
                                devices = cloudState.devices,
                                isSignedIn = cookie != null,
                                folderVersion = folderVersion,
                                onDevicesLoaded = { list, newCookie ->
                                    cloudViewModel.updateDevices(list)
                                    cookie = newCookie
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
                            3 -> ServerSetupTab(
                                currentUrl = serverUrl,
                                isSignedIn = cookie != null,
                                devices = cloudState.devices,
                                selectedDeviceId = cloudState.activeDeviceId,
                                volumeKey = cloudState.activeVolume,
                                onRefreshStatus = {
                                    val ck = cookie
                                    if (ck != null && serverUrl.startsWith("http")) {
                                        cloudViewModel.reloadCloud(serverUrl, ck, prefs, forceRefresh = true)
                                    }
                                },
                                updateState = updateUiState,
                                themePref = themePref,
                                onSelectTheme = { next ->
                                    themePref = next
                                    prefs.setThemePreference(next.name)
                                },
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
                }

                previewEntry?.let { entry ->
                    val previewFiles = remember(cloudState.entries) { cloudState.entries.filter { !it.isDir } }
                    val currentIdx = previewFiles.indexOfFirst { it.relativePath == entry.relativePath }
                    val hasPrev = currentIdx > 0
                    val hasNext = currentIdx >= 0 && currentIdx < previewFiles.lastIndex
                    NativePreviewDialog(
                        entry = entry,
                        bytes = previewBytes,
                        loading = previewLoading,
                        error = previewError,
                        currentIndex = if (currentIdx >= 0) currentIdx else 0,
                        totalCount = previewFiles.size,
                        hasPrev = hasPrev,
                        hasNext = hasNext,
                        onPrev = { if (hasPrev) openPreviewItem(previewFiles[currentIdx - 1]) },
                        onNext = { if (hasNext) openPreviewItem(previewFiles[currentIdx + 1]) },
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
                        containerColor = palette.surface,
                        title = { Text("Save File") },
                        text = {
                            Text(
                                if (savedDirName != null) "Save \"${entry.name}\" into \"$savedDirName\"?"
                                else "Choose where to save \"${entry.name}\" on your phone."
                            )
                        },
                        confirmButton = {
                            CloudoraButton(
                                text = if (savedDirName != null) "Save to $savedDirName" else "Choose Folder...",
                                height = 42.dp,
                                onClick = {
                                    downloadPrompt = null
                                    val ck = cookie ?: return@CloudoraButton
                                    if (savedDirUri != null) {
                                        val dir = DocumentFile.fromTreeUri(this@MainActivity, savedDirUri)
                                        val doc = dir?.createFile("application/octet-stream", entry.name)
                                        if (doc != null) {
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                CloudApiClient.downloadToUri(
                                                    this@MainActivity,
                                                    serverUrl,
                                                    ck,
                                                    cloudState.activeDeviceId,
                                                    entry.volumeKey,
                                                    entry.relativePath,
                                                    doc.uri,
                                                )
                                            }
                                            return@CloudoraButton
                                        }
                                    }
                                    pendingDownloadEntry = entry
                                    saveDownloadPicker.launch(entry.name)
                                },
                            )
                        },
                        dismissButton = {
                            CloudoraButton(text = "Cancel", variant = ButtonVariant.Ghost, height = 42.dp, onClick = { downloadPrompt = null })
                        },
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
        val palette = CloudoraTheme.palette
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
        var workerTone by remember { mutableStateOf(StatusTone.Muted) }

        LaunchedEffect(Unit) {
            while (true) {
                val infos = withContext(Dispatchers.IO) {
                    WorkManager.getInstance(this@MainActivity).getWorkInfosByTag("cloudora_backup_now").get()
                }
                val latest = infos.lastOrNull()
                when (latest?.state) {
                    WorkInfo.State.RUNNING -> { workerStateText = "Backing up..."; workerTone = StatusTone.Accent }
                    WorkInfo.State.ENQUEUED -> { workerStateText = "Queued"; workerTone = StatusTone.Warn }
                    WorkInfo.State.SUCCEEDED -> { workerStateText = "Completed"; workerTone = StatusTone.Ok }
                    WorkInfo.State.FAILED -> { workerStateText = "Failed"; workerTone = StatusTone.Danger }
                    else -> { workerStateText = "Idle"; workerTone = StatusTone.Muted }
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
            modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
            contentPadding = PaddingValues(top = CloudoraSpacing.md, bottom = 108.dp),
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Auto-Backup", style = MaterialTheme.typography.headlineSmall, color = palette.text)
                        Text(
                            "Mirror selected phone folders to your Redmi automatically.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                    StatusPill(text = workerStateText, tone = workerTone, showDot = true)
                }
            }

            if (!isSignedIn || devices.isEmpty()) {
                item {
                    CloudoraCard {
                        StepperHeader(step = "0", title = "Connect Account")
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        OutlinedTextField(value = email, onValueChange = { email = it }, label = { Text("Email") }, singleLine = true, shape = ControlShape, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Password") }, singleLine = true, shape = ControlShape, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        OutlinedTextField(value = totp, onValueChange = { totp = it }, label = { Text("2FA Code (if enabled)") }, singleLine = true, shape = ControlShape, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(CloudoraSpacing.sm))
                        CloudoraButton(
                            text = if (loading) "Connecting..." else "Sign In & Load Redmi",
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
                        )
                        authMsg?.let {
                            Spacer(Modifier.height(CloudoraSpacing.xs))
                            Text(it, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        }
                    }
                }
            }

            // Step 1: Destination
            item {
                CloudoraCard {
                    LaunchedEffect(devices) {
                        if (devices.isNotEmpty() && devices.none { it.id == selectedDev }) {
                            val next = devices.firstOrNull { it.status == "online" } ?: devices.first()
                            selectedDev = next.id
                            prefs.saveBackupTarget(next.id, volume, targetDir, enabled)
                        }
                    }
                    StepperHeader(step = "1", title = "Destination on Redmi")
                    Spacer(Modifier.height(CloudoraSpacing.xs))

                    devices.forEach { d ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            RadioButton(
                                selected = selectedDev == d.id,
                                onClick = {
                                    selectedDev = d.id
                                    prefs.saveBackupTarget(d.id, volume, targetDir, enabled)
                                },
                            )
                            Text(d.deviceName, style = MaterialTheme.typography.bodyMedium, color = palette.text)
                            StatusPill(
                                text = d.status,
                                tone = if (d.status == "online") StatusTone.Ok else StatusTone.Danger,
                            )
                        }
                    }

                    val selectedDeviceObj = devices.firstOrNull { it.id == selectedDev }
                    val intVol = selectedDeviceObj?.volumes?.firstOrNull { it.volumeKey == "internal" }
                    val sdVol = selectedDeviceObj?.volumes?.firstOrNull { it.volumeKey == "microsd" }

                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                        CloudoraChip(
                            label = if (intVol != null) "Internal (${intVol.status})" else "Internal",
                            selected = volume == "internal",
                            onClick = {
                                volume = "internal"
                                prefs.saveBackupTarget(selectedDev, "internal", targetDir, enabled)
                            },
                        )
                        CloudoraChip(
                            label = if (sdVol != null) "SD Card (${sdVol.status})" else "SD Card",
                            selected = volume == "microsd",
                            onClick = {
                                volume = "microsd"
                                prefs.saveBackupTarget(selectedDev, "microsd", targetDir, enabled)
                            },
                        )
                    }

                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    OutlinedTextField(
                        value = targetDir,
                        onValueChange = {
                            targetDir = it
                            prefs.saveBackupTarget(selectedDev, volume, it, enabled)
                        },
                        label = { Text("Base Folder in Cloud (blank = root)") },
                        placeholder = { Text("Leave blank for Cloud base folder") },
                        singleLine = true,
                        shape = ControlShape,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    Surface(
                        shape = ControlShape,
                        color = palette.surface2,
                        border = BorderStroke(1.dp, palette.border),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val cleanTarget = targetDir.trim('/')
                        val pathPreview = if (cleanTarget.isNotEmpty()) "$volLabel / $cleanTarget / <FolderName>" else "$volLabel / <FolderName>"
                        Text(
                            text = "$targetDeviceName -> $pathPreview",
                            modifier = Modifier.padding(CloudoraSpacing.sm),
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            }

            // Step 2: Sources
            item {
                CloudoraCard {
                    StepperHeader(step = "2", title = "Source Folders")
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Text(
                        text = if (folderNames.isEmpty()) "No phone folders selected yet." else "Watching: ${folderNames.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (folderNames.isEmpty()) palette.muted else palette.text,
                    )
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                        CloudoraButton(
                            text = "Add Folder",
                            onClick = onPickFolder,
                            variant = ButtonVariant.Secondary,
                            leadingIcon = Icons.Rounded.CreateNewFolder,
                            height = 44.dp,
                        )
                        if (folderNames.isNotEmpty()) {
                            CloudoraButton(
                                text = "Clear",
                                onClick = onClearFolders,
                                variant = ButtonVariant.Ghost,
                                height = 44.dp,
                            )
                        }
                    }
                }
            }

            // Step 3: Schedule
            item {
                CloudoraCard {
                    StepperHeader(step = "3", title = "Schedule & Run")
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = CloudoraSpacing.sm)) {
                            Text("Automatic 15-min backup", style = MaterialTheme.typography.bodyMedium, color = palette.text)
                            Text(
                                "WorkManager runs every 15 minutes when connected to Wi-Fi or mobile data.",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.muted,
                            )
                        }
                        Switch(
                            checked = enabled,
                            onCheckedChange = {
                                enabled = it
                                prefs.saveBackupTarget(selectedDev, volume, targetDir, it)
                                onSchedule(it)
                            },
                        )
                    }

                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Text("Last run: $liveSummary", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    CloudoraButton(
                        text = "Backup Now",
                        onClick = onBackupNow,
                        enabled = isSignedIn && selectedDev.isNotBlank() && folderNames.isNotEmpty(),
                        leadingIcon = Icons.Rounded.Backup,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    @Composable
    private fun StepperHeader(step: String, title: String) {
        val palette = CloudoraTheme.palette
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
        ) {
            Surface(
                shape = CircleShape,
                color = palette.accentSoft,
                modifier = Modifier.size(26.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(step, style = MaterialTheme.typography.labelSmall, color = palette.accent)
                }
            }
            Text(title, style = MaterialTheme.typography.titleMedium, color = palette.text)
        }
    }

    @Composable
    private fun ServerSetupTab(
        currentUrl: String,
        isSignedIn: Boolean,
        devices: List<DeviceDto>,
        selectedDeviceId: String,
        volumeKey: String,
        onRefreshStatus: () -> Unit,
        updateState: UpdateUiState,
        themePref: ThemePreference,
        onSelectTheme: (ThemePreference) -> Unit,
        onCheckForUpdates: () -> Unit,
        onOpenUpdateDialog: () -> Unit,
        onSave: (String) -> Unit,
        onSignOut: () -> Unit,
    ) {
        val palette = CloudoraTheme.palette
        var url by remember(currentUrl) { mutableStateOf(currentUrl.ifBlank { "https://" }) }
        val dlUri = prefs.getDownloadFolderUri()
        val dlName = remember(folderVersion, dlUri) {
            dlUri?.let { DocumentFile.fromTreeUri(this@MainActivity, it)?.name ?: it.lastPathSegment }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
            contentPadding = PaddingValues(top = CloudoraSpacing.md, bottom = 108.dp),
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
        ) {
            item {
                Text("Server & Settings", style = MaterialTheme.typography.headlineSmall, color = palette.text)
            }

            item {
                val activeDevice = devices.firstOrNull { it.id == selectedDeviceId } ?: devices.firstOrNull()
                val isOnline = activeDevice?.status == "online"
                val activeVol = activeDevice?.volumes?.firstOrNull { it.volumeKey == volumeKey }
                val usedPct = if (activeVol != null && activeVol.totalBytes > 0) {
                    ((activeVol.usedBytes * 100) / activeVol.totalBytes).toInt().coerceIn(0, 100)
                } else 0

                Text("AGENT STATUS", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                CloudoraCard(contentPadding = PaddingValues(CloudoraSpacing.md)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.md),
                    ) {
                        StorageRing(
                            percent = usedPct,
                            size = 64.dp,
                            strokeWidth = 6.dp,
                            label = "Storage used $usedPct%",
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                            ) {
                                Text(
                                    text = activeDevice?.deviceName ?: "No Redmi Paired",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = palette.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                StatusPill(
                                    text = if (isOnline) "Online" else "Offline",
                                    tone = if (isOnline) StatusTone.Ok else StatusTone.Danger,
                                    showDot = true,
                                )
                            }
                            Text(
                                text = if (activeVol != null && activeVol.totalBytes > 0) {
                                    "${fmtBytes(activeVol.availableBytes)} free of ${fmtBytes(activeVol.totalBytes)}"
                                } else {
                                    "Tap refresh to sync storage"
                                },
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                color = palette.muted,
                            )
                        }
                        CloudoraIconButton(
                            icon = Icons.Rounded.Refresh,
                            contentDescription = "Refresh status",
                            onClick = onRefreshStatus,
                        )
                    }
                }
            }

            item {
                Text("SERVER CONNECTION", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                CloudoraCard {
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("Render Server URL") },
                        placeholder = { Text("https://your-app.onrender.com") },
                        singleLine = true,
                        shape = ControlShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    CloudoraButton(
                        text = "Save & Open Cloud",
                        enabled = url.startsWith("http"),
                        onClick = { onSave(url) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item {
                Text("APPEARANCE", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                CloudoraCard {
                    Text("Theme", style = MaterialTheme.typography.titleMedium, color = palette.text)
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    SegmentedControl(
                        selected = themePref,
                        options = listOf(
                            SegmentedOption(ThemePreference.SYSTEM, "System"),
                            SegmentedOption(ThemePreference.DARK, "Dark"),
                            SegmentedOption(ThemePreference.LIGHT, "Light"),
                        ),
                        onSelect = onSelectTheme,
                    )
                }
            }

            item {
                Text("DOWNLOADS", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                CloudoraCard {
                    Text("Download Folder", style = MaterialTheme.typography.titleMedium, color = palette.text)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = dlName ?: "Ask where to save every time",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                        CloudoraButton(
                            text = "Select Folder",
                            variant = ButtonVariant.Secondary,
                            onClick = { downloadFolderPicker.launch(null) },
                            height = 44.dp,
                        )
                        if (dlUri != null) {
                            CloudoraButton(
                                text = "Always Ask",
                                variant = ButtonVariant.Ghost,
                                height = 44.dp,
                                onClick = {
                                    prefs.setDownloadFolderUri(null)
                                    folderVersion++
                                },
                            )
                        }
                    }
                }
            }

            item {
                Text("APP UPDATES", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                Spacer(Modifier.height(CloudoraSpacing.xs))
                CloudoraCard {
                    Text(
                        text = "Installed: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.text,
                    )
                    updateState.statusMessage?.let { msg ->
                        Spacer(Modifier.height(4.dp))
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.accent2)
                    }
                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                        CloudoraButton(
                            text = if (updateState.isChecking) "Checking..." else "Check for Updates",
                            enabled = !updateState.isChecking,
                            variant = ButtonVariant.Secondary,
                            onClick = onCheckForUpdates,
                            height = 44.dp,
                        )
                        if (updateState.availableRelease != null && !updateState.showDialog) {
                            CloudoraButton(
                                text = "View Update",
                                onClick = onOpenUpdateDialog,
                                height = 44.dp,
                            )
                        }
                    }
                }
            }

            if (isSignedIn) {
                item {
                    Text("ACCOUNT", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    CloudoraButton(
                        text = "Sign Out",
                        variant = ButtonVariant.Danger,
                        leadingIcon = Icons.Rounded.Logout,
                        onClick = onSignOut,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}
