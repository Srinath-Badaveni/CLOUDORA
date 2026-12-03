package com.pocketcloud.agent.ui

import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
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
import java.util.concurrent.TimeUnit

data class VaultFileEntry(
    val entryId: String,
    val volumeKey: String,
    val name: String,
    val relativePath: String,
    val size: Long,
    val mimeCategory: String,
    val wrappedFek: String,
    val streamHeader: String,
    val keyVersion: Int,
)

private fun normalizeServerOrigin(raw: String): String {
    val trimmed = raw.trim().trimEnd('/')
    val uri = Uri.parse(trimmed)
    val host = uri.host ?: throw IllegalStateException("Device not paired with a valid Server URL")
    val isLocal = host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") || host.startsWith("10.")
    val scheme = if (!isLocal && uri.scheme.equals("http", ignoreCase = true)) "https" else (uri.scheme ?: "https")
    val portPart = if (uri.port > 0) ":${uri.port}" else ""
    return "$scheme://$host$portPart"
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
    val lifecycleOwner = LocalLifecycleOwner.current
    val palette = CloudoraTheme.palette
    val scope = rememberCoroutineScope()

    var vrk by remember { mutableStateOf<ByteArray?>(null) }
    var hasOfflineVault by remember { mutableStateOf(credentialStore.getOfflineWrappedVrk() != null) }

    // 3-step first-time setup wizard:
    // Step 1 = Email & Password
    // Step 2 = 2FA Authenticator Code (only if required by server)
    // Step 3 = Recovery Key & Create Offline Passphrase
    var setupStep by remember {
        mutableIntStateOf(if (credentialStore.getClientCookie().isNullOrBlank()) 1 else 3)
    }

    var email by remember { mutableStateOf(credentialStore.getClientEmail()) }
    var password by remember { mutableStateOf("") }
    var totpCode by remember { mutableStateOf("") }
    var recoveryKey by remember { mutableStateOf("") }
    var localPassphrase by remember { mutableStateOf("") }

    var busy by remember { mutableStateOf(false) }
    var statusMsg by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf("") }
    var vaultFiles by remember { mutableStateOf<List<VaultFileEntry>>(emptyList()) }
    var search by remember { mutableStateOf("") }

    val resolvedServerUrl = remember(serverUrl) {
        serverUrl.ifBlank { credentialStore.getServerUrl() }
    }

    fun wipeSensitiveMemory() {
        vrk?.fill(0)
        vrk = null
        vaultFiles = emptyList()
        File(context.cacheDir, "vault_previews").deleteRecursively()
    }

    // Auto-lock & wipe RAM/temp previews when leaving screen or backgrounding app
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                wipeSensitiveMemory()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(obs)
            wipeSensitiveMemory()
        }
    }

    val http = remember {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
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
                    if (e.optBoolean("isDir", false)) continue
                    if (e.optString("encryptionVersion") != "e2ee-v1") continue
                    val entryId = e.optString("entryId", "")
                    val encMeta = e.optString("encryptedMeta", "")
                    val wFek = e.optString("wrappedFek", "")
                    val sHdr = e.optString("streamHeader", "")
                    if (entryId.isBlank() || encMeta.isBlank() || wFek.isBlank() || sHdr.isBlank()) continue
                    val meta = runCatching { LocalVaultCrypto.decryptMetadata(activeVrk, encMeta, entryId) }.getOrNull() ?: continue
                    parsed.add(
                        VaultFileEntry(
                            entryId = entryId,
                            volumeKey = e.optString("volumeKey", "internal"),
                            name = meta.optString("name", entryId),
                            relativePath = meta.optString("relativePath", entryId),
                            size = meta.optLong("size", e.optLong("size", 0L)),
                            mimeCategory = meta.optString("mimeCategory", "file"),
                            wrappedFek = wFek,
                            streamHeader = sHdr,
                            keyVersion = e.optInt("keyVersion", 1),
                        )
                    )
                }
                parsed
            }.onSuccess { list ->
                withContext(Dispatchers.Main) {
                    vaultFiles = list
                    statusMsg = if (list.isEmpty()) "No encrypted E2EE files found in catalog." else "${list.size} encrypted file(s) ready"
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    errorMsg = err.message ?: "Failed to load vault catalog"
                }
            }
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

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(CloudoraSpacing.md),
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
                        "Decrypt .clde files locally on Redmi. Keys stay in RAM & wipe on lock.",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.muted,
                    )
                }
                StatusPill(
                    text = if (vrk != null) "Unlocked" else "Locked",
                    tone = if (vrk != null) StatusTone.Ok else StatusTone.Warn,
                    showDot = true,
                )
            }
        }

        if (vrk == null) {
            item {
                CloudoraCard {
                    if (hasOfflineVault) {
                        // Offline Passphrase Unlock Screen
                        Text(
                            "Enter your Offline Passphrase to unlock:",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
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
                                            LocalVaultCrypto.unwrapVrkWithLocalPassphrase(localPassphrase, saved.first, saved.second)
                                        }.onSuccess { unlocked ->
                                            withContext(Dispatchers.Main) {
                                                busy = false
                                                vrk = unlocked
                                                localPassphrase = ""
                                                loadCatalog(unlocked)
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
                                text = "Reset Setup",
                                variant = ButtonVariant.Ghost,
                                onClick = {
                                    credentialStore.clearOfflineWrappedVrk()
                                    hasOfflineVault = false
                                    setupStep = if (credentialStore.getClientCookie().isNullOrBlank()) 1 else 3
                                    errorMsg = ""
                                },
                            )
                        }
                    } else if (setupStep == 1) {
                        // Page 1: Email & Password (uses already-paired serverUrl)
                        VaultStepHeader(step = "1 / 3", title = "Sign In to Cloudora")
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Server: ${resolvedServerUrl.ifBlank { "Not paired yet" }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = palette.muted,
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = email,
                            onValueChange = { email = it },
                            label = { Text("Account Email") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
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
                        // Page 2: 2FA Verification
                        VaultStepHeader(step = "2 / 3", title = "Two-Factor Authentication")
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Enter the 6-digit code from your Authenticator app.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = totpCode,
                            onValueChange = { totpCode = it },
                            label = { Text("6-Digit 2FA Code") },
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
                                text = "Back",
                                variant = ButtonVariant.Ghost,
                                onClick = { setupStep = 1; errorMsg = "" },
                            )
                            CloudoraButton(
                                text = if (busy) "Verifying..." else "Verify 2FA",
                                enabled = !busy && totpCode.trim().length >= 6,
                                onClick = { performLogin(withTotp = true) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        // Page 3: Recovery Key & Offline Passphrase
                        VaultStepHeader(step = "3 / 3", title = "Offline Vault Passphrase")
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Enter your E2EE Recovery Key once, then choose an Offline Passphrase for future unlocks.",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.muted,
                        )
                        Spacer(Modifier.height(10.dp))
                        OutlinedTextField(
                            value = recoveryKey,
                            onValueChange = { recoveryKey = it },
                            label = { Text("E2EE Recovery Key") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(8.dp))
                        OutlinedTextField(
                            value = localPassphrase,
                            onValueChange = { localPassphrase = it },
                            label = { Text("Create Offline Passphrase (min 6 chars)") },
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
                                text = if (busy) "Setting up..." else "Save & Unlock",
                                enabled = !busy && recoveryKey.isNotBlank() && localPassphrase.length >= 6,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    busy = true
                                    errorMsg = ""
                                    scope.launch(Dispatchers.IO) {
                                        runCatching {
                                            val base = normalizeServerOrigin(resolvedServerUrl)
                                            val cookie = credentialStore.getClientCookie().orEmpty()
                                            if (cookie.isBlank()) throw IllegalStateException("Session expired. Please sign in again.")
                                            val recReq = Request.Builder()
                                                .url("$base/api/keys/recovery")
                                                .header("Cookie", cookie)
                                                .get()
                                                .build()
                                            val (saltB64, wrappedVrk, ver) = http.newCall(recReq).execute().use { resp ->
                                                val j = JSONObject(resp.body?.string() ?: "{}")
                                                if (resp.code == 401) {
                                                    throw IllegalStateException("SESSION_EXPIRED")
                                                }
                                                if (!resp.isSuccessful) {
                                                    throw IllegalStateException(j.optString("error", "Recovery fetch failed"))
                                                }
                                                Triple(j.getString("saltB64"), j.getString("wrappedVrk"), j.optInt("keyVersion", 1))
                                            }
                                            val unlockedVrk = LocalVaultCrypto.unlockWithRecovery(recoveryKey, saltB64, wrappedVrk)
                                            val (localSalt, localWrapped) = LocalVaultCrypto.wrapVrkWithLocalPassphrase(unlockedVrk, localPassphrase)
                                            credentialStore.saveOfflineWrappedVrk(localSalt, localWrapped, ver)
                                            unlockedVrk
                                        }.onSuccess { unlocked ->
                                            withContext(Dispatchers.Main) {
                                                busy = false
                                                hasOfflineVault = true
                                                vrk = unlocked
                                                recoveryKey = ""
                                                localPassphrase = ""
                                                loadCatalog(unlocked)
                                            }
                                        }.onFailure { err ->
                                            withContext(Dispatchers.Main) {
                                                busy = false
                                                if (err.message == "SESSION_EXPIRED") {
                                                    credentialStore.saveClientSession(resolvedServerUrl, email, "")
                                                    setupStep = 1
                                                    errorMsg = "Session expired, please sign in again."
                                                } else {
                                                    errorMsg = err.message ?: "Setup failed"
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
        } else {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = search,
                        onValueChange = { search = it },
                        placeholder = { Text("Search encrypted files...") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    CloudoraButton(
                        text = "Lock",
                        variant = ButtonVariant.Secondary,
                        onClick = { wipeSensitiveMemory() },
                    )
                }
                if (statusMsg.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(statusMsg, style = MaterialTheme.typography.bodySmall, color = palette.muted)
                }
                if (errorMsg.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(errorMsg, style = MaterialTheme.typography.bodySmall, color = palette.danger)
                }
            }

            val filtered = vaultFiles.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
            items(filtered, key = { "${it.volumeKey}:${it.entryId}" }) { item ->
                CloudoraCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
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
                                "${formatBytes(item.size)} · ${item.volumeKey} · ${item.mimeCategory}",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.muted,
                            )
                        }
                        CloudoraButton(
                            text = "Open",
                            onClick = {
                                val activeVrk = vrk ?: return@CloudoraButton
                                errorMsg = ""
                                statusMsg = "Decrypting ${item.name}..."
                                scope.launch(Dispatchers.IO) {
                                    runCatching {
                                        val adapter = adapters[item.volumeKey]
                                            ?: throw IllegalStateException("Volume ${item.volumeKey} not mounted")
                                        val (_, cipherIn) = adapter.openFileInputStream(".cloudora-vault/${item.entryId}.clde")
                                        val previewDir = File(context.cacheDir, "vault_previews").apply { if (!exists()) mkdirs() }
                                        val safeName = item.name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                                        val outFile = File(previewDir, safeName)
                                        cipherIn.use { input ->
                                            outFile.outputStream().use { output ->
                                                LocalVaultCrypto.decryptFileStream(
                                                    vrk = activeVrk,
                                                    wrappedFekB64 = item.wrappedFek,
                                                    streamHeaderB64 = item.streamHeader,
                                                    fileId = item.entryId,
                                                    keyVersion = item.keyVersion,
                                                    cipherIn = input,
                                                    plainOut = output,
                                                )
                                            }
                                        }
                                        val uri = FileProvider.getUriForFile(context, "${BuildConfig.APPLICATION_ID}.fileprovider", outFile)
                                        val ext = item.name.substringAfterLast('.', "").lowercase()
                                        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
                                        val intent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(uri, mime)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        context.startActivity(Intent.createChooser(intent, "Open ${item.name}"))
                                    }.onSuccess {
                                        withContext(Dispatchers.Main) { statusMsg = "Decrypted ${item.name}" }
                                    }.onFailure { err ->
                                        withContext(Dispatchers.Main) { errorMsg = err.message ?: "Failed to decrypt ${item.name}" }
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
