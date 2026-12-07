package com.cloudora.client

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

data class UpdateConfig(
    val owner: String,
    val repo: String,
    val tagPrefix: String,
    val apkAssetPrefix: String,
    val apiBaseUrl: String = "https://api.github.com",
) {
    companion object {
        fun fromBuildConfig(): UpdateConfig = UpdateConfig(
            owner = BuildConfig.GITHUB_OWNER,
            repo = BuildConfig.GITHUB_REPO,
            tagPrefix = BuildConfig.RELEASE_TAG_PREFIX,
            apkAssetPrefix = BuildConfig.APK_ASSET_PREFIX,
        )
    }
}

data class ReleaseUpdateInfo(
    val tagName: String,
    val versionCode: Int,
    val versionName: String,
    val releaseNotes: String,
    val apkUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long,
    val expectedSha256: String,
    val mandatory: Boolean,
)

sealed class UpdateCheckResult {
    data class UpdateAvailable(val release: ReleaseUpdateInfo) : UpdateCheckResult()
    data object UpToDate : UpdateCheckResult()
    data class Error(val message: String) : UpdateCheckResult()
}

class AppUpdateEngine(
    private val config: UpdateConfig,
    private val http: OkHttpClient = defaultClient(),
) {
    companion object {
        private const val TAG = "AppUpdateEngine"
        private val SHA256_REGEX = Regex("\\b([a-fA-F0-9]{64})\\b")
        private val BODY_VC_REGEX = Regex("versionCode\\s*[:=]\\s*(\\d+)", RegexOption.IGNORE_CASE)
        private val TAG_VC_REGEX = Regex("-vc(\\d+)$", RegexOption.IGNORE_CASE)
        private val NUMERIC_VER_REGEX = Regex("(\\d+(?:\\.\\d+)*)")

        private fun compareReleaseCandidates(a: JSONObject, b: JSONObject, tagPrefix: String): Int {
            val aBody = a.optString("body", "")
            val bBody = b.optString("body", "")
            val aTag = a.optString("tag_name", "")
            val bTag = b.optString("tag_name", "")

            val aVc = BODY_VC_REGEX.find(aBody)?.groupValues?.get(1)?.toIntOrNull()
                ?: TAG_VC_REGEX.find(aTag)?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
            val bVc = BODY_VC_REGEX.find(bBody)?.groupValues?.get(1)?.toIntOrNull()
                ?: TAG_VC_REGEX.find(bTag)?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
            if (aVc != bVc) return aVc.compareTo(bVc)

            val aNums = NUMERIC_VER_REGEX.find(aTag.removePrefix(tagPrefix))?.groupValues?.get(1)
                ?.split(".")?.mapNotNull { it.toIntOrNull() }.orEmpty()
            val bNums = NUMERIC_VER_REGEX.find(bTag.removePrefix(tagPrefix))?.groupValues?.get(1)
                ?.split(".")?.mapNotNull { it.toIntOrNull() }.orEmpty()
            val maxLen = maxOf(aNums.size, bNums.size)
            for (idx in 0 until maxLen) {
                val av = aNums.getOrElse(idx) { 0 }
                val bv = bNums.getOrElse(idx) { 0 }
                if (av != bv) return av.compareTo(bv)
            }

            val aPub = a.optString("published_at", a.optString("created_at", ""))
            val bPub = b.optString("published_at", b.optString("created_at", ""))
            return aPub.compareTo(bPub)
        }

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        fun computeSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }

    fun fetchLatestRelease(installedVersionCode: Int): UpdateCheckResult {
        return try {
            val url = "${config.apiBaseUrl.trimEnd('/')}/repos/${config.owner}/${config.repo}/releases?per_page=50"
            val req = Request.Builder()
                .url(url)
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "${config.apkAssetPrefix}-updater")
                .get()
                .build()

            val bodyStr = http.newCall(req).execute().use { resp ->
                when {
                    resp.code == 404 -> return UpdateCheckResult.Error("No releases repository found (${config.owner}/${config.repo}).")
                    resp.code == 403 || resp.code == 429 -> return UpdateCheckResult.Error("GitHub API rate limit reached. Try again later.")
                    !resp.isSuccessful -> return UpdateCheckResult.Error("Update check failed (HTTP ${resp.code}).")
                    else -> resp.body?.string() ?: ""
                }
            }

            if (bodyStr.isBlank()) {
                return UpdateCheckResult.Error("Empty response from GitHub Releases.")
            }

            val releases = JSONArray(bodyStr)
            val candidates = mutableListOf<JSONObject>()
            for (i in 0 until releases.length()) {
                val rel = releases.optJSONObject(i) ?: continue
                if (rel.optBoolean("draft", false) || rel.optBoolean("prerelease", false)) continue
                val tag = rel.optString("tag_name", "")
                val assets = rel.optJSONArray("assets") ?: JSONArray()
                val hasMatchingAsset = (0 until assets.length()).any { idx ->
                    val name = assets.optJSONObject(idx)?.optString("name", "") ?: ""
                    name.startsWith(config.apkAssetPrefix, ignoreCase = true) && name.endsWith(".apk", ignoreCase = true)
                }
                if (tag.startsWith(config.tagPrefix, ignoreCase = true) || hasMatchingAsset) {
                    candidates.add(rel)
                }
            }

            val matchedRelease = candidates.maxWithOrNull { a, b ->
                compareReleaseCandidates(a, b, config.tagPrefix)
            }

            if (matchedRelease == null) {
                return UpdateCheckResult.UpToDate
            }

            val parsed = parseReleaseObject(matchedRelease)
                ?: return UpdateCheckResult.Error("Latest release is missing a valid APK or SHA-256 checksum.")

            if (parsed.versionCode > installedVersionCode) {
                UpdateCheckResult.UpdateAvailable(parsed)
            } else {
                UpdateCheckResult.UpToDate
            }
        } catch (e: Exception) {
            runCatching { Log.w(TAG, "Update check failed: ${e.message}") }
            UpdateCheckResult.Error(e.message ?: "Unable to check for updates.")
        }
    }

    internal fun parseReleaseObject(rel: JSONObject): ReleaseUpdateInfo? {
        val tagName = rel.optString("tag_name", "").trim()
        val releaseBody = rel.optString("body", "").trim()
        val assets = rel.optJSONArray("assets") ?: return null

        var apkUrl = ""
        var apkFileName = ""
        var apkSize = 0L
        var shaAssetUrl = ""
        var metadataUrl = ""

        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            val dlUrl = asset.optString("browser_download_url", "")
            when {
                name.equals("update-metadata.json", ignoreCase = true) -> metadataUrl = dlUrl
                name.endsWith(".apk", ignoreCase = true) &&
                    (apkUrl.isEmpty() || name.startsWith(config.apkAssetPrefix, ignoreCase = true)) -> {
                    apkUrl = dlUrl
                    apkFileName = name
                    apkSize = asset.optLong("size", 0L)
                }
                name.endsWith(".sha256", ignoreCase = true) &&
                    (shaAssetUrl.isEmpty() || name.startsWith(config.apkAssetPrefix, ignoreCase = true)) -> {
                    shaAssetUrl = dlUrl
                }
            }
        }

        if (apkUrl.isBlank() || !apkUrl.startsWith("http")) return null

        var versionCode = 0
        var versionName = tagName.removePrefix(config.tagPrefix).removePrefix("v").ifBlank { tagName }
        var mandatory = false
        var notes = releaseBody
        var expectedSha = ""

        if (metadataUrl.isNotBlank()) {
            val metaStr = fetchTextAsset(metadataUrl)
            if (!metaStr.isNullOrBlank()) {
                runCatching {
                    val meta = JSONObject(metaStr)
                    versionCode = meta.optInt("versionCode", 0)
                    meta.optString("versionName", "").takeIf { it.isNotBlank() }?.let { versionName = it }
                    mandatory = meta.optBoolean("mandatory", false)
                    meta.optString("releaseNotes", "").takeIf { it.isNotBlank() }?.let { notes = it }
                    meta.optString("sha256", "").takeIf { it.isNotBlank() }?.let { expectedSha = it.lowercase() }
                }
            }
        }

        if (expectedSha.isBlank() && shaAssetUrl.isNotBlank()) {
            val shaText = fetchTextAsset(shaAssetUrl)
            if (!shaText.isNullOrBlank()) {
                expectedSha = SHA256_REGEX.find(shaText)?.groupValues?.get(1)?.lowercase() ?: ""
            }
        }

        if (versionCode <= 0) {
            versionCode = BODY_VC_REGEX.find(releaseBody)?.groupValues?.get(1)?.toIntOrNull()
                ?: TAG_VC_REGEX.find(tagName)?.groupValues?.get(1)?.toIntOrNull()
                ?: 0
        }

        if (versionCode <= 0 || !SHA256_REGEX.matches(expectedSha)) {
            return null
        }

        return ReleaseUpdateInfo(
            tagName = tagName,
            versionCode = versionCode,
            versionName = versionName,
            releaseNotes = notes.ifBlank { "Bug fixes and improvements." },
            apkUrl = apkUrl,
            apkFileName = apkFileName.ifBlank { "${config.apkAssetPrefix}-v$versionCode.apk" },
            apkSizeBytes = apkSize,
            expectedSha256 = expectedSha,
            mandatory = mandatory,
        )
    }

    private fun fetchTextAsset(url: String): String? {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "${config.apkAssetPrefix}-updater")
                .get()
                .build()
            http.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) resp.body?.string() else null
            }
        }.getOrNull()
    }

    fun downloadAndVerifyApk(
        release: ReleaseUpdateInfo,
        targetDir: File,
        onProgress: (downloaded: Long, total: Long) -> Unit,
        isCancelled: () -> Boolean,
    ): Result<File> {
        return runCatching {
            if (!targetDir.exists()) targetDir.mkdirs()
            val finalFile = File(targetDir, "${config.apkAssetPrefix}-v${release.versionCode}.apk")

            // Reuse already-verified cached APK to avoid duplicate downloads
            if (finalFile.exists() && finalFile.length() > 0) {
                val cachedSha = computeSha256(finalFile)
                if (cachedSha.equals(release.expectedSha256, ignoreCase = true)) {
                    onProgress(finalFile.length(), finalFile.length())
                    return@runCatching finalFile
                } else {
                    finalFile.delete()
                }
            }

            val partFile = File(targetDir, "${finalFile.name}.part")
            if (partFile.exists()) partFile.delete()

            val req = Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", "${config.apkAssetPrefix}-updater")
                .get()
                .build()

            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Download failed (HTTP ${resp.code}).")
                }
                val body = resp.body ?: throw IllegalStateException("Empty download body.")
                val total = body.contentLength().takeIf { it > 0 } ?: release.apkSizeBytes

                FileOutputStream(partFile).use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16 * 1024)
                        var downloaded = 0L
                        while (true) {
                            if (isCancelled()) {
                                throw CancellationException("Download cancelled.")
                            }
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            downloaded += read
                            onProgress(downloaded, total)
                        }
                        out.flush()
                    }
                }
            }

            val actualSha = computeSha256(partFile)
            if (!actualSha.equals(release.expectedSha256, ignoreCase = true)) {
                partFile.delete()
                throw SecurityException(
                    "APK checksum mismatch! Expected ${release.expectedSha256.take(12)}..., got ${actualSha.take(12)}...",
                )
            }

            // Clean older cached APKs and move verified file into place
            targetDir.listFiles()?.forEach { file ->
                if (file.name.endsWith(".apk") && file != finalFile) {
                    file.delete()
                }
            }
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            finalFile
        }.onFailure { err ->
            if (err is CancellationException) {
                File(targetDir, "${config.apkAssetPrefix}-v${release.versionCode}.apk.part").delete()
            }
        }
    }
}

object AppUpdatePrefs {
    private const val PREFS_NAME = "cloudora_app_updates"
    private const val KEY_DISMISSED_VC = "dismissed_version_code"

    fun getDismissedVersionCode(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getInt(KEY_DISMISSED_VC, 0)

    fun setDismissedVersionCode(context: Context, versionCode: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_DISMISSED_VC, versionCode)
            .apply()
    }
}

object AppUpdateInstaller {
    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    fun buildInstallPermissionIntent(context: Context): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))

    fun launchApkInstaller(context: Context, apkFile: File): Result<Unit> {
        return runCatching {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }
}
