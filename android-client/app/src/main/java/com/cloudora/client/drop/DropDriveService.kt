package com.cloudora.client.drop

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.cloudora.client.CloudApiClient
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Independent Google Drive API v3 + OAuth2 PKCE service for Cloudora Drop.
 * - Stores OAuth refresh/access tokens in Android Keystore-backed EncryptedSharedPreferences.
 * - Manages the dedicated Cloudora-Drop/ directory tree.
 * - Performs resumable chunked uploads/downloads with exponential backoff.
 * - Enforces the 10 GB/day application quota across devices via Drive quota reservation files.
 */
class DropDriveService(private val context: Context) {
    private val dohHttp = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val fallbackDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            try {
                val sys = Dns.SYSTEM.lookup(hostname)
                if (sys.isNotEmpty()) return sys
            } catch (_: UnknownHostException) {
            }
            val endpoints = listOf(
                "https://1.1.1.1/dns-query?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A",
                "https://8.8.8.8/resolve?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A",
            )
            for (ep in endpoints) {
                runCatching {
                    val req = Request.Builder().url(ep).header("Accept", "application/dns-json").get().build()
                    dohHttp.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val answers = JSONObject(resp.body?.string() ?: "{}").optJSONArray("Answer") ?: return@use
                        val ips = mutableListOf<InetAddress>()
                        for (i in 0 until answers.length()) {
                            val item = answers.optJSONObject(i) ?: continue
                            if (item.optInt("type") == 1) {
                                val data = item.optString("data", "")
                                if (data.isNotBlank()) ips.add(InetAddress.getByName(data))
                            }
                        }
                        if (ips.isNotEmpty()) return ips
                    }
                }
            }
            throw UnknownHostException("Unable to resolve host \"$hostname\"")
        }
    }

    private val http = OkHttpClient.Builder()
        .dns(fallbackDns)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val securePrefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "cloudora_drop_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    data class DropFolderIds(
        val rootId: String,
        val deviceRegistryId: String,
        val devicePublicKeysId: String,
        val transfersIncomingId: String,
        val transfersOutgoingId: String,
        val transfersActiveId: String,
        val transfersCompletedId: String,
        val transfersFailedId: String,
        val mediaImagesId: String,
        val mediaVideosId: String,
        val mediaDocumentsId: String,
        val mediaAudioId: String,
        val mediaArchivesId: String,
        val mediaApksId: String,
        val mediaOthersId: String,
        val manifestsId: String,
        val tombstonesId: String,
    )

    @Volatile
    private var cachedFolders: DropFolderIds? = null

    private fun sanitizeClientId(raw: String): String =
        raw.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .trimEnd('/')
            .trim()

    fun saveOAuthConfig(clientId: String, clientSecret: String = getOAuthClientSecret()) {
        securePrefs.edit()
            .putString("oauth_client_id", sanitizeClientId(clientId))
            .putString("oauth_client_secret", clientSecret.trim())
            .apply()
    }

    fun getOAuthClientId(): String = sanitizeClientId(securePrefs.getString("oauth_client_id", "") ?: "")

    fun getOAuthClientSecret(): String = securePrefs.getString("oauth_client_secret", "") ?: ""

    fun getConnectedEmail(): String = securePrefs.getString("connected_email", "") ?: ""

    fun hasOfflinePkce(): Boolean =
        !securePrefs.getString("refresh_token", "").isNullOrBlank() && getOAuthClientId().isNotBlank()

    fun isAuthenticated(): Boolean {
        if (!securePrefs.getString("refresh_token", "").isNullOrBlank()) return true
        if (!securePrefs.getString("backend_account_id", "").isNullOrBlank() &&
            !securePrefs.getString("backend_server_url", "").isNullOrBlank() &&
            !securePrefs.getString("backend_cookie", "").isNullOrBlank()
        ) return true
        val cached = securePrefs.getString("access_token", "") ?: ""
        val exp = securePrefs.getLong("access_token_exp", 0L)
        return cached.isNotBlank() && System.currentTimeMillis() < exp
    }

    fun ensureBackendCredentials(serverUrl: String, cookie: String, accountId: String) {
        if (!serverUrl.startsWith("http") || cookie.isBlank() || accountId.isBlank()) return
        securePrefs.edit()
            .putString("backend_server_url", serverUrl.trim().trimEnd('/'))
            .putString("backend_cookie", cookie)
            .putString("backend_account_id", accountId)
            .apply()
    }

    fun switchToBackendAccount(serverUrl: String, cookie: String, accountId: String): Result<String> {
        if (!serverUrl.startsWith("http") || cookie.isBlank() || accountId.isBlank()) {
            return Result.failure(IllegalStateException("Missing backend credentials for account switch"))
        }
        val res = CloudApiClient.mintGoogleDriveAccountToken(serverUrl, cookie, accountId)
        return res.map { minted ->
            setBackendAccountSession(
                serverUrl = serverUrl,
                cookie = cookie,
                accountId = minted.accountId.ifBlank { accountId },
                email = minted.email,
                accessToken = minted.accessToken,
                expiresInSec = minted.expiresInSec,
            )
            minted.accountId.ifBlank { accountId }
        }
    }

    fun forceRefreshAccessToken(): String {
        securePrefs.edit()
            .remove("access_token")
            .remove("access_token_exp")
            .apply()
        return getValidAccessToken()
    }

    fun setBackendAccountSession(
        serverUrl: String,
        cookie: String,
        accountId: String,
        email: String,
        accessToken: String,
        expiresInSec: Long,
    ) {
        securePrefs.edit()
            .putString("backend_server_url", serverUrl.trim().trimEnd('/'))
            .putString("backend_cookie", cookie)
            .putString("backend_account_id", accountId)
            .putString("connected_email", email)
            .putString("access_token", accessToken)
            .putLong("access_token_exp", System.currentTimeMillis() + (expiresInSec - 60L).coerceAtLeast(60L) * 1000L)
            .apply()
        cachedFolders = null
    }

    fun disconnect() {
        securePrefs.edit()
            .remove("refresh_token")
            .remove("access_token")
            .remove("access_token_exp")
            .remove("connected_email")
            .remove("backend_account_id")
            .remove("backend_server_url")
            .remove("backend_cookie")
            .apply()
        cachedFolders = null
    }

    fun buildPkceAuthUrl(redirectUri: String, loginHintEmail: String = ""): String {
        val clientId = getOAuthClientId()
        require(clientId.isNotBlank()) { "Google OAuth Client ID is not configured in Cloudora or Drop Settings" }
        val verifierBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val verifier = Base64.encodeToString(verifierBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val challengeBytes = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.encodeToString(challengeBytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        securePrefs.edit().putString("pkce_verifier", verifier).putString("pkce_redirect", redirectUri).apply()
        val scope = URLEncoder.encode("https://www.googleapis.com/auth/drive.file openid email profile", "UTF-8")
        val hint = loginHintEmail.trim()
        val promptParam = "select_account%20consent"
        val hintParam = if (hint.isNotBlank()) "&login_hint=${URLEncoder.encode(hint, "UTF-8")}" else ""
        return "https://accounts.google.com/o/oauth2/v2/auth" +
            "?client_id=${URLEncoder.encode(clientId, "UTF-8")}" +
            "&redirect_uri=${URLEncoder.encode(redirectUri, "UTF-8")}" +
            "&response_type=code" +
            "&scope=$scope" +
            "&access_type=offline" +
            "&prompt=$promptParam" +
            hintParam +
            "&code_challenge=$challenge" +
            "&code_challenge_method=S256"
    }

    /**
     * RFC 8252 loopback OAuth2 PKCE flow (http://127.0.0.1:<port>/callback).
     * Complies with Google's OAuth 2.0 policy for Desktop / Installed App OAuth Client IDs
     * without custom URI scheme rejections.
     */
    fun runLoopbackPkceAuth(
        loginHintEmail: String = "",
        onOpenUrl: (String) -> Unit,
    ): Result<String> = runCatching {
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 180_000
        try {
            val redirectUri = "http://127.0.0.1:${server.localPort}/callback"
            val authUrl = buildPkceAuthUrl(redirectUri, loginHintEmail)
            onOpenUrl(authUrl)

            var authCode: String? = null
            var authError: String? = null
            val deadline = System.currentTimeMillis() + 180_000L
            while (authCode == null && authError == null && System.currentTimeMillis() < deadline) {
                val sock = server.accept()
                sock.use { client ->
                    val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                    val reqLine = reader.readLine() ?: ""
                    while (true) {
                        val hdr = reader.readLine() ?: break
                        if (hdr.isEmpty()) break
                    }
                    val path = reqLine.split(" ").getOrNull(1) ?: "/"
                    if (path.startsWith("/favicon")) {
                        val out = client.getOutputStream()
                        out.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return@use
                    }
                    val query = path.substringAfter("?", "")
                    val params = query.split("&").mapNotNull { part ->
                        val eq = part.indexOf('=')
                        if (eq <= 0) null
                        else URLDecoder.decode(part.substring(0, eq), "UTF-8") to
                            URLDecoder.decode(part.substring(eq + 1), "UTF-8")
                    }.toMap()
                    authCode = params["code"]
                    authError = params["error"]

                    val appDeepLink = if (!authCode.isNullOrBlank()) {
                        "cloudora://drop/oauth?pkce_done=1"
                    } else {
                        "cloudora://drop/oauth?pkce_error=${URLEncoder.encode(authError ?: "cancelled", "UTF-8")}"
                    }
                    val html = if (!authCode.isNullOrBlank()) {
                        "<html><head><meta http-equiv='refresh' content='0;url=$appDeepLink'></head><body style='background:#09090b;color:#fafafa;font-family:sans-serif;text-align:center;padding:48px'><h2>Cloudora Drop Authorized</h2><p>Returning to Cloudora...</p><p><a href='$appDeepLink' style='color:#60a5fa'>Tap here to return to Cloudora</a></p><script>window.location.href='$appDeepLink';</script></body></html>"
                    } else {
                        "<html><head><meta http-equiv='refresh' content='0;url=$appDeepLink'></head><body style='background:#09090b;color:#f87171;font-family:sans-serif;text-align:center;padding:48px'><h2>Authorization Failed</h2><p>${authError ?: "Cancelled"}</p><p><a href='$appDeepLink' style='color:#60a5fa'>Return to Cloudora</a></p></body></html>"
                    }
                    val htmlBytes = html.toByteArray(Charsets.UTF_8)
                    val resp = "HTTP/1.1 302 Found\r\nLocation: $appDeepLink\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${htmlBytes.size}\r\nConnection: close\r\n\r\n"
                    client.getOutputStream().apply {
                        write(resp.toByteArray(Charsets.UTF_8))
                        write(htmlBytes)
                        flush()
                    }
                }
            }
            if (!authError.isNullOrBlank()) throw IllegalStateException("Google OAuth error: $authError")
            val code = authCode ?: throw IllegalStateException("Timed out waiting for Google OAuth callback")
            exchangeAuthCode(code).getOrThrow()
        } finally {
            runCatching { server.close() }
        }
    }

    fun exchangeAuthCode(code: String): Result<String> = runCatching {
        val clientId = getOAuthClientId()
        val clientSecret = getOAuthClientSecret()
        val verifier = securePrefs.getString("pkce_verifier", "") ?: ""
        val redirectUri = securePrefs.getString("pkce_redirect", "") ?: ""
        require(clientId.isNotBlank() && verifier.isNotBlank() && redirectUri.isNotBlank()) {
            "Missing PKCE OAuth state"
        }
        val bodyStr = buildString {
            append("code=").append(URLEncoder.encode(code, "UTF-8"))
            append("&client_id=").append(URLEncoder.encode(clientId, "UTF-8"))
            if (clientSecret.isNotBlank()) {
                append("&client_secret=").append(URLEncoder.encode(clientSecret, "UTF-8"))
            }
            append("&code_verifier=").append(URLEncoder.encode(verifier, "UTF-8"))
            append("&redirect_uri=").append(URLEncoder.encode(redirectUri, "UTF-8"))
            append("&grant_type=authorization_code")
        }
        val req = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(bodyStr.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        val tokJson = http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val j = JSONObject(raw)
            if (!resp.isSuccessful) {
                throw IllegalStateException(j.optString("error_description", j.optString("error", "OAuth exchange failed")))
            }
            j
        }
        val accessToken = tokJson.getString("access_token")
        val refreshToken = tokJson.optString("refresh_token", "")
        val expiresIn = tokJson.optLong("expires_in", 3600L)
        val email = fetchUserEmail(accessToken)
        securePrefs.edit()
            .putString("access_token", accessToken)
            .putLong("access_token_exp", System.currentTimeMillis() + (expiresIn - 60L) * 1000L)
            .apply { if (refreshToken.isNotBlank()) putString("refresh_token", refreshToken) }
            .putString("connected_email", email)
            .remove("pkce_verifier")
            .apply()
        email
    }

    private fun fetchUserEmail(accessToken: String): String {
        val req = Request.Builder()
            .url("https://openidconnect.googleapis.com/v1/userinfo")
            .header("Authorization", "Bearer $accessToken")
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) "" else JSONObject(resp.body?.string() ?: "{}").optString("email", "")
            }
        }.getOrDefault("")
    }

    fun getValidAccessToken(): String {
        val cached = securePrefs.getString("access_token", "") ?: ""
        val exp = securePrefs.getLong("access_token_exp", 0L)
        if (cached.isNotBlank() && System.currentTimeMillis() < exp) return cached

        val backendAccountId = securePrefs.getString("backend_account_id", "") ?: ""
        val backendServerUrl = securePrefs.getString("backend_server_url", "") ?: ""
        val backendCookie = securePrefs.getString("backend_cookie", "") ?: ""
        if (backendAccountId.isNotBlank() && backendServerUrl.startsWith("http") && backendCookie.isNotBlank()) {
            val backendTok = runCatching {
                val req = Request.Builder()
                    .url("$backendServerUrl/api/cloud/google-drive/accounts/${URLEncoder.encode(backendAccountId, "UTF-8")}/token")
                    .header("Cookie", backendCookie)
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                val j = http.newCall(req).execute().use { resp ->
                    val parsed = JSONObject(resp.body?.string() ?: "{}")
                    if (!resp.isSuccessful) throw IllegalStateException(parsed.optString("error", "Drive token refresh failed (${resp.code})"))
                    parsed
                }
                val tok = j.getString("accessToken")
                val expiresIn = j.optLong("expiresInSec", 3000L)
                securePrefs.edit()
                    .putString("access_token", tok)
                    .putLong("access_token_exp", System.currentTimeMillis() + (expiresIn - 60L).coerceAtLeast(60L) * 1000L)
                    .apply()
                tok
            }.getOrNull()
            if (!backendTok.isNullOrBlank()) return backendTok
        }

        val refresh = securePrefs.getString("refresh_token", "") ?: ""
        val clientId = getOAuthClientId()
        if (refresh.isBlank() || clientId.isBlank()) {
            throw IllegalStateException("Render unreachable and Offline PKCE not configured in Drop Settings")
        }
        val bodyStr = buildString {
            append("client_id=").append(URLEncoder.encode(clientId, "UTF-8"))
            val cs = getOAuthClientSecret()
            if (cs.isNotBlank()) {
                append("&client_secret=").append(URLEncoder.encode(cs, "UTF-8"))
            }
            append("&refresh_token=").append(URLEncoder.encode(refresh, "UTF-8"))
            append("&grant_type=refresh_token")
        }
        val req = Request.Builder()
            .url("https://oauth2.googleapis.com/token")
            .post(bodyStr.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        val j = http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            val parsed = JSONObject(raw)
            if (!resp.isSuccessful) throw IllegalStateException("OAuth refresh failed (${resp.code})")
            parsed
        }
        val tok = j.getString("access_token")
        val expiresIn = j.optLong("expires_in", 3600L)
        securePrefs.edit()
            .putString("access_token", tok)
            .putLong("access_token_exp", System.currentTimeMillis() + (expiresIn - 60L) * 1000L)
            .apply()
        return tok
    }

    fun ensureFolderStructure(): DropFolderIds {
        cachedFolders?.let { return it }
        val acctKey = (securePrefs.getString("backend_account_id", "")?.ifBlank { getConnectedEmail() } ?: "default").ifBlank { "default" }
        val cachedJson = securePrefs.getString("cached_folders_$acctKey", null)
        if (!cachedJson.isNullOrBlank()) {
            val loaded = runCatching {
                val j = JSONObject(cachedJson)
                DropFolderIds(
                    rootId = j.getString("rootId"),
                    deviceRegistryId = j.getString("deviceRegistryId"),
                    devicePublicKeysId = j.getString("devicePublicKeysId"),
                    transfersIncomingId = j.getString("transfersIncomingId"),
                    transfersOutgoingId = j.getString("transfersOutgoingId"),
                    transfersActiveId = j.getString("transfersActiveId"),
                    transfersCompletedId = j.getString("transfersCompletedId"),
                    transfersFailedId = j.getString("transfersFailedId"),
                    mediaImagesId = j.getString("mediaImagesId"),
                    mediaVideosId = j.getString("mediaVideosId"),
                    mediaDocumentsId = j.getString("mediaDocumentsId"),
                    mediaAudioId = j.getString("mediaAudioId"),
                    mediaArchivesId = j.getString("mediaArchivesId"),
                    mediaApksId = j.getString("mediaApksId"),
                    mediaOthersId = j.getString("mediaOthersId"),
                    manifestsId = j.getString("manifestsId"),
                    tombstonesId = j.getString("tombstonesId"),
                )
            }.getOrNull()
            val verifiedAt = securePrefs.getLong("folders_verified_at_$acctKey", 0L)
            val recentlyVerified = (System.currentTimeMillis() - verifiedAt) < 10L * 60L * 1000L
            if (loaded != null && loaded.rootId.isNotBlank() &&
                (recentlyVerified || (isFolderAlive(loaded.rootId) && isFolderAlive(loaded.deviceRegistryId) && isFolderAlive(loaded.manifestsId)))
            ) {
                if (!recentlyVerified) {
                    securePrefs.edit().putLong("folders_verified_at_$acctKey", System.currentTimeMillis()).apply()
                }
                cachedFolders = loaded
                return loaded
            }
            securePrefs.edit()
                .remove("cached_folders_$acctKey")
                .remove("folders_verified_at_$acctKey")
                .apply()
        }
        val root = ensureFolder("Cloudora-Drop", null)
        val devices = ensureFolder("Devices", root)
        val transfers = ensureFolder("Transfers", root)
        val media = ensureFolder("Media", root)
        val ids = DropFolderIds(
            rootId = root,
            deviceRegistryId = ensureFolder("Device-Registry", devices),
            devicePublicKeysId = ensureFolder("Device-Public-Keys", devices),
            transfersIncomingId = ensureFolder("Incoming", transfers),
            transfersOutgoingId = ensureFolder("Outgoing", transfers),
            transfersActiveId = ensureFolder("Active", transfers),
            transfersCompletedId = ensureFolder("Completed", transfers),
            transfersFailedId = ensureFolder("Failed", transfers),
            mediaImagesId = ensureFolder("Images", media),
            mediaVideosId = ensureFolder("Videos", media),
            mediaDocumentsId = ensureFolder("Documents", media),
            mediaAudioId = ensureFolder("Audio", media),
            mediaArchivesId = ensureFolder("Archives", media),
            mediaApksId = ensureFolder("APKs", media),
            mediaOthersId = ensureFolder("Others", media),
            manifestsId = ensureFolder("Manifests", root),
            tombstonesId = ensureFolder("Tombstones", root),
        )
        runCatching {
            val j = JSONObject().apply {
                put("rootId", ids.rootId)
                put("deviceRegistryId", ids.deviceRegistryId)
                put("devicePublicKeysId", ids.devicePublicKeysId)
                put("transfersIncomingId", ids.transfersIncomingId)
                put("transfersOutgoingId", ids.transfersOutgoingId)
                put("transfersActiveId", ids.transfersActiveId)
                put("transfersCompletedId", ids.transfersCompletedId)
                put("transfersFailedId", ids.transfersFailedId)
                put("mediaImagesId", ids.mediaImagesId)
                put("mediaVideosId", ids.mediaVideosId)
                put("mediaDocumentsId", ids.mediaDocumentsId)
                put("mediaAudioId", ids.mediaAudioId)
                put("mediaArchivesId", ids.mediaArchivesId)
                put("mediaApksId", ids.mediaApksId)
                put("mediaOthersId", ids.mediaOthersId)
                put("manifestsId", ids.manifestsId)
                put("tombstonesId", ids.tombstonesId)
            }
            securePrefs.edit()
                .putString("cached_folders_$acctKey", j.toString())
                .putLong("folders_verified_at_$acctKey", System.currentTimeMillis())
                .apply()
        }
        cachedFolders = ids
        return ids
    }

    private fun ensureFolder(name: String, parentId: String?): String {
        var tok = getValidAccessToken()
        val q = buildString {
            append("name='").append(name.replace("'", "\\'")).append("'")
            append(" and mimeType='application/vnd.google-apps.folder' and trashed=false")
            if (!parentId.isNullOrBlank()) append(" and '").append(parentId).append("' in parents")
        }
        val listUrl = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(q, "UTF-8")}&orderBy=createdTime%20asc&fields=files(id,name)&pageSize=1"
        for (attempt in 0..1) {
            val listReq = Request.Builder().url(listUrl).header("Authorization", "Bearer $tok").get().build()
            var needRefresh = false
            http.newCall(listReq).execute().use { resp ->
                if (resp.code == 401 && attempt == 0) {
                    needRefresh = true
                } else if (resp.isSuccessful) {
                    val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("files")
                    if (arr != null && arr.length() > 0) return arr.getJSONObject(0).getString("id")
                }
            }
            if (needRefresh) {
                tok = forceRefreshAccessToken()
                continue
            }
            val meta = JSONObject().apply {
                put("name", name)
                put("mimeType", "application/vnd.google-apps.folder")
                if (!parentId.isNullOrBlank()) put("parents", JSONArray(listOf(parentId)))
            }
            val createReq = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files?fields=id")
                .header("Authorization", "Bearer $tok")
                .post(meta.toString().toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(createReq).execute().use { resp ->
                if (resp.code == 401 && attempt == 0) {
                    tok = forceRefreshAccessToken()
                    return@use
                }
                val raw = resp.body?.string() ?: "{}"
                if (!resp.isSuccessful) throw IllegalStateException("Create folder '$name' failed (${resp.code})")
                return JSONObject(raw).getString("id")
            }
        }
        throw IllegalStateException("Create folder '$name' failed (401)")
    }

    fun getOrCreateDropAccountPublicKeyB64(folders: DropFolderIds): String {
        val found = findFileInFolder(folders.deviceRegistryId, "drop_account_key.json")
        if (found != null) {
            val pub = runCatching {
                JSONObject(downloadSmallTextFile(found.first)).optString("publicKeyX25519B64", "")
            }.getOrDefault("")
            if (pub.isNotBlank()) return pub
        }
        val kp = DropEncryptionService.generateDeviceKeyPair()
        val privB64 = android.util.Base64.encodeToString(kp.secretKey, android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
        val obj = JSONObject().apply {
            put("publicKeyX25519B64", kp.publicKeyB64)
            put("privateKeyX25519B64", privB64)
            put("keyVersion", 1)
        }
        upsertJsonFile(folders.deviceRegistryId, "drop_account_key.json", obj)
        return kp.publicKeyB64
    }

    fun fetchDeliveredHashesFromDrive(folders: DropFolderIds, receiverDeviceId: String): Set<String> {
        if (receiverDeviceId.isBlank()) return emptySet()
        val found = findFileInFolder(folders.deviceRegistryId, "delivered_$receiverDeviceId.json") ?: return emptySet()
        return runCatching {
            val arr = JSONObject(downloadSmallTextFile(found.first)).optJSONArray("hashes") ?: return@runCatching emptySet()
            buildSet {
                for (i in 0 until arr.length()) {
                    val h = arr.optString(i, "").trim().lowercase()
                    if (h.isNotBlank()) add(h)
                }
            }
        }.getOrDefault(emptySet())
    }

    @Volatile
    private var cachedFreeBytes: Long = -1L
    @Volatile
    private var cachedFreeAtMs: Long = 0L
    @Volatile
    private var cachedFreeAcctKey: String = ""

    fun getDriveFreeBytes(): Long {
        val acctKey = (securePrefs.getString("backend_account_id", "")?.ifBlank { getConnectedEmail() } ?: "default").ifBlank { "default" }
        val now = System.currentTimeMillis()
        if (cachedFreeBytes >= 0L && cachedFreeAcctKey == acctKey && now - cachedFreeAtMs < 20_000L) {
            return cachedFreeBytes
        }
        val tok = getValidAccessToken()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/about?fields=storageQuota")
            .header("Authorization", "Bearer $tok")
            .get()
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use Long.MAX_VALUE
            val q = JSONObject(resp.body?.string() ?: "{}").optJSONObject("storageQuota") ?: return@use Long.MAX_VALUE
            val limit = q.optString("limit", "0").toLongOrNull() ?: 0L
            val usage = q.optString("usage", "0").toLongOrNull() ?: 0L
            val free = if (limit <= 0L) Long.MAX_VALUE else (limit - usage).coerceAtLeast(0L)
            cachedFreeBytes = free
            cachedFreeAtMs = System.currentTimeMillis()
            cachedFreeAcctKey = acctKey
            free
        }
    }

    fun checkDriveStorageAvailable(requiredBytes: Long): Boolean =
        getDriveFreeBytes() >= requiredBytes

    fun deleteDriveFile(driveFileId: String): Boolean {
        if (driveFileId.isBlank()) return false
        val tok = getValidAccessToken()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$driveFileId")
            .header("Authorization", "Bearer $tok")
            .delete()
            .build()
        return http.newCall(req).execute().use { resp -> resp.isSuccessful || resp.code == 404 }
    }

    fun sweepStaleDropMedia(folders: DropFolderIds, maxAgeMs: Long = 24L * 3600L * 1000L): Int {
        val tok = getValidAccessToken()
        val cutoff = System.currentTimeMillis() - maxAgeMs
        var deleted = 0
        for (folderId in listOf(
            folders.mediaImagesId,
            folders.mediaVideosId,
            folders.mediaDocumentsId,
            folders.mediaAudioId,
            folders.mediaArchivesId,
            folders.mediaApksId,
            folders.mediaOthersId,
        )) {
            val q = "'$folderId' in parents and trashed=false"
            val url = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(q, "UTF-8")}&fields=files(id,createdTime)&pageSize=100"
            val arr = http.newCall(Request.Builder().url(url).header("Authorization", "Bearer $tok").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                JSONObject(resp.body?.string() ?: "{}").optJSONArray("files")
            } ?: continue
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                val id = f.optString("id", "")
                val createdIso = f.optString("createdTime", "")
                val createdMs = runCatching { java.time.Instant.parse(createdIso).toEpochMilli() }.getOrDefault(Long.MAX_VALUE)
                if (id.isNotBlank() && createdMs < cutoff) {
                    if (runCatching { deleteDriveFile(id) }.getOrDefault(false)) deleted++
                }
            }
        }
        return deleted
    }

    /**
     * Enforces the 10 GB/day application-level transfer quota across devices by reserving
     * bytes in Cloudora-Drop/quota_YYYY-MM-DD.json before starting an upload.
     */
    @Synchronized
    fun reserveDailyQuota(bytes: Long, dailyLimitBytes: Long = 10L * 1024L * 1024L * 1024L): Result<String> = runCatching {
        val folders = ensureFolderStructure()
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val fileName = "quota_${fmt.format(Date())}.json"
        val existing = findFileInFolder(folders.rootId, fileName)
        val currentJson = if (existing != null) {
            runCatching { JSONObject(downloadSmallTextFile(existing.first)) }.getOrNull() ?: JSONObject()
        } else {
            JSONObject()
        }
        val used = currentJson.optLong("reservedBytes", 0L)
        if (used + bytes > dailyLimitBytes) {
            throw IllegalStateException("Cloudora Drop daily 10 GB application allowance exceeded ($used / $dailyLimitBytes bytes)")
        }
        currentJson.put("dateUtc", fmt.format(Date()))
        currentJson.put("reservedBytes", used + bytes)
        currentJson.put("updatedAtMs", System.currentTimeMillis())
        upsertJsonFile(folders.rootId, fileName, currentJson)
    }

    private fun isFolderAlive(folderId: String): Boolean {
        if (folderId.isBlank()) return false
        val tok = runCatching { getValidAccessToken() }.getOrNull() ?: return false
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$folderId?fields=id,trashed")
            .header("Authorization", "Bearer $tok")
            .get()
            .build()
        return runCatching {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use false
                val j = JSONObject(resp.body?.string() ?: "{}")
                !j.optBoolean("trashed", false)
            }
        }.getOrDefault(false)
    }

    fun getActiveBackendAccountId(): String =
        securePrefs.getString("backend_account_id", "") ?: ""

    fun invalidateFolderCache() {
        val acctKey = (securePrefs.getString("backend_account_id", "")?.ifBlank { getConnectedEmail() } ?: "default").ifBlank { "default" }
        cachedFolders = null
        securePrefs.edit()
            .remove("cached_folders_$acctKey")
            .remove("folders_verified_at_$acctKey")
            .apply()
    }

    fun upsertJsonFile(folderId: String, name: String, json: JSONObject): String {
        return try {
            upsertJsonFileInternal(folderId, name, json)
        } catch (err: IllegalStateException) {
            if (err.message?.contains("(404)") != true) throw err
            // Stale folder ID on Drive (404): refresh folder structure and retry once
            val prev = cachedFolders
            invalidateFolderCache()
            val refreshed = ensureFolderStructure()
            val remappedFolderId = when (folderId) {
                prev?.rootId -> refreshed.rootId
                prev?.deviceRegistryId -> refreshed.deviceRegistryId
                prev?.devicePublicKeysId -> refreshed.devicePublicKeysId
                prev?.transfersIncomingId -> refreshed.transfersIncomingId
                prev?.transfersOutgoingId -> refreshed.transfersOutgoingId
                prev?.transfersActiveId -> refreshed.transfersActiveId
                prev?.transfersCompletedId -> refreshed.transfersCompletedId
                prev?.transfersFailedId -> refreshed.transfersFailedId
                prev?.manifestsId -> refreshed.manifestsId
                prev?.tombstonesId -> refreshed.tombstonesId
                else -> folderId
            }
            upsertJsonFileInternal(remappedFolderId, name, json)
        }
    }

    private fun upsertJsonFileInternal(folderId: String, name: String, json: JSONObject): String {
        val tok = getValidAccessToken()
        val existing = findFileInFolder(folderId, name)
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val url = if (existing != null) {
            "https://www.googleapis.com/upload/drive/v3/files/${existing.first}?uploadType=media&fields=id"
        } else {
            // Create metadata then upload media
            val meta = JSONObject().apply {
                put("name", name)
                put("mimeType", "application/json")
                put("parents", JSONArray(listOf(folderId)))
            }
            val cReq = Request.Builder()
                .url("https://www.googleapis.com/drive/v3/files?fields=id")
                .header("Authorization", "Bearer $tok")
                .post(meta.toString().toRequestBody("application/json".toMediaType()))
                .build()
            val newId = http.newCall(cReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("JSON file create failed (${resp.code})")
                JSONObject(resp.body?.string() ?: "{}").getString("id")
            }
            "https://www.googleapis.com/upload/drive/v3/files/$newId?uploadType=media&fields=id"
        }
        val methodReq = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $tok")
            .patch(bytes.toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(methodReq).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("JSON file write failed (${resp.code})")
            JSONObject(resp.body?.string() ?: "{}").optString("id", existing?.first ?: "")
        }
    }

    fun findFileInFolder(folderId: String, name: String): Pair<String, Long>? {
        val tok = getValidAccessToken()
        val q = "name='${name.replace("'", "\\'")}' and '$folderId' in parents and trashed=false"
        val url = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(q, "UTF-8")}&fields=files(id,size)&pageSize=1"
        val req = Request.Builder().url(url).header("Authorization", "Bearer $tok").get().build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("files") ?: return@use null
            if (arr.length() == 0) null
            else {
                val obj = arr.getJSONObject(0)
                obj.getString("id") to (obj.optString("size", "0").toLongOrNull() ?: 0L)
            }
        }
    }

    fun listFilesInFolder(folderId: String): List<Pair<String, String>> {
        val tok = getValidAccessToken()
        val q = "'$folderId' in parents and trashed=false"
        val url = "https://www.googleapis.com/drive/v3/files?q=${URLEncoder.encode(q, "UTF-8")}&fields=files(id,name)&pageSize=100"
        val req = Request.Builder().url(url).header("Authorization", "Bearer $tok").get().build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use emptyList()
            val arr = JSONObject(resp.body?.string() ?: "{}").optJSONArray("files") ?: return@use emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(o.getString("id") to o.getString("name"))
                }
            }
        }
    }

    fun downloadSmallTextFile(fileId: String): String {
        val tok = getValidAccessToken()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
            .header("Authorization", "Bearer $tok")
            .get()
            .build()
        return http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Download failed (${resp.code})")
            resp.body?.string() ?: ""
        }
    }

    /**
     * Google Drive resumable upload with configurable chunk size (multiples of 256 KiB)
     * and exponential backoff on 5xx / 429 errors.
     */
    fun uploadUriResumable(
        context: Context,
        folderId: String,
        fileName: String,
        sourceUri: android.net.Uri,
        totalSize: Long,
        chunkSizeBytes: Int = 4 * 1024 * 1024,
        existingSessionUri: String = "",
        onSessionCreated: (String) -> Unit = {},
        shouldCancel: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Pair<String, String> {
        val tok = getValidAccessToken()
        val total = if (totalSize > 0L) totalSize else {
            context.contentResolver.openAssetFileDescriptor(sourceUri, "r")?.use { it.length }?.takeIf { it > 0L }
                ?: throw IllegalStateException("Cannot determine size for $fileName")
        }
        var sessionUri = existingSessionUri
        var offset = 0L
        if (sessionUri.isNotBlank()) {
            val probeReq = Request.Builder()
                .url(sessionUri)
                .header("Content-Range", "bytes */$total")
                .header("Content-Length", "0")
                .put(ByteArray(0).toRequestBody(null))
                .build()
            val probeResult = runCatching {
                http.newCall(probeReq).execute().use { resp ->
                    when {
                        resp.code == 308 -> {
                            val rangeHdr = resp.header("Range").orEmpty()
                            val m = Regex("bytes=0-(\\d+)").find(rangeHdr)
                            val nextOff = if (m != null) (m.groupValues[1].toLong() + 1L) else 0L
                            nextOff.coerceIn(0L, total) to ""
                        }
                        resp.isSuccessful -> {
                            val raw = resp.body?.string() ?: "{}"
                            total to JSONObject(raw).optString("id", "")
                        }
                        else -> -1L to ""
                    }
                }
            }.getOrElse { -1L to "" }
            if (probeResult.second.isNotBlank()) {
                if (cachedFreeBytes > total) cachedFreeBytes -= total
                onProgress(total, total)
                return probeResult.second to ""
            }
            if (probeResult.first >= 0L) {
                offset = probeResult.first
            } else {
                sessionUri = ""
            }
        }

        if (sessionUri.isBlank()) {
            val initMeta = JSONObject().apply {
                put("name", fileName)
                put("parents", JSONArray(listOf(folderId)))
            }
            val initReq = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id")
                .header("Authorization", "Bearer $tok")
                .header("X-Upload-Content-Type", "application/octet-stream")
                .header("X-Upload-Content-Length", total.toString())
                .post(initMeta.toString().toRequestBody("application/json".toMediaType()))
                .build()
            sessionUri = http.newCall(initReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Resumable init failed (${resp.code})")
                resp.header("Location") ?: throw IllegalStateException("Missing resumable upload Location")
            }
            onSessionCreated(sessionUri)
        }
        if (offset > 0L) onProgress(offset, total)

        val alignedChunk = ((chunkSizeBytes.coerceAtLeast(256 * 1024)) / (256 * 1024)) * (256 * 1024)
        val buf = ByteArray(alignedChunk)
        val md = java.security.MessageDigest.getInstance("SHA-256")
        context.contentResolver.openInputStream(sourceUri)?.use { ins ->
            var skipRem = offset
            val skipBuf = ByteArray(64 * 1024)
            while (skipRem > 0L) {
                val n = ins.read(skipBuf, 0, minOf(skipBuf.size.toLong(), skipRem).toInt())
                if (n < 0) break
                md.update(skipBuf, 0, n)
                skipRem -= n
            }
            while (offset < total && !shouldCancel()) {
                var readTotal = 0
                while (readTotal < buf.size) {
                    val n = ins.read(buf, readTotal, buf.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal <= 0) break
                md.update(buf, 0, readTotal)
                val end = offset + readTotal - 1L
                var attempt = 0
                var uploadedId = ""
                while (true) {
                    val body = object : RequestBody() {
                        override fun contentType() = "application/octet-stream".toMediaType()
                        override fun contentLength() = readTotal.toLong()
                        override fun writeTo(sink: BufferedSink) {
                            sink.write(buf, 0, readTotal)
                        }
                    }
                    val putReq = Request.Builder()
                        .url(sessionUri)
                        .header("Content-Range", "bytes $offset-$end/$total")
                        .put(body)
                        .build()
                    val code = http.newCall(putReq).execute().use { resp ->
                        if (resp.code == 200 || resp.code == 201) {
                            uploadedId = JSONObject(resp.body?.string() ?: "{}").optString("id", "")
                        }
                        resp.code
                    }
                    if (code == 200 || code == 201 || code == 308) break
                    if ((code == 429 || code >= 500) && attempt < 4) {
                        attempt++
                        Thread.sleep(1000L shl attempt)
                        continue
                    }
                    throw IllegalStateException("Resumable chunk upload failed ($code)")
                }
                offset += readTotal
                onProgress(offset, total)
                if (uploadedId.isNotBlank()) {
                    if (cachedFreeBytes > total) cachedFreeBytes -= total
                    val shaHex = md.digest().joinToString("") { "%02x".format(it) }
                    return uploadedId to shaHex
                }
            }
        } ?: throw IllegalStateException("Cannot read $fileName")
        if (shouldCancel()) throw IllegalStateException("Upload cancelled")
        throw IllegalStateException("Upload finished without Drive file ID")
    }

    fun uploadFileResumable(
        folderId: String,
        fileName: String,
        sourceFile: File,
        chunkSizeBytes: Int = 4 * 1024 * 1024,
        existingSessionUri: String = "",
        onSessionCreated: (String) -> Unit = {},
        shouldCancel: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): String {
        val tok = getValidAccessToken()
        val total = sourceFile.length()
        if (total in 1L..(5L * 1024L * 1024L) && existingSessionUri.isBlank()) {
            val fastId = runCatching { uploadFileMultipart(tok, folderId, fileName, sourceFile, onProgress) }.getOrNull()
            if (!fastId.isNullOrBlank()) {
                if (cachedFreeBytes > total) cachedFreeBytes -= total
                return fastId
            }
        }

        var sessionUri = existingSessionUri
        var offset = 0L
        if (sessionUri.isNotBlank()) {
            val probeReq = Request.Builder()
                .url(sessionUri)
                .header("Content-Range", "bytes */$total")
                .header("Content-Length", "0")
                .put(ByteArray(0).toRequestBody(null))
                .build()
            val probeResult = runCatching {
                http.newCall(probeReq).execute().use { resp ->
                    when {
                        resp.code == 308 -> {
                            val rangeHdr = resp.header("Range").orEmpty()
                            val m = Regex("bytes=0-(\\d+)").find(rangeHdr)
                            val nextOff = if (m != null) (m.groupValues[1].toLong() + 1L) else 0L
                            nextOff.coerceIn(0L, total) to ""
                        }
                        resp.isSuccessful -> {
                            val raw = resp.body?.string() ?: "{}"
                            total to JSONObject(raw).optString("id", "")
                        }
                        else -> -1L to ""
                    }
                }
            }.getOrElse { -1L to "" }
            if (probeResult.second.isNotBlank()) {
                if (cachedFreeBytes > total) cachedFreeBytes -= total
                onProgress(total, total)
                return probeResult.second
            }
            if (probeResult.first >= 0L) {
                offset = probeResult.first
            } else {
                sessionUri = ""
            }
        }

        if (sessionUri.isBlank()) {
            val initMeta = JSONObject().apply {
                put("name", fileName)
                put("parents", JSONArray(listOf(folderId)))
            }
            val initReq = Request.Builder()
                .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id")
                .header("Authorization", "Bearer $tok")
                .header("X-Upload-Content-Type", "application/octet-stream")
                .header("X-Upload-Content-Length", total.toString())
                .post(initMeta.toString().toRequestBody("application/json".toMediaType()))
                .build()
            sessionUri = http.newCall(initReq).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("Resumable init failed (${resp.code})")
                resp.header("Location") ?: throw IllegalStateException("Missing resumable upload Location")
            }
            onSessionCreated(sessionUri)
        }
        if (offset > 0L) onProgress(offset, total)

        val alignedChunk = ((chunkSizeBytes.coerceAtLeast(256 * 1024)) / (256 * 1024)) * (256 * 1024)
        val buf = ByteArray(alignedChunk)
        FileInputStream(sourceFile).use { fis ->
            var skipRem = offset
            val skipBuf = ByteArray(64 * 1024)
            while (skipRem > 0L) {
                val n = fis.read(skipBuf, 0, minOf(skipBuf.size.toLong(), skipRem).toInt())
                if (n < 0) break
                skipRem -= n
            }
            while (offset < total && !shouldCancel()) {
                var readTotal = 0
                while (readTotal < buf.size) {
                    val n = fis.read(buf, readTotal, buf.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal <= 0) break
                val end = offset + readTotal - 1L
                var attempt = 0
                var uploadedId = ""
                while (true) {
                    val body = object : RequestBody() {
                        override fun contentType() = "application/octet-stream".toMediaType()
                        override fun contentLength() = readTotal.toLong()
                        override fun writeTo(sink: BufferedSink) {
                            sink.write(buf, 0, readTotal)
                        }
                    }
                    val putReq = Request.Builder()
                        .url(sessionUri)
                        .header("Content-Range", "bytes $offset-$end/$total")
                        .put(body)
                        .build()
                    val code = http.newCall(putReq).execute().use { resp ->
                        if (resp.code == 200 || resp.code == 201) {
                            uploadedId = JSONObject(resp.body?.string() ?: "{}").optString("id", "")
                        }
                        resp.code
                    }
                    if (code == 200 || code == 201 || code == 308) break
                    if ((code == 429 || code >= 500) && attempt < 4) {
                        attempt++
                        Thread.sleep(1000L shl attempt)
                        continue
                    }
                    throw IllegalStateException("Resumable chunk upload failed ($code)")
                }
                offset += readTotal
                onProgress(offset, total)
                if (uploadedId.isNotBlank()) {
                    if (cachedFreeBytes > total) cachedFreeBytes -= total
                    return uploadedId
                }
            }
        }
        if (shouldCancel()) throw IllegalStateException("Upload cancelled")
        throw IllegalStateException("Upload finished without Drive file ID")
    }

    private fun uploadFileMultipart(
        tok: String,
        folderId: String,
        fileName: String,
        sourceFile: File,
        onProgress: (Long, Long) -> Unit,
    ): String {
        val boundary = "cloudora_${System.nanoTime()}"
        val meta = JSONObject().apply {
            put("name", fileName)
            put("parents", JSONArray(listOf(folderId)))
        }.toString()
        val prefix = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n"
            .toByteArray(Charsets.UTF_8)
        val suffix = "\r\n--$boundary--".toByteArray(Charsets.UTF_8)
        val fileLen = sourceFile.length()
        val body = object : RequestBody() {
            override fun contentType() = "multipart/related; boundary=$boundary".toMediaType()
            override fun contentLength() = prefix.size + fileLen + suffix.size
            override fun writeTo(sink: BufferedSink) {
                sink.write(prefix)
                FileInputStream(sourceFile).use { fis ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        sink.write(buf, 0, n)
                    }
                }
                sink.write(suffix)
            }
        }
        val req = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
            .header("Authorization", "Bearer $tok")
            .post(body)
            .build()
        val id = http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Multipart upload failed (${resp.code})")
            JSONObject(resp.body?.string() ?: "{}").getString("id")
        }
        onProgress(fileLen, fileLen)
        return id
    }

    fun downloadFileToTemp(
        driveFileId: String,
        destFile: File,
        shouldCancel: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): File {
        val tok = getValidAccessToken()
        val req = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$driveFileId?alt=media")
            .header("Authorization", "Bearer $tok")
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Drive download failed (${resp.code})")
            val body = resp.body ?: throw IllegalStateException("Empty Drive download")
            val total = body.contentLength()
            var written = 0L
            body.byteStream().use { ins ->
                FileOutputStream(destFile).use { fos ->
                    val buf = ByteArray(256 * 1024)
                    while (!shouldCancel()) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        fos.write(buf, 0, n)
                        written += n
                        onProgress(written, total)
                    }
                    fos.flush()
                }
            }
            if (shouldCancel()) throw IllegalStateException("Download cancelled")
        }
        return destFile
    }
}
