package com.pocketcloud.agent.security

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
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
    private const val FILE_BATCH_SIZE = 200
    private const val FOLDER_BATCH_SIZE = 500
    private val PREP_WORKERS = Runtime.getRuntime().availableProcessors().coerceIn(3, 4)
    private const val HASH_BUFFER_BYTES = 256 * 1024
    private const val INLINE_IMAGE_READ_LIMIT = 4L * 1024L * 1024L // Single-read images <= 4 MiB in RAM
    private const val FULL_VIDEO_CACHE_LIMIT = 12L * 1024L * 1024L // Cache full clip up to 12 MiB; larger videos upload 4+1 Head+Tail (~5 MiB)

    private val running = AtomicBoolean(false)
    // Serialized Lane-2 background executor so video_cache uploads never compete with each other on phone uplink
    private val videoCacheExecutor = Executors.newSingleThreadExecutor()
    private val livePlaybackActiveCount = java.util.concurrent.atomic.AtomicInteger(0)

    fun notifyLivePlaybackStart() {
        livePlaybackActiveCount.incrementAndGet()
    }

    fun notifyLivePlaybackEnd() {
        livePlaybackActiveCount.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
    }

    private fun waitForLivePlaybackYield(maxWaitMs: Long = 20_000L) {
        val start = System.currentTimeMillis()
        while (livePlaybackActiveCount.get() > 0 && System.currentTimeMillis() - start < maxWaitMs) {
            runCatching { Thread.sleep(250L) }.onFailure { return }
        }
    }

    private fun buildTinyBlurDataUrl(thumbBytes: ByteArray): String {
        if (thumbBytes.isEmpty()) return ""
        return runCatching {
            val bmp = BitmapFactory.decodeByteArray(thumbBytes, 0, thumbBytes.size) ?: return ""
            val targetW = 20
            val targetH = ((bmp.height * targetW.toFloat()) / bmp.width.coerceAtLeast(1)).toInt().coerceIn(8, 28)
            val scaled = Bitmap.createScaledBitmap(bmp, targetW, targetH, true)
            if (scaled !== bmp) bmp.recycle()
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, 42, out)
            scaled.recycle()
            "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }.getOrDefault("")
    }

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

    private data class VideoCacheTask(
        val doc: DocumentFile,
        val entryId: String,
        val keyVersion: Int,
        val plainSize: Long,
        val fekCopy: ByteArray,
    )

    private data class PreparedVaultFile(
        val payload: JSONObject,
        val indexEntry: PlainIndexStore.PlainIndexEntry,
        val entryId: String,
        val encryptedThumb: String?,
        val videoCacheTask: VideoCacheTask? = null,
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
            val videoCacheAllowed = checkAgentVideoCacheEnabled(httpClient, baseUrl, creds)
            val targets = if (onlyVolumeKey != null) {
                adapters.filterKeys { it == onlyVolumeKey }
            } else {
                adapters
            }

            var totalFolders = 0
            var totalEncrypted = 0
            var totalFailed = 0
            val folderBlindCache = ConcurrentHashMap<String, String>()
            val prepPool = Executors.newFixedThreadPool(PREP_WORKERS)
            val commitPool = Executors.newSingleThreadExecutor()

            try {
                LocalVaultCrypto.VrkBatchSubkeys(vrk).use { batchCrypto ->
                    for ((volKey, adapter) in targets) {
                        val rootDoc = adapter.resolveRootDoc() ?: continue
                        if (!rootDoc.canWrite()) continue

                        val dirPayloads = LinkedHashMap<String, JSONObject>()
                        val plainFiles = mutableListOf<PendingPlainFile>()
                        walkPlainTree(
                            rootDoc = rootDoc,
                            volumeKey = volKey,
                            batchCrypto = batchCrypto,
                            folderBlindCache = folderBlindCache,
                            trackedPlainPaths = trackedPlainPaths,
                            dirPayloads = dirPayloads,
                            plainFiles = plainFiles,
                        )

                        // 1. Register the exact E2EE folder hierarchy top-down before indexing files
                        if (dirPayloads.isNotEmpty()) {
                            val dirList = dirPayloads.values.toList()
                            for (chunk in dirList.chunked(FOLDER_BATCH_SIZE)) {
                                postE2eeBatch(httpClient, baseUrl, creds, volKey, chunk)
                            }
                            totalFolders += dirList.size
                        }

                        if (plainFiles.isEmpty()) {
                            adapter.invalidateCache()
                            continue
                        }

                        // Check stability across all newly pasted files in ONE single 300ms pause (O(1) instead of O(N))
                        val stablePending = filterStableFilesBatch(plainFiles)
                        var pendingCommit: Future<Pair<Int, Int>>? = null

                        for (slice in stablePending.chunked(FILE_BATCH_SIZE)) {
                            val futures = slice.map { pending ->
                                prepPool.submit(Callable<PreparedVaultFile?> {
                                    runCatching {
                                        preparePlainVaultEntry(
                                            context = context,
                                            adapter = adapter,
                                            volumeKey = volKey,
                                            batchCrypto = batchCrypto,
                                            folderBlindCache = folderBlindCache,
                                            vrkVersion = vrkVersion,
                                            pending = pending,
                                            includeVideoCache = videoCacheAllowed,
                                        )
                                    }.onFailure { err ->
                                        Log.w(TAG, "Failed preparing ${pending.relPath}: ${err.message}")
                                    }.getOrNull()
                                })
                            }
                            val batch = ArrayList<PreparedVaultFile>(slice.size)
                            for (fut in futures) {
                                val res = runCatching { fut.get() }.getOrNull()
                                if (res != null) {
                                    batch.add(res)
                                } else {
                                    totalFailed++
                                }
                            }
                            // Wait for prior batch upload only right before queuing the next upload (CPU + network overlap)
                            if (pendingCommit != null) {
                                val (okCount, failCount) = runCatching { pendingCommit.get() }.getOrElse { 0 to 0 }
                                totalEncrypted += okCount
                                totalFailed += failCount
                                pendingCommit = null
                            }
                            if (batch.isNotEmpty()) {
                                pendingCommit = commitPool.submit(Callable<Pair<Int, Int>> {
                                    commitBatch(
                                        context = context,
                                        httpClient = httpClient,
                                        baseUrl = baseUrl,
                                        creds = creds,
                                        volumeKey = volKey,
                                        batch = batch,
                                    )
                                })
                            }
                        }

                        if (pendingCommit != null) {
                            val (okCount, failCount) = runCatching { pendingCommit.get() }.getOrElse { 0 to 0 }
                            totalEncrypted += okCount
                            totalFailed += failCount
                        }

                        adapter.invalidateCache()
                    }
                }
            } finally {
                prepPool.shutdown()
                commitPool.shutdown()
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
        batchCrypto: LocalVaultCrypto.VrkBatchSubkeys,
        folderBlindCache: ConcurrentHashMap<String, String>,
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
                    val entryId = folderBlindCache.getOrPut(relDir) { batchCrypto.computeBlindIndex(relDir) }
                    val parentId = if (parentPath.isEmpty()) {
                        "root"
                    } else {
                        folderBlindCache.getOrPut(parentPath) { batchCrypto.computeBlindIndex(parentPath) }
                    }
                    val modIso = Instant.ofEpochMilli(
                        child.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                    ).toString()
                    val encMeta = batchCrypto.encryptMetadata(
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

    private fun filterStableFilesBatch(plainFiles: List<PendingPlainFile>): List<PendingPlainFile> {
        val now = System.currentTimeMillis()
        val recentInitialSizes = HashMap<String, Long>()
        val candidates = ArrayList<PendingPlainFile>(plainFiles.size)
        for (pending in plainFiles) {
            if (!pending.doc.exists() || !pending.doc.canRead()) continue
            val modMs = pending.doc.lastModified()
            if (modMs > 0L && now - modMs < 3_500L) {
                recentInitialSizes[pending.relPath] = pending.doc.length()
            }
            candidates.add(pending)
        }
        if (recentInitialSizes.isEmpty()) return candidates

        // Single 300ms pause across ALL newly pasted files instead of sleeping 300ms per file
        runCatching { Thread.sleep(300L) }
        val checkNow = System.currentTimeMillis()
        return candidates.filter { pending ->
            val initLen = recentInitialSizes[pending.relPath] ?: return@filter true
            val curLen = pending.doc.length()
            val modMs = pending.doc.lastModified()
            val stable = curLen == initLen && !(curLen == 0L && checkNow - modMs < 2_500L)
            if (!stable) {
                Log.i(TAG, "Skipping file still being modified: ${pending.relPath}")
            }
            stable
        }
    }

    private fun preparePlainVaultEntry(
        context: Context,
        adapter: SafStorageAdapter,
        volumeKey: String,
        batchCrypto: LocalVaultCrypto.VrkBatchSubkeys,
        folderBlindCache: ConcurrentHashMap<String, String>,
        vrkVersion: Int,
        pending: PendingPlainFile,
        includeVideoCache: Boolean,
    ): PreparedVaultFile {
        val plainSize = pending.doc.length().coerceAtLeast(0L)
        val modIso = Instant.ofEpochMilli(
            pending.doc.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        ).toString()
        val mimeCat = SafStorageAdapter.categoryFor(pending.name, false)
        val fileId = LocalVaultCrypto.toB64Url(LocalVaultCrypto.randomBytes(16))
        val fek = LocalVaultCrypto.generateFileKey()
        var videoTask: VideoCacheTask? = null

        try {
            val vType = LocalVaultCrypto.categoryToVaultType(mimeCat)
            val vIdCandidate = LocalVaultCrypto.defaultVaultIdForType(vType)
            val vKeyEntry = LocalVaultCrypto.activeVaultKeys[vIdCandidate]
            val vUid = LocalVaultCrypto.activeUserId
            val hasV3Vault = vUid.isNotBlank() && vKeyEntry != null

            // Follow full Vault Key Hierarchy (e2ee-v3 when V3 hierarchy is active) while preserving seekable 1 MiB chunk framing (streamHeader="")
            val effectiveEncVer = if (hasV3Vault) LocalVaultCrypto.E2EE_VERSION_V3 else LocalVaultCrypto.E2EE_VERSION_V2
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
                batchCrypto.wrapFileKey(fek, fileId, vrkVersion) to ""
            }
            val effectiveVaultId = if (hasV3Vault) vIdCandidate else ""

            // Single-read fast path: for images <= 4 MiB, read once into memory and reuse for BOTH SHA-256 and thumbnail
            val digest = MessageDigest.getInstance("SHA-256")
            var measuredBytes = 0L
            var preloadedImageBytes: ByteArray? = null

            if (mimeCat == "image" && plainSize in 1L..INLINE_IMAGE_READ_LIMIT) {
                val baos = ByteArrayOutputStream(plainSize.toInt().coerceAtLeast(1024))
                val buf = ByteArray(64 * 1024)
                context.contentResolver.openInputStream(pending.doc.uri)?.use { plainIn ->
                    while (true) {
                        val n = plainIn.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            digest.update(buf, 0, n)
                            baos.write(buf, 0, n)
                            measuredBytes += n
                        }
                    }
                } ?: throw IllegalStateException("Cannot read plaintext file ${pending.relPath}")
                preloadedImageBytes = baos.toByteArray()
            } else {
                val buf = ByteArray(HASH_BUFFER_BYTES)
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
            }

            var blurDataUrl = ""
            var exifTakenAt = ""
            var exifWidth = 0
            var exifHeight = 0
            var exifLat: Double? = null
            var exifLon: Double? = null
            if (mimeCat == "image" && preloadedImageBytes != null) {
                runCatching {
                    ByteArrayInputStream(preloadedImageBytes).use { bis ->
                        val exif = ExifInterface(bis)
                        exifWidth = exif.getAttributeInt(ExifInterface.TAG_IMAGE_WIDTH, 0)
                        exifHeight = exif.getAttributeInt(ExifInterface.TAG_IMAGE_LENGTH, 0)
                        val dtRaw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
                            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
                            ?: ""
                        if (dtRaw.length >= 19) {
                            // Convert "YYYY:MM:DD HH:MM:SS" -> ISO-8601 UTC string
                            val datePart = dtRaw.substring(0, 10).replace(':', '-')
                            val timePart = dtRaw.substring(11, 19)
                            exifTakenAt = "${datePart}T${timePart}Z"
                        }
                        val latLon = FloatArray(2)
                        if (exif.getLatLong(latLon)) {
                            exifLat = latLon[0].toDouble()
                            exifLon = latLon[1].toDouble()
                        }
                    }
                }
            }
            val encryptedThumb: String? = if (mimeCat == "image" || mimeCat == "video") {
                runCatching {
                    val thumbBytes = adapter.generateThumbnailBytes(
                        doc = pending.doc,
                        relPath = pending.relPath,
                        maxSize = 240,
                        preloadedImageBytes = preloadedImageBytes,
                    )
                    blurDataUrl = buildTinyBlurDataUrl(thumbBytes)
                    batchCrypto.encryptThumbnail(thumbBytes, fileId)
                }.getOrNull()
            } else {
                null
            }
            preloadedImageBytes = null

            val plainSha256Hex = LocalVaultCrypto.bytesToHexLower(digest.digest())
            val finalPlainSize = measuredBytes.coerceAtLeast(plainSize)
            val v2Chunks = if (finalPlainSize <= 0L) 1L else (finalPlainSize + 1_048_575L) / 1_048_576L
            val expectedCipherSize = finalPlainSize + v2Chunks * 40L

            val mediaKindStr = when (mimeCat) {
                "image" -> "photo"
                "video" -> "video"
                "document", "pdf", "text", "spreadsheet" -> "document"
                else -> "other"
            }
            val vaultFileName = "$fileId.clde2"
            val parentId = if (pending.parentPath.isEmpty()) {
                "root"
            } else {
                folderBlindCache.getOrPut(pending.parentPath) { batchCrypto.computeBlindIndex(pending.parentPath) }
            }
            val extraMetaObj = JSONObject().apply {
                if (blurDataUrl.isNotBlank()) put("blurDataUrl", blurDataUrl)
                if (exifTakenAt.isNotBlank()) put("takenAt", exifTakenAt)
                if (exifWidth > 0) put("width", exifWidth)
                if (exifHeight > 0) put("height", exifHeight)
                if (exifLat != null && exifLon != null) {
                    put("gpsLat", exifLat)
                    put("gpsLon", exifLon)
                }
            }
            val extraMeta = if (extraMetaObj.length() > 0) extraMetaObj else null
            val encryptedMeta = batchCrypto.encryptMetadata(
                name = pending.name,
                relativePath = pending.relPath,
                parentPath = pending.parentPath,
                mimeCategory = mimeCat,
                size = finalPlainSize,
                modifiedAtIso = modIso,
                entryId = fileId,
                extraMeta = extraMeta,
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
                put("mediaKind", mediaKindStr)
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

            if (includeVideoCache && mimeCat == "video" && finalPlainSize > 0L) {
                videoTask = VideoCacheTask(
                    doc = pending.doc,
                    entryId = fileId,
                    keyVersion = effectiveKeyVersion,
                    plainSize = finalPlainSize,
                    fekCopy = fek.copyOf(),
                )
            }

            return PreparedVaultFile(
                payload = payload,
                indexEntry = indexEntry,
                entryId = fileId,
                encryptedThumb = encryptedThumb,
                videoCacheTask = videoTask,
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
            // Upload packed thumbnail sprite directly to Google Drive FIRST so its byte coordinates
            // piggyback directly onto POST /api/files/e2ee/batch (eliminating the extra /thumbnail HTTP call).
            val thumbPairs = batch.mapNotNull { item ->
                val encThumb = item.encryptedThumb
                if (!encThumb.isNullOrBlank()) item.entryId to encThumb else null
            }
            val drivePack = if (thumbPairs.isNotEmpty()) {
                runCatching {
                    GoogleDriveTransferHelper.uploadThumbPackOnly(
                        httpClient = httpClient,
                        baseUrl = baseUrl,
                        creds = creds,
                        volumeKey = volumeKey,
                        items = thumbPairs,
                    )
                }.getOrNull()
            } else {
                null
            }

            if (drivePack != null) {
                for (item in batch) {
                    val coords = drivePack.offsets[item.entryId] ?: continue
                    item.payload.put("driveThumbAccountId", drivePack.driveAccountId)
                    item.payload.put("thumbPackDriveId", drivePack.thumbPackDriveId)
                    item.payload.put("thumbOffset", coords.first)
                    item.payload.put("thumbLength", coords.second)
                }
            }

            postE2eeBatch(
                httpClient = httpClient,
                baseUrl = baseUrl,
                creds = creds,
                volumeKey = volumeKey,
                items = batch.map { it.payload },
                thumbPack = drivePack,
            )

            // Record plain index mappings immediately after registration so files stay in original format
            // without being re-indexed on later scans and can be encrypted on-the-fly on outbound requests.
            PlainIndexStore.saveBatch(context, batch.map { it.indexEntry })

            // Lane 2: offload heavy video_cache chunk encryption/uploads to background workers so Lane-1 batches finish fast
            val appCtx = context.applicationContext
            for (item in batch) {
                val task = item.videoCacheTask ?: continue
                videoCacheExecutor.execute {
                    try {
                        waitForLivePlaybackYield()
                        uploadVideoCacheForAgentFile(appCtx, httpClient, baseUrl, creds, volumeKey, task)
                    } catch (err: Throwable) {
                        Log.w(TAG, "Video cache upload skipped/failed for ${task.entryId}: ${err.message}")
                    } finally {
                        runCatching { task.fekCopy.fill(0) }
                    }
                }
            }

            // Single fallback batch call to Mongo if Google Drive is not configured
            if (drivePack == null && thumbPairs.isNotEmpty()) {
                val fallbackOk = runCatching {
                    postEncryptedThumbnailBatch(httpClient, baseUrl, creds, volumeKey, thumbPairs)
                }.getOrDefault(false)
                if (!fallbackOk) {
                    for ((eid, encT) in thumbPairs) {
                        runCatching {
                            postEncryptedThumbnail(httpClient, baseUrl, creds, volumeKey, eid, encT)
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
        thumbPack: GoogleDriveTransferHelper.ThumbPackUploadResult? = null,
    ) {
        if (items.isEmpty()) return
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        val bodyStr = JSONObject().apply {
            put("deviceId", creds.deviceId)
            put("volumeKey", volumeKey)
            put("items", arr)
            if (thumbPack != null) {
                put(
                    "thumbPack",
                    JSONObject().apply {
                        put("driveAccountId", thumbPack.driveAccountId)
                        put("thumbPackDriveId", thumbPack.thumbPackDriveId)
                        put("packSize", thumbPack.packSize)
                    }
                )
            }
        }.toString()

        var lastErr: Throwable? = null
        for (attempt in 1..3) {
            val req = Request.Builder()
                .url("$baseUrl/api/files/e2ee/batch")
                .header("x-device-id", creds.deviceId)
                .header("x-device-token", creds.deviceToken)
                .post(bodyStr.toRequestBody(JSON_MEDIA))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                if (resp.isSuccessful) return
                if ((resp.code == 429 || resp.code in 500..599) && attempt < 3) {
                    val retrySec = resp.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 30L) ?: (attempt * 2L)
                    lastErr = IllegalStateException("E2EE batch registration failed: HTTP ${resp.code}")
                    runCatching { Thread.sleep(retrySec * 1000L) }
                } else {
                    val errMsg = runCatching { JSONObject(raw).optString("error") }.getOrNull()
                        ?.takeIf { it.isNotBlank() } ?: "HTTP ${resp.code}"
                    throw IllegalStateException("E2EE batch registration failed: $errMsg")
                }
            }
        }
        throw lastErr ?: IllegalStateException("E2EE batch registration failed")
    }

    private fun postEncryptedThumbnailBatch(
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
        volumeKey: String,
        items: List<Pair<String, String>>,
    ): Boolean {
        if (items.isEmpty()) return true
        val arr = JSONArray()
        for ((entryId, encThumb) in items) {
            arr.put(
                JSONObject().apply {
                    put("entryId", entryId)
                    put("encryptedThumb", encThumb)
                }
            )
        }
        val body = JSONObject().apply {
            put("deviceId", creds.deviceId)
            put("volumeKey", volumeKey)
            put("thumbItems", arr)
        }.toString().toRequestBody(JSON_MEDIA)

        val req = Request.Builder()
            .url("$baseUrl/api/files/thumbnail")
            .header("x-device-id", creds.deviceId)
            .header("x-device-token", creds.deviceToken)
            .post(body)
            .build()

        httpClient.newCall(req).execute().use { resp ->
            return resp.isSuccessful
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

    private fun checkAgentVideoCacheEnabled(
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
    ): Boolean {
        return runCatching {
            val req = Request.Builder()
                .url("$baseUrl/api/transfers/agent/video-cache/status")
                .header("x-device-id", creds.deviceId)
                .header("x-device-token", creds.deviceToken)
                .get()
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@runCatching false
                val j = JSONObject(resp.body?.string() ?: "{}")
                j.optBoolean("enabled", false) && j.optBoolean("videoCacheAllowed", false)
            }
        }.getOrDefault(false)
    }

    private fun uploadVideoCacheForAgentFile(
        context: Context,
        httpClient: OkHttpClient,
        baseUrl: String,
        creds: PairedCredentials,
        volumeKey: String,
        task: VideoCacheTask,
    ) {
        try {
            val chunkPlain = LocalVaultCrypto.V2_PLAIN_CHUNK_SIZE
            val totalChunks = ((task.plainSize + chunkPlain - 1L) / chunkPlain).toInt().coerceAtLeast(1)
            val cacheFull = task.plainSize <= FULL_VIDEO_CACHE_LIMIT
            val buf = ByteArray(chunkPlain)
            val bundleItems = mutableListOf<Pair<Int, ByteArray>>()
            var headCount = 0
            var tailIdx = -1

            context.contentResolver.openInputStream(task.doc.uri)?.use { input ->
                var cIdx = 0
                while (true) {
                    var readTotal = 0
                    while (readTotal < buf.size) {
                        val n = input.read(buf, readTotal, buf.size - readTotal)
                        if (n < 0) break
                        readTotal += n
                    }
                    if (readTotal <= 0) break
                    if (cacheFull || cIdx < 4 || cIdx == totalChunks - 1) {
                        val ct = LocalVaultCrypto.encryptV2Chunk(
                            fek = task.fekCopy,
                            fileId = task.entryId,
                            keyVersion = task.keyVersion,
                            chunkIndex = cIdx,
                            plain = buf,
                            plainLen = readTotal,
                        )
                        bundleItems.add(cIdx to ct)
                        if (cacheFull || cIdx < 4) headCount++ else tailIdx = cIdx
                    }
                    cIdx++
                }
            }
            if (bundleItems.isEmpty()) return

            val htBaos = ByteArrayOutputStream()
            val dos = java.io.DataOutputStream(htBaos)
            dos.writeInt(bundleItems.size)
            for ((idx, bytes) in bundleItems) {
                dos.writeInt(idx)
                dos.writeInt(bytes.size)
                dos.write(bytes)
            }
            dos.flush()
            val htBytes = htBaos.toByteArray()
            // Yield phone upload bandwidth to any active photo/video retrieval before starting network PUT
            waitForLivePlaybackYield()

            val initBody = JSONObject().apply {
                put("deviceId", creds.deviceId)
                put("volumeKey", volumeKey)
                put("fileId", task.entryId)
                put("headTailSize", htBytes.size)
            }.toString().toRequestBody(JSON_MEDIA)
            val initReq = Request.Builder()
                .url("$baseUrl/api/transfers/agent/video-cache/headtail-init")
                .header("x-device-id", creds.deviceId)
                .header("x-device-token", creds.deviceToken)
                .post(initBody)
                .build()
            val initJson = httpClient.newCall(initReq).execute().use { resp ->
                val raw = resp.body?.string() ?: "{}"
                val j = JSONObject(raw)
                if (!resp.isSuccessful) throw IllegalStateException(j.optString("error", "Video cache init failed (${resp.code})"))
                j
            }
            if (initJson.optBoolean("alreadyExists", false)) return

            val provider = initJson.optString("provider", "")
            val isPartial = !cacheFull
            if (provider == "gdrive") {
                val sessionUri = initJson.optString("sessionUri", "").ifBlank { initJson.optString("uploadUrl", "") }
                val accId = initJson.optString("accountId", "")
                var driveFileId = initJson.optString("driveFileId", "")
                if (sessionUri.isBlank() || accId.isBlank()) return
                val tot = htBytes.size
                val putReq = Request.Builder()
                    .url(sessionUri)
                    .header("Content-Type", "application/octet-stream")
                    .apply { if (tot > 0) header("Content-Range", "bytes 0-${tot - 1}/$tot") }
                    .put(htBytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                val uploadedId = httpClient.newCall(putReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Drive video cache PUT failed (${resp.code})")
                    JSONObject(resp.body?.string() ?: "{}").optString("id", "")
                }
                if (uploadedId.isNotBlank()) driveFileId = uploadedId
                if (driveFileId.isBlank()) throw IllegalStateException("Missing Drive fileId for video cache")

                val compBody = JSONObject().apply {
                    put("deviceId", creds.deviceId)
                    put("volumeKey", volumeKey)
                    put("fileId", task.entryId)
                    put("provider", "gdrive")
                    put("driveAccountId", accId)
                    put("driveFileId", driveFileId)
                    put("headSize", htBytes.size)
                    put("headChunkCount", headCount)
                    put("tailChunkIndex", tailIdx)
                    put("isPreview", false)
                    put("isPartialPreview", isPartial)
                }.toString().toRequestBody(JSON_MEDIA)
                val compReq = Request.Builder()
                    .url("$baseUrl/api/transfers/agent/video-cache/headtail-complete")
                    .header("x-device-id", creds.deviceId)
                    .header("x-device-token", creds.deviceToken)
                    .post(compBody)
                    .build()
                httpClient.newCall(compReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Drive video cache complete failed (${resp.code})")
                }
            } else {
                val headKey = initJson.optString("headKey", "")
                val putUrl = initJson.optString("uploadUrl", "")
                if (putUrl.isBlank() || headKey.isBlank()) return
                val putReq = Request.Builder()
                    .url(putUrl)
                    .put(htBytes.toRequestBody("application/octet-stream".toMediaType()))
                    .build()
                httpClient.newCall(putReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("S3 video cache PUT failed (${resp.code})")
                }
                val compBody = JSONObject().apply {
                    put("deviceId", creds.deviceId)
                    put("volumeKey", volumeKey)
                    put("fileId", task.entryId)
                    put("provider", provider.ifBlank { "b2_emergency" })
                    put("headKey", headKey)
                    put("headSize", htBytes.size)
                    put("headChunkCount", headCount)
                    put("tailChunkIndex", tailIdx)
                    put("isPreview", false)
                    put("isPartialPreview", isPartial)
                }.toString().toRequestBody(JSON_MEDIA)
                val compReq = Request.Builder()
                    .url("$baseUrl/api/transfers/agent/video-cache/headtail-complete")
                    .header("x-device-id", creds.deviceId)
                    .header("x-device-token", creds.deviceToken)
                    .post(compBody)
                    .build()
                httpClient.newCall(compReq).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("S3 video cache complete failed (${resp.code})")
                }
            }
        } finally {
            task.fekCopy.fill(0)
        }
    }
}
