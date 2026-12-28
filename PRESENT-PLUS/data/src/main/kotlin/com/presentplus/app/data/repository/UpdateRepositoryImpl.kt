package com.presentplus.app.data.repository

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.presentplus.app.core.common.IoDispatcher
import com.presentplus.app.core.datastore.PresentPreferencesDataSource
import com.presentplus.app.core.security.ChecksumVerifier
import com.presentplus.app.domain.model.ReleaseManifest
import com.presentplus.app.domain.model.SemVer
import com.presentplus.app.domain.model.UpdateChannel
import com.presentplus.app.domain.repository.UpdateRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UpdateRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val prefsDataSource: PresentPreferencesDataSource,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : UpdateRepository {

    companion object {
        const val GITHUB_REPO = "Srinath-Badaveni/G-Photos-"
        private const val RELEASES_API = "https://api.github.com/repos/$GITHUB_REPO/releases"
        private const val DB_SCHEMA_VERSION = 1
    }

    private val json = Json { ignoreUnknownKeys = true }

    override fun getInstalledVersionName(): String {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.versionName?.removeSuffix("-debug") ?: "1.0.0"
        }.getOrDefault("1.0.0")
    }

    override fun getInstalledVersionCode(): Int {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
            info.longVersionCode.toInt()
        }.getOrDefault(1)
    }

    override fun getDatabaseSchemaVersion(): Int = DB_SCHEMA_VERSION

    override fun getVersionHistory(): List<ReleaseManifest> = listOf(
        ReleaseManifest(
            version = "1.0.0",
            versionCode = 1,
            releaseDate = "2026-12-28",
            releaseChannel = "STABLE",
            minAndroidSdk = 28,
            whatsNew = "Initial production release of PRESENT+ — Make Every Day Count.",
            newFeatures = listOf(
                "100% offline-first architecture with 27-table Room database",
                "Optimistic Minimalism UI with Light, Dark & AMOLED themes",
                "Digital Wellbeing, Focus Timer & App Blocker",
                "Personal Finance, Health, Planner, Habits & Encrypted Vault",
                "In-App Update Center with SHA-256 verification"
            ),
            bugFixes = listOf("Initial release baseline"),
            performanceImprovements = listOf("Event-driven sync with zero background polling")
        )
    )

    override suspend fun getCachedRelease(): ReleaseManifest? = withContext(ioDispatcher) {
        val raw = prefsDataSource.preferences.first().cachedReleaseManifestJson
        if (raw.isBlank()) return@withContext null
        runCatching { json.decodeFromString<ReleaseManifest>(raw) }.getOrNull()
    }

    override suspend fun checkForUpdates(channel: UpdateChannel): Result<ReleaseManifest?> =
        withContext(ioDispatcher) {
            runCatching {
                val releasesText = httpGet(RELEASES_API)
                val releases = json.parseToJsonElement(releasesText).jsonArray
                val matching = releases.firstNotNullOfOrNull { element ->
                    val obj = element.jsonObject
                    val isDraft = obj["draft"]?.jsonPrimitive?.booleanOrNull ?: false
                    if (isDraft) return@firstNotNullOfOrNull null
                    val isPrerelease = obj["prerelease"]?.jsonPrimitive?.booleanOrNull ?: false
                    val tagName = obj["tag_name"]?.jsonPrimitive?.content.orEmpty()
                    val inferredChannel = when {
                        tagName.contains("dev", ignoreCase = true) -> UpdateChannel.DEVELOPMENT
                        isPrerelease || tagName.contains("beta", ignoreCase = true) -> UpdateChannel.BETA
                        else -> UpdateChannel.STABLE
                    }
                    val channelAllowed = when (channel) {
                        UpdateChannel.STABLE -> inferredChannel == UpdateChannel.STABLE
                        UpdateChannel.BETA -> inferredChannel == UpdateChannel.STABLE || inferredChannel == UpdateChannel.BETA
                        UpdateChannel.DEVELOPMENT -> true
                    }
                    if (!channelAllowed) return@firstNotNullOfOrNull null
                    parseReleaseObject(obj, inferredChannel)
                }

                if (matching != null) {
                    prefsDataSource.cacheLatestRelease(
                        manifestJson = json.encodeToString(matching),
                        checkedAtMillis = System.currentTimeMillis()
                    )
                } else {
                    prefsDataSource.cacheLatestRelease(
                        manifestJson = prefsDataSource.preferences.first().cachedReleaseManifestJson,
                        checkedAtMillis = System.currentTimeMillis()
                    )
                }
                matching
            }
        }

    private fun parseReleaseObject(obj: JsonObject, channel: UpdateChannel): ReleaseManifest {
        val tagName = obj["tag_name"]?.jsonPrimitive?.content.orEmpty().removePrefix("v")
        val publishedAt = obj["published_at"]?.jsonPrimitive?.content.orEmpty().take(10)
        val body = obj["body"]?.jsonPrimitive?.content.orEmpty()
        val htmlUrl = obj["html_url"]?.jsonPrimitive?.content.orEmpty()
        val assets: JsonArray = obj["assets"]?.jsonArray ?: JsonArray(emptyList())

        val manifestAsset = assets.firstOrNull {
            it.jsonObject["name"]?.jsonPrimitive?.content == "release-manifest.json"
        }?.jsonObject
        val manifestUrl = manifestAsset?.get("browser_download_url")?.jsonPrimitive?.content

        if (!manifestUrl.isNullOrBlank()) {
            val remoteManifest = runCatching {
                json.decodeFromString<ReleaseManifest>(httpGet(manifestUrl))
            }.getOrNull()
            if (remoteManifest != null) return remoteManifest
        }

        val apkAsset = assets.firstOrNull {
            it.jsonObject["name"]?.jsonPrimitive?.content?.endsWith(".apk") == true
        }?.jsonObject
        val shaAsset = assets.firstOrNull {
            it.jsonObject["name"]?.jsonPrimitive?.content?.endsWith(".sha256") == true
        }?.jsonObject

        val shaChecksum = shaAsset?.get("browser_download_url")?.jsonPrimitive?.content?.let { url ->
            runCatching { httpGet(url).trim().substringBefore(" ") }.getOrDefault("")
        }.orEmpty()

        return ReleaseManifest(
            version = tagName.ifBlank { "1.0.0" },
            versionCode = (SemVer.parse(tagName)?.let { it.major * 10000 + it.minor * 100 + it.patch }) ?: 1,
            releaseDate = publishedAt.ifBlank { "Unknown" },
            releaseChannel = channel.name,
            apkSizeBytes = apkAsset?.get("size")?.jsonPrimitive?.longOrNull ?: 0L,
            apkDownloadUrl = apkAsset?.get("browser_download_url")?.jsonPrimitive?.content.orEmpty(),
            sha256Checksum = shaChecksum,
            releaseNotesUrl = htmlUrl,
            whatsNew = body.ifBlank { "Release $tagName" }
        )
    }

    override suspend fun downloadAndVerifyApk(
        manifest: ReleaseManifest,
        onProgress: (Float) -> Unit
    ): Result<File> = withContext(ioDispatcher) {
        runCatching {
            require(manifest.apkDownloadUrl.isNotBlank()) { "No APK download URL available" }
            val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
            val targetFile = File(updatesDir, "PRESENT-PLUS-${manifest.version}.apk")
            val tempFile = File(updatesDir, "PRESENT-PLUS-${manifest.version}.apk.part")
            if (tempFile.exists()) tempFile.delete()

            val conn = (URL(manifest.apkDownloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "PRESENT-PLUS-Android")
            }
            try {
                conn.connect()
                if (conn.responseCode !in 200..299) {
                    error("Download failed with HTTP ${conn.responseCode}")
                }
                val totalBytes = conn.contentLengthLong.takeIf { it > 0 } ?: manifest.apkSizeBytes
                var downloaded = 0L
                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(8192)
                        var read = input.read(buffer)
                        while (read != -1) {
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                onProgress((downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f))
                            }
                            read = input.read(buffer)
                        }
                    }
                }
            } finally {
                conn.disconnect()
            }

            if (manifest.sha256Checksum.isNotBlank()) {
                val valid = ChecksumVerifier.verifySha256(tempFile, manifest.sha256Checksum)
                if (!valid) {
                    tempFile.delete()
                    error("SHA-256 checksum verification failed! Package rejected for safety.")
                }
            }

            if (targetFile.exists()) targetFile.delete()
            if (!tempFile.renameTo(targetFile)) {
                tempFile.copyTo(targetFile, overwrite = true)
                tempFile.delete()
            }
            onProgress(1f)
            targetFile
        }
    }

    private fun httpGet(urlString: String): String {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "PRESENT-PLUS-Android")
        }
        return try {
            conn.connect()
            if (conn.responseCode !in 200..299) {
                error("HTTP ${conn.responseCode} from GitHub Releases")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
