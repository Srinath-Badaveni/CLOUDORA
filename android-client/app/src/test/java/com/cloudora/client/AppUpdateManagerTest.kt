package com.cloudora.client

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class AppUpdateManagerTest {
    private lateinit var server: MockWebServer
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        tempDir = createTempDir("client_update_test_")
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun fetchLatestRelease_filtersOtherAppAndParsesMetadata() {
        val apkBytes = "dummy-apk-payload".toByteArray()
        val sha = sha256Hex(apkBytes)
        val baseUrl = server.url("/").toString().trimEnd('/')

        val releasesJson = """
            [
              {
                "tag_name": "agent-v1.0.9",
                "draft": false,
                "prerelease": false,
                "body": "Agent release",
                "assets": [
                  { "name": "cloudora-agent-release.apk", "size": 100, "browser_download_url": "$baseUrl/agent.apk" }
                ]
              },
              {
                "tag_name": "client-v1.0.5",
                "draft": false,
                "prerelease": false,
                "body": "Client notes",
                "assets": [
                  { "name": "cloudora-client-release.apk", "size": ${apkBytes.size}, "browser_download_url": "$baseUrl/client.apk" },
                  { "name": "update-metadata.json", "size": 120, "browser_download_url": "$baseUrl/meta.json" }
                ]
              }
            ]
        """.trimIndent()

        val metaJson = """
            {
              "versionCode": 5,
              "versionName": "1.0.5",
              "mandatory": true,
              "releaseNotes": "Faster backup and security fix",
              "sha256": "$sha"
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(releasesJson))
        server.enqueue(MockResponse().setResponseCode(200).setBody(metaJson))

        val engine = AppUpdateEngine(
            UpdateConfig(
                owner = "Srinath-Badaveni",
                repo = "CLOUDORA",
                tagPrefix = "client-v",
                apkAssetPrefix = "cloudora-client",
                apiBaseUrl = baseUrl,
            )
        )

        val res = engine.fetchLatestRelease(installedVersionCode = 2)
        assertTrue(res is UpdateCheckResult.UpdateAvailable)
        val release = (res as UpdateCheckResult.UpdateAvailable).release
        assertEquals(5, release.versionCode)
        assertEquals("1.0.5", release.versionName)
        assertTrue(release.mandatory)
        assertEquals(sha, release.expectedSha256)

        // When installedVersionCode >= 5, returns UpToDate
        server.enqueue(MockResponse().setResponseCode(200).setBody(releasesJson))
        server.enqueue(MockResponse().setResponseCode(200).setBody(metaJson))
        val upToDate = engine.fetchLatestRelease(installedVersionCode = 5)
        assertTrue(upToDate is UpdateCheckResult.UpToDate)
    }

    @Test
    fun downloadAndVerifyApk_succeedsOnValidShaAndRejectsMismatch() {
        val apkBytes = "valid-signed-apk-bytes-123456".toByteArray()
        val validSha = sha256Hex(apkBytes)
        val baseUrl = server.url("/").toString().trimEnd('/')

        val engine = AppUpdateEngine(
            UpdateConfig("Srinath-Badaveni", "CLOUDORA", "client-v", "cloudora-client", baseUrl)
        )

        val validRelease = ReleaseUpdateInfo(
            tagName = "client-v1.0.2",
            versionCode = 2,
            versionName = "1.0.2",
            releaseNotes = "Update",
            apkUrl = "$baseUrl/valid.apk",
            apkFileName = "cloudora-client-release.apk",
            apkSizeBytes = apkBytes.size.toLong(),
            expectedSha256 = validSha,
            mandatory = false,
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody(String(apkBytes)))
        var lastDownloaded = 0L
        val okRes = engine.downloadAndVerifyApk(
            release = validRelease,
            targetDir = tempDir,
            onProgress = { dl, _ -> lastDownloaded = dl },
            isCancelled = { false },
        )
        assertTrue(okRes.isSuccess)
        assertEquals(apkBytes.size.toLong(), lastDownloaded)
        assertTrue(okRes.getOrThrow().exists())

        // Mismatched checksum must fail and not leave an APK file
        val badRelease = validRelease.copy(
            versionCode = 3,
            apkUrl = "$baseUrl/bad.apk",
            expectedSha256 = "0".repeat(64),
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody("tampered-bytes"))
        val badRes = engine.downloadAndVerifyApk(
            release = badRelease,
            targetDir = tempDir,
            onProgress = { _, _ -> },
            isCancelled = { false },
        )
        assertTrue(badRes.isFailure)
        assertFalse(File(tempDir, "cloudora-client-v3.apk").exists())
        assertFalse(File(tempDir, "cloudora-client-v3.apk.part").exists())
    }

    @Test
    fun fetchLatestRelease_picksHighestVersionEvenWhenGithubListsV100AfterV99() {
        val apkBytes = "v102-apk-bytes".toByteArray()
        val sha = sha256Hex(apkBytes)
        val baseUrl = server.url("/").toString().trimEnd('/')

        val releasesJson = """
            [
              {
                "tag_name": "client-v1.0.99",
                "draft": false,
                "prerelease": false,
                "body": "### Cloudora Client v1.0.99 (versionCode: 100)\n\nOlder release",
                "assets": [
                  { "name": "cloudora-client-release.apk", "size": 100, "browser_download_url": "$baseUrl/old.apk" }
                ]
              },
              {
                "tag_name": "client-v1.0.102",
                "draft": false,
                "prerelease": false,
                "body": "### Cloudora Client v1.0.102 (versionCode: 103)\n\nLatest release",
                "assets": [
                  { "name": "cloudora-client-release.apk", "size": ${apkBytes.size}, "browser_download_url": "$baseUrl/latest.apk" },
                  { "name": "update-metadata.json", "size": 140, "browser_download_url": "$baseUrl/meta-102.json" }
                ]
              }
            ]
        """.trimIndent()

        val metaJson = """
            {
              "versionCode": 103,
              "versionName": "1.0.102",
              "mandatory": false,
              "releaseNotes": "Latest release",
              "sha256": "$sha"
            }
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(releasesJson))
        server.enqueue(MockResponse().setResponseCode(200).setBody(metaJson))

        val engine = AppUpdateEngine(
            UpdateConfig("Srinath-Badaveni", "CLOUDORA", "client-v", "cloudora-client", baseUrl)
        )
        val res = engine.fetchLatestRelease(installedVersionCode = 100)
        assertTrue(res is UpdateCheckResult.UpdateAvailable)
        val release = (res as UpdateCheckResult.UpdateAvailable).release
        assertEquals(103, release.versionCode)
        assertEquals("1.0.102", release.versionName)
    }
}
