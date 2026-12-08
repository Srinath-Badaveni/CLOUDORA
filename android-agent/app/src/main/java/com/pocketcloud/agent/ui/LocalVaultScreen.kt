package com.pocketcloud.agent.ui

import android.app.DatePickerDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.FrameLayout
import android.widget.VideoView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.pocketcloud.agent.BuildConfig
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.LocalVaultCrypto
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.ui.components.*
import com.pocketcloud.agent.ui.theme.CloudoraSpacing
import com.pocketcloud.agent.ui.theme.CloudoraTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Calendar
import java.util.concurrent.TimeUnit

data class VaultFileEntry(
    val entryId: String,
    val parentId: String,
    val parentPath: String,
    val volumeKey: String,
    val isDir: Boolean,
    val name: String,
    val relativePath: String,
    val size: Long,
    val mimeCategory: String,
    val modifiedAt: String,
    val modifiedMs: Long,
    val wrappedFek: String,
    val streamHeader: String,
    val keyVersion: Int,
    val encryptionVersion: String = "e2ee-v1",
    val vaultId: String = "",
    val vaultKeyVersion: Int = keyVersion,
    val keyWrapNonce: String = "",
    val userId: String = "",
)

/**
 * RAM-only session holder so switching tabs or opening an external viewer
 * does NOT auto-lock the vault; it stays unlocked until the user taps Lock.
 */
object AgentVaultSession {
    @Volatile
    var vrk: ByteArray? = null

    fun lock(cacheDir: File) {
        vrk?.fill(0)
        vrk = null
        File(cacheDir, "vault_previews").deleteRecursively()
        File(cacheDir, "vault_thumbs").deleteRecursively()
    }
}

private fun normalizeServerOrigin(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    val uri = Uri.parse(trimmed)
    val host = uri.host ?: throw IllegalStateException("Device not paired with a valid Server URL")
    val isLocal = host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") || host.startsWith("10.")
    val scheme = if (!isLocal && uri.scheme.equals("http", ignoreCase = true)) "https" else (uri.scheme ?: "https")
    val portPart = if (uri.port > 0) ":${uri.port}" else ""
    return "$scheme://$host$portPart"
}

private fun parseEpochMs(iso: String): Long =
    runCatching { Instant.parse(iso).toEpochMilli() }.getOrDefault(0L)

private fun categoryIcon(item: VaultFileEntry) = when {
    item.isDir -> Icons.Rounded.Folder
    item.mimeCategory == "image" -> Icons.Rounded.Image
    item.mimeCategory == "video" -> Icons.Rounded.Videocam
    item.mimeCategory == "audio" -> Icons.Rounded.AudioFile
    item.mimeCategory == "pdf" -> Icons.Rounded.PictureAsPdf
    item.mimeCategory in setOf("text", "document") -> Icons.Rounded.Description
    item.mimeCategory == "archive" -> Icons.Rounded.FolderZip
    else -> Icons.Rounded.InsertDriveFile
}

@Composable
private fun VaultStepHeader(step: String, title: String) {
    val palette = CloudoraTheme.palette
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusPill(text = "Step $step", tone = StatusTone.Accent)
        Text(title, style = MaterialTheme.typography.titleSmall, color = palette.text, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun LocalVaultScreen(
    credentialStore: CredentialStore,
    adapters: Map<String, SafStorageAdapter>,
    serverUrl: String,
    deviceId: String,
) {
    val context = LocalContext.current
    val palette = CloudoraTheme.palette
    val scope = rememberCoroutineScope()

    var vrk by remember {
        mutableStateOf(
            AgentVaultSession.vrk ?: LocalVaultCrypto.activeVrk?.also { AgentVaultSession.vrk = it }
        )
    }
    var hasOfflineVault by remember { mutableStateOf(credentialStore.getOfflineWrappedVrk() != null) }

    var setupStep by remember {
        mutableIntStateOf(if (credentialStore.getClientCookie().isNullOrBlank()) 1 else 3)
    }

    var email by remember { mutableStateOf(credentialStore.getClientEmail()) }
    var password by remember { mutableStateOf("") }
    var totpCode by remember { mutableStateOf("") }
    var masterPasswordInput by remember { mutableStateOf("") }
    var localPassphrase by remember { mutableStateOf("") }
    var v3SyncStatus by remember { mutableStateOf("CHECKING") }
    var deviceFp by remember { mutableStateOf("") }

    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf("") }
    var vaultEntries by remember { mutableStateOf<List<VaultFileEntry>>(emptyList()) }
    var currentFolderPath by remember { mutableStateOf("") }
    var search by remember { mutableStateOf("") }

    // View, format/category, date, and sort controls
    var isGridView by remember { mutableStateOf(true) }
    var showFilters by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableStateOf("all") } // all, image, video, document, audio, archive
    var dateFilter by remember { mutableStateOf("any") } // any, today, 7d, 30d, exact
    var exactDateStr by remember { mutableStateOf("") } // yyyy-MM-dd
    var sortMode by remember { mutableStateOf("newest") } // newest, name, size

    // In-app full-screen swipe media viewer state (for images & videos only)
    var mediaViewerItems by remember { mutableStateOf<List<VaultFileEntry>>(emptyList()) }
    var mediaViewerStartIdx by remember { mutableIntStateOf(0) }
    var mediaViewerOpen by remember { mutableStateOf(false) }

    var pendingSaveItem by remember { mutableStateOf<VaultFileEntry?>(null) }

    val saveFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*")
    ) { destUri: Uri? ->
        val target = pendingSaveItem
        pendingSaveItem = null
        val activeVrk = vrk
        if (destUri == null || target == null || activeVrk == null) return@rememberLauncherForActivityResult
        errorMsg = ""
        statusMsg = "Decrypting & saving ${target.name}..."
        scope.launch(Dispatchers.IO) {
            runCatching {
                val opened = adapters[target.volumeKey]?.openVaultFileInputStream(target.entryId)
                    ?: adapters.values.firstNotNullOfOrNull { it.openVaultFileInputStream(target.entryId) }
                if (opened != null) {
                    val (_, cipherIn) = opened
                    cipherIn.use { input ->
                        context.contentResolver.openOutputStream(destUri)?.use { output ->
                            val isSecretStream = target.streamHeader.isNotBlank() && target.encryptionVersion != "e2ee-v2"
                            if (isSecretStream) {
                                LocalVaultCrypto.decryptFileStream(
                                    vrk = activeVrk,
                                    wrappedFekB64 = target.wrappedFek,
                                    streamHeaderB64 = target.streamHeader,
                                    fileId = target.entryId,
                                    keyVersion = target.keyVersion,
                                    cipherIn = input,
                                    plainOut = output,
                                    vaultId = target.vaultId,
                                    keyWrapNonce = target.keyWrapNonce,
                                    vaultKeyVersion = target.vaultKeyVersion,
                                    userIdHint = target.userId,
                                    encryptionVersion = target.encryptionVersion,
                                )
                            } else {
                                LocalVaultCrypto.decryptV2FileStream(
                                    vrk = activeVrk,
                                    wrappedFekB64 = target.wrappedFek,
                                    fileId = target.entryId,
                                    keyVersion = target.keyVersion,
                                    cipherIn = input,
                                    plainOut = output,
                                    vaultId = target.vaultId,
                                    keyWrapNonce = target.keyWrapNonce,
                                    vaultKeyVersion = target.vaultKeyVersion,
                                    userIdHint = target.userId,
                                    encryptionVersion = target.encryptionVersion,
                                )
                            }
                        } ?: throw IllegalStateException("Cannot open destination file")
                    }
                } else {
                    val plainOpened = runCatching { adapters[target.volumeKey]?.openFileInputStream(target.relativePath) }.getOrNull()
                        ?: adapters.values.firstNotNullOfOrNull { runCatching { it.openFileInputStream(target.relativePath) }.getOrNull() }
                        ?: throw IllegalStateException("File not found on ${target.volumeKey}")
                    plainOpened.second.use { input ->
                        context.contentResolver.openOutputStream(destUri)?.use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                        } ?: throw IllegalStateException("Cannot open destination file")
                    }
                }
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    statusMsg = "Saved decrypted copy: ${target.name}"
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    errorMsg = err.message ?: "Failed to save ${target.name}"
                }
            }
        }
    }

    val resolvedServerUrl = remember(serverUrl) {
        serverUrl.ifBlank { credentialStore.getServerUrl() }
    }

    val http = remember {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    suspend fun decryptItemToCacheFile(item: VaultFileEntry, activeVrk: ByteArray): File =
        withContext(Dispatchers.IO) {
            val previewDir = File(context.cacheDir, "vault_previews").apply { if (!exists()) mkdirs() }
            val safeName = "${item.entryId}_${item.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")}"
            val outFile = File(previewDir, safeName)
            if (outFile.exists() && outFile.length() > 0L) return@withContext outFile

            val tmpOut = File(previewDir, "${safeName}.tmp_${System.nanoTime()}")
            try {
                val plainIndexed = com.pocketcloud.agent.security.PlainIndexStore.lookup(context, item.entryId)
                val plainRelCandidate = plainIndexed?.optString("plainRelPath", "")?.takeIf { it.isNotBlank() }
                    ?: item.relativePath.takeIf { !it.startsWith(".cloudora-vault/") && !it.endsWith(".clde2") && !it.endsWith(".clde3") && !it.endsWith(".clde") }
                val plainVolCandidate = plainIndexed?.optString("volumeKey", "")?.takeIf { it.isNotBlank() } ?: item.volumeKey

                val plainOpened = if (!plainRelCandidate.isNullOrBlank()) {
                    runCatching { adapters[plainVolCandidate]?.openFileInputStream(plainRelCandidate) }.getOrNull()
                        ?: adapters.values.firstNotNullOfOrNull { runCatching { it.openFileInputStream(plainRelCandidate) }.getOrNull() }
                } else null

                if (plainOpened != null) {
                    plainOpened.second.use { input ->
                        tmpOut.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 64 * 1024)
                            output.flush()
                        }
                    }
                } else {
                    val opened = adapters[item.volumeKey]?.openVaultFileInputStream(item.entryId)
                        ?: adapters.values.firstNotNullOfOrNull { it.openVaultFileInputStream(item.entryId) }
                        ?: runCatching { adapters[item.volumeKey]?.openFileInputStream(".cloudora-vault/${item.entryId}.clde3") }.getOrNull()
                        ?: runCatching { adapters[item.volumeKey]?.openFileInputStream(".cloudora-vault/${item.entryId}.clde2") }.getOrNull()
                        ?: runCatching { adapters[item.volumeKey]?.openFileInputStream(".cloudora-vault/${item.entryId}.clde") }.getOrNull()
                        ?: throw IllegalStateException("File not found on ${item.volumeKey} (${item.relativePath})")

                    val (_, cipherIn) = opened
                    cipherIn.use { input ->
                        tmpOut.outputStream().use { output ->
                            val isSecretStream = item.streamHeader.isNotBlank() && item.encryptionVersion != "e2ee-v2"
                            if (isSecretStream) {
                                LocalVaultCrypto.decryptFileStream(
                                    vrk = activeVrk,
                                    wrappedFekB64 = item.wrappedFek,
                                    streamHeaderB64 = item.streamHeader,
                                    fileId = item.entryId,
                                    keyVersion = item.keyVersion,
                                    cipherIn = input,
                                    plainOut = output,
                                    vaultId = item.vaultId,
                                    keyWrapNonce = item.keyWrapNonce,
                                    vaultKeyVersion = item.vaultKeyVersion,
                                    userIdHint = item.userId,
                                    encryptionVersion = item.encryptionVersion,
                                )
                            } else {
                                LocalVaultCrypto.decryptV2FileStream(
                                    vrk = activeVrk,
                                    wrappedFekB64 = item.wrappedFek,
                                    fileId = item.entryId,
                                    keyVersion = item.keyVersion,
                                    cipherIn = input,
                                    plainOut = output,
                                    vaultId = item.vaultId,
                                    keyWrapNonce = item.keyWrapNonce,
                                    vaultKeyVersion = item.vaultKeyVersion,
                                    userIdHint = item.userId,
                                    encryptionVersion = item.encryptionVersion,
                                )
                            }
                            output.flush()
                        }
                    }
                }
                if (tmpOut.length() <= 0L) throw IllegalStateException("Decrypted file is empty")
                if (outFile.exists()) outFile.delete()
                if (!tmpOut.renameTo(outFile)) {
                    tmpOut.copyTo(outFile, overwrite = true)
                    tmpOut.delete()
                }
                outFile
            } catch (err: Throwable) {
                runCatching { tmpOut.delete() }
                throw err
            }
        }

    suspend fun loadOrCreateGridThumb(item: VaultFileEntry, activeVrk: ByteArray): ImageBitmap? =
        withContext(Dispatchers.IO) {
            if (item.mimeCategory != "image" && item.mimeCategory != "video") return@withContext null
            val thumbDir = File(context.cacheDir, "vault_thumbs").apply { if (!exists()) mkdirs() }
            val thumbFile = File(thumbDir, "${item.entryId}.jpg")
            if (thumbFile.exists() && thumbFile.length() > 0L) {
                return@withContext BitmapFactory.decodeFile(thumbFile.absolutePath)?.asImageBitmap()
            }
            val decrypted = decryptItemToCacheFile(item, activeVrk)
            val rawBmp: Bitmap? = if (item.mimeCategory == "image") {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(decrypted.absolutePath, opts)
                var sample = 1
                while (opts.outWidth / sample > 320 || opts.outHeight / sample > 320) sample *= 2
                BitmapFactory.decodeFile(decrypted.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
            } else {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(decrypted.absolutePath)
                    mmr.getFrameAtTime(0) ?: mmr.frameAtTime
                } catch (_: Throwable) {
                    null
                } finally {
                    runCatching { mmr.release() }
                }
            }
            val bmp = rawBmp ?: return@withContext null
            val ratio = minOf(1f, 220f / maxOf(bmp.width, bmp.height).coerceAtLeast(1))
            val scaled = if (ratio < 1f) {
                Bitmap.createScaledBitmap(bmp, (bmp.width * ratio).toInt().coerceAtLeast(1), (bmp.height * ratio).toInt().coerceAtLeast(1), true)
            } else bmp
            if (scaled != bmp) bmp.recycle()
            runCatching {
                thumbFile.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 72, it) }
            }
            scaled.asImageBitmap()
        }

    fun openDecryptedFile(item: VaultFileEntry, currentList: List<VaultFileEntry>) {
        val activeVrk = vrk ?: return
        val isImageOrVideo = item.mimeCategory == "image" || item.mimeCategory == "video"
        if (isImageOrVideo) {
            val mediaOnly = currentList.filter { !it.isDir && (it.mimeCategory == "image" || it.mimeCategory == "video") }
            val idx = mediaOnly.indexOfFirst { it.entryId == item.entryId }.coerceAtLeast(0)
            mediaViewerItems = if (mediaOnly.isNotEmpty()) mediaOnly else listOf(item)
            mediaViewerStartIdx = idx
            mediaViewerOpen = true
            return
        }

        errorMsg = ""
        statusMsg = "Decrypting ${item.name}..."
        scope.launch {
            runCatching {
                val outFile = decryptItemToCacheFile(item, activeVrk)
                val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", outFile)
                val ext = item.name.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mime)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(intent, "Open ${item.name}"))
            }.onSuccess {
                statusMsg = "Decrypted ${item.name}"
            }.onFailure { err ->
                errorMsg = err.message ?: "Failed to decrypt ${item.name}"
            }
        }
    }

    fun loadCatalog(activeVrk: ByteArray) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val cookie = credentialStore.getClientCookie().orEmpty()
                if (cookie.isNotBlank() && resolvedServerUrl.startsWith("http") && deviceId.isNotBlank()) {
                    runCatching {
                        val base = normalizeServerOrigin(resolvedServerUrl)
                        val allEntries = JSONArray()
                        for (vol in listOf("internal", "microsd")) {
                            val req = Request.Builder()
                                .url("$base/api/files/list?deviceId=$deviceId&volumeKey=$vol&recursive=true&pageSize=500")
                                .header("Cookie", cookie)
                                .get()
                                .build()
                            http.newCall(req).execute().use { resp ->
                                if (resp.isSuccessful) {
                                    val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("entries")
                                    if (arr != null) {
                                        for (i in 0 until arr.length()) {
                                            allEntries.put(arr.getJSONObject(i))
                                        }
                                    }
                                }
                            }
                        }
                        if (allEntries.length() > 0) {
                            credentialStore.saveVaultCatalogCache(allEntries.toString())
                        }
                    }
                }

                val cachedStr = credentialStore.getVaultCatalogCache() ?: "[]"
                val arr = JSONArray(cachedStr)
                val parsed = mutableListOf<VaultFileEntry>()
                for (i in 0 until arr.length()) {
                    val e = arr.getJSONObject(i)
                    val encVer = e.optString("encryptionVersion", "e2ee-v1")
                    if (encVer !in setOf("e2ee-v1", "e2ee-v2", "e2ee-v3")) continue
                    val isDir = e.optBoolean("isDir", false)
                    val entryId = e.optString("entryId", "")
                    val encMeta = e.optString("encryptedMeta", "")
                    val wFek = e.optString("wrappedFek", "")
                    val sHdr = e.optString("streamHeader", "")
                    val vId = e.optString("vaultId", "")
                    val vKeyVer = e.optInt("vaultKeyVersion", e.optInt("keyVersion", 1))
                    val kwNonce = e.optString("keyWrapNonce", "")
                    if (entryId.isBlank() || encMeta.isBlank()) continue
                    if (!isDir && (wFek.isBlank() || ((encVer == "e2ee-v1" || (encVer == "e2ee-v3" && sHdr.isBlank() && kwNonce.isBlank())) && sHdr.isBlank()))) continue
                    val meta = runCatching { LocalVaultCrypto.decryptMetadata(activeVrk, encMeta, entryId) }.getOrNull() ?: continue
                    val rel = meta.optString("relativePath", entryId).trim('/')
                    val pPath = meta.optString(
                        "parentPath",
                        if (rel.contains('/')) rel.substringBeforeLast('/') else ""
                    ).trim('/')
                    val modIso = meta.optString("modifiedAt", e.optString("modifiedAt", ""))
                    parsed.add(
                        VaultFileEntry(
                            entryId = entryId,
                            parentId = e.optString("parentId", "root"),
                            parentPath = pPath,
                            volumeKey = e.optString("volumeKey", "internal"),
                            isDir = isDir,
                            name = meta.optString("name", entryId),
                            relativePath = rel,
                            size = meta.optLong("size", e.optLong("size", 0L)),
                            mimeCategory = if (isDir) "folder" else meta.optString("mimeCategory", "file"),
                            modifiedAt = modIso,
                            modifiedMs = parseEpochMs(modIso),
                            wrappedFek = wFek,
                            streamHeader = sHdr,
                            keyVersion = e.optInt("keyVersion", 1),
                            encryptionVersion = encVer,
                            vaultId = vId,
                            vaultKeyVersion = vKeyVer,
                            keyWrapNonce = kwNonce,
                            userId = LocalVaultCrypto.activeUserId,
                        )
                    )
                }
                parsed
            }.onSuccess { list ->
                withContext(Dispatchers.Main) {
                    vaultEntries = list
                    statusMsg = if (list.isEmpty()) "No encrypted E2EE files found in catalog." else "${list.size} encrypted item(s) ready"
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    errorMsg = err.message ?: "Failed to load vault catalog"
                }
            }
        }
    }

    LaunchedEffect(vrk) {
        val active = vrk
        if (active != null && vaultEntries.isEmpty()) {
            loadCatalog(active)
        }
    }

    fun performLogin(withTotp: Boolean) {
        busy = true
        errorMsg = ""
        scope.launch(Dispatchers.IO) {
            runCatching {
                val base = normalizeServerOrigin(resolvedServerUrl)
                val loginJson = JSONObject().apply {
                    put("email", email.trim())
                    put("password", password)
                    if (withTotp && totpCode.isNotBlank()) {
                        put("totpCode", totpCode.trim())
                    }
                }
                val loginReq = Request.Builder()
                    .url("$base/api/auth/login")
                    .post(loginJson.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                http.newCall(loginReq).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val errJson = runCatching { JSONObject(rawBody) }.getOrNull()
                        if (errJson?.optBoolean("requires2fa", false) == true && !withTotp) {
                            return@runCatching "NEED_2FA"
                        }
                        val msg = errJson?.optString("error")?.takeIf { it.isNotBlank() }
                            ?: "Login failed (${resp.code})"
                        throw IllegalStateException(msg)
                    }
                    val cookie = resp.headers("Set-Cookie")
                        .firstOrNull { it.startsWith("cloudora.sid=") }
                        ?.substringBefore(";")
                        ?: throw IllegalStateException("Missing session cookie")
                    credentialStore.saveClientSession(base, email.trim(), cookie)
                    "OK"
                }
            }.onSuccess { outcome ->
                withContext(Dispatchers.Main) {
                    busy = false
                    if (outcome == "NEED_2FA") {
                        setupStep = 2
                    } else {
                        password = ""
                        totpCode = ""
                        setupStep = 3
                    }
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    busy = false
                    errorMsg = err.message ?: "Login failed"
                }
            }
        }
    }

    if (vrk == null) {
        val bottomInset = rememberCloudoraBottomBarInset()
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(horizontal = CloudoraSpacing.md),
            contentPadding = PaddingValues(top = CloudoraSpacing.md, bottom = bottomInset),
            verticalArrangement = Arrangement.spacedBy(CloudoraSpacing.sm),
        ) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Offline Vault", style = MaterialTheme.typography.headlineSmall, color = palette.text)
                        Text(
                            "Browse folders & decrypt files locally. Stays unlocked until you tap Lock.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                    }
                    StatusPill(text = "Locked", tone = StatusTone.Warn, showDot = true)
                }
            }

            item {
                CloudoraCard {
                    if (hasOfflineVault) {
                        Text("Enter your Offline Passphrase to unlock:", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = localPassphrase,
                            onValueChange = { localPassphrase = it },
                            label = { Text("Offline Passphrase") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (errorMsg.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CloudoraButton(
                                text = if (busy) "Unlocking..." else "Unlock Offline",
                                enabled = !busy && localPassphrase.length >= 6,
                                onClick = {
                                    busy = true
                                    errorMsg = ""
                                    val saved = credentialStore.getOfflineWrappedVrk()
                                    if (saved == null) {
                                        hasOfflineVault = false
                                        busy = false
                                        return@CloudoraButton
                                    }
                                    scope.launch(Dispatchers.IO) {
                                        runCatching {
                                            val unwrapped = LocalVaultCrypto.unwrapVrkWithLocalPassphrase(localPassphrase, saved.first, saved.second)
                                            LocalVaultCrypto.activeVrk = unwrapped
                                            credentialStore.loadV3Hierarchy()
                                            unwrapped
                                        }.onSuccess { unlocked ->
                                            withContext(Dispatchers.Main) {
                                                busy = false
                                                AgentVaultSession.vrk = unlocked
                                                vrk = unlocked
                                                localPassphrase = ""
                                                loadCatalog(unlocked)
                                                com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                                            }
                                        }.onFailure {
                                            withContext(Dispatchers.Main) {
                                                busy = false
                                                errorMsg = "Invalid passphrase"
                                            }
                                        }
                                    }
                                },
                            )
                            CloudoraButton(
                                text = "Use Master Password / Key",
                                variant = ButtonVariant.Ghost,
                                onClick = {
                                    credentialStore.clearOfflineWrappedVrk()
                                    hasOfflineVault = false
                                    setupStep = if (credentialStore.getClientCookie().isNullOrBlank()) 1 else 3
                                    v3SyncStatus = "AWAITING_MASTER_PASSWORD"
                                    errorMsg = ""
                                },
                            )
                        }
                    } else if (setupStep == 1) {
                        VaultStepHeader(step = "1 / 3", title = "Sign In to Cloudora")
                        Spacer(Modifier.height(4.dp))
                        Text("Server: ${resolvedServerUrl.ifBlank { "Not paired yet" }}", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(value = email, onValueChange = { email = it }, label = { Text("Account Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = password,
                            onValueChange = { password = it },
                            label = { Text("Account Password") },
                            visualTransformation = PasswordVisualTransformation(),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (errorMsg.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                        }
                        Spacer(Modifier.height(12.dp))
                        CloudoraButton(
                            text = if (busy) "Signing in..." else "Continue",
                            enabled = !busy && email.isNotBlank() && password.isNotBlank() && resolvedServerUrl.startsWith("http"),
                            onClick = { performLogin(withTotp = false) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else if (setupStep == 2) {
                        VaultStepHeader(step = "2 / 3", title = "Two-Factor Authentication")
                        Spacer(Modifier.height(6.dp))
                        Text("Enter the 6-digit code from your Authenticator app.", style = MaterialTheme.typography.bodySmall, color = palette.muted)
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(value = totpCode, onValueChange = { totpCode = it }, label = { Text("6-Digit 2FA Code") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        if (errorMsg.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CloudoraButton(text = "Back", variant = ButtonVariant.Ghost, onClick = { setupStep = 1; errorMsg = "" })
                            CloudoraButton(
                                text = if (busy) "Verifying..." else "Verify 2FA",
                                enabled = !busy && totpCode.trim().length >= 6,
                                onClick = { performLogin(withTotp = true) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        LaunchedEffect(setupStep, resolvedServerUrl) {
                            val id = withContext(Dispatchers.IO) {
                                credentialStore.getOrCreateAgentV3DeviceIdentity().also { it.boxSecretKey.fill(0) }
                            }
                            deviceFp = id.fingerprint
                            val cookie = credentialStore.getClientCookie().orEmpty()
                            if (cookie.isNotBlank() && resolvedServerUrl.startsWith("http")) {
                                val res = withContext(Dispatchers.IO) {
                                    com.pocketcloud.agent.security.AgentKeySyncManager.enrollAndSyncWithWebApproval(
                                        credentialStore,
                                        normalizeServerOrigin(resolvedServerUrl),
                                        cookie,
                                    )
                                }
                                res.onSuccess { st ->
                                    v3SyncStatus = st
                                    if (st == "SYNCED") {
                                        val activeVrk = LocalVaultCrypto.activeVrk ?: credentialStore.getRawVrk()
                                        if (activeVrk != null) {
                                            AgentVaultSession.vrk = activeVrk
                                            vrk = activeVrk
                                            loadCatalog(activeVrk)
                                            com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                                        }
                                    }
                                }.onFailure { err ->
                                    if (err.message == "SESSION_EXPIRED") {
                                        credentialStore.saveClientSession(resolvedServerUrl, email, "")
                                        setupStep = 1
                                        errorMsg = "Session expired, please sign in again."
                                    } else {
                                        v3SyncStatus = "PENDING_APPROVAL"
                                        errorMsg = err.message ?: ""
                                    }
                                }
                            }
                        }

                        VaultStepHeader(step = "3 / 3", title = "Master RSA-2048 Packet & Long Master Password")
                        Spacer(Modifier.height(6.dp))
                        if (deviceFp.isNotBlank()) {
                            Text("Device Fingerprint: $deviceFp", style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            Spacer(Modifier.height(4.dp))
                        }

                        if (v3SyncStatus == "PENDING_APPROVAL" || v3SyncStatus == "CHECKING" || v3SyncStatus == "NOT_INITIALIZED") {
                            Text(
                                if (v3SyncStatus == "NOT_INITIALIZED") {
                                    "Initialize your Master RSA-2048 Vault on Web first, then tap Check Web Approval."
                                } else {
                                    "Approve this device on Web (Devices -> Approve & Send Encrypted Packet), then tap Check Web Approval."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.muted,
                            )
                            if (errorMsg.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CloudoraButton(
                                    text = "Sign Out",
                                    variant = ButtonVariant.Ghost,
                                    onClick = {
                                        credentialStore.saveClientSession(resolvedServerUrl, email, "")
                                        setupStep = 1
                                        errorMsg = ""
                                    },
                                )
                                CloudoraButton(
                                    text = if (busy) "Checking..." else "Check Web Approval",
                                    enabled = !busy,
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        busy = true
                                        errorMsg = ""
                                        scope.launch(Dispatchers.IO) {
                                            val cookie = credentialStore.getClientCookie().orEmpty()
                                            val res = com.pocketcloud.agent.security.AgentKeySyncManager.enrollAndSyncWithWebApproval(
                                                credentialStore,
                                                normalizeServerOrigin(resolvedServerUrl),
                                                cookie,
                                            )
                                            withContext(Dispatchers.Main) {
                                                busy = false
                                                res.onSuccess { st ->
                                                    v3SyncStatus = st
                                                    if (st == "PENDING_APPROVAL") {
                                                        statusMsg = "Still awaiting approval on Web."
                                                    } else if (st == "SYNCED") {
                                                        val activeVrk = LocalVaultCrypto.activeVrk ?: credentialStore.getRawVrk()
                                                        if (activeVrk != null) {
                                                            AgentVaultSession.vrk = activeVrk
                                                            vrk = activeVrk
                                                            loadCatalog(activeVrk)
                                                            com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                                                        }
                                                    }
                                                }.onFailure { err ->
                                                    if (err.message == "SESSION_EXPIRED") {
                                                        credentialStore.saveClientSession(resolvedServerUrl, email, "")
                                                        setupStep = 1
                                                        errorMsg = "Session expired, please sign in again."
                                                    } else {
                                                        errorMsg = err.message ?: "Approval check failed"
                                                    }
                                                }
                                            }
                                        }
                                    },
                                )
                                CloudoraButton(
                                    text = "Enter Key",
                                    variant = ButtonVariant.Secondary,
                                    enabled = !busy,
                                    onClick = {
                                        v3SyncStatus = "AWAITING_MASTER_PASSWORD"
                                        errorMsg = ""
                                    },
                                )
                            }
                        } else {
                            Text(
                                "Enter your Long Master Password (or Recovery Secret / Account Key) to decrypt ARK + VRK + Vault Keys and optionally set an Offline Passphrase.",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.muted,
                            )
                            Spacer(Modifier.height(10.dp))
                            OutlinedTextField(
                                value = masterPasswordInput,
                                onValueChange = { masterPasswordInput = it },
                                label = { Text("Long Master Password or Recovery Key") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                value = localPassphrase,
                                onValueChange = { localPassphrase = it },
                                label = { Text("Offline Unlock Passphrase (optional, min 6 chars)") },
                                visualTransformation = PasswordVisualTransformation(),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (errorMsg.isNotBlank()) {
                                Spacer(Modifier.height(6.dp))
                                Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CloudoraButton(
                                    text = "Sign Out",
                                    variant = ButtonVariant.Ghost,
                                    onClick = {
                                        credentialStore.saveClientSession(resolvedServerUrl, email, "")
                                        setupStep = 1
                                        errorMsg = ""
                                    },
                                )
                                CloudoraButton(
                                    text = if (busy) "Decrypting..." else "Open Packet & Unlock",
                                    enabled = !busy && masterPasswordInput.isNotEmpty(),
                                    modifier = Modifier.weight(1f),
                                    onClick = {
                                        busy = true
                                        errorMsg = ""
                                        scope.launch(Dispatchers.IO) {
                                            runCatching {
                                                val base = normalizeServerOrigin(resolvedServerUrl)
                                                val cookie = credentialStore.getClientCookie().orEmpty()
                                                if (cookie.isBlank()) throw IllegalStateException("SESSION_EXPIRED")
                                                com.pocketcloud.agent.security.AgentKeySyncManager.unlockWithMasterPassword(
                                                    credentialStore,
                                                    base,
                                                    cookie,
                                                    masterPasswordInput,
                                                ).getOrThrow()
                                                val unlockedVrk = LocalVaultCrypto.activeVrk ?: credentialStore.getRawVrk()
                                                    ?: throw IllegalStateException("Unlocked VRK missing")
                                                if (localPassphrase.length >= 6) {
                                                    val (localSalt, localWrapped) = LocalVaultCrypto.wrapVrkWithLocalPassphrase(unlockedVrk, localPassphrase)
                                                    credentialStore.saveOfflineWrappedVrk(localSalt, localWrapped, credentialStore.getRawVrkVersion())
                                                }
                                                unlockedVrk
                                            }.onSuccess { unlocked ->
                                                withContext(Dispatchers.Main) {
                                                    busy = false
                                                    hasOfflineVault = credentialStore.getOfflineWrappedVrk() != null
                                                    AgentVaultSession.vrk = unlocked
                                                    vrk = unlocked
                                                    masterPasswordInput = ""
                                                    localPassphrase = ""
                                                    loadCatalog(unlocked)
                                                    com.pocketcloud.agent.service.AgentForegroundService.sharedClient?.triggerUsbVaultSync(force = true)
                                                }
                                            }.onFailure { err ->
                                                withContext(Dispatchers.Main) {
                                                    busy = false
                                                    if (err.message == "SESSION_EXPIRED") {
                                                        credentialStore.saveClientSession(resolvedServerUrl, email, "")
                                                        setupStep = 1
                                                        errorMsg = "Session expired, please sign in again."
                                                    } else {
                                                        errorMsg = err.message ?: "Invalid Long Master Password"
                                                    }
                                                }
                                            }
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
        return
    }

    // Unlocked Vault Browser with Folder Structure, Grid/List View, Date & Format Filters
    val nowMs = System.currentTimeMillis()
    val zone = ZoneId.systemDefault()
    val todayDate = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()

    val filteredItems = remember(vaultEntries, currentFolderPath, search, selectedCategory, dateFilter, exactDateStr, sortMode) {
        val list = vaultEntries.filter { item ->
            // Maintain folder structure: always scope to currentFolderPath (unless global search is typed)
            val inFolder = if (search.isNotBlank()) {
                item.name.contains(search, ignoreCase = true)
            } else {
                item.parentPath == currentFolderPath
            }
            if (!inFolder) return@filter false

            // Keep folders visible when browsing folder structure unless a file-only format filter is active
            if (item.isDir) {
                return@filter selectedCategory == "all" && dateFilter == "any"
            }

            val matchesCat = when (selectedCategory) {
                "all" -> true
                "document" -> item.mimeCategory in setOf("pdf", "text", "document")
                else -> item.mimeCategory == selectedCategory
            }
            if (!matchesCat) return@filter false

            val matchesDate = when (dateFilter) {
                "any" -> true
                "today" -> item.modifiedMs > 0 && Instant.ofEpochMilli(item.modifiedMs).atZone(zone).toLocalDate() == todayDate
                "7d" -> item.modifiedMs >= nowMs - 7L * 24 * 3600 * 1000
                "30d" -> item.modifiedMs >= nowMs - 30L * 24 * 3600 * 1000
                "exact" -> {
                    if (exactDateStr.isBlank() || item.modifiedMs <= 0) false
                    else Instant.ofEpochMilli(item.modifiedMs).atZone(zone).toLocalDate() == LocalDate.parse(exactDateStr)
                }
                else -> true
            }
            matchesDate
        }

        list.sortedWith { a, b ->
            val dirCmp = (if (a.isDir) 0 else 1) - (if (b.isDir) 0 else 1)
            if (dirCmp != 0) dirCmp
            else when (sortMode) {
                "size" -> b.size.compareTo(a.size)
                "name" -> a.name.compareTo(b.name, ignoreCase = true)
                else -> b.modifiedMs.compareTo(a.modifiedMs)
            }
        }
    }

    val bottomInset = rememberCloudoraBottomBarInset()
    LazyVerticalGrid(
        columns = if (isGridView) GridCells.Fixed(4) else GridCells.Fixed(1),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = if (isGridView) 6.dp else CloudoraSpacing.md,
            end = if (isGridView) 6.dp else CloudoraSpacing.md,
            top = CloudoraSpacing.sm,
            bottom = bottomInset,
        ),
        verticalArrangement = Arrangement.spacedBy(if (isGridView) 4.dp else CloudoraSpacing.sm),
        horizontalArrangement = Arrangement.spacedBy(if (isGridView) 4.dp else CloudoraSpacing.sm),
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            val hasActiveFilters = selectedCategory != "all" || dateFilter != "any" || sortMode != "newest"
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Offline Vault", style = MaterialTheme.typography.titleLarge, color = palette.text)
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { showFilters = !showFilters }) {
                            Icon(
                                imageVector = Icons.Rounded.FilterList,
                                contentDescription = "Toggle Filters",
                                tint = if (showFilters || hasActiveFilters) palette.accent else palette.muted,
                            )
                        }
                        IconButton(onClick = { isGridView = !isGridView }) {
                            Icon(
                                imageVector = if (isGridView) Icons.Rounded.ViewList else Icons.Rounded.GridView,
                                contentDescription = if (isGridView) "List View" else "Grid View",
                                tint = palette.accent,
                            )
                        }
                        CloudoraButton(
                            text = "Lock",
                            variant = ButtonVariant.Secondary,
                            onClick = {
                                AgentVaultSession.lock(context.cacheDir)
                                vrk = null
                                vaultEntries = emptyList()
                                currentFolderPath = ""
                            },
                        )
                    }
                }

                OutlinedTextField(
                    value = search,
                    onValueChange = { search = it },
                    placeholder = { Text("Search encrypted files & folders...") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (showFilters) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "all" to "All",
                            "image" to "Photos",
                            "video" to "Videos",
                            "document" to "Docs",
                            "audio" to "Audio",
                            "archive" to "Archives",
                        ).forEach { (key, label) ->
                            CloudoraChip(
                                label = label,
                                selected = selectedCategory == key,
                                onClick = { selectedCategory = key },
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        listOf(
                            "any" to "Any Date",
                            "today" to "Today",
                            "7d" to "7 Days",
                            "30d" to "30 Days",
                        ).forEach { (key, label) ->
                            CloudoraChip(
                                label = label,
                                selected = dateFilter == key,
                                onClick = { dateFilter = key },
                            )
                        }
                        CloudoraChip(
                            label = if (dateFilter == "exact" && exactDateStr.isNotBlank()) exactDateStr else "Pick Date",
                            selected = dateFilter == "exact",
                            onClick = {
                                val cal = Calendar.getInstance()
                                DatePickerDialog(
                                    context,
                                    { _, y, m, d ->
                                        exactDateStr = String.format("%04d-%02d-%02d", y, m + 1, d)
                                        dateFilter = "exact"
                                    },
                                    cal.get(Calendar.YEAR),
                                    cal.get(Calendar.MONTH),
                                    cal.get(Calendar.DAY_OF_MONTH),
                                ).show()
                            },
                        )
                        CloudoraChip(
                            label = "Sort: ${sortMode.replaceFirstChar { it.uppercase() }}",
                            selected = false,
                            onClick = {
                                sortMode = when (sortMode) {
                                    "newest" -> "name"
                                    "name" -> "size"
                                    else -> "newest"
                                }
                            },
                        )
                    }
                }

                // Folder Breadcrumb & Up Navigation
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (currentFolderPath.isEmpty()) "/ (Root)" else "/ $currentFolderPath",
                        style = MaterialTheme.typography.labelMedium,
                        color = palette.accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (currentFolderPath.isNotEmpty()) {
                        TextButton(
                            onClick = {
                                currentFolderPath = if (currentFolderPath.contains('/')) {
                                    currentFolderPath.substringBeforeLast('/')
                                } else {
                                    ""
                                }
                            },
                        ) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Up", modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Up")
                        }
                    }
                }

                if (statusMsg.isNotBlank()) {
                    Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
                if (errorMsg.isNotBlank()) {
                    Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                }
            }
        }

        items(filteredItems, key = { "${it.volumeKey}:${it.entryId}:${it.isDir}" }) { item ->
            if (isGridView) {
                if (item.isDir) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.surface2)
                            .clickable {
                                currentFolderPath = item.relativePath
                                search = ""
                            }
                            .padding(6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = item.name,
                                tint = palette.accent,
                                modifier = Modifier.size(30.dp),
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                item.name,
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.text,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                } else {
                    val activeKey = vrk
                    var thumbBmp by remember(item.entryId) { mutableStateOf<ImageBitmap?>(null) }
                    LaunchedEffect(item.entryId, activeKey) {
                        if (activeKey != null && (item.mimeCategory == "image" || item.mimeCategory == "video")) {
                            thumbBmp = runCatching { loadOrCreateGridThumb(item, activeKey) }.getOrNull()
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(1f)
                            .clip(RoundedCornerShape(8.dp))
                            .background(palette.surface2)
                            .clickable { openDecryptedFile(item, filteredItems) },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (thumbBmp != null) {
                            Image(
                                bitmap = thumbBmp!!,
                                contentDescription = item.name,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (item.mimeCategory == "video") {
                                Icon(
                                    imageVector = Icons.Rounded.PlayCircleFilled,
                                    contentDescription = "Play video",
                                    tint = Color.White.copy(alpha = 0.9f),
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                        } else {
                            Icon(
                                imageVector = categoryIcon(item),
                                contentDescription = item.name,
                                tint = palette.muted,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    }
                }
            } else {
                CloudoraCard(
                    modifier = if (item.isDir) {
                        Modifier.fillMaxWidth().clickable {
                            currentFolderPath = item.relativePath
                            search = ""
                        }
                    } else {
                        Modifier.fillMaxWidth()
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = categoryIcon(item),
                                contentDescription = null,
                                tint = if (item.isDir) palette.accent else palette.muted,
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    item.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = palette.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    if (item.isDir) "Folder · ${item.volumeKey}"
                                    else "${formatBytes(item.size)} · ${item.volumeKey} · ${item.mimeCategory}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.muted,
                                )
                            }
                        }
                        if (item.isDir) {
                            Icon(Icons.Rounded.ChevronRight, contentDescription = "Open folder", tint = palette.muted)
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                CloudoraButton(
                                    text = "Save",
                                    variant = ButtonVariant.Secondary,
                                    onClick = {
                                        pendingSaveItem = item
                                        saveFileLauncher.launch(item.name)
                                    },
                                )
                                CloudoraButton(
                                    text = "Open",
                                    onClick = { openDecryptedFile(item, filteredItems) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Full-screen in-app swipe media viewer for Images & Videos only
    val activeVrk = vrk
    if (mediaViewerOpen && activeVrk != null && mediaViewerItems.isNotEmpty()) {
        val pagerState = rememberPagerState(
            initialPage = mediaViewerStartIdx.coerceIn(0, mediaViewerItems.lastIndex),
            pageCount = { mediaViewerItems.size },
        )
        Dialog(
            onDismissRequest = { mediaViewerOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier.fillMaxSize(),
                ) { page ->
                    val currentItem = mediaViewerItems[page]
                    var decryptedFile by remember(currentItem.entryId) { mutableStateOf<File?>(null) }
                    var pageErr by remember(currentItem.entryId) { mutableStateOf<String?>(null) }

                    LaunchedEffect(currentItem.entryId) {
                        pageErr = null
                        runCatching { decryptItemToCacheFile(currentItem, activeVrk) }
                            .onSuccess { decryptedFile = it }
                            .onFailure { pageErr = it.message ?: "Decryption failed" }
                    }

                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        when {
                            pageErr != null -> Text(
                                pageErr ?: "Error",
                                color = Color.Red,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(16.dp),
                            )
                            decryptedFile == null -> CircularProgressIndicator(color = Color.White)
                            currentItem.mimeCategory == "image" -> {
                                val bmp = remember(decryptedFile!!.absolutePath) {
                                    BitmapFactory.decodeFile(decryptedFile!!.absolutePath)?.asImageBitmap()
                                }
                                if (bmp != null) {
                                    Image(
                                        bitmap = bmp,
                                        contentDescription = currentItem.name,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                } else {
                                    Text("Unable to decode image", color = Color.White)
                                }
                            }
                            currentItem.mimeCategory == "video" -> {
                                VaultVideoPlayer(
                                    filePath = decryptedFile!!.absolutePath,
                                    isActivePage = pagerState.currentPage == page,
                                )
                            }
                        }
                    }
                }

                // Top overlay bar
                val shownItem = mediaViewerItems.getOrNull(pagerState.currentPage)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            shownItem?.name.orEmpty(),
                            color = Color.White,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${pagerState.currentPage + 1} / ${mediaViewerItems.size}",
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (shownItem != null) {
                            IconButton(onClick = {
                                pendingSaveItem = shownItem
                                saveFileLauncher.launch(shownItem.name)
                            }) {
                                Icon(Icons.Rounded.Download, contentDescription = "Save", tint = Color.White)
                            }
                        }
                        IconButton(onClick = { mediaViewerOpen = false }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close", tint = Color.White)
                        }
                    }
                }
            }
        }
    }
}

private fun formatMediaMs(ms: Int): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val mins = totalSec / 60
    val secs = totalSec % 60
    return String.format("%d:%02d", mins, secs)
}

@Composable
private fun VaultVideoPlayer(
    filePath: String,
    isActivePage: Boolean,
) {
    val ctx = LocalContext.current
    var videoViewRef by remember { mutableStateOf<VideoView?>(null) }
    var mediaPlayerRef by remember { mutableStateOf<MediaPlayer?>(null) }
    var isPlaying by remember { mutableStateOf(false) }
    var isMuted by remember { mutableStateOf(false) }
    var durationMs by remember { mutableIntStateOf(0) }
    var currentMs by remember { mutableIntStateOf(0) }
    var isSeeking by remember { mutableStateOf(false) }
    var showControls by remember { mutableStateOf(true) }
    var playbackError by remember(filePath) { mutableStateOf<String?>(null) }

    LaunchedEffect(isActivePage, videoViewRef) {
        val vv = videoViewRef ?: return@LaunchedEffect
        if (!isActivePage && vv.isPlaying) {
            vv.pause()
            isPlaying = false
        }
    }

    LaunchedEffect(isPlaying, isSeeking, videoViewRef) {
        while (isPlaying && !isSeeking) {
            val vv = videoViewRef
            if (vv != null) {
                currentMs = vv.currentPosition.coerceAtLeast(0)
            }
            kotlinx.coroutines.delay(300L)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { showControls = !showControls },
        contentAlignment = Alignment.Center,
    ) {
        if (playbackError != null) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    playbackError ?: "Unable to play video in built-in player",
                    color = Color.White,
                    style = MaterialTheme.typography.bodyMedium,
                )
                CloudoraButton(
                    text = "Open in External Player",
                    onClick = {
                        runCatching {
                            val file = File(filePath)
                            val uri = FileProvider.getUriForFile(ctx, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
                            val ext = file.name.substringAfterLast('.', "").lowercase()
                            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "video/*"
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(uri, mime)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            ctx.startActivity(Intent.createChooser(intent, "Play video"))
                        }
                    },
                )
            }
        } else {
            AndroidView(
                factory = { viewCtx ->
                    FrameLayout(viewCtx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        val vv = VideoView(viewCtx).apply {
                            layoutParams = FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                android.view.Gravity.CENTER,
                            )
                            setOnErrorListener { _, what, extra ->
                                playbackError = "Codec/player error ($what/$extra)"
                                isPlaying = false
                                true
                            }
                            setOnPreparedListener { mp ->
                                mediaPlayerRef = mp
                                mp.isLooping = false
                                durationMs = mp.duration.coerceAtLeast(0)
                                if (isActivePage) {
                                    start()
                                    isPlaying = true
                                }
                            }
                            setOnCompletionListener {
                                isPlaying = false
                                currentMs = durationMs
                                showControls = true
                            }
                            val file = File(filePath)
                            val contentUri = runCatching {
                                FileProvider.getUriForFile(viewCtx, "${BuildConfig.APPLICATION_ID}.fileprovider", file)
                            }.getOrNull()
                            if (contentUri != null) {
                                setVideoURI(contentUri)
                            } else {
                                setVideoPath(filePath)
                            }
                        }
                        videoViewRef = vv
                        addView(vv)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (playbackError == null && showControls) {
            Column(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.65f))
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        formatMediaMs(currentMs),
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                    )
                    Slider(
                        value = currentMs.toFloat().coerceIn(0f, durationMs.coerceAtLeast(1).toFloat()),
                        onValueChange = {
                            isSeeking = true
                            currentMs = it.toInt()
                        },
                        onValueChangeFinished = {
                            videoViewRef?.seekTo(currentMs)
                            isSeeking = false
                        },
                        valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        formatMediaMs(durationMs),
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = {
                        val vv = videoViewRef ?: return@IconButton
                        val target = (vv.currentPosition - 10_000).coerceAtLeast(0)
                        vv.seekTo(target)
                        currentMs = target
                    }) {
                        Icon(Icons.Rounded.Replay10, contentDescription = "Rewind 10s", tint = Color.White)
                    }

                    IconButton(onClick = {
                        val vv = videoViewRef ?: return@IconButton
                        if (vv.isPlaying) {
                            vv.pause()
                            isPlaying = false
                        } else {
                            vv.start()
                            isPlaying = true
                        }
                    }) {
                        Icon(
                            imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                            contentDescription = if (isPlaying) "Pause" else "Play",
                            tint = Color.White,
                            modifier = Modifier.size(34.dp),
                        )
                    }

                    IconButton(onClick = {
                        val vv = videoViewRef ?: return@IconButton
                        val target = (vv.currentPosition + 10_000).coerceAtMost(durationMs.coerceAtLeast(0))
                        vv.seekTo(target)
                        currentMs = target
                    }) {
                        Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s", tint = Color.White)
                    }

                    IconButton(onClick = {
                        val mp = mediaPlayerRef ?: return@IconButton
                        isMuted = !isMuted
                        val vol = if (isMuted) 0f else 1f
                        mp.setVolume(vol, vol)
                    }) {
                        Icon(
                            imageVector = if (isMuted) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp,
                            contentDescription = if (isMuted) "Unmute" else "Mute",
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }
}
