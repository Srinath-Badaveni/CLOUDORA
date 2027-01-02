package com.cloudora.client

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
import com.cloudora.client.intelligence.IntelligenceNotificationWorker
import com.cloudora.client.ui.CloudViewModel
import com.cloudora.client.ui.CollectionsScreen
import com.cloudora.client.ui.FullScreenMediaViewer
import com.cloudora.client.ui.GalleryPlaceholderSection
import com.cloudora.client.ui.IntelligenceDashboardScreen
import com.cloudora.client.ui.IntelligenceSettingsScreen
import com.cloudora.client.ui.LibraryHubScreen
import com.cloudora.client.ui.LibraryRoute
import com.cloudora.client.ui.LibrarySubPageHeader
import com.cloudora.client.ui.MemoriesScreen
import com.cloudora.client.ui.PhotosTimelineScreen
import com.cloudora.client.ui.SearchScreen
import com.cloudora.client.ui.YearlyHighlightsScreen
import com.cloudora.client.ui.components.*
import com.cloudora.client.ui.theme.CloudoraSpacing
import com.cloudora.client.ui.theme.CloudoraTheme
import com.cloudora.client.ui.theme.ControlShape
import com.cloudora.client.ui.theme.TabularStyle
import com.cloudora.client.ui.theme.ThemePreference
import com.cloudora.client.ui.theme.ThemePreset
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
    private var pendingDownloadQuality: String = "original"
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

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val nativeUploadPicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        val target = pendingUploadTarget ?: return@registerForActivityResult
        val cookie = prefs.getCookie() ?: return@registerForActivityResult
        if (uris.isEmpty()) return@registerForActivityResult

        lifecycleScope.launch(Dispatchers.IO) {
            val serverUrl = prefs.getServerUrl()
            var resolvedDeviceId = target.first
            var resolvedVolumeKey = target.second.ifBlank { "internal" }
            if (resolvedDeviceId.isBlank()) {
                val devs = CloudApiClient.getDevices(serverUrl, cookie).getOrNull().orEmpty()
                val dev = devs.firstOrNull { it.id == prefs.getTargetDevice() }
                    ?: devs.firstOrNull { it.status == "online" }
                    ?: devs.firstOrNull()
                if (dev != null) {
                    resolvedDeviceId = dev.id
                    val vol = dev.volumes.firstOrNull { it.volumeKey == resolvedVolumeKey && it.status == "writable" }
                        ?: dev.volumes.firstOrNull { it.status == "writable" }
                    if (vol != null) resolvedVolumeKey = vol.volumeKey
                }
            }

            if (resolvedDeviceId.isBlank()) {
                val errMsg = "No connected storage device found. Connect Redmi Agent first."
                UploadProgressTracker.startSession("Upload", uris.size, 0L)
                UploadProgressTracker.finishSession(errMsg, lastError = errMsg)
                UploadNotificationHelper.postCompleted(this@MainActivity, UploadProgressTracker.state.value)
                withContext(Dispatchers.Main) {
                    uploadBannerState = errMsg
                }
                return@launch
            }

            val metas = uris.map { queryUriMeta(it) }
            val totalBytes = metas.sumOf { it.second.coerceAtLeast(0L) }
            val initialEntries = uris.mapIndexed { idx, uri ->
                val (name, size) = metas[idx]
                val rel = if (target.third.isNotBlank()) "${target.third.trim('/')}/$name" else name
                UploadFileEntry(
                    id = uri.toString(),
                    name = name,
                    relativePath = rel,
                    totalBytes = size.coerceAtLeast(0L),
                    status = UploadFileStatus.PENDING,
                )
            }
            UploadProgressTracker.startSession(
                mode = "Upload",
                totalFiles = uris.size,
                totalBytes = totalBytes,
                files = initialEntries,
            )
            UploadNotificationHelper.postProgress(this@MainActivity, UploadProgressTracker.state.value)

            val existing = CloudApiClient.listAllEntriesInDir(
                serverUrl = serverUrl,
                cookie = cookie,
                deviceId = resolvedDeviceId,
                volumeKey = resolvedVolumeKey,
                path = target.third,
            ).getOrNull()
                ?.filter { !it.isDir }
                ?.associate { it.name to it.size }
                ?: emptyMap()

            var completedBytes = 0L
            var uploadedCount = 0
            var skippedCount = 0
            var failedCount = 0
            var lastError: String? = null
            var lastNotifyMs = 0L

            CloudApiClient.beginThumbBatch()
            try {
                for ((idx, uri) in uris.withIndex()) {
                val fileId = uri.toString()
                val (name, size) = metas[idx]
                val safeSize = size.coerceAtLeast(0L)
                val bytesBefore = completedBytes

                if (existing[name] == safeSize) {
                    skippedCount++
                    completedBytes += safeSize
                    UploadProgressTracker.updateFileProgress(
                        fileId = fileId,
                        fileName = name,
                        fileIndex = idx + 1,
                        fileUploadedBytes = safeSize,
                        fileTotalBytes = safeSize,
                        completedBytesBeforeFile = bytesBefore,
                    )
                    UploadProgressTracker.recordFileOutcome(fileId = fileId, fileName = name, skipped = true)
                    UploadNotificationHelper.postProgress(this@MainActivity, UploadProgressTracker.state.value)
                    continue
                }

                UploadProgressTracker.updateFileProgress(
                    fileId = fileId,
                    fileName = name,
                    fileIndex = idx + 1,
                    fileUploadedBytes = 0L,
                    fileTotalBytes = safeSize,
                    completedBytesBeforeFile = bytesBefore,
                )
                UploadNotificationHelper.postProgress(this@MainActivity, UploadProgressTracker.state.value)
                withContext(Dispatchers.Main) {
                    uploadBannerState = "Uploading ${idx + 1}/${uris.size}: $name..."
                }

                val res = CloudApiClient.uploadUriInChunks(
                    context = this@MainActivity,
                    serverUrl = serverUrl,
                    cookie = cookie,
                    deviceId = resolvedDeviceId,
                    volumeKey = resolvedVolumeKey,
                    targetDir = target.third,
                    fileName = name,
                    totalSize = safeSize,
                    sourceUri = uri,
                    prefs = prefs,
                    onProgress = { fileDone, fileTotal ->
                        UploadProgressTracker.updateFileProgress(
                            fileId = fileId,
                            fileName = name,
                            fileIndex = idx + 1,
                            fileUploadedBytes = fileDone,
                            fileTotalBytes = fileTotal,
                            completedBytesBeforeFile = bytesBefore,
                        )
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyMs >= 350L || fileDone >= fileTotal) {
                            lastNotifyMs = now
                            UploadNotificationHelper.postProgress(this@MainActivity, UploadProgressTracker.state.value)
                            val pct = if (fileTotal > 0L) ((fileDone * 100L) / fileTotal).toInt().coerceIn(0, 100) else 0
                            launch(Dispatchers.Main) {
                                uploadBannerState = "Uploading ${idx + 1}/${uris.size}: $name ($pct%)"
                            }
                        }
                    },
                )
                completedBytes += safeSize
                if (res.isSuccess) {
                    uploadedCount++
                    val resumedFrom = res.getOrNull()?.resumedFromBytes ?: 0L
                    UploadProgressTracker.recordFileOutcome(fileId = fileId, fileName = name, uploaded = true, resumedFromBytes = resumedFrom)
                } else {
                    failedCount++
                    lastError = res.exceptionOrNull()?.message ?: "Upload failed"
                    UploadProgressTracker.recordFileOutcome(fileId = fileId, fileName = name, failed = true, error = lastError)
                }
            }
            } finally {
                CloudApiClient.endThumbBatch(serverUrl, cookie, resolvedDeviceId, resolvedVolumeKey)
            }

            val summary = if (failedCount == 0) {
                "Committed $uploadedCount, skipped $skippedCount same file(s)"
            } else {
                "Committed $uploadedCount, skipped $skippedCount, failed $failedCount${if (!lastError.isNullOrBlank()) ": $lastError" else ""}"
            }
            UploadProgressTracker.finishSession(summaryMessage = summary, lastError = lastError)
            UploadNotificationHelper.postCompleted(this@MainActivity, UploadProgressTracker.state.value)

            withContext(Dispatchers.Main) {
                if (failedCount > 0) {
                    uploadBannerState = summary
                } else {
                    uploadBannerState = summary
                    onUploadCompleteCallback?.invoke()
                    delay(3500L)
                    if (uploadBannerState == summary) {
                        uploadBannerState = null
                    }
                }
            }
        }
    }

    private val saveDownloadPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri: Uri? ->
        val entry = pendingDownloadEntry ?: return@registerForActivityResult
        pendingDownloadEntry = null
        val quality = pendingDownloadQuality
        pendingDownloadQuality = "original"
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
                    entryId = entry.entryId,
                    encryptionVersion = entry.encryptionVersion,
                    quality = quality,
                )
            }
        }
    }

    private val cloudFolderUploadPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        val target = pendingUploadTarget ?: return@registerForActivityResult
        val cookie = prefs.getCookie() ?: return@registerForActivityResult
        if (treeUri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            val serverUrl = prefs.getServerUrl()
            var resolvedDeviceId = target.first
            var resolvedVolumeKey = target.second.ifBlank { "internal" }
            if (resolvedDeviceId.isBlank()) {
                val devs = CloudApiClient.getDevices(serverUrl, cookie).getOrNull().orEmpty()
                val dev = devs.firstOrNull { it.id == prefs.getTargetDevice() }
                    ?: devs.firstOrNull { it.status == "online" }
                    ?: devs.firstOrNull()
                if (dev != null) {
                    resolvedDeviceId = dev.id
                    val vol = dev.volumes.firstOrNull { it.volumeKey == resolvedVolumeKey && it.status == "writable" }
                        ?: dev.volumes.firstOrNull { it.status == "writable" }
                    if (vol != null) resolvedVolumeKey = vol.volumeKey
                }
            }
            if (resolvedDeviceId.isBlank()) {
                withContext(Dispatchers.Main) {
                    uploadBannerState = "No connected storage device found. Connect Redmi Agent first."
                }
                return@launch
            }
            UploadProgressTracker.startSession("Folder Upload", 0, 0L)
            withContext(Dispatchers.Main) { uploadBannerState = "Scanning folder..." }
            val result = runCatching {
                CloudApiClient.uploadTreeUriRecursive(
                    context = this@MainActivity,
                    serverUrl = serverUrl,
                    cookie = cookie,
                    deviceId = resolvedDeviceId,
                    volumeKey = resolvedVolumeKey,
                    targetParentDir = target.third,
                    treeUri = treeUri,
                    prefs = prefs,
                    onProgress = { doneFiles, totalFiles, name, doneBytes, totBytes ->
                        val pct = if (totBytes > 0L) ((doneBytes * 100L) / totBytes).toInt().coerceIn(0, 100) else 0
                        launch(Dispatchers.Main) {
                            uploadBannerState = "Folder (${doneFiles + 1}/$totalFiles): $name ($pct%)"
                        }
                    },
                )
            }
            withContext(Dispatchers.Main) {
                val (banner, errMsg) = result.fold(
                    onSuccess = { (up, skip, fail) ->
                        if (up > 0 || skip > 0) onUploadCompleteCallback?.invoke()
                        val msg = if (fail > 0) {
                            "Folder upload: $up uploaded, $skip skipped, $fail failed"
                        } else {
                            "Folder upload done: $up uploaded, $skip skipped"
                        }
                        msg to (if (fail > 0) "$fail file(s) failed" else null)
                    },
                    onFailure = { err ->
                        val msg = "Folder upload failed: ${err.message}"
                        msg to (err.message ?: "Folder upload failed")
                    }
                )
                uploadBannerState = banner
                UploadProgressTracker.finishSession(banner, errMsg)
                delay(3500L)
                if (uploadBannerState == banner) uploadBannerState = null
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

    private var lanNsdDiscovery: LanNsdDiscoveryManager? = null

    private var pendingGoogleAuthCodeState by mutableStateOf<String?>(null)
    private var pendingDropOAuthCodeState by mutableStateOf<String?>(null)
    private var pendingDropSharedUrisState by mutableStateOf<List<Uri>>(emptyList())

    @Suppress("DEPRECATION")
    private fun handleGoogleAuthIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action == Intent.ACTION_SEND) {
            val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
            if (uri != null) {
                pendingDropSharedUrisState = listOf(uri)
                return
            }
        } else if (action == Intent.ACTION_SEND_MULTIPLE) {
            val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            }
            if (!uris.isNullOrEmpty()) {
                pendingDropSharedUrisState = uris
                return
            }
        }
        val data = intent.data ?: return
        if (data.scheme == "cloudora" && data.host == "auth" && data.path?.startsWith("/google") == true) {
            val code = data.getQueryParameter("code")?.trim().orEmpty()
            if (code.isNotEmpty()) {
                pendingGoogleAuthCodeState = code
            }
        } else if (data.scheme == "cloudora" && data.host == "drop" && data.path?.startsWith("/oauth") == true) {
            val code = data.getQueryParameter("code")?.trim().orEmpty()
            if (code.isNotEmpty()) {
                pendingDropOAuthCodeState = code
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleGoogleAuthIntent(intent)
    }

    override fun onDestroy() {
        lanNsdDiscovery?.stopDiscovery()
        CloudApiClient.lanDiscoveryProvider = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        prefs = ClientPrefs(this)
        handleGoogleAuthIntent(intent)
        lanNsdDiscovery = LanNsdDiscoveryManager(this).also { mgr ->
            CloudApiClient.lanDiscoveryProvider = { mgr.devices.value }
            mgr.startDiscovery()
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        runCatching {
            val wm = WorkManager.getInstance(this)
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val intReq = PeriodicWorkRequestBuilder<IntelligenceNotificationWorker>(1, java.util.concurrent.TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            wm.enqueueUniquePeriodicWork("cloudora_intelligence_periodic", ExistingPeriodicWorkPolicy.KEEP, intReq)
        }

        val initialDeepLinkRoute = intent?.getStringExtra("cloudora_route") ?: ""

        setContent {
            var themePref by remember {
                mutableStateOf(
                    runCatching { ThemePreference.valueOf(prefs.getThemePreference()) }
                        .getOrDefault(ThemePreference.SYSTEM)
                )
            }
            var themePreset by remember {
                mutableStateOf(
                    runCatching { ThemePreset.valueOf(prefs.getThemePreset()) }
                        .getOrDefault(ThemePreset.AURORA_CLOUD)
                )
            }
            var reduceMotion by remember { mutableStateOf(prefs.isReduceMotion()) }
            var hapticsEnabled by remember { mutableStateOf(prefs.isHapticsEnabled()) }
            var wifiOnlyDrop by remember { mutableStateOf(prefs.isWifiOnlyDrop()) }
            var thumbQuality by remember { mutableStateOf(prefs.getThumbnailQuality()) }

            CloudoraTheme(
                preference = themePref,
                preset = themePreset,
                reduceMotion = reduceMotion,
                hapticsEnabled = hapticsEnabled,
            ) {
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
                var selectedTab by remember { mutableIntStateOf(if (initialDeepLinkRoute.isNotBlank()) 4 else 0) }
                var libraryRoute by remember {
                    mutableStateOf(
                        when (initialDeepLinkRoute) {
                            "cloud" -> LibraryRoute.CloudServices
                            "transfers", "backup" -> LibraryRoute.Backup
                            "devices" -> LibraryRoute.Profile
                            "intelligence_settings" -> LibraryRoute.IntelligenceSettings
                            "intelligence" -> LibraryRoute.Intelligence
                            else -> if (initialDeepLinkRoute.isNotBlank()) LibraryRoute.Intelligence else LibraryRoute.Hub
                        }
                    )
                }

                LaunchedEffect(pendingDropSharedUrisState) {
                    if (pendingDropSharedUrisState.isNotEmpty()) {
                        selectedTab = 4
                        libraryRoute = LibraryRoute.Drop
                    }
                }

                if (cookie == null || !serverUrl.startsWith("http")) {
                    AuroraBackground(modifier = Modifier.fillMaxSize()) {
                        Box(modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                            SingleSignInScreen(
                                initialServerUrl = serverUrl,
                                initialEmail = prefs.getEmail(),
                                pendingGoogleCode = pendingGoogleAuthCodeState,
                                onConsumeGoogleCode = { pendingGoogleAuthCodeState = null },
                                onSignedIn = { url, newCookie, email ->
                                    if (!prefs.getEmail().equals(email.trim(), ignoreCase = true)) {
                                        prefs.clearVaultKey()
                                        prefs.clearV3Hierarchy()
                                    }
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
                var previewLocalFile by remember { mutableStateOf<File?>(null) }
                var previewLoading by remember { mutableStateOf(false) }
                var previewError by remember { mutableStateOf<String?>(null) }
                var downloadPrompt by remember { mutableStateOf<RemoteEntryDto?>(null) }
                var mediaViewerState by remember { mutableStateOf<Pair<RemoteEntryDto, List<RemoteEntryDto>>?>(null) }
                var pendingAlbumAddItems by remember { mutableStateOf<List<RemoteEntryDto>>(emptyList()) }

                LaunchedEffect(cookie, serverUrl) {
                    val ck = cookie
                    if (!ck.isNullOrBlank() && serverUrl.isNotBlank()) {
                        withContext(Dispatchers.IO) {
                            CloudApiClient.enrollAndSyncWithWebApproval(prefs, serverUrl, ck)
                        }
                    }
                }

                fun openFileWithSystemApp(file: File, fileName: String) {
                    runCatching {
                        val ext = fileName.substringAfterLast('.', "").lowercase()
                        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                        val uri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", file)
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, mime)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(Intent.createChooser(intent, "Open $fileName"))
                    }.onFailure { err ->
                        previewError = "No app found to open this file: ${err.message}"
                    }
                }

                fun openPreviewItem(item: RemoteEntryDto) {
                    previewEntry = item
                    previewBytes = null
                    previewLocalFile = null
                    previewError = null
                    val ck = cookie ?: return
                    val ext = item.name.substringAfterLast('.', "").lowercase()
                    val isVid = item.mimeCategory == "video" || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v")
                    if (isVid) {
                        // Video streams chunk-by-chunk via E2eeVideoStreamProxy instead of downloading the whole file upfront
                        previewLoading = false
                        return
                    }
                    val effDevId = item.deviceId.ifBlank { cloudState.activeDeviceId }
                    val effVolKey = item.volumeKey.ifBlank { cloudState.activeVolume }
                    val isImg = item.mimeCategory == "image" || ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif")
                    val isTxt = item.mimeCategory == "text" || ext in setOf(
                        "txt", "md", "csv", "json", "log", "xml", "yaml", "yml",
                        "html", "htm", "css", "js", "ts", "tsx", "jsx", "py", "kt", "java", "sql", "sh", "ini", "conf"
                    )
                    previewLoading = true
                    lifecycleScope.launch(Dispatchers.IO) {
                        com.cloudora.client.crypto.MediaCacheManager.pruneExpired(cacheDir)
                        if (isImg) {
                            val cached = com.cloudora.client.crypto.MediaCacheManager.getCachedFile(
                                cacheDir,
                                effDevId,
                                item,
                            )
                            if (cached != null) {
                                val cachedBytes = runCatching { cached.readBytes() }.getOrNull()
                                if (cachedBytes != null && cachedBytes.isNotEmpty()) {
                                    withContext(Dispatchers.Main) {
                                        previewLoading = false
                                        previewBytes = cachedBytes
                                    }
                                    return@launch
                                }
                            }
                        }
                        if (isImg || isTxt) {
                            val res = CloudApiClient.fetchPreviewBytes(
                                serverUrl,
                                ck,
                                effDevId,
                                effVolKey,
                                item.relativePath,
                                entryId = item.entryId,
                                encryptionVersion = item.encryptionVersion,
                            )
                            if (isImg) {
                                res.onSuccess { fetched ->
                                    com.cloudora.client.crypto.MediaCacheManager.putBytes(
                                        cacheDir,
                                        effDevId,
                                        item,
                                        fetched,
                                    )
                                }
                            }
                            withContext(Dispatchers.Main) {
                                previewLoading = false
                                res.onSuccess { previewBytes = it }.onFailure { previewError = it.message }
                            }
                        } else {
                            val dir = File(cacheDir, "previews").apply { if (!exists()) mkdirs() }
                            val safeName = item.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                            val dest = File(dir, safeName)
                            val res = CloudApiClient.downloadToUri(
                                this@MainActivity,
                                serverUrl,
                                ck,
                                effDevId,
                                effVolKey,
                                item.relativePath,
                                Uri.fromFile(dest),
                                entryId = item.entryId,
                                encryptionVersion = item.encryptionVersion,
                            )
                            withContext(Dispatchers.Main) {
                                previewLoading = false
                                res.onSuccess { previewLocalFile = dest }.onFailure { previewError = it.message }
                            }
                        }
                    }
                }

                LaunchedEffect(cookie, serverUrl) {
                    if (cookie != null && serverUrl.startsWith("http")) {
                        cloudViewModel.reloadCloud(serverUrl, cookie, prefs)
                    }
                }

                val tabStateHolder = rememberSaveableStateHolder()
                val tabPagerState = rememberPagerState(initialPage = selectedTab.coerceIn(0, 4)) { 5 }
                var islandSearchQuery by remember { mutableStateOf("") }

                LaunchedEffect(selectedTab) {
                    val target = selectedTab.coerceIn(0, 4)
                    if (tabPagerState.currentPage != target) {
                        tabPagerState.animateScrollToPage(target)
                    }
                }
                LaunchedEffect(tabPagerState.settledPage) {
                    if (!tabPagerState.isScrollInProgress && selectedTab != tabPagerState.settledPage) {
                        selectedTab = tabPagerState.settledPage
                    }
                }

                BackHandler(
                    enabled = selectedTab != 0 ||
                        (selectedTab == 4 && libraryRoute != LibraryRoute.Hub) ||
                        cloudState.currentPath.isNotEmpty()
                ) {
                    if (selectedTab == 4 && libraryRoute == LibraryRoute.Files && cloudState.currentPath.isNotEmpty()) {
                        cloudViewModel.navigatePath(
                            cloudState.currentPath.substringBeforeLast('/', ""),
                            serverUrl,
                            cookie ?: "",
                            prefs,
                        )
                    } else if (selectedTab == 4 && libraryRoute != LibraryRoute.Hub) {
                        libraryRoute = if (libraryRoute == LibraryRoute.Progress) LibraryRoute.Backup else LibraryRoute.Hub
                    } else if (selectedTab == 0 && cloudState.currentPath.isNotEmpty()) {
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
                Box(modifier = Modifier.fillMaxSize()) {
                Scaffold(
                    containerColor = Color.Transparent,
                    contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                ) { padding ->
                    HorizontalPager(
                        state = tabPagerState,
                        beyondViewportPageCount = 1,
                        modifier = Modifier.padding(padding).fillMaxSize(),
                    ) { tab ->
                        tabStateHolder.SaveableStateProvider(tab) {
                            when (tab) {
                            0 -> {
                                PhotosTimelineScreen(
                                    serverUrl = serverUrl,
                                    cookie = cookie ?: "",
                                    deviceId = cloudState.activeDeviceId,
                                    uploadStatus = uploadBannerState,
                                    refreshNonce = folderVersion,
                                    onOpenViewer = { entry, list -> mediaViewerState = entry to list },
                                    onAddToAlbum = { picked ->
                                        pendingAlbumAddItems = picked
                                        selectedTab = 1
                                    },
                                    onUploadClick = {
                                        pendingUploadTarget = Triple(cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath)
                                        onUploadCompleteCallback = {
                                            folderVersion++
                                            cloudViewModel.reloadCloud(serverUrl, cookie, prefs)
                                        }
                                        nativeUploadPicker.launch(arrayOf("image/*", "video/*"))
                                    },
                                    onShareEntry = { item ->
                                        val ck = cookie ?: return@PhotosTimelineScreen
                                        val targetDev = item.deviceId.ifBlank { cloudState.activeDeviceId }
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val res = CloudApiClient.createEncryptedShare(serverUrl, ck, targetDev, item.volumeKey, item.relativePath, item.name)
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
                                )
                            }
                            1 -> CollectionsScreen(
                                serverUrl = serverUrl,
                                cookie = cookie ?: "",
                                deviceId = cloudState.activeDeviceId,
                                pendingAddItems = pendingAlbumAddItems,
                                onClearPendingAdd = { pendingAlbumAddItems = emptyList() },
                                onOpenViewer = { entry, list -> mediaViewerState = entry to list },
                            )
                            2 -> MemoriesScreen(
                                serverUrl = serverUrl,
                                cookie = cookie ?: "",
                                deviceId = cloudState.activeDeviceId,
                                onOpenViewer = { entry, list -> mediaViewerState = entry to list },
                                onOpenHighlights = {
                                    selectedTab = 4
                                    libraryRoute = LibraryRoute.Highlights
                                },
                            )
                            3 -> SearchScreen(
                                serverUrl = serverUrl,
                                cookie = cookie ?: "",
                                deviceId = cloudState.activeDeviceId,
                                externalQuery = islandSearchQuery,
                                onExternalQueryChange = { islandSearchQuery = it },
                                onOpenViewer = { entry, list ->
                                    val ext = entry.name.substringAfterLast('.', "").lowercase()
                                    val mc = entry.mimeCategory.lowercase()
                                    val isVisualMedia = mc in setOf("image", "photo", "video") ||
                                        entry.mediaKind in setOf("photo", "video") ||
                                        ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v")
                                    if (isVisualMedia) {
                                        val mediaOnly = list.filter { it2 ->
                                            val e2 = it2.name.substringAfterLast('.', "").lowercase()
                                            val m2 = it2.mimeCategory.lowercase()
                                            m2 in setOf("image", "photo", "video") ||
                                                it2.mediaKind in setOf("photo", "video") ||
                                                e2 in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "heif", "avif", "mp4", "mkv", "webm", "mov", "avi", "3gp", "m4v")
                                        }.ifEmpty { listOf(entry) }
                                        mediaViewerState = entry to mediaOnly
                                    } else {
                                        openPreviewItem(entry)
                                    }
                                },
                            )
                            4 -> Column(modifier = Modifier.fillMaxSize()) {
                                if (libraryRoute != LibraryRoute.Hub) {
                                    LibrarySubPageHeader(
                                        title = when (libraryRoute) {
                                            LibraryRoute.Files -> "My Files"
                                            LibraryRoute.Backup -> "Auto Backup"
                                            LibraryRoute.CloudServices -> "Cloud Services"
                                            LibraryRoute.Progress -> "Upload Progress"
                                            LibraryRoute.Diagnostics -> "LAN & Speed Diagnostics"
                                            LibraryRoute.Drop -> "Cloudora Drop"
                                            LibraryRoute.Overview -> "Storage Overview"
                                            LibraryRoute.Profile -> "Account & Updates"
                                            LibraryRoute.Highlights -> "Yearly Highlights"
                                            LibraryRoute.Intelligence -> "Personal Intelligence"
                                            LibraryRoute.IntelligenceSettings -> "Intelligence & Privacy"
                                            LibraryRoute.Hub -> "Library"
                                        },
                                        onBack = {
                                            libraryRoute = when (libraryRoute) {
                                                LibraryRoute.Progress -> LibraryRoute.Backup
                                                LibraryRoute.IntelligenceSettings -> LibraryRoute.Intelligence
                                                else -> LibraryRoute.Hub
                                            }
                                        },
                                    )
                                }
                                when (libraryRoute) {
                                    LibraryRoute.Hub -> LibraryHubScreen(
                                        serverUrl = serverUrl,
                                        cookie = cookie ?: "",
                                        devices = cloudState.devices,
                                        backupEnabled = prefs.isBackupEnabled(),
                                        backupSummary = prefs.getSummary(),
                                        uploadStatus = uploadBannerState,
                                        onNavigate = { route -> libraryRoute = route },
                                        onUploadClick = {
                                            pendingUploadTarget = Triple(cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath)
                                            onUploadCompleteCallback = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs) }
                                            nativeUploadPicker.launch(arrayOf("*/*"))
                                        },
                                    )
                                    LibraryRoute.Overview -> HomeDashboardScreen(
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
                                            libraryRoute = LibraryRoute.Files
                                        },
                                        onUploadClick = {
                                            pendingUploadTarget = Triple(cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath)
                                            onUploadCompleteCallback = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs) }
                                            nativeUploadPicker.launch(arrayOf("*/*"))
                                        },
                                        onOpenBackup = { libraryRoute = LibraryRoute.Backup },
                                        onOpenProfile = { libraryRoute = LibraryRoute.Profile },
                                        onOpenProgress = { libraryRoute = LibraryRoute.Progress },
                                        onRefresh = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs, forceRefresh = true) },
                                    )
                                    LibraryRoute.Files -> NativeCloudBrowserScreen(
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
                                        onUploadFolderClick = {
                                            pendingUploadTarget = Triple(cloudState.activeDeviceId, cloudState.activeVolume, cloudState.currentPath)
                                            onUploadCompleteCallback = { cloudViewModel.reloadCloud(serverUrl, cookie, prefs) }
                                            cloudFolderUploadPicker.launch(null)
                                        },
                                        onOpenProgress = { libraryRoute = LibraryRoute.Progress },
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
                                                CloudApiClient.deleteEntry(
                                                    serverUrl,
                                                    ck,
                                                    cloudState.activeDeviceId,
                                                    cloudState.activeVolume,
                                                    item.relativePath,
                                                    entryId = item.entryId,
                                                    encryptionVersion = item.encryptionVersion,
                                                )
                                                withContext(Dispatchers.Main) { cloudViewModel.reloadCloud(serverUrl, ck, prefs) }
                                            }
                                        },
                                        onDeleteBatch = { list ->
                                            val ck = cookie ?: return@NativeCloudBrowserScreen
                                            lifecycleScope.launch(Dispatchers.IO) {
                                                CloudApiClient.deleteEntriesBatch(
                                                    serverUrl,
                                                    ck,
                                                    cloudState.activeDeviceId,
                                                    cloudState.activeVolume,
                                                    list,
                                                )
                                                withContext(Dispatchers.Main) { cloudViewModel.reloadCloud(serverUrl, ck, prefs) }
                                            }
                                        },
                                    )
                                    LibraryRoute.Backup -> AutoBackupTab(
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
                                            libraryRoute = LibraryRoute.Progress
                                        },
                                        onOpenProgress = { libraryRoute = LibraryRoute.Progress },
                                    )
                                    LibraryRoute.CloudServices -> NativeCloudServicesScreen(
                                        serverUrl = serverUrl,
                                        cookie = cookie,
                                    )
                                    LibraryRoute.Progress -> BackupProgressScreen(
                                        onBack = { libraryRoute = LibraryRoute.Backup },
                                        onBackupNow = {
                                            val c = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                                            val req = OneTimeWorkRequestBuilder<FolderBackupWorker>()
                                                .setConstraints(c)
                                                .addTag("cloudora_backup_now")
                                                .build()
                                            WorkManager.getInstance(this@MainActivity).enqueue(req)
                                        },
                                    )
                                    LibraryRoute.Highlights -> YearlyHighlightsScreen(
                                        serverUrl = serverUrl,
                                        cookie = cookie ?: "",
                                        deviceId = cloudState.activeDeviceId,
                                        onOpenViewer = { entry, list -> mediaViewerState = entry to list },
                                    )
                                    LibraryRoute.Intelligence -> IntelligenceDashboardScreen(
                                        serverUrl = serverUrl,
                                        cookie = cookie ?: "",
                                        deviceId = cloudState.activeDeviceId,
                                        onNavigateRoute = { route ->
                                            when (route) {
                                                "memories" -> {
                                                    selectedTab = 2
                                                    libraryRoute = LibraryRoute.Hub
                                                }
                                                "cloud" -> libraryRoute = LibraryRoute.CloudServices
                                                "transfers", "backup" -> libraryRoute = LibraryRoute.Backup
                                                "devices" -> libraryRoute = LibraryRoute.Profile
                                                "intelligence_settings" -> libraryRoute = LibraryRoute.IntelligenceSettings
                                                else -> libraryRoute = LibraryRoute.Intelligence
                                            }
                                        },
                                        onSearchQuery = { q ->
                                            islandSearchQuery = q
                                            selectedTab = 3
                                        },
                                        onOpenSettings = { libraryRoute = LibraryRoute.IntelligenceSettings },
                                        onOpenViewer = { entry, list -> mediaViewerState = entry to list },
                                    )
                                    LibraryRoute.IntelligenceSettings -> IntelligenceSettingsScreen(
                                        serverUrl = serverUrl,
                                        cookie = cookie ?: "",
                                        onBack = { libraryRoute = LibraryRoute.Intelligence },
                                    )
                                    LibraryRoute.Diagnostics -> {
                                        val peers by (lanNsdDiscovery?.devices ?: kotlinx.coroutines.flow.MutableStateFlow(emptyList())).collectAsState()
                                        com.cloudora.client.ui.DiagnosticsScreen(nsdDevices = peers)
                                    }
                                    LibraryRoute.Drop -> com.cloudora.client.drop.DropHomeScreen(
                                        serverUrl = serverUrl,
                                        cookie = cookie,
                                        registeredDevices = cloudState.devices,
                                        pendingOAuthCode = pendingDropOAuthCodeState,
                                        onConsumeOAuthCode = { pendingDropOAuthCodeState = null },
                                        initialSharedUris = pendingDropSharedUrisState,
                                        onConsumeSharedUris = { pendingDropSharedUrisState = emptyList() },
                                    )
                                    LibraryRoute.Profile -> ServerSetupTab(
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
                                        themePreset = themePreset,
                                        onSelectPreset = { next ->
                                            themePreset = next
                                            prefs.setThemePreset(next.name)
                                        },
                                        reduceMotion = reduceMotion,
                                        onToggleReduceMotion = { v ->
                                            reduceMotion = v
                                            prefs.setReduceMotion(v)
                                        },
                                        hapticsEnabled = hapticsEnabled,
                                        onToggleHaptics = { v ->
                                            hapticsEnabled = v
                                            prefs.setHapticsEnabled(v)
                                        },
                                        wifiOnlyDrop = wifiOnlyDrop,
                                        onToggleWifiOnlyDrop = { v ->
                                            wifiOnlyDrop = v
                                            prefs.setWifiOnlyDrop(v)
                                        },
                                        thumbQuality = thumbQuality,
                                        onSelectThumbQuality = { q ->
                                            thumbQuality = q
                                            prefs.setThumbnailQuality(q)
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
                    }
                }
                CloudoraBottomNav(
                    items = listOf(
                        DockWheelItem(0, "Photos", Icons.Rounded.PhotoLibrary),
                        DockWheelItem(1, "Collections", Icons.Rounded.CollectionsBookmark),
                        DockWheelItem(2, "Memories", Icons.Rounded.History),
                        DockWheelItem(3, "Search", Icons.Rounded.Search),
                        DockWheelItem(4, "Library", Icons.Rounded.Folder),
                    ),
                    selectedId = selectedTab,
                    onSelect = { tabId ->
                        if (tabId == 4 && selectedTab == 4) {
                            libraryRoute = LibraryRoute.Hub
                        }
                        selectedTab = tabId
                    },
                    searchTabId = 3,
                    searchQuery = islandSearchQuery,
                    onSearchQueryChange = { islandSearchQuery = it },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
                }
                }

                mediaViewerState?.let { (initial, list) ->
                    FullScreenMediaViewer(
                        items = list,
                        initialEntry = initial,
                        serverUrl = serverUrl,
                        cookie = cookie ?: "",
                        defaultDeviceId = cloudState.activeDeviceId,
                        onDismiss = { mediaViewerState = null },
                        onDownload = { entry ->
                            mediaViewerState = null
                            downloadPrompt = entry
                        },
                        onShare = { item ->
                            val ck = cookie ?: return@FullScreenMediaViewer
                            val targetDev = item.deviceId.ifBlank { cloudState.activeDeviceId }
                            lifecycleScope.launch(Dispatchers.IO) {
                                val res = CloudApiClient.createEncryptedShare(serverUrl, ck, targetDev, item.volumeKey, item.relativePath, item.name)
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
                        onAddToAlbum = { entry ->
                            mediaViewerState = null
                            pendingAlbumAddItems = listOf(entry)
                            selectedTab = 1
                        },
                        onItemMutated = { folderVersion++ },
                        onItemDeleted = { folderVersion++ },
                    )
                }

                previewEntry?.let { entry ->
                    val previewFiles = remember(cloudState.entries) { cloudState.entries.filter { !it.isDir } }
                    val currentIdx = previewFiles.indexOfFirst { it.relativePath == entry.relativePath }
                    val hasPrev = currentIdx > 0
                    val hasNext = currentIdx >= 0 && currentIdx < previewFiles.lastIndex
                    NativePreviewDialog(
                        entry = entry,
                        bytes = previewBytes,
                        localFile = previewLocalFile,
                        loading = previewLoading,
                        error = previewError,
                        currentIndex = if (currentIdx >= 0) currentIdx else 0,
                        totalCount = previewFiles.size,
                        hasPrev = hasPrev,
                        hasNext = hasNext,
                        serverUrl = serverUrl,
                        cookie = cookie ?: "",
                        deviceId = cloudState.activeDeviceId,
                        onPrev = { if (hasPrev) openPreviewItem(previewFiles[currentIdx - 1]) },
                        onNext = { if (hasNext) openPreviewItem(previewFiles[currentIdx + 1]) },
                        onOpenExternal = { file -> openFileWithSystemApp(file, entry.name) },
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
                    val isVideo = entry.mimeCategory == "video" ||
                        entry.name.substringAfterLast('.', "").lowercase() in setOf("mp4", "mkv", "mov", "webm", "avi", "m4v", "3gp")
                    var selectedQuality by remember(entry.entryId, entry.relativePath) { mutableStateOf("original") }
                    AlertDialog(
                        onDismissRequest = { downloadPrompt = null },
                        containerColor = palette.surface,
                        title = { Text("Save File") },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text(
                                    if (savedDirName != null) "Save \"${entry.name}\" into \"$savedDirName\"?"
                                    else "Choose where to save \"${entry.name}\" on your phone."
                                )
                                if (isVideo) {
                                    Text(
                                        "Download Quality",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.muted,
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(
                                            selected = selectedQuality == "standard",
                                            onClick = { selectedQuality = "standard" },
                                            label = { Text("Standard (360p B2, Fast)") },
                                        )
                                        FilterChip(
                                            selected = selectedQuality == "original",
                                            onClick = { selectedQuality = "original" },
                                            label = { Text("Original (Agent, Full Quality)") },
                                        )
                                    }
                                    Text(
                                        if (selectedQuality == "standard") "Downloads the cached B2 preview without waking your Agent."
                                        else "Fetches the full original E2EE file from your Agent (stages via B2 if needed).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.muted,
                                    )
                                }
                            }
                        },
                        confirmButton = {
                            CloudoraButton(
                                text = if (savedDirName != null) "Save to $savedDirName" else "Choose Folder...",
                                height = 42.dp,
                                onClick = {
                                    val chosenQuality = if (isVideo) selectedQuality else "original"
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
                                                    entryId = entry.entryId,
                                                    encryptionVersion = entry.encryptionVersion,
                                                    quality = chosenQuality,
                                                )
                                            }
                                            return@CloudoraButton
                                        }
                                    }
                                    pendingDownloadEntry = entry
                                    pendingDownloadQuality = chosenQuality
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
        onOpenProgress: () -> Unit,
    ) {
        val palette = CloudoraTheme.palette
        var selectedDev by remember { mutableStateOf(prefs.getTargetDevice()) }
        var volume by remember { mutableStateOf(prefs.getTargetVolume()) }
        var targetDir by remember { mutableStateOf(prefs.getTargetDir()) }
        var enabled by remember { mutableStateOf(prefs.isBackupEnabled()) }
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
        val bottomInset = rememberCloudoraBottomBarInset()

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
            contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Mirror selected phone folders to your Redmi automatically.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                        modifier = Modifier.weight(1f).padding(end = CloudoraSpacing.sm),
                    )
                    StatusPill(text = workerStateText, tone = workerTone, showDot = true)
                }
            }

            item {
                var vaultUnlocked by remember {
                    mutableStateOf(
                        prefs.getVaultKey() != null &&
                            com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.isNotEmpty()
                    )
                }
                var syncStatus by remember { mutableStateOf("CHECKING") } // CHECKING | NOT_INITIALIZED | PENDING_APPROVAL | AWAITING_MASTER_PASSWORD | SYNCED
                var deviceFp by remember { mutableStateOf("") }
                var masterPwInput by remember { mutableStateOf("") }
                var masterPwConfirm by remember { mutableStateOf("") }
                var vaultBusy by remember { mutableStateOf(false) }
                var vaultErr by remember { mutableStateOf("") }
                var vaultStatusMsg by remember { mutableStateOf("") }
                var pairDeviceName by remember { mutableStateOf("Redmi Storage Agent") }
                var generatedCode by remember { mutableStateOf("") }
                var pairBusy by remember { mutableStateOf(false) }
                var pairErr by remember { mutableStateOf("") }
                val scope = rememberCoroutineScope()

                LaunchedEffect(vaultUnlocked) {
                    val ck = prefs.getCookie().orEmpty()
                    val srv = prefs.getServerUrl()
                    val fp = withContext(Dispatchers.IO) {
                        prefs.getOrCreateClientV3DeviceIdentity().also { it.boxSecretKey.fill(0) }.fingerprint
                    }
                    deviceFp = fp
                    if (ck.isNotBlank() && srv.isNotBlank()) {
                        val sRes = withContext(Dispatchers.IO) {
                            CloudApiClient.enrollAndSyncWithWebApproval(prefs, srv, ck)
                        }
                        val statusStr = sRes.getOrNull() ?: "PENDING_APPROVAL"
                        syncStatus = statusStr
                        if (statusStr == "SYNCED") {
                            vaultUnlocked = prefs.getVaultKey() != null &&
                                com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.isNotEmpty()
                        } else if (sRes.isFailure) {
                            vaultErr = sRes.exceptionOrNull()?.message ?: ""
                        }
                    }
                }

                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            when {
                                vaultUnlocked -> "Master RSA-2048 · ARK + VRK Active"
                                syncStatus == "NOT_INITIALIZED" -> "Create Master E2EE Key"
                                syncStatus == "AWAITING_MASTER_PASSWORD" -> "Encrypted Packet Ready"
                                syncStatus == "PENDING_APPROVAL" -> "Device Pending Approval"
                                else -> "E2EE Vault Locked"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            color = palette.text,
                        )
                        StatusPill(
                            text = when {
                                vaultUnlocked -> "Unlocked"
                                syncStatus == "NOT_INITIALIZED" -> "Not Setup"
                                syncStatus == "AWAITING_MASTER_PASSWORD" -> "Enter Password"
                                syncStatus == "PENDING_APPROVAL" -> "Pending Approval"
                                else -> "Locked"
                            },
                            tone = if (vaultUnlocked) StatusTone.Ok else StatusTone.Warn,
                            showDot = true,
                        )
                    }
                    if (!vaultUnlocked) {
                        Spacer(Modifier.height(6.dp))
                        val isNewVault = syncStatus == "NOT_INITIALIZED"
                        if (deviceFp.isNotBlank()) {
                            Text(
                                "Device Fingerprint: $deviceFp",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.muted,
                            )
                            Spacer(Modifier.height(4.dp))
                        }
                        when {
                            isNewVault -> {
                                Text(
                                    "Set a Long Master Password (min 12 chars) to protect your Master RSA-2048 key, ARK, and VRK.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = masterPwInput,
                                    onValueChange = { masterPwInput = it },
                                    label = { Text("Long Master Password (min 12 chars)") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Spacer(Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = masterPwConfirm,
                                    onValueChange = { masterPwConfirm = it },
                                    label = { Text("Confirm Long Master Password") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (vaultErr.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(vaultErr, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                                }
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    enabled = !vaultBusy && masterPwInput.trim().length >= 12 && masterPwInput == masterPwConfirm,
                                    onClick = {
                                        val ck = prefs.getCookie().orEmpty()
                                        val srv = prefs.getServerUrl()
                                        if (ck.isBlank() || srv.isBlank()) {
                                            vaultErr = "Sign in to Cloudora first."
                                            return@Button
                                        }
                                        vaultBusy = true
                                        vaultErr = ""
                                        scope.launch(Dispatchers.IO) {
                                            val res = CloudApiClient.initializeVaultOnClient(
                                                srv,
                                                ck,
                                                android.os.Build.MODEL ?: "Android Client",
                                                masterPwInput,
                                                prefs,
                                            )
                                            withContext(Dispatchers.Main) {
                                                vaultBusy = false
                                                if (res.isSuccess) {
                                                    vaultUnlocked = true
                                                    syncStatus = "SYNCED"
                                                    masterPwInput = ""
                                                    masterPwConfirm = ""
                                                    vaultStatusMsg = "Master RSA-2048 + ARK + VRK initialized!"
                                                } else {
                                                    vaultErr = res.exceptionOrNull()?.message ?: "Vault initialization failed"
                                                }
                                            }
                                        }
                                    },
                                ) {
                                    Text(if (vaultBusy) "Creating RSA-2048 Keys..." else "Create Master E2EE Keys")
                                }
                            }
                            syncStatus == "PENDING_APPROVAL" -> {
                                Text(
                                    "Approve this device on Web (Devices or Settings → Approve & Send Encrypted Packet), then tap Check Approval.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                )
                                if (vaultErr.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(vaultErr, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                                }
                                if (vaultStatusMsg.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(vaultStatusMsg, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                                }
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(
                                        enabled = !vaultBusy,
                                        onClick = {
                                            val ck = prefs.getCookie().orEmpty()
                                            val srv = prefs.getServerUrl()
                                            if (ck.isBlank() || srv.isBlank()) return@Button
                                            vaultBusy = true
                                            vaultErr = ""
                                            vaultStatusMsg = ""
                                            scope.launch(Dispatchers.IO) {
                                                val sRes = CloudApiClient.enrollAndSyncWithWebApproval(prefs, srv, ck)
                                                withContext(Dispatchers.Main) {
                                                    vaultBusy = false
                                                    val st = sRes.getOrNull()
                                                    if (st != null) {
                                                        syncStatus = st
                                                        if (st == "SYNCED") {
                                                            vaultUnlocked = true
                                                        } else if (st == "PENDING_APPROVAL") {
                                                            vaultStatusMsg = "Still awaiting approval on Web."
                                                        }
                                                    } else {
                                                        vaultErr = sRes.exceptionOrNull()?.message ?: "Check failed"
                                                    }
                                                }
                                            }
                                        },
                                    ) {
                                        Text(if (vaultBusy) "Checking..." else "Check Approval")
                                    }
                                }
                            }
                            else -> {
                                Text(
                                    "Encrypted RSA-2048 shared packet received. Enter your Long Master Password to decrypt ARK + VRK and save them encrypted locally.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                )
                                Spacer(Modifier.height(8.dp))
                                OutlinedTextField(
                                    value = masterPwInput,
                                    onValueChange = { masterPwInput = it },
                                    label = { Text("Long Master Password") },
                                    visualTransformation = PasswordVisualTransformation(),
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                if (vaultErr.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(vaultErr, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                                }
                                if (vaultStatusMsg.isNotBlank()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(vaultStatusMsg, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                                }
                                Spacer(Modifier.height(8.dp))
                                Button(
                                    enabled = !vaultBusy && masterPwInput.isNotEmpty(),
                                    onClick = {
                                        val ck = prefs.getCookie().orEmpty()
                                        val srv = prefs.getServerUrl()
                                        if (ck.isBlank() || srv.isBlank()) {
                                            vaultErr = "Sign in to Cloudora first."
                                            return@Button
                                        }
                                        vaultBusy = true
                                        vaultErr = ""
                                        scope.launch(Dispatchers.IO) {
                                            val uRes = CloudApiClient.unlockWithMasterPassword(prefs, srv, ck, masterPwInput)
                                            withContext(Dispatchers.Main) {
                                                vaultBusy = false
                                                if (uRes.isSuccess) {
                                                    vaultUnlocked = true
                                                    syncStatus = "SYNCED"
                                                    masterPwInput = ""
                                                    vaultStatusMsg = "Keys decrypted & saved locally (${uRes.getOrNull()})"
                                                } else {
                                                    vaultErr = uRes.exceptionOrNull()?.message ?: "Invalid Long Master Password"
                                                }
                                            }
                                        }
                                    },
                                ) {
                                    Text(if (vaultBusy) "Decrypting Packet..." else "Open Packet & Save Locally")
                                }
                            }
                        }
                    }
                    if (vaultUnlocked) {
                        Spacer(Modifier.height(6.dp))
                        var b2Info by remember { mutableStateOf<Triple<Boolean, Long, Long>?>(null) }
                        LaunchedEffect(vaultUnlocked) {
                            val ck = prefs.getCookie().orEmpty()
                            val srv = prefs.getServerUrl()
                            if (ck.isNotBlank() && srv.isNotBlank()) {
                                b2Info = withContext(Dispatchers.IO) { CloudApiClient.getB2Status(srv, ck) }
                            }
                        }
                        b2Info?.let { (enabled, used, quota) ->
                            if (enabled) {
                                val usedMb = used / (1024.0 * 1024.0)
                                val quotaGb = quota / (1024.0 * 1024.0 * 1024.0)
                                Text(
                                    "Cloud Vault (B2): ${"%.1f".format(usedMb)} MB / ${"%.1f".format(quotaGb)} GB · Compartments: ${com.cloudora.client.crypto.E2eeCrypto.activeVaultKeys.size}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                )
                                Spacer(Modifier.height(6.dp))
                            }
                        }
                        OutlinedButton(
                            onClick = {
                                prefs.clearVaultKey()
                                prefs.clearV3Hierarchy()
                                vaultUnlocked = false
                                syncStatus = "AWAITING_MASTER_PASSWORD"
                            },
                        ) {
                            Text("Lock & Clear Local Keys")
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Client-only Encryption / Plaintext Mode Toggle (synced to backend & paired Agents)
                var skipEncryption by remember { mutableStateOf(prefs.isSkipEncryptionEnabled()) }
                var plainToggleBusy by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    val ck = prefs.getCookie().orEmpty()
                    val srv = prefs.getServerUrl()
                    if (ck.isNotBlank() && srv.isNotBlank()) {
                        val remoteVal = withContext(Dispatchers.IO) { CloudApiClient.fetchPlaintextMode(srv, ck) }
                        if (remoteVal != null) {
                            prefs.setSkipEncryptionEnabled(remoteVal)
                            skipEncryption = remoteVal
                        }
                    }
                }
                GlassCard {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Skip Encryption (Plaintext Mode)", style = MaterialTheme.typography.titleSmall, color = palette.text)
                            Text(
                                "New uploads & Drop transfers skip E2EE on Client & Agents. Existing encrypted files still decrypt automatically.",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.muted,
                            )
                        }
                        Switch(
                            checked = skipEncryption,
                            enabled = !plainToggleBusy,
                            onCheckedChange = { nextVal ->
                                skipEncryption = nextVal
                                prefs.setSkipEncryptionEnabled(nextVal)
                                val ck = prefs.getCookie().orEmpty()
                                val srv = prefs.getServerUrl()
                                if (ck.isNotBlank() && srv.isNotBlank()) {
                                    plainToggleBusy = true
                                    scope.launch {
                                        withContext(Dispatchers.IO) { CloudApiClient.setPlaintextMode(srv, ck, nextVal) }
                                        plainToggleBusy = false
                                    }
                                }
                            },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Unified E2EE Devices (matches Web UI: Approve & Send Encrypted Packet + Revoke)
                var e2eeDevices by remember { mutableStateOf<List<CloudApiClient.E2eeDeviceInfo>>(emptyList()) }
                var e2eeDevsLoading by remember { mutableStateOf(false) }
                var e2eeDevsErr by remember { mutableStateOf("") }
                var e2eeActionBusyId by remember { mutableStateOf<String?>(null) }
                var e2eeRefreshTick by remember { mutableIntStateOf(0) }

                LaunchedEffect(vaultUnlocked, e2eeRefreshTick) {
                    val ck = prefs.getCookie().orEmpty()
                    val srv = prefs.getServerUrl()
                    if (ck.isNotBlank() && srv.isNotBlank()) {
                        e2eeDevsLoading = true
                        e2eeDevsErr = ""
                        val res = withContext(Dispatchers.IO) {
                            CloudApiClient.fetchE2eeDevices(prefs, srv, ck)
                        }
                        e2eeDevsLoading = false
                        res.onSuccess { e2eeDevices = it }
                            .onFailure { e2eeDevsErr = it.message ?: "Failed to load E2EE devices" }
                    }
                }

                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Unified E2EE Devices", style = MaterialTheme.typography.titleSmall, color = palette.text)
                            if (deviceFp.isNotBlank()) {
                                Text(
                                    "This Device FP: $deviceFp",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.muted,
                                )
                            }
                        }
                        TextButton(
                            enabled = !e2eeDevsLoading,
                            onClick = { e2eeRefreshTick++ },
                        ) {
                            Text(if (e2eeDevsLoading) "Loading..." else "Refresh")
                        }
                    }
                    if (e2eeDevsErr.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(e2eeDevsErr, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                    }
                    if (e2eeDevices.isEmpty() && !e2eeDevsLoading) {
                        Spacer(Modifier.height(6.dp))
                        Text("No enrolled E2EE devices found.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    }
                    e2eeDevices.forEach { dev ->
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = palette.surface.copy(alpha = 0.65f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        "${dev.deviceName} (${dev.platform})",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = palette.text,
                                        modifier = Modifier.weight(1f),
                                    )
                                    StatusPill(
                                        text = if (dev.isCurrentDevice) "This Device" else dev.enrollmentStatus,
                                        tone = when (dev.enrollmentStatus) {
                                            "enrolled" -> StatusTone.Ok
                                            "revoked" -> StatusTone.Danger
                                            else -> StatusTone.Warn
                                        },
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    "${dev.keyWrapAlgorithm} · ARK v${dev.arkVersion}" +
                                        (if (dev.hardwareSecurityLevel.isNotBlank()) " · ${dev.hardwareSecurityLevel}" else ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.muted,
                                )
                                if (dev.fingerprint.isNotBlank()) {
                                    Text(
                                        "FP: ${dev.fingerprint}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.muted,
                                    )
                                }
                                val isBusy = e2eeActionBusyId == dev.deviceId
                                if (dev.enrollmentStatus != "revoked") {
                                    Spacer(Modifier.height(6.dp))
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (dev.enrollmentStatus == "pending_approval" && vaultUnlocked) {
                                            Button(
                                                enabled = !isBusy,
                                                onClick = {
                                                    val ck = prefs.getCookie().orEmpty()
                                                    val srv = prefs.getServerUrl()
                                                    e2eeActionBusyId = dev.deviceId
                                                    e2eeDevsErr = ""
                                                    scope.launch(Dispatchers.IO) {
                                                        val res = CloudApiClient.approveE2eeDevice(prefs, srv, ck, dev)
                                                        withContext(Dispatchers.Main) {
                                                            e2eeActionBusyId = null
                                                            res.onSuccess { e2eeRefreshTick++ }
                                                                .onFailure { e2eeDevsErr = it.message ?: "Approve failed" }
                                                        }
                                                    }
                                                },
                                            ) {
                                                Text(if (isBusy) "Approving..." else "Approve & Send Packet")
                                            }
                                        }
                                        if (!dev.isCurrentDevice) {
                                            OutlinedButton(
                                                enabled = !isBusy,
                                                onClick = {
                                                    val ck = prefs.getCookie().orEmpty()
                                                    val srv = prefs.getServerUrl()
                                                    e2eeActionBusyId = dev.deviceId
                                                    e2eeDevsErr = ""
                                                    scope.launch(Dispatchers.IO) {
                                                        val res = CloudApiClient.revokeE2eeDevice(srv, ck, dev.deviceId)
                                                        withContext(Dispatchers.Main) {
                                                            e2eeActionBusyId = null
                                                            res.onSuccess { e2eeRefreshTick++ }
                                                                .onFailure { e2eeDevsErr = it.message ?: "Revoke failed" }
                                                        }
                                                    }
                                                },
                                            ) {
                                                Text("Revoke")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("Link Storage Device", style = MaterialTheme.typography.titleSmall, color = palette.text)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Generate a pairing code and enter it in the Cloudora Agent app on your storage phone.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = pairDeviceName,
                        onValueChange = { pairDeviceName = it },
                        label = { Text("Device Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (generatedCode.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Pairing Code: $generatedCode",
                            style = MaterialTheme.typography.titleMedium,
                            color = palette.accent,
                        )
                    }
                    if (pairErr.isNotBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(pairErr, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                    }
                    Spacer(Modifier.height(8.dp))
                    Button(
                        enabled = !pairBusy,
                        onClick = {
                            val ck = prefs.getCookie().orEmpty()
                            val srv = prefs.getServerUrl()
                            if (ck.isBlank() || srv.isBlank()) {
                                pairErr = "Sign in to Cloudora first."
                                return@Button
                            }
                            pairBusy = true
                            pairErr = ""
                            scope.launch(Dispatchers.IO) {
                                val res = CloudApiClient.createPairingCode(srv, ck, pairDeviceName)
                                withContext(Dispatchers.Main) {
                                    pairBusy = false
                                    res.onSuccess { (code, _, _) ->
                                        generatedCode = code
                                    }.onFailure { err ->
                                        pairErr = err.message ?: "Failed to create pairing code"
                                    }
                                }
                            }
                        },
                    ) {
                        Text(if (pairBusy) "Generating..." else "Generate Pairing Code")
                    }
                }
            }

            if (devices.isEmpty()) {
                item {
                    GlassCard(contentPadding = PaddingValues(14.dp)) {
                        Text(
                            "No Redmi device found yet. Tap Refresh in Profile or pair your Redmi Agent.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                }
            }

            // Step 1: Destination
            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    LaunchedEffect(devices) {
                        if (devices.isNotEmpty() && devices.none { it.id == selectedDev }) {
                            val next = devices.firstOrNull { it.status == "online" } ?: devices.first()
                            selectedDev = next.id
                            prefs.saveBackupTarget(next.id, volume, targetDir, enabled)
                        }
                    }
                    StepperHeader(step = "1", title = "Destination on Redmi")
                    Spacer(Modifier.height(CloudoraSpacing.xs))

                    devices.filter { it.status != "revoked" }.forEach { d ->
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
                GlassCard(contentPadding = PaddingValues(14.dp)) {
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
                GlassCard(contentPadding = PaddingValues(14.dp)) {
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
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    CloudoraButton(
                        text = "View Upload Progress",
                        onClick = onOpenProgress,
                        variant = ButtonVariant.Secondary,
                        leadingIcon = Icons.Rounded.Timeline,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    @Composable
    private fun BackupProgressScreen(
        onBack: () -> Unit,
        onBackupNow: () -> Unit,
    ) {
        val palette = CloudoraTheme.palette
        val progress by UploadProgressTracker.state.collectAsStateWithLifecycle()
        val overallPct = (progress.overallProgress * 100f).toInt().coerceIn(0, 100)
        val filePct = (progress.fileProgress * 100f).toInt().coerceIn(0, 100)
        val bottomInset = rememberCloudoraBottomBarInset()

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
            contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = progress.mode.ifBlank { "Idle" },
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                        modifier = Modifier.weight(1f).padding(end = CloudoraSpacing.sm),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    StatusPill(
                        text = when {
                            progress.active -> "Running"
                            progress.failedCount > 0 || !progress.lastError.isNullOrBlank() -> "Issues"
                            progress.uploadedCount > 0 || progress.skippedCount > 0 -> "Done"
                            else -> "Idle"
                        },
                        tone = when {
                            progress.active -> StatusTone.Accent
                            progress.failedCount > 0 || !progress.lastError.isNullOrBlank() -> StatusTone.Danger
                            progress.uploadedCount > 0 || progress.skippedCount > 0 -> StatusTone.Ok
                            else -> StatusTone.Muted
                        },
                        showDot = true,
                    )
                }
            }

            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Overall Progress", style = MaterialTheme.typography.titleMedium, color = palette.text)
                        Text("$overallPct%", style = MaterialTheme.typography.titleMedium.merge(TabularStyle), color = palette.accent)
                    }
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    GlassProgressIndicator(progress = progress.overallProgress, height = 10.dp)
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${formatCompactBytes(progress.overallBytesUploaded)} / ${formatCompactBytes(progress.overallTotalBytes)}",
                            style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                            color = palette.muted,
                        )
                        if (progress.totalFiles > 0) {
                            Text(
                                text = "${progress.fileIndex.coerceAtMost(progress.totalFiles)} / ${progress.totalFiles} files",
                                style = MaterialTheme.typography.bodySmall.merge(TabularStyle),
                                color = palette.muted,
                            )
                        }
                    }

                    if (progress.active && progress.currentFile.isNotBlank()) {
                        Spacer(Modifier.height(CloudoraSpacing.sm))
                        Text(
                            text = "Current file: ${progress.currentFile} ($filePct%)",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(CloudoraSpacing.xxs))
                        GlassProgressIndicator(progress = progress.fileProgress, height = 6.dp)
                    }

                    Spacer(Modifier.height(CloudoraSpacing.sm))
                    Text(
                        text = progress.statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )

                    if (!progress.lastError.isNullOrBlank()) {
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        Surface(
                            shape = ControlShape,
                            color = palette.danger.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, palette.danger.copy(alpha = 0.4f)),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = progress.lastError!!,
                                modifier = Modifier.padding(CloudoraSpacing.xs),
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.danger,
                            )
                        }
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    GlassCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(12.dp)) {
                        Text("Committed", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        val sub = if (progress.resumedCount > 0) " (${progress.resumedCount} resumed)" else ""
                        Text("${progress.uploadedCount}$sub", style = MaterialTheme.typography.titleMedium.merge(TabularStyle), color = palette.ok)
                    }
                    GlassCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(12.dp)) {
                        Text("Skipped", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        Text("${progress.skippedCount}", style = MaterialTheme.typography.titleLarge.merge(TabularStyle), color = palette.text)
                    }
                    GlassCard(modifier = Modifier.weight(1f), contentPadding = PaddingValues(12.dp)) {
                        Text("Failed", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        Text("${progress.failedCount}", style = MaterialTheme.typography.titleLarge.merge(TabularStyle), color = palette.danger)
                    }
                }
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs),
                ) {
                    CloudoraButton(
                        text = "Backup Now",
                        onClick = onBackupNow,
                        leadingIcon = Icons.Rounded.Backup,
                        modifier = Modifier.weight(1f),
                    )
                    CloudoraButton(
                        text = "Back",
                        onClick = onBack,
                        variant = ButtonVariant.Secondary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }

            if (progress.files.isNotEmpty()) {
                item {
                    Text(
                        text = "Folder & Selected Files (${progress.files.size})",
                        style = MaterialTheme.typography.titleMedium,
                        color = palette.text,
                        modifier = Modifier.padding(top = CloudoraSpacing.xs),
                    )
                }
                items(progress.files.size, key = { idx -> progress.files[idx].id }) { idx ->
                    val f = progress.files[idx]
                    val fPct = if (f.totalBytes > 0L) ((f.uploadedBytes * 100L) / f.totalBytes).toInt().coerceIn(0, 100) else 0
                    val fProg = if (f.totalBytes > 0L) (f.uploadedBytes.toFloat() / f.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                    GlassCard(contentPadding = PaddingValues(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = CloudoraSpacing.xs)) {
                                Text(
                                    text = f.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (f.relativePath.isNotBlank() && f.relativePath != f.name) {
                                    Text(
                                        text = f.relativePath,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.muted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            StatusPill(
                                text = when (f.status) {
                                    UploadFileStatus.PENDING -> "Pending"
                                    UploadFileStatus.UPLOADING -> "$fPct%"
                                    UploadFileStatus.COMMITTED -> if (f.resumedFromBytes > 0L) "Resumed" else "Committed"
                                    UploadFileStatus.SKIPPED -> "Skipped"
                                    UploadFileStatus.FAILED -> "Failed"
                                },
                                tone = when (f.status) {
                                    UploadFileStatus.PENDING -> StatusTone.Muted
                                    UploadFileStatus.UPLOADING -> StatusTone.Accent
                                    UploadFileStatus.COMMITTED -> StatusTone.Ok
                                    UploadFileStatus.SKIPPED -> StatusTone.Warn
                                    UploadFileStatus.FAILED -> StatusTone.Danger
                                },
                                showDot = f.status == UploadFileStatus.UPLOADING,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = "${formatCompactBytes(f.uploadedBytes)} / ${formatCompactBytes(f.totalBytes)}",
                                style = MaterialTheme.typography.labelSmall.merge(TabularStyle),
                                color = palette.muted,
                            )
                        }
                        if (f.status == UploadFileStatus.UPLOADING || f.status == UploadFileStatus.COMMITTED) {
                            Spacer(Modifier.height(6.dp))
                            GlassProgressIndicator(
                                progress = if (f.status == UploadFileStatus.COMMITTED) 1f else fProg,
                                height = 5.dp,
                            )
                        }
                        if (!f.error.isNullOrBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = f.error!!,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.danger,
                            )
                        }
                    }
                }
            }

            if (progress.recentItems.isNotEmpty()) {
                item {
                    GlassCard(contentPadding = PaddingValues(14.dp)) {
                        Text("Recent Activity", style = MaterialTheme.typography.titleMedium, color = palette.text)
                        Spacer(Modifier.height(CloudoraSpacing.xs))
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            progress.recentItems.forEach { line ->
                                Text(
                                    text = line,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (line.startsWith("Failed:")) palette.danger else palette.muted,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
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
        themePreset: ThemePreset = ThemePreset.AURORA_CLOUD,
        onSelectPreset: (ThemePreset) -> Unit = {},
        reduceMotion: Boolean = false,
        onToggleReduceMotion: (Boolean) -> Unit = {},
        hapticsEnabled: Boolean = true,
        onToggleHaptics: (Boolean) -> Unit = {},
        wifiOnlyDrop: Boolean = false,
        onToggleWifiOnlyDrop: (Boolean) -> Unit = {},
        thumbQuality: String = "balanced",
        onSelectThumbQuality: (String) -> Unit = {},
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
        val bottomInset = rememberCloudoraBottomBarInset()

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
            contentPadding = PaddingValues(top = 0.dp, bottom = bottomInset),
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        ) {
            item {
                val activeDevice = devices.firstOrNull { it.id == selectedDeviceId }
                    ?: devices.firstOrNull { !it.status.equals("revoked", ignoreCase = true) }
                    ?: devices.firstOrNull()
                val isOnline = activeDevice?.status == "online"
                val activeVol = activeDevice?.volumes?.firstOrNull { it.volumeKey == volumeKey && it.totalBytes > 0L }
                    ?: activeDevice?.volumes?.firstOrNull { it.totalBytes > 0L }
                    ?: activeDevice?.volumes?.firstOrNull { it.volumeKey == volumeKey }
                val usedPct = if (activeVol != null && activeVol.totalBytes > 0) {
                    ((activeVol.usedBytes * 100) / activeVol.totalBytes).toInt().coerceIn(0, 100)
                } else 0

                GlassCard(elevated = true, contentPadding = PaddingValues(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
                    ) {
                        StorageRing(
                            percent = usedPct,
                            size = 58.dp,
                            strokeWidth = 6.dp,
                            label = "Storage used $usedPct%",
                        )
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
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
                        GlassIconButton(
                            icon = Icons.Rounded.Refresh,
                            contentDescription = "Refresh status",
                            onClick = onRefreshStatus,
                        )
                    }
                }
            }

            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("SERVER CONNECTION", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = url,
                        onValueChange = { url = it },
                        label = { Text("Render Server URL") },
                        placeholder = { Text("https://your-app.onrender.com") },
                        singleLine = true,
                        shape = ControlShape,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    GlassButton(
                        text = "Save & Open Cloud",
                        enabled = url.startsWith("http"),
                        onClick = { onSave(url) },
                        modifier = Modifier.fillMaxWidth(),
                        height = 44.dp,
                    )
                }
            }

            if (isSignedIn) {
                item {
                    val scope = rememberCoroutineScope()
                    var devMsg by remember { mutableStateOf("") }
                    var confirmDelete by remember { mutableStateOf<DeviceDto?>(null) }
                    val ck = prefs.getCookie().orEmpty()

                    confirmDelete?.let { target ->
                        AlertDialog(
                            onDismissRequest = { confirmDelete = null },
                            containerColor = palette.surface,
                            titleContentColor = palette.text,
                            textContentColor = palette.text,
                            title = { Text("Delete ${target.deviceName}?") },
                            text = { Text("Permanently remove this device and its cached metadata from Cloudora?") },
                            confirmButton = {
                                GlassButton(
                                    text = "Delete",
                                    variant = ButtonVariant.Danger,
                                    onClick = {
                                        val delTarget = target
                                        confirmDelete = null
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                CloudApiClient.deleteDevice(currentUrl, ck, delTarget.id)
                                            }
                                            devMsg = if (r.isSuccess) "Deleted ${delTarget.deviceName}" else (r.exceptionOrNull()?.message ?: "Delete failed")
                                            onRefreshStatus()
                                        }
                                    },
                                )
                            },
                            dismissButton = {
                                TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
                            },
                        )
                    }

                    GlassCard(contentPadding = PaddingValues(14.dp)) {
                        Text("CONNECTED DEVICES", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        if (devMsg.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(devMsg, style = MaterialTheme.typography.labelSmall, color = palette.accent2)
                        }
                        Spacer(Modifier.height(6.dp))
                        if (devices.isEmpty()) {
                            Text("No paired devices yet.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                devices.forEach { d ->
                                    val isRevoked = d.status.equals("revoked", ignoreCase = true)
                                    val isOnline = d.status.equals("online", ignoreCase = true)
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(d.deviceName, style = MaterialTheme.typography.bodyMedium, color = palette.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            StatusPill(
                                                text = d.status,
                                                tone = when {
                                                    isOnline -> StatusTone.Ok
                                                    isRevoked -> StatusTone.Danger
                                                    else -> StatusTone.Muted
                                                },
                                            )
                                        }
                                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            GlassButton(
                                                text = if (isRevoked) "Approve" else "Revoke",
                                                variant = if (isRevoked) ButtonVariant.Primary else ButtonVariant.Secondary,
                                                height = 34.dp,
                                                onClick = {
                                                    scope.launch {
                                                        val r = withContext(Dispatchers.IO) {
                                                            if (isRevoked) CloudApiClient.approveDevice(currentUrl, ck, d.id)
                                                            else CloudApiClient.revokeDevice(currentUrl, ck, d.id)
                                                        }
                                                        devMsg = if (r.isSuccess) {
                                                            if (isRevoked) "Approved ${d.deviceName}" else "Revoked ${d.deviceName}"
                                                        } else {
                                                            r.exceptionOrNull()?.message ?: "Action failed"
                                                        }
                                                        onRefreshStatus()
                                                    }
                                                },
                                            )
                                            GlassButton(
                                                text = "Delete",
                                                variant = ButtonVariant.Danger,
                                                height = 34.dp,
                                                onClick = { confirmDelete = d },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("APPEARANCE & PERSONALIZATION", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(6.dp))
                    SegmentedControl(
                        selected = themePref,
                        options = listOf(
                            SegmentedOption(ThemePreference.SYSTEM, "System"),
                            SegmentedOption(ThemePreference.DARK, "Dark"),
                            SegmentedOption(ThemePreference.LIGHT, "Light"),
                        ),
                        onSelect = onSelectTheme,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text("Theme Preset", style = MaterialTheme.typography.labelMedium, color = palette.text)
                    Spacer(Modifier.height(6.dp))
                    CloudoraThemePresetSelector(
                        selected = themePreset,
                        onSelect = onSelectPreset,
                    )
                }
            }

            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("ANIMATIONS & HAPTICS", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(4.dp))
                    CloudoraSwitchRow(
                        title = "Reduce Motion",
                        subtitle = "Minimizes springs, pulses, and screen transitions",
                        checked = reduceMotion,
                        onCheckedChange = onToggleReduceMotion,
                    )
                    CloudoraSwitchRow(
                        title = "Haptic Feedback",
                        subtitle = "Subtle tactile confirmation on taps and toggles",
                        checked = hapticsEnabled,
                        onCheckedChange = onToggleHaptics,
                    )
                }
            }

            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("NETWORK & TRANSFER", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(4.dp))
                    CloudoraSwitchRow(
                        title = "Wi-Fi Only Uploads",
                        subtitle = "Pause Cloudora Drop uploads on mobile data",
                        checked = wifiOnlyDrop,
                        onCheckedChange = onToggleWifiOnlyDrop,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text("Thumbnail Quality", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                    Spacer(Modifier.height(6.dp))
                    SegmentedControl(
                        selected = thumbQuality,
                        options = listOf(
                            SegmentedOption("saver", "Saver"),
                            SegmentedOption("balanced", "Balanced"),
                            SegmentedOption("high", "High"),
                        ),
                        onSelect = onSelectThumbQuality,
                    )
                }
            }

            item {
                val ctx = LocalContext.current
                var cacheClearedMsg by remember { mutableStateOf("") }
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("CACHE & STORAGE", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(6.dp))
                    if (cacheClearedMsg.isNotBlank()) {
                        Text(cacheClearedMsg, style = MaterialTheme.typography.labelSmall, color = palette.ok)
                        Spacer(Modifier.height(4.dp))
                    }
                    GlassButton(
                        text = "Clear Thumbnail & Preview Cache",
                        variant = ButtonVariant.Secondary,
                        height = 42.dp,
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val dir = File(ctx.cacheDir, "image_cache")
                            val freed = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                            runCatching { dir.deleteRecursively() }
                            cacheClearedMsg = "Cleared ${freed / (1024 * 1024)} MB of cached thumbnails"
                        },
                    )
                }
            }

            item {
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("DOWNLOAD FOLDER", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = dlName ?: "Ask where to save every time",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                        GlassButton(
                            text = "Select Folder",
                            variant = ButtonVariant.Secondary,
                            onClick = { downloadFolderPicker.launch(null) },
                            height = 42.dp,
                        )
                        if (dlUri != null) {
                            GlassButton(
                                text = "Always Ask",
                                variant = ButtonVariant.Ghost,
                                height = 42.dp,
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
                GlassCard(contentPadding = PaddingValues(14.dp)) {
                    Text("APP UPDATES", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "Installed: v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.text,
                    )
                    updateState.statusMessage?.let { msg ->
                        Spacer(Modifier.height(4.dp))
                        Text(msg, style = MaterialTheme.typography.bodySmall, color = palette.accent2)
                    }
                    Spacer(Modifier.height(CloudoraSpacing.xs))
                    Row(horizontalArrangement = Arrangement.spacedBy(CloudoraSpacing.xs)) {
                        GlassButton(
                            text = if (updateState.isChecking) "Checking..." else "Check for Updates",
                            enabled = !updateState.isChecking,
                            variant = ButtonVariant.Secondary,
                            onClick = onCheckForUpdates,
                            height = 42.dp,
                        )
                        if (updateState.availableRelease != null && !updateState.showDialog) {
                            GlassButton(
                                text = "View Update",
                                onClick = onOpenUpdateDialog,
                                height = 42.dp,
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
