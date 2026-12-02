package com.pocketcloud.agent.update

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
        tempDir = createTempDir("agent_update_test_")
    }

    @After
    fun tearDown() {
        server.shutdown()
        tempDir.deleteRecursively()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun fetchLatestRelease_filtersAgentTagAndReadsShaAsset() {
        val apkBytes = "agent-apk-content".toByteArray()
        val sha = sha256Hex(apkBytes)
        val baseUrl = server.url("/").toString().trimEnd('/')

        val releasesJson = """
            [
              {
                "tag_name": "client-v1.0.9",
                "draft": false,
                "prerelease": false,
                "assets": [
                  { "name": "cloudora-client-release.apk", "size": 100, "browser_download_url": "$baseUrl/client.apk" }
                ]
              },
              {
                "tag_name": "agent-v1.0.4-vc4",
                "draft": false,
                "prerelease": false,
                "body": "Agent update\nversionCode: 4",
                "assets": [
                  { "name": "cloudora-agent-release.apk", "size": ${apkBytes.size}, "browser_download_url": "$baseUrl/agent.apk" },
                  { "name": "cloudora-agent-release.apk.sha256", "size": 80, "browser_download_url": "$baseUrl/agent.sha256" }
                ]
              }
            ]
        """.trimIndent()

        server.enqueue(MockResponse().setResponseCode(200).setBody(releasesJson))
        server.enqueue(MockResponse().setResponseCode(200).setBody("$sha  cloudora-agent-release.apk\n"))

        val engine = AppUpdateEngine(
            UpdateConfig(
                owner = "Srinath-Badaveni",
                repo = "CLOUDORA",
                tagPrefix = "agent-v",
                apkAssetPrefix = "cloudora-agent",
                apiBaseUrl = baseUrl,
            )
        )

        val res = engine.fetchLatestRelease(installedVersionCode = 1)
        assertTrue(res is UpdateCheckResult.UpdateAvailable)
        val release = (res as UpdateCheckResult.UpdateAvailable).release
        assertEquals(4, release.versionCode)
        assertEquals(sha, release.expectedSha256)
    }

    @Test
    fun downloadAndVerifyApk_rejectsInvalidChecksum() {
        val baseUrl = server.url("/").toString().trimEnd('/')
        val engine = AppUpdateEngine(
            UpdateConfig("Srinath-Badaveni", "CLOUDORA", "agent-v", "cloudora-agent", baseUrl)
        )
        val release = ReleaseUpdateInfo(
            tagName = "agent-v1.0.2",
            versionCode = 2,
            versionName = "1.0.2",
            releaseNotes = "Fix",
            apkUrl = "$baseUrl/agent.apk",
            apkFileName = "cloudora-agent-release.apk",
            apkSizeBytes = 10L,
            expectedSha256 = "f".repeat(64),
            mandatory = false,
        )

        server.enqueue(MockResponse().setResponseCode(200).setBody("bad-payload"))
        val res = engine.downloadAndVerifyApk(release, tempDir, { _, _ -> }, { false })
        assertTrue(res.isFailure)
        assertFalse(File(tempDir, "cloudora-agent-v2.apk").exists())
    }
}
