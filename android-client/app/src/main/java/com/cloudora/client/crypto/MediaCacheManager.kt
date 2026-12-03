package com.cloudora.client.crypto

import com.cloudora.client.RemoteEntryDto
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * App-internal 7-day media cache stored strictly inside context.cacheDir/media_cache.
 * Stores fully viewed/decrypted images and videos so repeat views load locally
 * without re-transferring from the agent device. Expired entries (> 7 days) are
 * automatically deleted.
 */
object MediaCacheManager {
    private const val MEDIA_CACHE_DIR = "media_cache"
    private const val STREAM_CACHE_DIR = "stream_cache"
    private const val MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
    private const val STALE_STREAM_AGE_MS = 60L * 60L * 1000L

    private fun cacheDir(appCacheDir: File): File =
        File(appCacheDir, MEDIA_CACHE_DIR).apply { if (!exists()) mkdirs() }

    private fun cacheKeyFile(appCacheDir: File, deviceId: String, entry: RemoteEntryDto): File {
        val rawKey = "$deviceId|${entry.volumeKey}|${entry.entryId.ifBlank { entry.relativePath }}|${entry.size}"
        val digest = MessageDigest.getInstance("SHA-256").digest(rawKey.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        val ext = entry.name.substringAfterLast('.', "").lowercase()
            .replace(Regex("[^a-z0-9]"), "")
            .take(8)
        val fileName = if (ext.isNotEmpty()) "$hex.$ext" else hex
        return File(cacheDir(appCacheDir), fileName)
    }

    fun pruneExpired(appCacheDir: File) {
        val now = System.currentTimeMillis()
        runCatching {
            File(appCacheDir, MEDIA_CACHE_DIR).listFiles()?.forEach { f ->
                if (f.isFile && (now - f.lastModified() > MAX_AGE_MS || f.name.endsWith(".tmp"))) {
                    f.delete()
                }
            }
        }
        runCatching {
            File(appCacheDir, STREAM_CACHE_DIR).listFiles()?.forEach { f ->
                if (f.isFile && now - f.lastModified() > STALE_STREAM_AGE_MS) {
                    f.delete()
                }
            }
        }
    }

    fun getCachedFile(appCacheDir: File, deviceId: String, entry: RemoteEntryDto): File? {
        val file = cacheKeyFile(appCacheDir, deviceId, entry)
        if (!file.exists() || !file.isFile || file.length() <= 0L) return null
        val age = System.currentTimeMillis() - file.lastModified()
        if (age > MAX_AGE_MS) {
            runCatching { file.delete() }
            return null
        }
        return file
    }

    fun putBytes(appCacheDir: File, deviceId: String, entry: RemoteEntryDto, bytes: ByteArray) {
        if (bytes.isEmpty()) return
        runCatching {
            pruneExpired(appCacheDir)
            val target = cacheKeyFile(appCacheDir, deviceId, entry)
            val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
            FileOutputStream(tmp).use { it.write(bytes) }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }

    fun promoteFile(appCacheDir: File, deviceId: String, entry: RemoteEntryDto, completedFile: File): File? {
        if (!completedFile.exists() || completedFile.length() <= 0L) return null
        return runCatching {
            pruneExpired(appCacheDir)
            val target = cacheKeyFile(appCacheDir, deviceId, entry)
            val tmp = File(target.parentFile, "${target.name}.${System.nanoTime()}.tmp")
            completedFile.copyTo(tmp, overwrite = true)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target
        }.getOrNull()
    }
}
