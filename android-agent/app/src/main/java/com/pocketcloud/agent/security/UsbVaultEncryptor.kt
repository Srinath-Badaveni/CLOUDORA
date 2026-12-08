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
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Indexes unencrypted files added locally (e.g., via USB/MTP or phone file manager) inside the
 * Agent's granted SAF folders while keeping all original plaintext files and folders intact.
 * Generates blind-indexed metadata (`e2ee-v2`), wrapped FEKs, SHA-256 digests, encrypted
 * thumbnails, and local `PlainIndexStore` mappings so outbound reads encrypt on-the-fly without
 * duplicating or deleting the user's original files.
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
        val indexEntry: PlainIndexStore.PlainIndexEntry,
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

            val trackedPlainPaths = PlainIndexStore.loadTrackedPlainKeys(context)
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

                val batch = mutableListOf<PreparedVaultFile>()

                for (pending in plainFiles) {
                    if (!pending.doc.exists() || !pending.doc.canRead()) continue
                    if (!isFileStableForIngest(pending.doc)) {
                        Log.i(TAG, "Skipping file still being modified: ${pending.relPath}")
                        continue
                    }

                    val prepared = runCatching {
                        preparePlainVaultEntry(
                            context = context,
                            adapter = adapter,
                            volumeKey = volKey,
                            vrk = vrk,
                            vrkVersion = vrkVersion,
                            pending = pending,
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Failed preparing ${pending.relPath}: ${err.message}")
                        totalFailed++
                    }.getOrNull() ?: continue

                    batch.add(prepared)
                    if (batch.size >= 15) {
                        val (okCount, failCount) = commitBatch(
                            context = context,
                            httpClient = httpClient,
                            baseUrl = baseUrl,
                            creds = creds,
                            volumeKey = volKey,
                            batch = batch,
                        )
                        totalEncrypted += okCount
                        totalFailed += failCount
                        batch.clear()
                    }
                }

                if (batch.isNotEmpty()) {
                    val (okCount, failCount) = commitBatch(
                        context = context,
                        httpClient = httpClient,
                        baseUrl = baseUrl,
                        creds = creds,
                        volumeKey = volKey,
                        batch = batch,
                    )
                    totalEncrypted += okCount
                    totalFailed += failCount
                    batch.clear()
                }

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

    private fun preparePlainVaultEntry(
        context: Context,
        adapter: SafStorageAdapter,
        volumeKey: String,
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

        try {
            val vType = LocalVaultCrypto.categoryToVaultType(mimeCat)
            val vIdCandidate = LocalVaultCrypto.defaultVaultIdForType(vType)
            val vKeyEntry = LocalVaultCrypto.activeVaultKeys[vIdCandidate]
            val vUid = LocalVaultCrypto.activeUserId
            val hasV3Vault = vUid.isNotBlank() && vKeyEntry != null

            // Register as seekable e2ee-v2 matching TransferEngine's on-demand plain re-encryption
            val effectiveEncVer = LocalVaultCrypto.E2EE_VERSION_V2
            val vaultKeyVerForFile = if (hasV3Vault) vKeyEntry!!.second else vrkVersion
            val effectiveKeyVersion = if (hasV3Vault) vaultKeyVerForFile else vrkVersion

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

            // Capture and encrypt thumbnail while original plaintext remains untouched
            val encryptedThumb: String? = if (mimeCat == "image" || mimeCat == "video") {
                runCatching {
                    val (_, b64) = adapter.generateThumbnailBase64(pending.relPath, 240)
                    val thumbBytes = Base64.decode(b64, Base64.NO_WRAP)
                    LocalVaultCrypto.encryptThumbnail(vrk, thumbBytes, fileId)
                }.getOrNull()
            } else {
                null
            }

            // Stream plaintext once to measure exact byte count and SHA-256 integrity hash (no duplicate .clde write)
            val digest = MessageDigest.getInstance("SHA-256")
            var measuredBytes = 0L
            val buf = ByteArray(64 * 1024)
            context.contentResolver.openInputStream(pending.doc.uri)?.use { plainIn ->
                while (true) {
                    val n = plainIn.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        digest.update(buf, 0, n)
                        measuredBytes += n
                    }
                }
            } ?: throw IllegalStateException("Cannot read plaintext file ${pending.relPath}")

            val plainSha256Hex = digest.digest().joinToString("") { "%02x".format(it) }
            val finalPlainSize = measuredBytes.coerceAtLeast(plainSize)
            val v2Chunks = if (finalPlainSize <= 0L) 1L else (finalPlainSize + 1_048_575L) / 1_048_576L
            val expectedCipherSize = finalPlainSize + v2Chunks * 40L

            val vaultFileName = "$fileId.clde2"
            val parentId = if (pending.parentPath.isEmpty()) {
                "root"
            } else {
                LocalVaultCrypto.computeBlindIndex(vrk, pending.parentPath)
            }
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

            val chunkSz = LocalVaultCrypto.V2_PLAIN_CHUNK_SIZE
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
                if (plainSha256Hex.isNotBlank()) {
                    put("integrityHash", plainSha256Hex)
                }
                put("streamHeader", "")
                put("encryptedMeta", encryptedMeta)
                put("size", expectedCipherSize)
                put("plainSize", finalPlainSize)
                put("modifiedAt", modIso)
            }

            val indexEntry = PlainIndexStore.PlainIndexEntry(
                fileId = fileId,
                volumeKey = volumeKey,
                plainRelPath = pending.relPath,
                encryptionVersion = effectiveEncVer,
                keyVersion = effectiveKeyVersion,
                wrappedFek = wrappedFek,
                vaultId = effectiveVaultId,
                vaultKeyVersion = vaultKeyVerForFile,
                keyWrapNonce = keyWrapNonce,
                userId = vUid,
            )

            return PreparedVaultFile(
                payload = payload,
                indexEntry = indexEntry,
                entryId = fileId,
                encryptedThumb = encryptedThumb,
            )
        } finally {
            fek.fill(0)
        }
    }

    private fun commitBatch(
        context: Context,
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
        volumeKey: String,
        batch: List<PreparedVaultFile>,
    ): Pair<Int, Int> {
        return try {
            postE2eeBatch(httpClient, baseUrl, creds, volumeKey, batch.map { it.payload })

            // Record plain index mappings immediately after registration so files stay in original format
            // without being re-indexed on later scans and can be encrypted on-the-fly on outbound requests.
            PlainIndexStore.saveBatch(context, batch.map { it.indexEntry })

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

            if (!uploadedViaDrive) {
                for (item in batch) {
                    if (!item.encryptedThumb.isNullOrBlank()) {
                        runCatching {
                            postEncryptedThumbnail(httpClient, baseUrl, creds, volumeKey, item.entryId, item.encryptedThumb)
                        }
                    }
                }
            }
            Pair(batch.size, 0)
        } catch (err: Throwable) {
            Log.w(TAG, "Batch E2EE registration failed; original files untouched: ${err.message}")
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
}
