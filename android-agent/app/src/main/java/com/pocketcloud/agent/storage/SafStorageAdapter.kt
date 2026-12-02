package com.pocketcloud.agent.storage

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.PathSanitizer
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

data class VolumeStatus(
    val volumeKey: String,
    val label: String,
    val mountPath: String?,
    val status: String,
    val readable: Boolean,
    val writable: Boolean,
    val totalBytes: Long,
    val usedBytes: Long,
    val availableBytes: Long,
    val adapterType: String = "android_saf",
    val message: String? = null,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("volumeKey", volumeKey)
        put("label", label)
        put("mountPath", mountPath ?: JSONObject.NULL)
        put("status", status)
        put("readable", readable)
        put("writable", writable)
        put("totalBytes", totalBytes)
        put("usedBytes", usedBytes)
        put("availableBytes", availableBytes)
        put("adapterType", adapterType)
        put("details", JSONObject().apply {
            if (message != null) put("message", message)
            put("persistedSaf", mountPath != null)
        })
    }
}

data class FileEntryDto(
    val name: String,
    val relativePath: String,
    val volumeKey: String,
    val isDir: Boolean,
    val size: Long,
    val modifiedAt: String,
    val mimeCategory: String,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("relativePath", relativePath)
        put("volumeKey", volumeKey)
        put("isDir", isDir)
        put("size", size)
        put("modifiedAt", modifiedAt)
        put("mimeCategory", mimeCategory)
        put("available", true)
    }
}

class SafStorageAdapter(
    private val context: Context,
    private val credentialStore: CredentialStore,
    val volumeKey: String,
    val label: String,
) {
    companion object {
        private const val TMP_DIR_NAME = ".pocketcloud-tmp"
        private val EXT_CATEGORY = mapOf(
            "png" to "image", "jpg" to "image", "jpeg" to "image", "gif" to "image", "webp" to "image", "bmp" to "image",
            "mp4" to "video", "mkv" to "video", "mov" to "video", "avi" to "video", "webm" to "video", "3gp" to "video",
            "mp3" to "audio", "wav" to "audio", "flac" to "audio", "m4a" to "audio", "ogg" to "audio",
            "pdf" to "pdf",
            "txt" to "text", "md" to "text", "csv" to "text", "json" to "text", "log" to "text", "xml" to "text",
            "doc" to "document", "docx" to "document", "xls" to "document", "xlsx" to "document", "ppt" to "document",
            "zip" to "archive", "rar" to "archive", "7z" to "archive", "tar" to "archive", "gz" to "archive",
        )

        fun categoryFor(name: String, isDir: Boolean): String {
            if (isDir) return "folder"
            val ext = name.substringAfterLast('.', "").lowercase()
            return EXT_CATEGORY[ext] ?: "file"
        }
    }

    fun persistUri(uri: Uri) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        context.contentResolver.takePersistableUriPermission(uri, flags)
        credentialStore.saveVolumeUri(volumeKey, uri)
    }

    private fun hasPersistedPermission(uri: Uri): Pair<Boolean, Boolean> {
        val perms = context.contentResolver.persistedUriPermissions
        val match = perms.firstOrNull { it.uri == uri } ?: return Pair(false, false)
        return Pair(match.isReadPermission, match.isWritePermission)
    }

    fun resolveRootDoc(): DocumentFile? {
        val uri = credentialStore.getVolumeUri(volumeKey) ?: return null
        val (canRead, _) = hasPersistedPermission(uri)
        if (!canRead) return null
        val doc = DocumentFile.fromTreeUri(context, uri) ?: return null
        if (!doc.exists() || !doc.isDirectory) return null
        return doc
    }

    fun probeStatus(): VolumeStatus {
        val uri = credentialStore.getVolumeUri(volumeKey)
            ?: return VolumeStatus(
                volumeKey = volumeKey,
                label = label,
                mountPath = null,
                status = "permission_required",
                readable = false,
                writable = false,
                totalBytes = 0,
                usedBytes = 0,
                availableBytes = 0,
                message = "Select a $label folder using the Android folder picker.",
            )

        val (persistedRead, persistedWrite) = hasPersistedPermission(uri)
        if (!persistedRead) {
            return VolumeStatus(
                volumeKey = volumeKey,
                label = label,
                mountPath = uri.toString(),
                status = "permission_required",
                readable = false,
                writable = false,
                totalBytes = 0,
                usedBytes = 0,
                availableBytes = 0,
                message = "Persisted URI permission was revoked. Re-select the folder.",
            )
        }

        val rootDoc = DocumentFile.fromTreeUri(context, uri)
        if (rootDoc == null || !rootDoc.exists() || !rootDoc.isDirectory) {
            return VolumeStatus(
                volumeKey = volumeKey,
                label = label,
                mountPath = uri.toString(),
                status = "unmounted",
                readable = false,
                writable = false,
                totalBytes = 0,
                usedBytes = 0,
                availableBytes = 0,
                message = "$label is currently unavailable or unmounted.",
            )
        }

        val readable = runCatching { rootDoc.listFiles(); true }.getOrDefault(false)
        var writable = false
        var probeError: String? = null

        if (readable && persistedWrite && rootDoc.canWrite()) {
            val probeName = ".pocketcloud_probe_${System.currentTimeMillis()}"
            val probeFile = runCatching { rootDoc.createFile("application/octet-stream", probeName) }.getOrNull()
            if (probeFile != null) {
                writable = runCatching {
                    context.contentResolver.openOutputStream(probeFile.uri)?.use { it.write(byteArrayOf(111, 107)) }
                    true
                }.getOrElse {
                    probeError = it.message
                    false
                }
                runCatching { probeFile.delete() }
            } else {
                probeError = "Could not create probe file on SAF provider"
            }
        }

        val (totalBytes, usedBytes, availBytes) = queryVolumeBytes(rootDoc.uri)

        val status = when {
            writable -> "writable"
            readable -> "readable"
            else -> "permission_required"
        }

        return VolumeStatus(
            volumeKey = volumeKey,
            label = label,
            mountPath = rootDoc.name ?: uri.lastPathSegment ?: uri.toString(),
            status = status,
            readable = readable,
            writable = writable,
            totalBytes = totalBytes,
            usedBytes = usedBytes,
            availableBytes = availBytes,
            message = probeError ?: if (writable) "Healthy" else "Read-only or permission required",
        )
    }

    private fun queryVolumeBytes(treeUri: Uri): Triple<Long, Long, Long> {
        // Query SAF root document via ParcelFileDescriptor + Os.fstatvfs
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
            context.contentResolver.openFileDescriptor(docUri, "r")?.use { pfd ->
                val stat = Os.fstatvfs(pfd.fileDescriptor)
                val bsize = stat.f_frsize.takeIf { it > 0 } ?: stat.f_bsize
                val total = stat.f_blocks * bsize
                val avail = stat.f_bavail * bsize
                val free = stat.f_bfree * bsize
                val used = (total - free).coerceAtLeast(0L)
                Triple(total, used, avail)
            } ?: Triple(0L, 0L, 0L)
        }.getOrDefault(Triple(0L, 0L, 0L))
    }

    private fun resolvePath(relPath: String): DocumentFile {
        val root = resolveRootDoc() ?: throw IllegalStateException("$label is not mounted or accessible")
        val segments = PathSanitizer.normalizeRelativePath(relPath)
        var current = root
        for (seg in segments) {
            current = current.findFile(seg) ?: throw NoSuchElementException("Path not found: $relPath")
        }
        return current
    }

    fun getOrCreateTempDir(): DocumentFile {
        val root = resolveRootDoc() ?: throw IllegalStateException("$label is not mounted")
        return root.findFile(TMP_DIR_NAME)
            ?: root.createDirectory(TMP_DIR_NAME)
            ?: throw IllegalStateException("Cannot create $TMP_DIR_NAME")
    }

    fun listFiles(
        relPath: String,
        search: String = "",
        sortBy: String = "name",
        sortOrder: String = "asc",
        page: Int = 1,
        pageSize: Int = 100,
    ): JSONObject {
        val dir = resolvePath(relPath)
        if (!dir.isDirectory) throw IllegalArgumentException("Target path is not a directory")
        val cleanSegments = PathSanitizer.normalizeRelativePath(relPath)
        val cleanPrefix = cleanSegments.joinToString("/")
        val searchLower = search.trim().lowercase()

        val items = mutableListOf<FileEntryDto>()
        for (child in dir.listFiles()) {
            val name = child.name ?: continue
            if (name == TMP_DIR_NAME || name.startsWith(".pocketcloud_probe_")) continue
            if (searchLower.isNotEmpty() && !name.lowercase().contains(searchLower)) continue

            val isDir = child.isDirectory
            val entryRel = if (cleanPrefix.isEmpty()) name else "$cleanPrefix/$name"
            val modIso = Instant.ofEpochMilli(child.lastModified()).toString()
            items.add(
                FileEntryDto(
                    name = name,
                    relativePath = entryRel,
                    volumeKey = volumeKey,
                    isDir = isDir,
                    size = if (isDir) 0L else child.length(),
                    modifiedAt = modIso,
                    mimeCategory = categoryFor(name, isDir),
                )
            )
        }

        val mult = if (sortOrder == "desc") -1 else 1
        items.sortWith { a, b ->
            val dirCmp = (if (a.isDir) 0 else 1) - (if (b.isDir) 0 else 1)
            if (dirCmp != 0) dirCmp
            else when (sortBy) {
                "size" -> a.size.compareTo(b.size) * mult
                "modifiedAt" -> a.modifiedAt.compareTo(b.modifiedAt) * mult
                "type" -> a.mimeCategory.compareTo(b.mimeCategory) * mult
                else -> a.name.compareTo(b.name, ignoreCase = true) * mult
            }
        }

        val totalCount = items.size
        val safePage = page.coerceAtLeast(1)
        val safeSize = pageSize.coerceIn(1, 500)
        val from = ((safePage - 1) * safeSize).coerceAtMost(totalCount)
        val to = (from + safeSize).coerceAtMost(totalCount)
        val arr = org.json.JSONArray()
        for (item in items.subList(from, to)) {
            arr.put(item.toJson())
        }

        return JSONObject().apply {
            put("volumeKey", volumeKey)
            put("path", cleanPrefix)
            put("entries", arr)
            put("totalCount", totalCount)
            put("volumeStatus", probeStatus().status)
        }
    }

    fun createFolder(parentRelPath: String, rawName: String): JSONObject {
        val parent = resolvePath(parentRelPath)
        if (!parent.isDirectory) throw IllegalArgumentException("Parent is not a directory")
        val existing = parent.listFiles().mapNotNull { it.name }.toSet()
        val finalName = PathSanitizer.uniqueName(existing, PathSanitizer.sanitizeName(rawName, "New Folder"))
        parent.createDirectory(finalName) ?: throw IllegalStateException("Failed to create folder $finalName")
        val prefix = PathSanitizer.normalizeRelativePath(parentRelPath).joinToString("/")
        return JSONObject().apply {
            put("name", finalName)
            put("relativePath", if (prefix.isEmpty()) finalName else "$prefix/$finalName")
            put("volumeKey", volumeKey)
        }
    }

    fun renameEntry(relPath: String, rawNewName: String): JSONObject {
        val segments = PathSanitizer.normalizeRelativePath(relPath)
        if (segments.isEmpty()) throw IllegalArgumentException("Cannot rename volume root")
        val doc = resolvePath(relPath)
        val parentRel = segments.dropLast(1).joinToString("/")
        val parent = resolvePath(parentRel)
        val existing = parent.listFiles().mapNotNull { it.name }.toSet()
        val finalName = PathSanitizer.uniqueName(existing, PathSanitizer.sanitizeName(rawNewName))
        if (!doc.renameTo(finalName)) {
            throw IllegalStateException("SAF provider refused rename to $finalName")
        }
        return JSONObject().apply {
            put("oldPath", segments.joinToString("/"))
            put("newPath", if (parentRel.isEmpty()) finalName else "$parentRel/$finalName")
            put("name", finalName)
        }
    }

    fun moveEntry(sourceRelPath: String, targetDirRelPath: String): JSONObject {
        val srcSegments = PathSanitizer.normalizeRelativePath(sourceRelPath)
        if (srcSegments.isEmpty()) throw IllegalArgumentException("Cannot move volume root")
        val srcDoc = resolvePath(sourceRelPath)
        if (srcDoc.isDirectory) throw IllegalArgumentException("Moving folders is not supported on SAF; move files individually")
        val dstDir = resolvePath(targetDirRelPath)
        if (!dstDir.isDirectory) throw IllegalArgumentException("Target is not a directory")

        val existing = dstDir.listFiles().mapNotNull { it.name }.toSet()
        val finalName = PathSanitizer.uniqueName(existing, srcDoc.name ?: "moved.bin")
        val newFile = dstDir.createFile(srcDoc.type ?: "application/octet-stream", finalName)
            ?: throw IllegalStateException("Cannot create destination file")

        context.contentResolver.openInputStream(srcDoc.uri)?.use { input ->
            context.contentResolver.openOutputStream(newFile.uri)?.use { output ->
                input.copyTo(output, bufferSize = 64 * 1024)
            }
        } ?: throw IllegalStateException("Failed to copy file during move")

        srcDoc.delete()
        val dstPrefix = PathSanitizer.normalizeRelativePath(targetDirRelPath).joinToString("/")
        return JSONObject().apply {
            put("oldPath", srcSegments.joinToString("/"))
            put("newPath", if (dstPrefix.isEmpty()) finalName else "$dstPrefix/$finalName")
            put("name", finalName)
        }
    }

    fun deleteEntry(relPath: String): JSONObject {
        val segments = PathSanitizer.normalizeRelativePath(relPath)
        if (segments.isEmpty()) throw IllegalArgumentException("Cannot delete volume root")
        val doc = resolvePath(relPath)
        if (!doc.delete()) {
            throw IllegalStateException("Failed to delete $relPath")
        }
        return JSONObject().apply {
            put("deletedPath", segments.joinToString("/"))
        }
    }

    fun openFileInputStream(relPath: String): Pair<DocumentFile, InputStream> {
        val doc = resolvePath(relPath)
        if (doc.isDirectory) throw IllegalArgumentException("Cannot download a directory")
        val stream = context.contentResolver.openInputStream(doc.uri)
            ?: throw IllegalStateException("Cannot open input stream for $relPath")
        return Pair(doc, stream)
    }

    fun resolveDirectory(relPath: String): DocumentFile {
        val doc = resolvePath(relPath)
        if (!doc.isDirectory) throw IllegalArgumentException("Target is not a directory")
        return doc
    }

    fun openOutputStream(doc: DocumentFile, append: Boolean = false): OutputStream {
        val mode = if (append) "wa" else "w"
        return context.contentResolver.openOutputStream(doc.uri, mode)
            ?: throw IllegalStateException("Cannot open output stream")
    }
}
