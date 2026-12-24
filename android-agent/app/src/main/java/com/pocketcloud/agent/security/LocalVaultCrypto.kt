package com.pocketcloud.agent.security

import android.util.Base64
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import com.goterl.lazysodium.interfaces.AEAD
import com.goterl.lazysodium.interfaces.Box
import com.goterl.lazysodium.interfaces.GenericHash
import com.goterl.lazysodium.interfaces.PwHash
import com.goterl.lazysodium.interfaces.SecretStream
import com.goterl.lazysodium.interfaces.Sign
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

object LocalVaultCrypto {
    private val sodium = LazySodiumAndroid(SodiumAndroid())
    private val rng = SecureRandom()

    const val PLAIN_CHUNK_SIZE = 4 * 1024 * 1024
    const val V2_PLAIN_CHUNK_SIZE = 1024 * 1024
    const val E2EE_VERSION_V1 = "e2ee-v1"
    const val E2EE_VERSION_V2 = "e2ee-v2"
    const val E2EE_VERSION_V3 = "e2ee-v3"

    @Volatile
    var activeVrk: ByteArray? = null

    @Volatile
    var activeArk: ByteArray? = null

    @Volatile
    var activeArkVersion: Int = 1

    @Volatile
    var activeUserId: String = ""

    val activeVaultKeys = ConcurrentHashMap<String, Pair<ByteArray, Int>>()

    fun clearHierarchyMemory() {
        activeVrk?.fill(0)
        activeVrk = null
        activeArk?.fill(0)
        activeArk = null
        activeVaultKeys.values.forEach { it.first.fill(0) }
        activeVaultKeys.clear()
        activeUserId = ""
    }

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { rng.nextBytes(it) }

    fun toB64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun fromB64Url(str: String): ByteArray =
        Base64.decode(str, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun deriveSubkey(vrk: ByteArray, subkeyId: Long, context8: String): ByteArray {
        val out = ByteArray(32)
        val ctx = context8.toByteArray(Charsets.UTF_8)
        sodium.cryptoKdfDeriveFromKey(out, out.size, subkeyId, ctx, vrk)
        return out
    }

    private fun aeadEncrypt(key: ByteArray, plaintext: ByteArray, aad: String): String {
        val nonce = ByteArray(AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES).also { rng.nextBytes(it) }
        val ct = ByteArray(plaintext.size + AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val ctLen = longArrayOf(0L)
        val adBytes = aad.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
            ct,
            ctLen,
            plaintext,
            plaintext.size.toLong(),
            adBytes,
            adBytes.size.toLong(),
            null,
            nonce,
            key,
        )
        check(ok) { "AEAD encryption failed" }
        val packed = ByteArray(nonce.size + ctLen[0].toInt())
        System.arraycopy(nonce, 0, packed, 0, nonce.size)
        System.arraycopy(ct, 0, packed, nonce.size, ctLen[0].toInt())
        return toB64Url(packed)
    }

    internal fun aeadDecrypt(key: ByteArray, packedB64: String, aad: String): ByteArray {
        val packed = fromB64Url(packedB64)
        val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
        require(packed.size > npub + AEAD.XCHACHA20POLY1305_IETF_ABYTES) { "Ciphertext too short" }
        val nonce = packed.copyOfRange(0, npub)
        val ct = packed.copyOfRange(npub, packed.size)
        val pt = ByteArray(ct.size - AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val ptLen = longArrayOf(0L)
        val adBytes = aad.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
            pt,
            ptLen,
            null,
            ct,
            ct.size.toLong(),
            adBytes,
            adBytes.size.toLong(),
            nonce,
            key,
        )
        check(ok) { "AEAD decryption failed" }
        return pt.copyOf(ptLen[0].toInt())
    }

    private fun derivePassphraseKey(passphrase: String, salt: ByteArray): ByteArray {
        val key = ByteArray(32)
        val passBytes = passphrase.trim().toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoPwHash(
            key,
            key.size,
            passBytes,
            passBytes.size,
            salt,
            PwHash.OPSLIMIT_INTERACTIVE,
            PwHash.MEMLIMIT_INTERACTIVE,
            PwHash.Alg.PWHASH_ALG_ARGON2ID13,
        )
        check(ok) { "Argon2id key derivation failed" }
        return key
    }

    fun unlockWithRecovery(recoveryPhrase: String, saltB64: String, wrappedVrk: String): ByteArray {
        val key = derivePassphraseKey(recoveryPhrase, fromB64Url(saltB64))
        return try {
            aeadDecrypt(key, wrappedVrk, "recovery:$saltB64")
        } finally {
            key.fill(0)
        }
    }

    fun wrapVrkWithLocalPassphrase(vrk: ByteArray, localPassphrase: String): Pair<String, String> {
        val salt = ByteArray(PwHash.SALTBYTES).also { rng.nextBytes(it) }
        val saltB64 = toB64Url(salt)
        val key = derivePassphraseKey(localPassphrase, salt)
        return try {
            saltB64 to aeadEncrypt(key, vrk, "local-vault:$saltB64")
        } finally {
            key.fill(0)
        }
    }

    fun unwrapVrkWithLocalPassphrase(localPassphrase: String, saltB64: String, wrappedVrk: String): ByteArray {
        val key = derivePassphraseKey(localPassphrase, fromB64Url(saltB64))
        return try {
            aeadDecrypt(key, wrappedVrk, "local-vault:$saltB64")
        } finally {
            key.fill(0)
        }
    }

    fun decryptMetadata(vrk: ByteArray, packedB64: String, entryId: String): JSONObject {
        val metaKey = deriveSubkey(vrk, 1L, "CLDRMETA")
        return try {
            val pt = aeadDecrypt(metaKey, packedB64, "meta:$entryId")
            JSONObject(String(pt, Charsets.UTF_8))
        } finally {
            metaKey.fill(0)
        }
    }

    fun decryptFileStream(
        vrk: ByteArray?,
        wrappedFekB64: String,
        streamHeaderB64: String,
        fileId: String,
        keyVersion: Int,
        cipherIn: InputStream,
        plainOut: OutputStream,
        vaultId: String = "",
        keyWrapNonce: String = "",
        vaultKeyVersion: Int = keyVersion,
        userIdHint: String = "",
        encryptionVersion: String = E2EE_VERSION_V1,
    ) {
        val fek = resolveEntryFek(
            vrk = vrk,
            wrappedFekB64 = wrappedFekB64,
            fileId = fileId,
            keyVersion = keyVersion,
            encryptionVersion = encryptionVersion,
            vaultId = vaultId,
            keyWrapNonce = keyWrapNonce,
            vaultKeyVersion = vaultKeyVersion,
            userIdHint = userIdHint,
        )
        try {
            val header = fromB64Url(streamHeaderB64)
            require(header.size == SecretStream.HEADERBYTES) { "Invalid secretstream header" }
            val state = SecretStream.State()
            check(sodium.cryptoSecretStreamInitPull(state, header, fek)) { "SecretStream init failed" }

            val maxCipherChunk = PLAIN_CHUNK_SIZE + SecretStream.ABYTES
            val buf = ByteArray(maxCipherChunk)
            var chunkIdx = 0
            var finalized = false

            while (true) {
                var readTotal = 0
                while (readTotal < buf.size) {
                    val n = cipherIn.read(buf, readTotal, buf.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal <= 0) break
                val slice = if (readTotal == buf.size) buf else buf.copyOf(readTotal)
                val plain = ByteArray(readTotal - SecretStream.ABYTES)
                val plainLen = longArrayOf(0L)
                val tag = ByteArray(1)
                val ad = "chunk:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
                val ok = sodium.cryptoSecretStreamPull(
                    state,
                    plain,
                    plainLen,
                    tag,
                    slice,
                    readTotal.toLong(),
                    ad,
                    ad.size.toLong(),
                )
                check(ok) { "Authentication failed on chunk $chunkIdx" }
                plainOut.write(plain, 0, plainLen[0].toInt())
                if (tag[0] == SecretStream.TAG_FINAL) {
                    finalized = true
                }
                chunkIdx++
            }
            check(finalized) { "Truncated ciphertext: missing TAG_FINAL" }
        } finally {
            fek.fill(0)
        }
    }

    fun decryptV2FileStream(
        vrk: ByteArray?,
        wrappedFekB64: String,
        fileId: String,
        keyVersion: Int,
        cipherIn: InputStream,
        plainOut: OutputStream,
        vaultId: String = "",
        keyWrapNonce: String = "",
        vaultKeyVersion: Int = keyVersion,
        userIdHint: String = "",
        encryptionVersion: String = E2EE_VERSION_V2,
    ) {
        val fek = resolveEntryFek(
            vrk = vrk,
            wrappedFekB64 = wrappedFekB64,
            fileId = fileId,
            keyVersion = keyVersion,
            encryptionVersion = encryptionVersion,
            vaultId = vaultId,
            keyWrapNonce = keyWrapNonce,
            vaultKeyVersion = vaultKeyVersion,
            userIdHint = userIdHint,
        )
        try {
            decryptV2WithFekToStream(
                fek = fek,
                fileId = fileId,
                keyVersion = keyVersion,
                cipherIn = cipherIn,
                plainOut = plainOut,
                fallbackKeyVersion = vaultKeyVersion,
            )
        } finally {
            fek.fill(0)
        }
    }

    fun decryptV2WithFekToStream(
        fek: ByteArray,
        fileId: String,
        keyVersion: Int,
        cipherIn: InputStream,
        plainOut: OutputStream,
        fallbackKeyVersion: Int = keyVersion,
    ) {
        val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
        val overhead = npub + AEAD.XCHACHA20POLY1305_IETF_ABYTES
        val maxCipherChunk = (1024 * 1024) + overhead
        val buf = ByteArray(maxCipherChunk)
        val versionCandidates = listOf(keyVersion, fallbackKeyVersion, 1).distinct()
        var activeVer = keyVersion
        var chunkIdx = 0
        while (true) {
            var readTotal = 0
            while (readTotal < buf.size) {
                val n = cipherIn.read(buf, readTotal, buf.size - readTotal)
                if (n < 0) break
                readTotal += n
            }
            if (readTotal <= 0) break
            require(readTotal >= overhead) { "Corrupt v2 chunk $chunkIdx ($readTotal bytes)" }
            val nonce = buf.copyOfRange(0, npub)
            val ct = buf.copyOfRange(npub, readTotal)
            val plain = ByteArray(ct.size - AEAD.XCHACHA20POLY1305_IETF_ABYTES)
            val plainLen = longArrayOf(0L)
            var ok = false
            val tryVersions = if (chunkIdx == 0) versionCandidates else listOf(activeVer)
            for (vTry in tryVersions) {
                val ad = "v2:$fileId:v$vTry:$chunkIdx".toByteArray(Charsets.UTF_8)
                if (sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
                        plain,
                        plainLen,
                        null,
                        ct,
                        ct.size.toLong(),
                        ad,
                        ad.size.toLong(),
                        nonce,
                        fek,
                    )
                ) {
                    activeVer = vTry
                    ok = true
                    break
                }
            }
            check(ok) { "Authentication failed on v2 chunk $chunkIdx" }
            plainOut.write(plain, 0, plainLen[0].toInt())
            chunkIdx++
        }
    }

    fun encryptV2FileStream(
        vrk: ByteArray?,
        wrappedFekB64: String,
        fileId: String,
        keyVersion: Int,
        plainIn: InputStream,
        cipherOut: OutputStream,
        vaultId: String = "",
        keyWrapNonce: String = "",
        vaultKeyVersion: Int = keyVersion,
        userIdHint: String = "",
        encryptionVersion: String = E2EE_VERSION_V2,
    ) {
        val fek = resolveEntryFek(
            vrk = vrk,
            wrappedFekB64 = wrappedFekB64,
            fileId = fileId,
            keyVersion = keyVersion,
            encryptionVersion = encryptionVersion,
            vaultId = vaultId,
            keyWrapNonce = keyWrapNonce,
            vaultKeyVersion = vaultKeyVersion,
            userIdHint = userIdHint,
        )
        try {
            val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
            val abytes = AEAD.XCHACHA20POLY1305_IETF_ABYTES
            val buf = ByteArray(1024 * 1024)
            var chunkIdx = 0
            while (true) {
                var readTotal = 0
                while (readTotal < buf.size) {
                    val n = plainIn.read(buf, readTotal, buf.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                if (readTotal <= 0 && chunkIdx > 0) break
                val nonce = ByteArray(npub).also { rng.nextBytes(it) }
                val ct = ByteArray(readTotal + abytes)
                val ctLen = longArrayOf(0L)
                val ad = "v2:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
                val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
                    ct,
                    ctLen,
                    buf,
                    readTotal.toLong(),
                    ad,
                    ad.size.toLong(),
                    null,
                    nonce,
                    fek,
                )
                check(ok) { "v2 chunk $chunkIdx encryption failed" }
                cipherOut.write(nonce)
                cipherOut.write(ct, 0, ctLen[0].toInt())
                chunkIdx++
            }
            cipherOut.flush()
        } finally {
            fek.fill(0)
        }
    }

    /**
     * Zero-temp streaming e2ee-v2 encryptor wrapping a plaintext [InputStream].
     * Holds a single 1 MiB chunk in RAM and supports fast chunk-stride [skip] without
     * materializing a duplicate `.clde2` file on disk before uploading.
     */
    class V2StreamingEncryptInputStream(
        private val plainIn: InputStream,
        fekRaw: ByteArray,
        private val fileId: String,
        private val keyVersion: Int,
        private val knownPlainTotal: Long = -1L,
    ) : InputStream() {
        private val fek = fekRaw.copyOf()
        private val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
        private val abytes = AEAD.XCHACHA20POLY1305_IETF_ABYTES
        private val plainBuf = ByteArray(V2_PLAIN_CHUNK_SIZE)
        private val cipherBuf = ByteArray(npub + V2_PLAIN_CHUNK_SIZE + abytes)
        private var cipherPos = 0
        private var cipherLen = 0
        private var chunkIdx = 0
        private var plainConsumed = 0L
        private var eof = false
        private var closed = false

        private fun fillNextChunk(): Boolean {
            if (eof) return false
            var readTotal = 0
            while (readTotal < plainBuf.size) {
                val n = plainIn.read(plainBuf, readTotal, plainBuf.size - readTotal)
                if (n < 0) break
                readTotal += n
            }
            if (readTotal <= 0 && chunkIdx > 0) {
                eof = true
                return false
            }
            if (readTotal > 0) plainConsumed += readTotal
            val nonce = ByteArray(npub).also { rng.nextBytes(it) }
            val ct = ByteArray(readTotal + abytes)
            val ctLen = longArrayOf(0L)
            val ad = "v2:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
            val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
                ct,
                ctLen,
                plainBuf,
                readTotal.toLong(),
                ad,
                ad.size.toLong(),
                null,
                nonce,
                fek,
            )
            check(ok) { "v2 streaming chunk $chunkIdx encryption failed" }
            val ctInt = ctLen[0].toInt()
            System.arraycopy(nonce, 0, cipherBuf, 0, npub)
            System.arraycopy(ct, 0, cipherBuf, npub, ctInt)
            cipherPos = 0
            cipherLen = npub + ctInt
            chunkIdx++
            if (readTotal < plainBuf.size) {
                eof = true
            }
            return true
        }

        override fun read(): Int {
            val one = ByteArray(1)
            val n = read(one, 0, 1)
            return if (n <= 0) -1 else (one[0].toInt() and 0xFF)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed || len <= 0) return if (len == 0) 0 else -1
            if (cipherPos >= cipherLen) {
                if (!fillNextChunk()) return -1
            }
            var copied = 0
            while (copied < len) {
                if (cipherPos >= cipherLen) {
                    if (!fillNextChunk()) break
                }
                val avail = cipherLen - cipherPos
                val take = minOf(len - copied, avail)
                System.arraycopy(cipherBuf, cipherPos, b, off + copied, take)
                cipherPos += take
                copied += take
            }
            return if (copied == 0) -1 else copied
        }

        override fun skip(n: Long): Long {
            if (closed || n <= 0L) return 0L
            var skipped = 0L
            val cipherStride = V2_PLAIN_CHUNK_SIZE.toLong() + npub + abytes
            // Consume buffered ciphertext first
            if (cipherPos < cipherLen) {
                val avail = (cipherLen - cipherPos).toLong()
                val take = minOf(n, avail)
                cipherPos += take.toInt()
                skipped += take
            }
            // Fast-skip whole 1 MiB plaintext chunks without invoking AEAD crypto
            if (plainIn is java.io.FileInputStream && n - skipped >= cipherStride && !eof) {
                val maxChunksBySize = if (knownPlainTotal >= 0L) {
                    ((knownPlainTotal - plainConsumed).coerceAtLeast(0L) - 1L).coerceAtLeast(0L) / V2_PLAIN_CHUNK_SIZE.toLong()
                } else {
                    Long.MAX_VALUE
                }
                val wantedChunks = (n - skipped) / cipherStride
                val chunks = minOf(wantedChunks, maxChunksBySize)
                if (chunks > 0L) {
                    val pSkip = chunks * V2_PLAIN_CHUNK_SIZE.toLong()
                    plainIn.channel.position(plainIn.channel.position() + pSkip)
                    plainConsumed += pSkip
                    chunkIdx += chunks.toInt()
                    skipped += chunks * cipherStride
                }
            }
            while (n - skipped >= cipherStride && !eof) {
                val plainRemaining = if (knownPlainTotal >= 0L) (knownPlainTotal - plainConsumed).coerceAtLeast(0L) else -1L
                if (plainRemaining in 0L..V2_PLAIN_CHUNK_SIZE.toLong()) break
                var pSkip = V2_PLAIN_CHUNK_SIZE.toLong()
                while (pSkip > 0L) {
                    val s = plainIn.skip(pSkip)
                    if (s > 0L) {
                        pSkip -= s
                        plainConsumed += s
                    } else {
                        val r = plainIn.read(plainBuf, 0, minOf(plainBuf.size.toLong(), pSkip).toInt())
                        if (r < 0) {
                            eof = true
                            break
                        }
                        pSkip -= r
                        plainConsumed += r
                    }
                }
                if (pSkip > 0L) break
                chunkIdx++
                skipped += cipherStride
            }
            // Consume remaining sub-chunk delta via normal read
            if (skipped < n && !eof) {
                val remBuf = ByteArray(minOf(64 * 1024L, n - skipped).toInt())
                while (skipped < n) {
                    val want = minOf(remBuf.size.toLong(), n - skipped).toInt()
                    val r = read(remBuf, 0, want)
                    if (r <= 0) break
                    skipped += r
                }
            }
            return skipped
        }

        override fun close() {
            if (!closed) {
                closed = true
                fek.fill(0)
                plainBuf.fill(0)
                cipherBuf.fill(0)
                runCatching { plainIn.close() }
            }
        }
    }

    fun openV2EncryptingStreamWithFek(
        fek: ByteArray,
        fileId: String,
        keyVersion: Int,
        plainIn: InputStream,
        knownPlainTotal: Long = -1L,
    ): V2StreamingEncryptInputStream = V2StreamingEncryptInputStream(
        plainIn = plainIn,
        fekRaw = fek,
        fileId = fileId,
        keyVersion = keyVersion,
        knownPlainTotal = knownPlainTotal,
    )

    fun openV2EncryptingStream(
        vrk: ByteArray?,
        wrappedFekB64: String,
        fileId: String,
        keyVersion: Int,
        plainIn: InputStream,
        knownPlainTotal: Long = -1L,
        vaultId: String = "",
        keyWrapNonce: String = "",
        vaultKeyVersion: Int = keyVersion,
        userIdHint: String = "",
        encryptionVersion: String = E2EE_VERSION_V2,
    ): V2StreamingEncryptInputStream {
        val fek = resolveEntryFek(
            vrk = vrk,
            wrappedFekB64 = wrappedFekB64,
            fileId = fileId,
            keyVersion = keyVersion,
            encryptionVersion = encryptionVersion,
            vaultId = vaultId,
            keyWrapNonce = keyWrapNonce,
            vaultKeyVersion = vaultKeyVersion,
            userIdHint = userIdHint,
        )
        return try {
            V2StreamingEncryptInputStream(
                plainIn = plainIn,
                fekRaw = fek,
                fileId = fileId,
                keyVersion = keyVersion,
                knownPlainTotal = knownPlainTotal,
            )
        } finally {
            fek.fill(0)
        }
    }

    data class BoxKeyPair(val publicKey: ByteArray, val secretKey: ByteArray, val publicKeyB64: String)

    fun generateBoxKeyPair(): BoxKeyPair {
        val pub = ByteArray(Box.PUBLICKEYBYTES)
        val priv = ByteArray(Box.SECRETKEYBYTES)
        check(sodium.cryptoBoxKeypair(pub, priv)) { "Failed to generate X25519 keypair" }
        return BoxKeyPair(pub, priv, toB64Url(pub))
    }

    fun deriveTransitKey(
        agentPriv: ByteArray,
        agentPub: ByteArray,
        clientPubB64: String,
    ): ByteArray {
        val clientPub = fromB64Url(clientPubB64)
        require(clientPub.size == Box.PUBLICKEYBYTES) { "Invalid client public key" }
        val shared = ByteArray(Box.BEFORENMBYTES)
        check(sodium.cryptoBoxBeforeNm(shared, clientPub, agentPriv)) { "ECDH key agreement failed" }
        val contextBytes = ByteArray(shared.size + clientPub.size + agentPub.size)
        System.arraycopy(shared, 0, contextBytes, 0, shared.size)
        System.arraycopy(clientPub, 0, contextBytes, shared.size, clientPub.size)
        System.arraycopy(agentPub, 0, contextBytes, shared.size + clientPub.size, agentPub.size)
        shared.fill(0)
        val out = ByteArray(32)
        val domain = "CLDR_TX1".toByteArray(Charsets.UTF_8)
        check(sodium.cryptoGenericHash(out, out.size, contextBytes, contextBytes.size.toLong(), domain, domain.size)) {
            "Transit key derivation failed"
        }
        contextBytes.fill(0)
        return out
    }

    fun decryptSealedKeyPayload(transitKey: ByteArray, sealedKeyB64: String, fileId: String): JSONObject {
        val plain = aeadDecrypt(transitKey, sealedKeyB64, "seal:$fileId")
        return JSONObject(String(plain, Charsets.UTF_8))
    }

    fun encryptTransitChunk(transitKey: ByteArray, plain: ByteArray, plainLen: Int, aad: String): ByteArray {
        val nonce = ByteArray(AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES).also { rng.nextBytes(it) }
        val ct = ByteArray(plainLen + AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val ctLen = longArrayOf(0L)
        val adBytes = aad.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
            ct,
            ctLen,
            plain,
            plainLen.toLong(),
            adBytes,
            adBytes.size.toLong(),
            null,
            nonce,
            transitKey,
        )
        check(ok) { "Transit chunk encryption failed" }
        val out = ByteArray(nonce.size + ctLen[0].toInt())
        System.arraycopy(nonce, 0, out, 0, nonce.size)
        System.arraycopy(ct, 0, out, nonce.size, ctLen[0].toInt())
        return out
    }

    fun decryptCldeWithFekToStream(
        fek: ByteArray,
        streamHeaderB64: String,
        fileId: String,
        keyVersion: Int,
        cipherIn: InputStream,
        plainOut: OutputStream,
    ) {
        val header = fromB64Url(streamHeaderB64)
        require(header.size == SecretStream.HEADERBYTES) { "Invalid secretstream header" }
        val state = SecretStream.State()
        check(sodium.cryptoSecretStreamInitPull(state, header, fek)) { "SecretStream init failed" }

        val maxCipherChunk = PLAIN_CHUNK_SIZE + SecretStream.ABYTES
        val buf = ByteArray(maxCipherChunk)
        var chunkIdx = 0
        var finalized = false

        while (true) {
            var readTotal = 0
            while (readTotal < buf.size) {
                val n = cipherIn.read(buf, readTotal, buf.size - readTotal)
                if (n < 0) break
                readTotal += n
            }
            if (readTotal <= 0) break
            val slice = if (readTotal == buf.size) buf else buf.copyOf(readTotal)
            val plain = ByteArray(readTotal - SecretStream.ABYTES)
            val plainLen = longArrayOf(0L)
            val tag = ByteArray(1)
            val ad = "chunk:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
            val ok = sodium.cryptoSecretStreamPull(
                state,
                plain,
                plainLen,
                tag,
                slice,
                readTotal.toLong(),
                ad,
                ad.size.toLong(),
            )
            check(ok) { "Authentication failed on chunk $chunkIdx" }
            plainOut.write(plain, 0, plainLen[0].toInt())
            if (tag[0] == SecretStream.TAG_FINAL) {
                finalized = true
            }
            chunkIdx++
        }
        check(finalized) { "Truncated ciphertext: missing TAG_FINAL" }
    }

    fun generateSignPublicKeyB64(): String {
        val pub = ByteArray(Sign.PUBLICKEYBYTES)
        val priv = ByteArray(Sign.SECRETKEYBYTES)
        check(sodium.cryptoSignKeypair(pub, priv)) { "Failed to generate Ed25519 signing keypair" }
        priv.fill(0)
        return toB64Url(pub)
    }

    fun buildKeyWrapAad(
        purpose: String,
        userId: String,
        vaultId: String,
        fileId: String,
        keyVersion: Int,
        encryptionVersion: String = E2EE_VERSION_V3,
    ): String = listOf(
        "v3",
        purpose,
        "u:$userId",
        "v:$vaultId",
        "f:$fileId",
        "kv:$keyVersion",
        "fmt:$encryptionVersion",
    ).joinToString("|")

    fun aeadWrapWithNonce(wrappingKey: ByteArray, plaintextKey: ByteArray, aad: String): Pair<String, String> {
        val nonce = randomBytes(AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES)
        val ct = ByteArray(plaintextKey.size + AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val ctLen = longArrayOf(0L)
        val adBytes = aad.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
            ct,
            ctLen,
            plaintextKey,
            plaintextKey.size.toLong(),
            adBytes,
            adBytes.size.toLong(),
            null,
            nonce,
            wrappingKey,
        )
        check(ok) { "Key wrap AEAD encryption failed" }
        return toB64Url(ct.copyOf(ctLen[0].toInt())) to toB64Url(nonce)
    }

    fun aeadUnwrapWithNonce(
        wrappingKey: ByteArray,
        wrappedKeyB64: String,
        nonceB64: String,
        aad: String,
    ): ByteArray {
        val nonce = fromB64Url(nonceB64)
        require(nonce.size == AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES) { "Invalid key-wrap nonce length" }
        val ct = fromB64Url(wrappedKeyB64)
        require(ct.size > AEAD.XCHACHA20POLY1305_IETF_ABYTES) { "Wrapped key ciphertext too short" }
        val pt = ByteArray(ct.size - AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val ptLen = longArrayOf(0L)
        val adBytes = aad.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
            pt,
            ptLen,
            null,
            ct,
            ct.size.toLong(),
            adBytes,
            adBytes.size.toLong(),
            nonce,
            wrappingKey,
        )
        check(ok) { "Key unwrap AEAD authentication failed" }
        return pt.copyOf(ptLen[0].toInt())
    }

    fun unwrapVaultKeyWithArk(
        ark: ByteArray,
        wrappedVaultKey: String,
        wrappingNonce: String,
        userId: String,
        vaultId: String,
        keyVersion: Int,
    ): ByteArray {
        val aad = buildKeyWrapAad("vault-wrap", userId, vaultId, vaultId, keyVersion, E2EE_VERSION_V3)
        return aeadUnwrapWithNonce(ark, wrappedVaultKey, wrappingNonce, aad)
    }

    fun unwrapFekWithVaultKey(
        vaultKey: ByteArray,
        wrappedFileKey: String,
        keyWrapNonce: String,
        userId: String,
        vaultId: String,
        fileId: String,
        keyVersion: Int,
        encryptionVersion: String = E2EE_VERSION_V3,
    ): ByteArray {
        val aad = buildKeyWrapAad("fek-wrap", userId, vaultId, fileId, keyVersion, encryptionVersion)
        return aeadUnwrapWithNonce(vaultKey, wrappedFileKey, keyWrapNonce, aad)
    }

    fun resolveEntryFek(
        vrk: ByteArray?,
        wrappedFekB64: String,
        fileId: String,
        keyVersion: Int,
        encryptionVersion: String = E2EE_VERSION_V1,
        vaultId: String = "",
        keyWrapNonce: String = "",
        vaultKeyVersion: Int = keyVersion,
        userIdHint: String = "",
    ): ByteArray {
        if (vaultId.isNotBlank() && keyWrapNonce.isNotBlank()) {
            val vEntry = activeVaultKeys[vaultId]
            val uid = activeUserId.ifBlank { userIdHint }
            if (vEntry != null && uid.isNotBlank()) {
                val primaryFmt = encryptionVersion.ifBlank { E2EE_VERSION_V3 }
                val fallbackFmt = if (primaryFmt == E2EE_VERSION_V3) E2EE_VERSION_V2 else E2EE_VERSION_V3
                val verCandidates = listOf(vaultKeyVersion, keyVersion, 1).distinct()
                for (vTry in verCandidates) {
                    for (fmtTry in listOf(primaryFmt, fallbackFmt)) {
                        try {
                            return unwrapFekWithVaultKey(
                                vaultKey = vEntry.first,
                                wrappedFileKey = wrappedFekB64,
                                keyWrapNonce = keyWrapNonce,
                                userId = uid,
                                vaultId = vaultId,
                                fileId = fileId,
                                keyVersion = vTry,
                                encryptionVersion = fmtTry,
                            )
                        } catch (_: Throwable) {
                            // Try next candidate
                        }
                    }
                }
            }
        }
        val effectiveVrk = vrk ?: activeVrk
            ?: throw IllegalStateException("Cloudora encryption keys are locked")
        val wrapKey = deriveSubkey(effectiveVrk, 4L, "CLDRFEKW")
        return try {
            val vrkVers = listOf(keyVersion, vaultKeyVersion, 1).distinct()
            var lastErr: Throwable? = null
            for (vTry in vrkVers) {
                try {
                    return aeadDecrypt(wrapKey, wrappedFekB64, "fek:$fileId:v$vTry")
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
            throw lastErr ?: IllegalStateException("Key unwrap AEAD authentication failed")
        } finally {
            wrapKey.fill(0)
        }
    }

    /**
     * Derives the X25519 + Blake2b-256 device sync key matching Web `wrapV3SyncEnvelopeForDevice`:
     * context = sharedSecret || recipientBoxPub (myBoxPub) || senderBoxPub.
     */
    fun deriveSyncEnvelopeKey(
        myBoxPriv: ByteArray,
        myBoxPub: ByteArray,
        senderBoxPubB64: String,
    ): ByteArray {
        val senderPub = fromB64Url(senderBoxPubB64)
        require(senderPub.size == Box.PUBLICKEYBYTES) { "Invalid sender public key" }
        val shared = ByteArray(Box.BEFORENMBYTES)
        check(sodium.cryptoBoxBeforeNm(shared, senderPub, myBoxPriv)) { "ECDH key agreement failed" }
        val contextBytes = ByteArray(shared.size + myBoxPub.size + senderPub.size)
        System.arraycopy(shared, 0, contextBytes, 0, shared.size)
        System.arraycopy(myBoxPub, 0, contextBytes, shared.size, myBoxPub.size)
        System.arraycopy(senderPub, 0, contextBytes, shared.size + myBoxPub.size, senderPub.size)
        shared.fill(0)
        val out = ByteArray(32)
        val domain = "CLDR_TX1".toByteArray(Charsets.UTF_8)
        check(sodium.cryptoGenericHash(out, out.size, contextBytes, contextBytes.size.toLong(), domain, domain.size)) {
            "Sync envelope key derivation failed"
        }
        contextBytes.fill(0)
        return out
    }

    fun decryptDeviceSyncPayload(
        envelopeJson: String,
        myBoxPriv: ByteArray,
        myBoxPub: ByteArray,
        myDeviceId: String,
    ): JSONObject {
        val env = JSONObject(envelopeJson)
        val senderDeviceId = env.getString("senderDeviceId")
        val senderBoxPub = env.getString("senderBoxPublicKey")
        val arkVersion = env.optInt("arkVersion", 1)
        val cipherB64 = env.getString("ciphertext")
        val myBoxPubB64 = toB64Url(myBoxPub)
        val aad = "v3-dev-env:$myDeviceId:$senderDeviceId:$arkVersion:$myBoxPubB64:$senderBoxPub"
        val syncKey = deriveSyncEnvelopeKey(myBoxPriv, myBoxPub, senderBoxPub)
        return try {
            val pt = aeadDecrypt(syncKey, cipherB64, aad)
            val json = JSONObject(String(pt, Charsets.UTF_8))
            pt.fill(0)
            json
        } finally {
            syncKey.fill(0)
        }
    }

    fun unlockMasterRsaLock(
        masterPassword: String,
        userId: String,
        masterLock: JSONObject,
    ): JSONObject {
        val saltB64 = masterLock.getString("masterRsaPrivSalt")
        val salt = fromB64Url(saltB64)
        val kdf = masterLock.optJSONObject("kdfParameters")
        val opsLimit = kdf?.optLong("opsLimit", PwHash.OPSLIMIT_INTERACTIVE.toLong()) ?: PwHash.OPSLIMIT_INTERACTIVE.toLong()
        val memLimit = kdf?.optLong("memLimit", PwHash.MEMLIMIT_INTERACTIVE.toLong()) ?: PwHash.MEMLIMIT_INTERACTIVE.toLong()
        val arkVer = masterLock.optInt("arkVersion", 1)
        val kdfKey = ByteArray(32)
        val passBytes = masterPassword.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoPwHash(
            kdfKey,
            kdfKey.size,
            passBytes,
            passBytes.size,
            salt,
            opsLimit,
            com.sun.jna.NativeLong(memLimit),
            PwHash.Alg.PWHASH_ALG_ARGON2ID13,
        )
        check(ok) { "Argon2id key derivation failed" }
        var pkcs8Bytes: ByteArray? = null
        var ewkRaw: ByteArray? = null
        return try {
            val aad = buildKeyWrapAad("master-rsa-priv", userId, "salt:$saltB64", "master-rsa", arkVer, E2EE_VERSION_V3)
            pkcs8Bytes = aeadUnwrapWithNonce(
                kdfKey,
                masterLock.getString("encryptedMasterRsaPriv"),
                masterLock.getString("masterRsaPrivNonce"),
                aad,
            )
            val privKey = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
            val encRoot = masterLock.getJSONObject("masterEncryptedRoot")
            val rsaBytes = Base64.decode(encRoot.getString("rsaWrappedKeyB64"), Base64.DEFAULT)
            val rsaCipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
            val oaepParams = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
            rsaCipher.init(Cipher.DECRYPT_MODE, privKey, oaepParams)
            ewkRaw = rsaCipher.doFinal(rsaBytes)

            val iv = Base64.decode(encRoot.getString("payloadIvB64"), Base64.DEFAULT)
            val ct = Base64.decode(encRoot.getString("payloadCipherB64"), Base64.DEFAULT)
            val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
            aesCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(ewkRaw, "AES"), GCMParameterSpec(128, iv))
            val pt = aesCipher.doFinal(ct)
            try {
                JSONObject(String(pt, Charsets.UTF_8))
            } finally {
                pt.fill(0)
            }
        } finally {
            kdfKey.fill(0)
            pkcs8Bytes?.fill(0)
            ewkRaw?.fill(0)
        }
    }

    fun unlockArkWithRecoverySecret(
        secretB64: String,
        encryptedArkBackup: String,
        recoveryNonce: String,
        userId: String,
        arkVersion: Int,
    ): ByteArray {
        val key = fromB64Url(secretB64.trim())
        require(key.size == 32) { "Recovery secret must decode to 32 bytes (256-bit)" }
        val aad = buildKeyWrapAad("ark-recovery-secret", userId, "account-root", "ark", arkVersion, E2EE_VERSION_V3)
        return try {
            aeadUnwrapWithNonce(key, encryptedArkBackup, recoveryNonce, aad)
        } finally {
            key.fill(0)
        }
    }

    fun unlockArkWithPassword(
        password: String,
        encryptedArkBackup: String,
        recoveryNonce: String,
        recoverySalt: String,
        opsLimit: Long = PwHash.OPSLIMIT_INTERACTIVE.toLong(),
        memLimit: Long = PwHash.MEMLIMIT_INTERACTIVE.toLong(),
        userId: String,
        arkVersion: Int,
    ): ByteArray {
        val salt = fromB64Url(recoverySalt)
        val kdfKey = ByteArray(32)
        val passBytes = password.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoPwHash(
            kdfKey,
            kdfKey.size,
            passBytes,
            passBytes.size,
            salt,
            opsLimit,
            com.sun.jna.NativeLong(memLimit),
            PwHash.Alg.PWHASH_ALG_ARGON2ID13,
        )
        check(ok) { "Argon2id key derivation failed" }
        val aad = buildKeyWrapAad("ark-recovery-password", userId, "salt:$recoverySalt", "ark", arkVersion, E2EE_VERSION_V3)
        return try {
            aeadUnwrapWithNonce(kdfKey, encryptedArkBackup, recoveryNonce, aad)
        } finally {
            kdfKey.fill(0)
        }
    }

    data class StreamEncryptOutcome(
        val streamHeaderB64: String,
        val plainBytes: Long,
        val cipherBytes: Long,
        val plainSha256Hex: String,
    )

    fun generateFileKey(): ByteArray {
        val key = ByteArray(SecretStream.KEYBYTES)
        sodium.cryptoSecretStreamKeygen(key)
        return key
    }

    fun categoryToVaultType(mimeCategory: String): String {
        return when (mimeCategory.lowercase()) {
            "image", "photo", "photos" -> "photos"
            "video", "videos" -> "videos"
            "pdf", "text", "document", "documents" -> "documents"
            else -> "other"
        }
    }

    fun defaultVaultIdForType(vaultType: String): String = "vault_$vaultType"

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    fun bytesToHexLower(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_DIGITS[v ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(out)
    }

    /**
     * Pre-derived VRK subkeys for high-throughput batch USB ingest (avoids 40k KDF calls on 10k files).
     */
    class VrkBatchSubkeys(vrk: ByteArray) : java.io.Closeable {
        private val metaKey = deriveSubkey(vrk, 1L, "CLDRMETA")
        private val indexKey = deriveSubkey(vrk, 2L, "CLDRINDX")
        private val thumbKey = deriveSubkey(vrk, 3L, "CLDRTHMB")
        private val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")

        fun computeBlindIndex(normalizedPath: String): String {
            val out = ByteArray(GenericHash.BYTES)
            val msg = normalizedPath.toByteArray(Charsets.UTF_8)
            sodium.cryptoGenericHash(out, out.size, msg, msg.size.toLong(), indexKey, indexKey.size)
            return bytesToHexLower(out)
        }

        fun encryptMetadata(
            name: String,
            relativePath: String,
            parentPath: String,
            mimeCategory: String,
            size: Long,
            modifiedAtIso: String,
            entryId: String,
            extraMeta: JSONObject? = null,
        ): String {
            val obj = JSONObject().apply {
                put("name", name)
                put("relativePath", relativePath)
                put("parentPath", parentPath)
                put("mimeCategory", mimeCategory)
                put("size", size)
                put("modifiedAt", modifiedAtIso)
                if (extraMeta != null) {
                    val keys = extraMeta.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        if (!has(k)) put(k, extraMeta.get(k))
                    }
                }
            }
            val json = obj.toString().toByteArray(Charsets.UTF_8)
            return aeadEncrypt(metaKey, json, "meta:$entryId")
        }

        fun encryptThumbnail(thumbBytes: ByteArray, entryId: String): String =
            aeadEncrypt(thumbKey, thumbBytes, "thumb:$entryId")

        fun wrapFileKey(fek: ByteArray, fileId: String, keyVersion: Int): String =
            aeadEncrypt(wrapKey, fek, "fek:$fileId:v$keyVersion")

        override fun close() {
            metaKey.fill(0)
            indexKey.fill(0)
            thumbKey.fill(0)
            wrapKey.fill(0)
        }
    }

    fun computeBlindIndex(vrk: ByteArray, normalizedPath: String): String {
        val indexKey = deriveSubkey(vrk, 2L, "CLDRINDX")
        return try {
            val out = ByteArray(GenericHash.BYTES)
            val msg = normalizedPath.toByteArray(Charsets.UTF_8)
            sodium.cryptoGenericHash(out, out.size, msg, msg.size.toLong(), indexKey, indexKey.size)
            bytesToHexLower(out)
        } finally {
            indexKey.fill(0)
        }
    }

    fun encryptMetadata(
        vrk: ByteArray,
        name: String,
        relativePath: String,
        parentPath: String,
        mimeCategory: String,
        size: Long,
        modifiedAtIso: String,
        entryId: String,
    ): String {
        val metaKey = deriveSubkey(vrk, 1L, "CLDRMETA")
        return try {
            val json = JSONObject().apply {
                put("name", name)
                put("relativePath", relativePath)
                put("parentPath", parentPath)
                put("mimeCategory", mimeCategory)
                put("size", size)
                put("modifiedAt", modifiedAtIso)
            }.toString().toByteArray(Charsets.UTF_8)
            aeadEncrypt(metaKey, json, "meta:$entryId")
        } finally {
            metaKey.fill(0)
        }
    }

    fun encryptThumbnail(vrk: ByteArray, thumbBytes: ByteArray, entryId: String): String {
        val thumbKey = deriveSubkey(vrk, 3L, "CLDRTHMB")
        return try {
            aeadEncrypt(thumbKey, thumbBytes, "thumb:$entryId")
        } finally {
            thumbKey.fill(0)
        }
    }

    fun wrapFileKey(vrk: ByteArray, fek: ByteArray, fileId: String, keyVersion: Int): String {
        val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
        return try {
            aeadEncrypt(wrapKey, fek, "fek:$fileId:v$keyVersion")
        } finally {
            wrapKey.fill(0)
        }
    }

    fun wrapFekWithVaultKey(
        vaultKey: ByteArray,
        fek: ByteArray,
        userId: String,
        vaultId: String,
        fileId: String,
        keyVersion: Int,
        encryptionVersion: String = E2EE_VERSION_V3,
    ): Pair<String, String> {
        val aad = buildKeyWrapAad("fek-wrap", userId, vaultId, fileId, keyVersion, encryptionVersion)
        return aeadWrapWithNonce(vaultKey, fek, aad)
    }

    fun encryptV3SecretStream(
        fek: ByteArray,
        fileId: String,
        keyVersion: Int,
        plainIn: InputStream,
        cipherOut: OutputStream,
    ): StreamEncryptOutcome {
        val state = SecretStream.State()
        val header = ByteArray(SecretStream.HEADERBYTES)
        check(sodium.cryptoSecretStreamInitPush(state, header, fek)) { "Failed to init secretstream push" }
        val headerB64 = toB64Url(header)
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(PLAIN_CHUNK_SIZE)
        var plainTotal = 0L
        var cipherTotal = 0L
        var chunkIdx = 0
        var pendingByte = plainIn.read()

        if (pendingByte < 0) {
            val ct = ByteArray(SecretStream.ABYTES)
            val ctLen = longArrayOf(0L)
            val ad = "chunk:$fileId:v$keyVersion:0".toByteArray(Charsets.UTF_8)
            val ok = sodium.cryptoSecretStreamPush(
                state,
                ct,
                ctLen,
                ByteArray(0),
                0L,
                ad,
                ad.size.toLong(),
                SecretStream.TAG_FINAL,
            )
            check(ok) { "Failed to encrypt empty chunk 0" }
            val len = ctLen[0].toInt()
            cipherOut.write(ct, 0, len)
            cipherTotal += len
        } else {
            while (pendingByte >= 0) {
                buf[0] = pendingByte.toByte()
                var readTotal = 1
                while (readTotal < buf.size) {
                    val n = plainIn.read(buf, readTotal, buf.size - readTotal)
                    if (n < 0) break
                    readTotal += n
                }
                val nextPending = plainIn.read()
                val isFinal = nextPending < 0
                digest.update(buf, 0, readTotal)
                plainTotal += readTotal

                val ct = ByteArray(readTotal + SecretStream.ABYTES)
                val ctLen = longArrayOf(0L)
                val ad = "chunk:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
                val tag = if (isFinal) SecretStream.TAG_FINAL else SecretStream.TAG_MESSAGE
                val ok = sodium.cryptoSecretStreamPush(
                    state,
                    ct,
                    ctLen,
                    buf,
                    readTotal.toLong(),
                    ad,
                    ad.size.toLong(),
                    tag,
                )
                check(ok) { "Failed to encrypt chunk $chunkIdx" }
                val len = ctLen[0].toInt()
                cipherOut.write(ct, 0, len)
                cipherTotal += len
                chunkIdx++
                pendingByte = nextPending
            }
        }
        cipherOut.flush()
        val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
        return StreamEncryptOutcome(
            streamHeaderB64 = headerB64,
            plainBytes = plainTotal,
            cipherBytes = cipherTotal,
            plainSha256Hex = shaHex,
        )
    }

    fun encryptV2Chunk(
        fek: ByteArray,
        fileId: String,
        keyVersion: Int,
        chunkIndex: Int,
        plain: ByteArray,
        plainLen: Int = plain.size,
    ): ByteArray {
        val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
        val abytes = AEAD.XCHACHA20POLY1305_IETF_ABYTES
        val nonce = ByteArray(npub).also { rng.nextBytes(it) }
        val ct = ByteArray(plainLen + abytes)
        val ctLen = longArrayOf(0L)
        val ad = "v2:$fileId:v$keyVersion:$chunkIndex".toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
            ct,
            ctLen,
            plain,
            plainLen.toLong(),
            ad,
            ad.size.toLong(),
            null,
            nonce,
            fek,
        )
        check(ok) { "v2 chunk $chunkIndex encryption failed" }
        val ctInt = ctLen[0].toInt()
        val out = ByteArray(npub + ctInt)
        System.arraycopy(nonce, 0, out, 0, npub)
        System.arraycopy(ct, 0, out, npub, ctInt)
        return out
    }

    fun encryptV2ChunksWithDigest(
        fek: ByteArray,
        fileId: String,
        keyVersion: Int,
        plainIn: InputStream,
        cipherOut: OutputStream,
    ): StreamEncryptOutcome {
        val digest = MessageDigest.getInstance("SHA-256")
        val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
        val abytes = AEAD.XCHACHA20POLY1305_IETF_ABYTES
        val buf = ByteArray(V2_PLAIN_CHUNK_SIZE)
        var plainTotal = 0L
        var cipherTotal = 0L
        var chunkIdx = 0
        while (true) {
            var readTotal = 0
            while (readTotal < buf.size) {
                val n = plainIn.read(buf, readTotal, buf.size - readTotal)
                if (n < 0) break
                readTotal += n
            }
            if (readTotal <= 0 && chunkIdx > 0) break
            if (readTotal > 0) {
                digest.update(buf, 0, readTotal)
                plainTotal += readTotal
            }
            val nonce = ByteArray(npub).also { rng.nextBytes(it) }
            val ct = ByteArray(readTotal + abytes)
            val ctLen = longArrayOf(0L)
            val ad = "v2:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
            val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
                ct,
                ctLen,
                buf,
                readTotal.toLong(),
                ad,
                ad.size.toLong(),
                null,
                nonce,
                fek,
            )
            check(ok) { "v2 chunk $chunkIdx encryption failed" }
            val ctInt = ctLen[0].toInt()
            cipherOut.write(nonce)
            cipherOut.write(ct, 0, ctInt)
            cipherTotal += npub + ctInt
            chunkIdx++
        }
        cipherOut.flush()
        val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
        return StreamEncryptOutcome(
            streamHeaderB64 = "",
            plainBytes = plainTotal,
            cipherBytes = cipherTotal,
            plainSha256Hex = shaHex,
        )
    }
}
