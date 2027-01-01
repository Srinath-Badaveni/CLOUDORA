package com.pocketcloud.agent.storage

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.system.Os
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.agent.security.CredentialStore
import com.pocketcloud.agent.security.PathSanitizer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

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
        private const val DIR_CACHE_TTL_MS = 45_000L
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

    private data class CachedDirList(val cachedAtMs: Long, val items: List<FileEntryDto>)
    private val dirCache = ConcurrentHashMap<String, CachedDirList>()
    private val pathDocCache = ConcurrentHashMap<String, DocumentFile>()
    private val vaultDocCache = ConcurrentHashMap<String, DocumentFile>()

    fun invalidateCache() {
        dirCache.clear()
        pathDocCache.clear()
        vaultDocCache.clear()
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

    private fun resolveLocalVaultFallbackDir(): File =
        File(context.filesDir, "cloudora-vault/$volumeKey").apply { mkdirs() }

    private fun resolvePath(relPath: String): DocumentFile {
        val segments = PathSanitizer.normalizeRelativePath(relPath)
        val cacheKey = segments.joinToString("/")
        pathDocCache[cacheKey]?.let { return it }
        if (pathDocCache.size > 4096) pathDocCache.clear()
        val root = resolveRootDoc() ?: throw IllegalStateException("$label is not mounted or accessible")
        var current = root
        if (segments.firstOrNull() == ".cloudora-vault") {
            val safVault = runCatching { root.findFile(".cloudora-vault") }.getOrNull()
            if (safVault != null && safVault.isDirectory) {
                current = safVault
            } else {
                var f = resolveLocalVaultFallbackDir()
                for (i in 1 until segments.size) {
                    f = File(f, segments[i])
                }
                if (!f.exists()) throw NoSuchElementException("Path not found: $relPath")
                val doc = DocumentFile.fromFile(f)
                pathDocCache[cacheKey] = doc
                return doc
            }
            for (i in 1 until segments.size) {
                current = current.findFile(segments[i]) ?: throw NoSuchElementException("Path not found: $relPath")
            }
            pathDocCache[cacheKey] = current
            return current
        }
        for (seg in segments) {
            current = current.findFile(seg) ?: throw NoSuchElementException("Path not found: $relPath")
        }
        pathDocCache[cacheKey] = current
        return current
    }

    fun getOrCreateTempDir(): DocumentFile {
        val root = resolveRootDoc() ?: throw IllegalStateException("$label is not mounted")
        val safTmp = runCatching {
            root.findFile(TMP_DIR_NAME)?.takeIf { it.isDirectory }
                ?: root.createDirectory(TMP_DIR_NAME)
        }.getOrNull()
        if (safTmp != null && safTmp.isDirectory) return safTmp
        val localCache = File(context.externalCacheDir ?: context.cacheDir, "pocketcloud-tmp/$volumeKey").apply {
            mkdirs()
        }
        return DocumentFile.fromFile(localCache)
    }

    fun listFiles(
        relPath: String,
        search: String = "",
        sortBy: String = "name",
        sortOrder: String = "asc",
        page: Int = 1,
        pageSize: Int = 100,
    ): JSONObject {
        val cleanSegments = PathSanitizer.normalizeRelativePath(relPath)
        val cleanPrefix = cleanSegments.joinToString("/")
        val searchLower = search.trim().lowercase()

        val cached = dirCache[cleanPrefix]
        val rawItems = if (cached != null && System.currentTimeMillis() - cached.cachedAtMs < DIR_CACHE_TTL_MS) {
            cached.items
        } else {
            val dir = resolvePath(relPath)
            if (!dir.isDirectory) throw IllegalArgumentException("Target path is not a directory")
            val fresh = mutableListOf<FileEntryDto>()
            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (name == TMP_DIR_NAME || name.startsWith(".pocketcloud_probe_")) continue
                val isDir = child.isDirectory
                val entryRel = if (cleanPrefix.isEmpty()) name else "$cleanPrefix/$name"
                val modIso = Instant.ofEpochMilli(child.lastModified()).toString()
                fresh.add(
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
            dirCache[cleanPrefix] = CachedDirList(System.currentTimeMillis(), fresh)
            fresh
        }

        val items = rawItems.filter { searchLower.isEmpty() || it.name.lowercase().contains(searchLower) }.toMutableList()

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
        val created = parent.createDirectory(finalName)
            ?: parent.findFile(finalName)?.takeIf { it.isDirectory }
            ?: throw IllegalStateException("Failed to create folder $finalName")
        invalidateCache()
        val prefix = PathSanitizer.normalizeRelativePath(parentRelPath).joinToString("/")
        val createdName = created.name ?: finalName
        return JSONObject().apply {
            put("name", createdName)
            put("relativePath", if (prefix.isEmpty()) createdName else "$prefix/$createdName")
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

    /**
     * Fast O(dirs + files) batch deletion: groups target files by parent folder so each folder
     * is resolved and listed via SAF once instead of repeating N segment walks.
     */
    fun deleteEntriesBatch(relPaths: List<String>): Int {
        if (relPaths.isEmpty()) return 0
        val root = resolveRootDoc() ?: return 0
        val dirCacheLocal = HashMap<String, DocumentFile?>()
        dirCacheLocal[""] = root
        val dirChildrenCache = HashMap<String, Map<String, DocumentFile>>()

        fun getDirChildren(dirPath: String): Map<String, DocumentFile> {
            dirChildrenCache[dirPath]?.let { return it }
            val dirDoc = dirCacheLocal.getOrPut(dirPath) {
                if (dirPath.isEmpty()) root
                else {
                    val parentPath = dirPath.substringBeforeLast('/', "")
                    val folderName = dirPath.substringAfterLast('/')
                    getDirChildren(parentPath)[folderName]?.takeIf { it.isDirectory }
                }
            } ?: return emptyMap()
            val map = HashMap<String, DocumentFile>()
            for (child in runCatching { dirDoc.listFiles() }.getOrDefault(emptyArray())) {
                val n = child.name ?: continue
                map[n] = child
            }
            dirChildrenCache[dirPath] = map
            return map
        }

        var deleted = 0
        for (raw in relPaths) {
            val segments = runCatching { PathSanitizer.normalizeRelativePath(raw) }.getOrNull() ?: continue
            if (segments.isEmpty()) continue
            val parentPath = if (segments.size == 1) "" else segments.dropLast(1).joinToString("/")
            val targetName = segments.last()
            val targetDoc = getDirChildren(parentPath)[targetName]
            if (targetDoc != null && runCatching { targetDoc.delete() }.getOrDefault(false)) {
                deleted++
            }
        }
        invalidateCache()
        return deleted
    }

    fun openFileInputStream(relPath: String): Pair<DocumentFile, InputStream> {
        var doc = resolvePath(relPath)
        if (doc.isDirectory) throw IllegalArgumentException("Cannot download a directory")
        val stream = runCatching { context.contentResolver.openInputStream(doc.uri) }.getOrNull() ?: run {
            val cacheKey = PathSanitizer.normalizeRelativePath(relPath).joinToString("/")
            pathDocCache.remove(cacheKey)
            doc = resolvePath(relPath)
            context.contentResolver.openInputStream(doc.uri)
        } ?: throw IllegalStateException("Cannot open input stream for $relPath")
        return Pair(doc, stream)
    }

    /**
     * Opens a seekable FileInputStream via ParcelFileDescriptor when supported by the SAF provider
     * (enabling O(1) FileChannel.position seeks), falling back to standard openInputStream otherwise.
     */
    fun openSeekableInputStream(relPath: String): Pair<DocumentFile, InputStream> {
        var doc = resolvePath(relPath)
        if (doc.isDirectory) throw IllegalArgumentException("Cannot download a directory")
        val pfd = runCatching { context.contentResolver.openFileDescriptor(doc.uri, "r") }.getOrNull()
        if (pfd != null) {
            return Pair(doc, android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd))
        }
        return openFileInputStream(relPath)
    }

    fun openVaultFileInputStream(fileId: String): Pair<DocumentFile, InputStream>? {
        val cached = vaultDocCache[fileId]
        if (cached != null) {
            val s = runCatching { context.contentResolver.openInputStream(cached.uri) }.getOrNull()
            if (s != null) return Pair(cached, s)
            vaultDocCache.remove(fileId)
        }
        val root = resolveRootDoc() ?: return null
        val safVault = runCatching { root.findFile(".cloudora-vault") }.getOrNull()
        val vaultDirs = buildList {
            if (safVault != null && safVault.isDirectory) add(safVault)
            add(DocumentFile.fromFile(resolveLocalVaultFallbackDir()))
        }
        var match: DocumentFile? = null
        for (vaultDir in vaultDirs) {
            for (f in vaultDir.listFiles()) {
                val n = f.name ?: continue
                if (f.isDirectory) continue
                val fid = n.substringBefore('.').substringBefore(' ')
                if (fid.isNotBlank()) vaultDocCache[fid] = f
                if (n == "$fileId.clde" || n.startsWith("$fileId.") || n.startsWith("$fileId ")) {
                    match = f
                }
            }
            if (match != null) break
        }
        val resolved = match ?: return null
        val stream = context.contentResolver.openInputStream(resolved.uri) ?: return null
        return Pair(resolved, stream)
    }

    fun resolveDirectory(relPath: String): DocumentFile {
        val root = resolveRootDoc() ?: throw IllegalStateException("$label is not mounted or accessible")
        val segments = PathSanitizer.normalizeRelativePath(relPath)
        if (segments.firstOrNull() == ".cloudora-vault") {
            val safVault = runCatching {
                root.findFile(".cloudora-vault")?.takeIf { it.isDirectory }
                    ?: root.createDirectory(".cloudora-vault")
                    ?: root.findFile(".cloudora-vault")?.takeIf { it.isDirectory }
            }.getOrNull()
            if (safVault == null || !safVault.isDirectory) {
                var dir = resolveLocalVaultFallbackDir()
                for (i in 1 until segments.size) {
                    dir = File(dir, segments[i]).apply { mkdirs() }
                }
                return DocumentFile.fromFile(dir)
            }
            var current: DocumentFile = safVault
            for (i in 1 until segments.size) {
                val seg = segments[i]
                val existing = current.findFile(seg)
                current = if (existing != null) {
                    if (!existing.isDirectory) throw IllegalArgumentException("Target is not a directory: $seg")
                    existing
                } else {
                    current.createDirectory(seg)
                        ?: current.findFile(seg)?.takeIf { it.isDirectory }
                        ?: throw IllegalStateException("Cannot create directory: $seg")
                }
            }
            return current
        }
        var current = root
        for (rawSeg in segments) {
            val seg = PathSanitizer.sanitizeName(rawSeg, "Folder")
            val existing = current.findFile(seg)
                ?: current.listFiles().firstOrNull { it.isDirectory && it.name.equals(seg, ignoreCase = true) }
            current = if (existing != null) {
                if (!existing.isDirectory) throw IllegalArgumentException("Target is not a directory: $seg")
                existing
            } else {
                current.createDirectory(seg)
                    ?: current.findFile(seg)?.takeIf { it.isDirectory }
                    ?: current.listFiles().firstOrNull { it.isDirectory && it.name.equals(seg, ignoreCase = true) }
                    ?: throw IllegalStateException("Cannot create directory: $seg")
            }
        }
        return current
    }

    fun openOutputStream(doc: DocumentFile, append: Boolean = false): OutputStream {
        if (append) {
            return context.contentResolver.openOutputStream(doc.uri, "wa")
                ?: throw IllegalStateException("Cannot open output stream")
        }
        return try {
            context.contentResolver.openOutputStream(doc.uri, "wt")
                ?: context.contentResolver.openOutputStream(doc.uri, "w")
                ?: throw IllegalStateException("Cannot open output stream")
        } catch (_: IllegalArgumentException) {
            context.contentResolver.openOutputStream(doc.uri, "w")
                ?: throw IllegalStateException("Cannot open output stream")
        }
    }

    fun scanAllEntries(maxDirs: Int = 300, maxFiles: Int = 10_000): List<FileEntryDto> {
        val root = resolveRootDoc() ?: return emptyList()
        val results = mutableListOf<FileEntryDto>()
        val queue = ArrayDeque<Pair<String, DocumentFile>>()
        queue.add("" to root)
        var dirsVisited = 0

        while (queue.isNotEmpty() && dirsVisited < maxDirs && results.size < maxFiles) {
            val (prefix, dir) = queue.removeFirst()
            dirsVisited++
            val dirItems = mutableListOf<FileEntryDto>()

            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (name == TMP_DIR_NAME || name.startsWith(".pocketcloud_probe_")) continue
                val isDir = child.isDirectory
                val rel = if (prefix.isEmpty()) name else "$prefix/$name"
                val modIso = Instant.ofEpochMilli(child.lastModified()).toString()
                val dto = FileEntryDto(
                    name = name,
                    relativePath = rel,
                    volumeKey = volumeKey,
                    isDir = isDir,
                    size = if (isDir) 0L else child.length(),
                    modifiedAt = modIso,
                    mimeCategory = categoryFor(name, isDir),
                )
                dirItems.add(dto)
                results.add(dto)
                if (isDir && dirsVisited + queue.size < maxDirs) {
                    queue.add(rel to child)
                }
                if (results.size >= maxFiles) break
            }
            dirCache[prefix] = CachedDirList(System.currentTimeMillis(), dirItems)
        }
        return results
    }

    /**
     * Generates raw JPEG thumbnail bytes directly from a resolved [DocumentFile] (avoiding O(N^2) SAF
     * directory traversal). If [preloadedImageBytes] is supplied for images, decodes from RAM with 0 extra disk opens.
     */
    fun generateThumbnailBytes(
        doc: DocumentFile,
        relPath: String,
        maxSize: Int = 240,
        preloadedImageBytes: ByteArray? = null,
    ): ByteArray {
        if (doc.isDirectory) throw IllegalArgumentException("Cannot thumbnail a directory")
        val name = doc.name ?: relPath.substringAfterLast('/')
        val cat = categoryFor(name, false)
        if (cat != "image" && cat != "video") {
            throw IllegalArgumentException("Unsupported thumbnail category: $cat")
        }

        val cacheDir = File(context.cacheDir, "thumbs").apply { if (!exists()) mkdirs() }
        val keyHash = MessageDigest.getInstance("SHA-256")
            .digest("$volumeKey:$relPath:${doc.lastModified()}:${maxSize}".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val thumbFile = File(cacheDir, "$keyHash.jpg")

        if (thumbFile.exists() && thumbFile.length() > 0) {
            return thumbFile.readBytes()
        }

        val bitmap: Bitmap = if (cat == "image") {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (preloadedImageBytes != null) {
                BitmapFactory.decodeByteArray(preloadedImageBytes, 0, preloadedImageBytes.size, opts)
            } else {
                context.contentResolver.openInputStream(doc.uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            }
            var inSample = 1
            while (opts.outWidth / inSample > maxSize * 2 || opts.outHeight / inSample > maxSize * 2) {
                inSample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
            val raw = if (preloadedImageBytes != null) {
                BitmapFactory.decodeByteArray(preloadedImageBytes, 0, preloadedImageBytes.size, decodeOpts)
            } else {
                context.contentResolver.openInputStream(doc.uri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                }
            } ?: throw IllegalStateException("Failed to decode image")
            scaleBitmap(raw, maxSize)
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, doc.uri)
                val frame = retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.frameAtTime
                    ?: throw IllegalStateException("Failed to extract video frame")
                scaleBitmap(frame, maxSize)
            } finally {
                runCatching { retriever.release() }
            }
        }

        val baos = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 72, baos)
        bitmap.recycle()
        val bytes = baos.toByteArray()
        runCatching { thumbFile.writeBytes(bytes) }
        return bytes
    }

    fun generateThumbnailBase64(relPath: String, maxSize: Int = 240): Pair<String, String> {
        val doc = resolvePath(relPath)
        val bytes = generateThumbnailBytes(doc, relPath, maxSize)
        val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
        return "image/jpeg" to b64
    }

    private fun scaleBitmap(src: Bitmap, maxSize: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxSize && h <= maxSize) return src
        val ratio = minOf(maxSize.toFloat() / w, maxSize.toFloat() / h)
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, nw, nh, true)
        if (scaled != src) src.recycle()
        return scaled
    }
}
