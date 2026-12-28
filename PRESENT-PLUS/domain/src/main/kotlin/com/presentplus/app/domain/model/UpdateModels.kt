package com.presentplus.app.domain.model

import kotlinx.serialization.Serializable

enum class UpdateChannel(val label: String, val description: String) {
    STABLE("Stable", "Recommended production releases"),
    BETA("Beta", "Experimental features before stable release"),
    DEVELOPMENT("Development", "Development builds for testing")
}

@Serializable
data class ReleaseManifest(
    val version: String,
    val versionCode: Int,
    val releaseDate: String,
    val releaseChannel: String = "STABLE",
    val minAndroidSdk: Int = 28,
    val apkSizeBytes: Long = 0L,
    val apkDownloadUrl: String = "",
    val sha256Checksum: String = "",
    val releaseNotesUrl: String = "",
    val whatsNew: String = "",
    val newFeatures: List<String> = emptyList(),
    val bugFixes: List<String> = emptyList(),
    val performanceImprovements: List<String> = emptyList(),
    val isSecurityUpdate: Boolean = false,
    val isCriticalFix: Boolean = false,
    val includesDbMigration: Boolean = false
)

object SemVer {
    data class Parsed(
        val major: Int,
        val minor: Int,
        val patch: Int,
        val preRelease: String = ""
    ) : Comparable<Parsed> {
        override fun compareTo(other: Parsed): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            if (patch != other.patch) return patch.compareTo(other.patch)
            if (preRelease.isEmpty() && other.preRelease.isNotEmpty()) return 1
            if (preRelease.isNotEmpty() && other.preRelease.isEmpty()) return -1
            return preRelease.compareTo(other.preRelease)
        }
    }

    fun parse(raw: String): Parsed? {
        val cleaned = raw.trim().removePrefix("v").removeSuffix("-debug")
        val mainAndPre = cleaned.split("-", limit = 2)
        val parts = mainAndPre[0].split(".")
        if (parts.size < 3) return null
        val major = parts[0].toIntOrNull() ?: return null
        val minor = parts[1].toIntOrNull() ?: return null
        val patch = parts[2].toIntOrNull() ?: return null
        val pre = if (mainAndPre.size > 1) mainAndPre[1] else ""
        return Parsed(major, minor, patch, pre)
    }

    fun isNewer(candidate: String, installed: String): Boolean {
        val c = parse(candidate) ?: return false
        val i = parse(installed) ?: return false
        return c > i
    }
}
