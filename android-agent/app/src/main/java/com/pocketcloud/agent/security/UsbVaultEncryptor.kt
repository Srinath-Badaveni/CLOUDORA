package com.pocketcloud.agent.security

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.pocketcloud.agent.network.GoogleDriveTransferHelper
import com.pocketcloud.agent.storage.SafStorageAdapter
import com.pocketcloud.agent.ui.AgentVaultSession
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatically encrypts unencrypted files copied locally (e.g., via USB/MTP or phone file manager)
 * inside the Agent's granted SAF folders into `.cloudora-vault/<entryId>.<clde3|clde2>`, registers
 * opaque blind-indexed folder & file records on the backend, uploads encrypted thumbnails,
 * and only then deletes the raw plaintext source files.
 */
object UsbVaultEncryptor {
    private const val TAG = "UsbVaultEncryptor"
    private const val VAULT_DIR_NAME = ".cloudora-vault"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val running = AtomicBoolean(false)

    private val SKIP_DIR_NAMES = setOf(
        ".cloudora-vault",
        ".cloudora-tmp",
        ".pocketcloud-tmp",
        "android",
        "autobackup",
        "lost.dir",
        "system volume information",
        "\$recycle.bin",
    )

    private val STANDARD_ANDROID_TOP_DIRS = setOf(
        "dcim",
        "pictures",
        "download",
        "downloads",
        "documents",
        "movies",
        "music",
        "alarms",
        "audiobooks",
        "notifications",
        "podcasts",
        "ringtones",
        "recordings",
        "android",
        "cloudora",
    )

    data class IngestSummary(
        val skippedLocked: Boolean = false,
        val skippedBusy: Boolean = false,
        val foldersSynced: Int = 0,
        val filesEncrypted: Int = 0,
        val filesFailed: Int = 0,
    )

    private data class PendingPlainFile(
        val doc: DocumentFile,
        val relPath: String,
        val parentPath: String,
        val name: String,
    )

    private data class PreparedVaultFile(
        val payload: JSONObject,
        val plainDoc: DocumentFile,
        val vaultDoc: DocumentFile,
        val parentPath: String,
        val entryId: String,
        val encryptedThumb: String?,
    )

    fun ingestAllVolumes(
        context: Context,
        credentialStore: CredentialStore,
        creds: PairedCredentials,
        adapters: Map<String, SafStorageAdapter>,
        httpClient: OkHttpClient,
        onlyVolumeKey: String? = null,
    ): IngestSummary {
        if (!running.compareAndSet(false, true)) {
            return IngestSummary(skippedBusy = true)
        }
        try {
            runCatching { credentialStore.loadV3Hierarchy() }
            val vrk = AgentVaultSession.vrk
                ?: LocalVaultCrypto.activeVrk
                ?: credentialStore.getRawVrk()?.also { LocalVaultCrypto.activeVrk = it }
            if (vrk == null || vrk.isEmpty()) {
                Log.i(TAG, "Vault keys locked; deferring USB E2EE ingest without sending plaintext names")
                return IngestSummary(skippedLocked = true)
            }
            val vrkVersion = credentialStore.getRawVrkVersion().coerceAtLeast(1)
            val baseUrl = creds.serverUrl.trim().trimEnd('/')
            if (baseUrl.isBlank()) return IngestSummary()

            val trackedPlainPaths = loadTrackedPlainPaths(context)
            val targets = if (onlyVolumeKey != null) {
                adapters.filterKeys { it == onlyVolumeKey }
            } else {
                adapters
            }

            var totalFolders = 0
            var totalEncrypted = 0
            var totalFailed = 0

            for ((volKey, adapter) in targets) {
                val rootDoc = adapter.resolveRootDoc() ?: continue
                if (!rootDoc.canWrite()) continue

                val dirPayloads = LinkedHashMap<String, JSONObject>()
                val plainFiles = mutableListOf<PendingPlainFile>()
                walkPlainTree(
                    rootDoc = rootDoc,
                    volumeKey = volKey,
                    vrk = vrk,
                    trackedPlainPaths = trackedPlainPaths,
                    dirPayloads = dirPayloads,
                    plainFiles = plainFiles,
                )

                // 1. Register the exact E2EE folder hierarchy top-down before uploading files
                if (dirPayloads.isNotEmpty()) {
                    val dirList = dirPayloads.values.toList()
                    for (chunk in dirList.chunked(150)) {
                        postE2eeBatch(httpClient, baseUrl, creds, volKey, chunk)
                    }
                    totalFolders += dirList.size
                }

                if (plainFiles.isEmpty()) {
                    adapter.invalidateCache()
                    continue
                }

                val tempDir = adapter.getOrCreateTempDir()
                val vaultDir = adapter.resolveDirectory(VAULT_DIR_NAME)
                val touchedParentDirs = LinkedHashSet<String>()
                val batch = mutableListOf<PreparedVaultFile>()

                for (pending in plainFiles) {
                    if (!pending.doc.exists() || !pending.doc.canRead()) continue
                    if (!isFileStableForIngest(pending.doc)) {
                        Log.i(TAG, "Skipping file still being modified: ${pending.relPath}")
                        continue
                    }

                    val prepared = runCatching {
                        encryptSingleFile(
                            context = context,
                            adapter = adapter,
                            tempDir = tempDir,
                            vaultDir = vaultDir,
                            vrk = vrk,
                            vrkVersion = vrkVersion,
                            pending = pending,
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Failed encrypting ${pending.relPath}: ${err.message}")
                        totalFailed++
                    }.getOrNull() ?: continue

                    batch.add(prepared)
                    if (batch.size >= 15) {
                        val (okCount, failCount) = commitAndCleanBatch(
                            httpClient = httpClient,
                            baseUrl = baseUrl,
                            creds = creds,
                            volumeKey = volKey,
                            batch = batch,
                            touchedParentDirs = touchedParentDirs,
                        )
                        totalEncrypted += okCount
                        totalFailed += failCount
                        batch.clear()
                    }
                }

                if (batch.isNotEmpty()) {
                    val (okCount, failCount) = commitAndCleanBatch(
                        httpClient = httpClient,
                        baseUrl = baseUrl,
                        creds = creds,
                        volumeKey = volKey,
                        batch = batch,
                        touchedParentDirs = touchedParentDirs,
                    )
                    totalEncrypted += okCount
                    totalFailed += failCount
                    batch.clear()
                }

                cleanupEmptiedDirectories(rootDoc, touchedParentDirs)
                adapter.invalidateCache()
            }

            if (totalFolders > 0 || totalEncrypted > 0 || totalFailed > 0) {
                Log.i(
                    TAG,
                    "USB E2EE ingest complete: folders=$totalFolders encrypted=$totalEncrypted failed=$totalFailed",
                )
            }
            return IngestSummary(
                foldersSynced = totalFolders,
                filesEncrypted = totalEncrypted,
                filesFailed = totalFailed,
            )
        } finally {
            running.set(false)
        }
    }

    private fun walkPlainTree(
        rootDoc: DocumentFile,
        volumeKey: String,
        vrk: ByteArray,
        trackedPlainPaths: Set<String>,
        dirPayloads: LinkedHashMap<String, JSONObject>,
        plainFiles: MutableList<PendingPlainFile>,
    ) {
        val queue = ArrayDeque<Pair<String, DocumentFile>>()
        queue.add("" to rootDoc)
        var dirsVisited = 0

        while (queue.isNotEmpty() && dirsVisited < 1_000 && plainFiles.size < 10_000) {
            val (prefix, dir) = queue.removeFirst()
            dirsVisited++

            for (child in dir.listFiles()) {
                val name = child.name ?: continue
                if (name.startsWith(".") || name.startsWith(".pocketcloud_probe_")) continue
                if (child.isDirectory) {
                    if (SKIP_DIR_NAMES.contains(name.lowercase())) continue
                    val relDir = if (prefix.isEmpty()) name else "$prefix/$name"
                    val parentPath = prefix
                    val entryId = LocalVaultCrypto.computeBlindIndex(vrk, relDir)
                    val parentId = if (parentPath.isEmpty()) {
                        "root"
                    } else {
                        LocalVaultCrypto.computeBlindIndex(vrk, parentPath)
                    }
                    val modIso = Instant.ofEpochMilli(
                        child.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                    ).toString()
                    val encMeta = LocalVaultCrypto.encryptMetadata(
                        vrk = vrk,
                        name = name,
                        relativePath = relDir,
                        parentPath = parentPath,
                        mimeCategory = "folder",
                        size = 0L,
                        modifiedAtIso = modIso,
                        entryId = entryId,
                    )
                    dirPayloads[entryId] = JSONObject().apply {
                        put("isDir", true)
                        put("entryId", entryId)
                        put("parentId", parentId)
                        put("encryptedMeta", encMeta)
                        put("modifiedAt", modIso)
                    }
                    queue.add(relDir to child)
                } else {
                    val lower = name.lowercase()
                    if (lower.endsWith(".clde") ||
                        lower.endsWith(".clde2") ||
                        lower.endsWith(".clde3") ||
                        lower.endsWith(".part") ||
                        lower.endsWith(".tmp") ||
                        lower.endsWith(".crdownload")
                    ) {
                        continue
                    }
                    val relFile = if (prefix.isEmpty()) name else "$prefix/$name"
                    if (trackedPlainPaths.contains("$volumeKey:$relFile")) {
                        continue
                    }
                    plainFiles.add(
                        PendingPlainFile(
                            doc = child,
                            relPath = relFile,
                            parentPath = prefix,
                            name = name,
                        )
                    )
                }
            }
        }
    }

    private fun isFileStableForIngest(doc: DocumentFile): Boolean {
        val modMs = doc.lastModified()
        val now = System.currentTimeMillis()
        if (modMs > 0L && now - modMs < 3_500L) {
            val s1 = doc.length()
            runCatching { Thread.sleep(300L) }
            val s2 = doc.length()
            if (s1 != s2 || (s1 == 0L && now - modMs < 2_500L)) {
                return false
            }
        }
        return true
    }

    private fun encryptSingleFile(
        context: Context,
        adapter: SafStorageAdapter,
        tempDir: DocumentFile,
        vaultDir: DocumentFile,
        vrk: ByteArray,
        vrkVersion: Int,
        pending: PendingPlainFile,
    ): PreparedVaultFile {
        val plainSize = pending.doc.length().coerceAtLeast(0L)
        val modIso = Instant.ofEpochMilli(
            pending.doc.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        ).toString()
        val mimeCat = SafStorageAdapter.categoryFor(pending.name, false)
        val fileId = LocalVaultCrypto.toB64Url(LocalVaultCrypto.randomBytes(16))
        val fek = LocalVaultCrypto.generateFileKey()
        var tempDoc: DocumentFile? = null

        try {
            val vType = LocalVaultCrypto.categoryToVaultType(mimeCat)
            val vIdCandidate = LocalVaultCrypto.defaultVaultIdForType(vType)
            val vKeyEntry = LocalVaultCrypto.activeVaultKeys[vIdCandidate]
            val vUid = LocalVaultCrypto.activeUserId
            val hasV3Vault = vUid.isNotBlank() && vKeyEntry != null

            val useV3 = hasV3Vault && mimeCat != "video"
            val vaultKeyVerForFile = if (hasV3Vault) vKeyEntry!!.second else vrkVersion
            val effectiveEncVer = if (useV3) LocalVaultCrypto.E2EE_VERSION_V3 else LocalVaultCrypto.E2EE_VERSION_V2
            val effectiveKeyVersion = if (useV3) vaultKeyVerForFile else vrkVersion

            val (wrappedFek, keyWrapNonce) = if (hasV3Vault) {
                LocalVaultCrypto.wrapFekWithVaultKey(
                    vaultKey = vKeyEntry!!.first,
                    fek = fek,
                    userId = vUid,
                    vaultId = vIdCandidate,
                    fileId = fileId,
                    keyVersion = vaultKeyVerForFile,
                    encryptionVersion = effectiveEncVer,
                )
            } else {
                LocalVaultCrypto.wrapFileKey(vrk, fek, fileId, vrkVersion) to ""
            }
            val effectiveVaultId = if (hasV3Vault) vIdCandidate else ""

            // Capture and encrypt thumbnail before removing plaintext USB source
            val encryptedThumb: String? = if (mimeCat == "image" || mimeCat == "video") {
                runCatching {
                    val (_, b64) = adapter.generateThumbnailBase64(pending.relPath, 240)
                    val thumbBytes = Base64.decode(b64, Base64.NO_WRAP)
                    LocalVaultCrypto.encryptThumbnail(vrk, thumbBytes, fileId)
                }.getOrNull()
            } else {
                null
            }

            val ext = if (useV3) "clde3" else "clde2"
            val vaultFileName = "$fileId.$ext"
            tempDoc = tempDir.createFile("application/octet-stream", "$vaultFileName.part")
                ?: throw IllegalStateException("Cannot create temp encrypted file for $vaultFileName")

            val streamOutcome = context.contentResolver.openInputStream(pending.doc.uri)?.use { plainIn ->
                adapter.openOutputStream(tempDoc, append = false).use { cipherOut ->
                    if (useV3) {
                        LocalVaultCrypto.encryptV3SecretStream(
                            fek = fek,
                            fileId = fileId,
                            keyVersion = effectiveKeyVersion,
                            plainIn = plainIn,
                            cipherOut = cipherOut,
                        )
                    } else {
                        LocalVaultCrypto.encryptV2ChunksWithDigest(
                            fek = fek,
                            fileId = fileId,
                            keyVersion = effectiveKeyVersion,
                            plainIn = plainIn,
                            cipherOut = cipherOut,
                        )
                    }
                }
            } ?: throw IllegalStateException("Cannot read plaintext file ${pending.relPath}")

            vaultDir.findFile(vaultFileName)?.delete()
            val vaultDoc = vaultDir.createFile("application/octet-stream", vaultFileName)
                ?: throw IllegalStateException("Cannot create vault file $vaultFileName")

            context.contentResolver.openInputStream(tempDoc.uri)?.use { inStream ->
                adapter.openOutputStream(vaultDoc, append = false).use { outStream ->
                    inStream.copyTo(outStream, bufferSize = 64 * 1024)
                    outStream.flush()
                }
            } ?: throw IllegalStateException("Cannot finalize ciphertext $vaultFileName")

            runCatching { tempDoc.delete() }
            tempDoc = null

            val writtenSize = vaultDoc.length()
            if (!vaultDoc.exists() || writtenSize <= 0L) {
                runCatching { vaultDoc.delete() }
                throw IllegalStateException("Encrypted vault file verification failed ($vaultFileName)")
            }

            val parentId = if (pending.parentPath.isEmpty()) {
                "root"
            } else {
                LocalVaultCrypto.computeBlindIndex(vrk, pending.parentPath)
            }
            val finalPlainSize = streamOutcome.plainBytes.coerceAtLeast(plainSize)
            val encryptedMeta = LocalVaultCrypto.encryptMetadata(
                vrk = vrk,
                name = pending.name,
                relativePath = pending.relPath,
                parentPath = pending.parentPath,
                mimeCategory = mimeCat,
                size = finalPlainSize,
                modifiedAtIso = modIso,
                entryId = fileId,
            )

            val chunkSz = if (useV3) LocalVaultCrypto.PLAIN_CHUNK_SIZE else LocalVaultCrypto.V2_PLAIN_CHUNK_SIZE
            val payload = JSONObject().apply {
                put("isDir", false)
                put("entryId", fileId)
                put("parentId", parentId)
                put("relativePath", "$VAULT_DIR_NAME/$vaultFileName")
                put("encryptionVersion", effectiveEncVer)
                put("keyVersion", effectiveKeyVersion)
                put("vaultKeyVersion", vaultKeyVerForFile)
                put("wrappedFek", wrappedFek)
                if (keyWrapNonce.isNotBlank()) put("keyWrapNonce", keyWrapNonce)
                if (effectiveVaultId.isNotBlank()) put("vaultId", effectiveVaultId)
                put("frameSize", chunkSz)
                put("chunkSize", chunkSz)
                if (streamOutcome.plainSha256Hex.isNotBlank()) {
                    put("integrityHash", streamOutcome.plainSha256Hex)
                }
                put("streamHeader", streamOutcome.streamHeaderB64)
                put("encryptedMeta", encryptedMeta)
                put("size", writtenSize)
                put("plainSize", finalPlainSize)
                put("modifiedAt", modIso)
            }

            return PreparedVaultFile(
                payload = payload,
                plainDoc = pending.doc,
                vaultDoc = vaultDoc,
                parentPath = pending.parentPath,
                entryId = fileId,
                encryptedThumb = encryptedThumb,
            )
        } catch (t: Throwable) {
            tempDoc?.let { runCatching { it.delete() } }
            throw t
        } finally {
            fek.fill(0)
        }
    }

    private fun commitAndCleanBatch(
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
        volumeKey: String,
        batch: List<PreparedVaultFile>,
        touchedParentDirs: LinkedHashSet<String>,
    ): Pair<Int, Int> {
        return try {
            postE2eeBatch(httpClient, baseUrl, creds, volumeKey, batch.map { it.payload })

            // Prefer uploading batch thumbnails as 1 encrypted pack to Google Drive (0 Mongo blob bytes)
            val thumbPairs = batch.mapNotNull { item ->
                val encThumb = item.encryptedThumb
                if (!encThumb.isNullOrBlank()) item.entryId to encThumb else null
            }
            val uploadedViaDrive = if (thumbPairs.isNotEmpty()) {
                runCatching {
                    GoogleDriveTransferHelper.uploadEncryptedThumbPackToDrive(
                        httpClient = httpClient,
                        baseUrl = baseUrl,
                        creds = creds,
                        volumeKey = volumeKey,
                        items = thumbPairs,
                    )
                }.getOrDefault(false)
            } else {
                true
            }

            var ok = 0
            for (item in batch) {
                if (!uploadedViaDrive && !item.encryptedThumb.isNullOrBlank()) {
                    runCatching {
                        postEncryptedThumbnail(httpClient, baseUrl, creds, volumeKey, item.entryId, item.encryptedThumb)
                    }
                }
                // Only remove the plaintext USB source after both ciphertext verification and server registration
                if (item.vaultDoc.exists() && item.vaultDoc.length() > 0L) {
                    runCatching { item.plainDoc.delete() }
                    if (item.parentPath.isNotEmpty()) {
                        addPathAndAncestors(item.parentPath, touchedParentDirs)
                    }
                }
                ok++
            }
            Pair(ok, 0)
        } catch (err: Throwable) {
            Log.w(TAG, "Batch E2EE registration failed; keeping plaintext USB source intact: ${err.message}")
            // Clean up unregistered vault blobs so space isn't wasted before next retry
            for (item in batch) {
                runCatching { item.vaultDoc.delete() }
            }
            Pair(0, batch.size)
        }
    }

    private fun postE2eeBatch(
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
        volumeKey: String,
        items: List<JSONObject>,
    ) {
        if (items.isEmpty()) return
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        val body = JSONObject().apply {
            put("deviceId", creds.deviceId)
            put("volumeKey", volumeKey)
            put("items", arr)
        }.toString().toRequestBody(JSON_MEDIA)

        val req = Request.Builder()
            .url("$baseUrl/api/files/e2ee/batch")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(body)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val raw = resp.body?.string() ?: "{}"
            if (!resp.isSuccessful) {
                val errMsg = runCatching { JSONObject(raw).optString("error") }.getOrNull()
                    ?.takeIf { it.isNotBlank() } ?: "HTTP ${resp.code}"
                throw IllegalStateException("E2EE batch registration failed: $errMsg")
            }
        }
    }

    private fun postEncryptedThumbnail(
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
        volumeKey: String,
        entryId: String,
        encryptedThumb: String,
    ) {
        val body = JSONObject().apply {
            put("deviceId", creds.deviceId)
            put("volumeKey", volumeKey)
            put("entryId", entryId)
            put("encryptedThumb", encryptedThumb)
        }.toString().toRequestBody(JSON_MEDIA)

        val req = Request.Builder()
            .url("$baseUrl/api/files/thumbnail")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(body)
            .build()

        httpClient.newCall(req).execute().use { /* best-effort */ }
    }

    private fun loadTrackedPlainPaths(context: Context): Set<String> {
        val f = File(context.filesDir, "cloudora_plain_index.json")
        if (!f.exists()) return emptySet()
        val root = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return emptySet()
        val result = HashSet<String>()
        val keys = root.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val obj = root.optJSONObject(k) ?: continue
            val vk = obj.optString("volumeKey", "").trim()
            val rel = obj.optString("plainRelPath", "").trim().trim('/')
            if (vk.isNotEmpty() && rel.isNotEmpty()) {
                result.add("$vk:$rel")
            }
        }
        return result
    }

    private fun addPathAndAncestors(relDir: String, out: MutableSet<String>) {
        val parts = relDir.split('/').filter { it.isNotBlank() }
        var acc = ""
        for (p in parts) {
            acc = if (acc.isEmpty()) p else "$acc/$p"
            out.add(acc)
        }
    }

    private fun cleanupEmptiedDirectories(rootDoc: DocumentFile, candidateDirs: Set<String>) {
        if (candidateDirs.isEmpty()) return
        val sorted = candidateDirs.sortedByDescending { it.count { ch -> ch == '/' } }
        for (relDir in sorted) {
            if (STANDARD_ANDROID_TOP_DIRS.contains(relDir.lowercase())) continue
            val dirDoc = resolveExistingDir(rootDoc, relDir) ?: continue
            if (dirDoc.isDirectory && dirDoc.listFiles().isEmpty()) {
                runCatching { dirDoc.delete() }
            }
        }
    }

    private fun resolveExistingDir(rootDoc: DocumentFile, relDir: String): DocumentFile? {
        var cur: DocumentFile? = rootDoc
        for (seg in relDir.split('/').filter { it.isNotBlank() }) {
            cur = cur?.findFile(seg) ?: return null
        }
        return cur
    }
}
