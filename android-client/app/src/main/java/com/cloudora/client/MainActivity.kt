package com.cloudora.client

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class MainActivity : ComponentActivity() {
    private lateinit var prefs: ClientPrefs
    private var fileChooserCb: ValueCallback<Array<Uri>>? = null
    private var activeWebView: WebView? = null
    private var folderVersion by mutableIntStateOf(0)
    private var pendingDownloadUrl: Pair<String, String>? = null // url to filename
    private var downloadConfirmPrompt by mutableStateOf<Pair<String, String>?>(null)

    private val webFilePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        fileChooserCb?.onReceiveValue(uris.toTypedArray())
        fileChooserCb = null
    }

    private val saveDownloadPicker = registerForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri: Uri? ->
        val pending = pendingDownloadUrl ?: return@registerForActivityResult
        pendingDownloadUrl = null
        if (destUri != null) {
            downloadUrlToSafUri(pending.first, destUri)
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

    private val backupFolderPicker = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            prefs.addSourceUri(uri)
            folderVersion++
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = ClientPrefs(this)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = activeWebView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val darkColors = darkColorScheme(
            background = Color(0xFF0D1117),
            surface = Color(0xFF161B22),
            primary = Color(0xFF2F81F7),
            onBackground = Color(0xFFF0F6FC),
            onSurface = Color(0xFFF0F6FC),
        )

        setContent {
            MaterialTheme(colorScheme = darkColors) {
                var serverUrl by remember { mutableStateOf(prefs.getServerUrl()) }
                var selectedTab by remember { mutableIntStateOf(if (serverUrl.startsWith("http")) 0 else 2) }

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
                            0 -> CloudWebTab(
                                serverUrl = serverUrl,
                                onWebViewReady = { activeWebView = it },
                                onFileChooser = { cb ->
                                    fileChooserCb?.onReceiveValue(null)
                                    fileChooserCb = cb
                                    webFilePicker.launch(arrayOf("*/*"))
                                },
                                onGoSetup = { selectedTab = 2 },
                            )
                            1 -> AutoBackupTab(
                                prefs = prefs,
                                folderVersion = folderVersion,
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
                                            .build()
                                        wm.enqueueUniquePeriodicWork("cloudora_client_backup", ExistingPeriodicWorkPolicy.UPDATE, req)
                                    } else {
                                        wm.cancelUniqueWork("cloudora_client_backup")
                                    }
                                },
                                onBackupNow = {
                                    val c = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                                    WorkManager.getInstance(this@MainActivity)
                                        .enqueue(OneTimeWorkRequestBuilder<FolderBackupWorker>().setConstraints(c).build())
                                },
                            )
                            2 -> ServerSetupTab(
                                currentUrl = serverUrl,
                                onSave = { url ->
                                    prefs.setServerUrl(url)
                                    serverUrl = prefs.getServerUrl()
                                    selectedTab = 0
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun CloudWebTab(
        serverUrl: String,
        onWebViewReady: (WebView) -> Unit,
        onFileChooser: (ValueCallback<Array<Uri>>) -> Unit,
        onGoSetup: () -> Unit,
    ) {
        if (!serverUrl.startsWith("http")) {
            Column(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Welcome to Cloudora", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("Enter your Render Cloudora URL to access all your Redmi files, photos, videos, and sharing.")
                Button(onClick = onGoSetup) { Text("Set Render URL") }
            }
            return
        }

        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                WebView(ctx).apply {
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    webViewClient = WebViewClient()
                    webChromeClient = object : WebChromeClient() {
                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?,
                        ): Boolean {
                            if (filePathCallback != null) {
                                onFileChooser(filePathCallback)
                                return true
                            }
                            return false
                        }
                    }
                    setDownloadListener { url, _userAgent, contentDisposition, mimetype, _ ->
                        // Never auto-download previews or without user confirmation
                        if (url.contains("preview=1") || url.contains("preview=true")) return@setDownloadListener
                        val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                        downloadConfirmPrompt = Pair(url, fileName)
                    }
                    loadUrl(serverUrl)
                    onWebViewReady(this)
                }
            },
        )

        downloadConfirmPrompt?.let { (dlUrl, dlName) ->
            val savedDirUri = prefs.getDownloadFolderUri()
            val savedDirName = savedDirUri?.let { DocumentFile.fromTreeUri(this@MainActivity, it)?.name }
            AlertDialog(
                onDismissRequest = { downloadConfirmPrompt = null },
                title = { Text("Download File") },
                text = {
                    Text(
                        if (savedDirName != null) "Save \"$dlName\" to configured folder \"$savedDirName\"?"
                        else "Choose where to save \"$dlName\" on your Samsung phone."
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        downloadConfirmPrompt = null
                        if (savedDirUri != null) {
                            val dir = DocumentFile.fromTreeUri(this@MainActivity, savedDirUri)
                            val doc = dir?.createFile("application/octet-stream", dlName)
                            if (doc != null) {
                                downloadUrlToSafUri(dlUrl, doc.uri)
                                return@Button
                            }
                        }
                        pendingDownloadUrl = Pair(dlUrl, dlName)
                        saveDownloadPicker.launch(dlName)
                    }) {
                        Text(if (savedDirName != null) "Save to $savedDirName" else "Choose Folder...")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { downloadConfirmPrompt = null }) { Text("Cancel") }
                },
            )
        }
    }

    private fun downloadUrlToSafUri(url: String, destUri: Uri) {
        val cookie = CookieManager.getInstance().getCookie(url) ?: ""
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                val client = okhttp3.OkHttpClient()
                val req = okhttp3.Request.Builder()
                    .url(url)
                    .apply { if (cookie.isNotBlank()) header("Cookie", cookie) }
                    .get()
                    .build()
                client.newCall(req).execute().use { resp ->
                    val body = resp.body ?: return@use
                    contentResolver.openOutputStream(destUri)?.use { out ->
                        body.byteStream().use { input -> input.copyTo(out, 64 * 1024) }
                    }
                }
            }
        }
    }

    @Composable
    private fun AutoBackupTab(
        prefs: ClientPrefs,
        folderVersion: Int,
        onPickFolder: () -> Unit,
        onClearFolders: () -> Unit,
        onSchedule: (Boolean) -> Unit,
        onBackupNow: () -> Unit,
    ) {
        var email by remember { mutableStateOf(prefs.getEmail()) }
        var password by remember { mutableStateOf("") }
        var totp by remember { mutableStateOf("") }
        var devices by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
        var selectedDev by remember { mutableStateOf(prefs.getTargetDevice()) }
        var volume by remember { mutableStateOf(prefs.getTargetVolume()) }
        var targetDir by remember { mutableStateOf(prefs.getTargetDir()) }
        var enabled by remember { mutableStateOf(prefs.isBackupEnabled()) }
        var status by remember { mutableStateOf<String?>(null) }
        var loading by remember { mutableStateOf(false) }

        val folderNames = remember(folderVersion) {
            prefs.getSourceUris().map { u ->
                DocumentFile.fromTreeUri(this@MainActivity, u)?.name ?: u.lastPathSegment ?: "Folder"
            }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text("Auto-Backup to Redmi", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text(
                    "Automatically upload new photos & files from selected folders on this phone to your Redmi.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("1. Account", fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(value = email, onValueChange = { email = it }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("Password") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        OutlinedTextField(value = totp, onValueChange = { totp = it }, label = { Text("2FA Code (if enabled)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Button(
                            enabled = !loading && prefs.getServerUrl().startsWith("http") && email.isNotBlank() && password.isNotBlank(),
                            onClick = {
                                loading = true
                                status = null
                                lifecycleScope.launch(Dispatchers.IO) {
                                    val res = FolderBackupWorker.loginAndLoadDevices(prefs.getServerUrl(), email, password, totp)
                                    withContext(Dispatchers.Main) {
                                        loading = false
                                        res.onSuccess { (cookie, list) ->
                                            prefs.saveSession(email, cookie)
                                            devices = list
                                            if (selectedDev.isBlank() && list.isNotEmpty()) {
                                                selectedDev = list.first().first
                                                prefs.saveBackupTarget(selectedDev, volume, targetDir, enabled)
                                            }
                                            status = "Signed in! Found ${list.size} Redmi device(s)."
                                        }.onFailure { err ->
                                            status = "Error: ${err.message}"
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (loading) "Signing in..." else "Sign In & Select Redmi")
                        }
                        status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("2. Folders & Destination", fontWeight = FontWeight.SemiBold)
                        devices.forEach { (id, label) ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                RadioButton(selected = selectedDev == id, onClick = {
                                    selectedDev = id
                                    prefs.saveBackupTarget(id, volume, targetDir, enabled)
                                })
                                Text(label, modifier = Modifier.padding(top = 12.dp))
                            }
                        }
                        OutlinedTextField(
                            value = targetDir,
                            onValueChange = {
                                targetDir = it
                                prefs.saveBackupTarget(selectedDev, volume, it, enabled)
                            },
                            label = { Text("Folder on Redmi") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = {
                                val next = if (volume == "microsd") "internal" else "microsd"
                                volume = next
                                prefs.saveBackupTarget(selectedDev, next, targetDir, enabled)
                            }) {
                                Text("Volume: ${if (volume == "microsd") "SD Card" else "Internal"}")
                            }
                            OutlinedButton(onClick = onPickFolder) { Text("+ Add Folder") }
                            if (folderNames.isNotEmpty()) {
                                OutlinedButton(onClick = onClearFolders) { Text("Clear") }
                            }
                        }
                        Text("Watching: ${if (folderNames.isEmpty()) "None" else folderNames.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                        Text("Last run: ${prefs.getSummary()}", style = MaterialTheme.typography.bodySmall)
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
                                enabled = prefs.getCookie() != null && selectedDev.isNotBlank() && folderNames.isNotEmpty(),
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
        onSave: (String) -> Unit,
    ) {
        var url by remember(currentUrl) { mutableStateOf(currentUrl.ifBlank { "https://" }) }
        Column(
            modifier = Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Cloudora Server", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            Text("Enter your Render Cloudora URL to connect this Samsung client app.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text("Render URL") },
                placeholder = { Text("https://your-app.onrender.com") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                enabled = url.startsWith("http"),
                onClick = { onSave(url) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Save & Open Cloudora")
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
            Text("Download Folder Configuration", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            val dlUri = prefs.getDownloadFolderUri()
            val dlName = remember(folderVersion, dlUri) {
                dlUri?.let { DocumentFile.fromTreeUri(this@MainActivity, it)?.name ?: it.lastPathSegment }
            }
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
        }
    }
}
