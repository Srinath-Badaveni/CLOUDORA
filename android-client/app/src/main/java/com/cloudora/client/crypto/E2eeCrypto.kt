package com.cloudora.client.crypto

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
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

object E2eeCrypto {
    private val sodium = LazySodiumAndroid(SodiumAndroid())
    private val rng = SecureRandom()

    @Volatile
    var activeVrk: ByteArray? = null

    @Volatile
    var activeArk: ByteArray? = null

    @Volatile
    var activeArkVersion: Int = 1

    @Volatile
    var activeUserId: String = ""

    // Maps vaultId -> Pair(vaultKeyBytes, vaultVersion)
    val activeVaultKeys = ConcurrentHashMap<String, Pair<ByteArray, Int>>()
    private val subkeyCache = ConcurrentHashMap<String, ByteArray>()

    const val E2EE_VERSION = "e2ee-v1"
    const val E2EE_VERSION_V2 = "e2ee-v2"
    const val E2EE_VERSION_V3 = "e2ee-v3"
    const val PLAIN_CHUNK_SIZE = 4 * 1024 * 1024
    const val V2_PLAIN_CHUNK_SIZE = 1024 * 1024
    const val V2_OVERHEAD_BYTES = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES + AEAD.XCHACHA20POLY1305_IETF_ABYTES
    const val V2_CIPHER_CHUNK_SIZE = V2_PLAIN_CHUNK_SIZE + V2_OVERHEAD_BYTES
    const val SECRETSTREAM_ABYTES = SecretStream.ABYTES

    fun toB64Url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun fromB64Url(str: String): ByteArray =
        Base64.decode(str, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun randomBytes(len: Int): ByteArray = ByteArray(len).also { rng.nextBytes(it) }

    fun generateFileKey(): ByteArray {
        val key = ByteArray(SecretStream.KEYBYTES)
        sodium.cryptoSecretStreamKeygen(key)
        return key
    }

    fun deriveSubkey(vrk: ByteArray, subkeyId: Long, context8: String): ByteArray {
        val keySig = if (vrk.size >= 8) {
            Base64.encodeToString(vrk, 0, minOf(vrk.size, 32), Base64.NO_WRAP or Base64.NO_PADDING)
        } else ""
        val cacheKey = if (keySig.isNotEmpty()) "$keySig:$subkeyId:$context8" else ""
        if (cacheKey.isNotEmpty()) {
            subkeyCache[cacheKey]?.let { return it }
        }
        val out = ByteArray(32)
        val ctx = context8.toByteArray(Charsets.UTF_8)
        require(ctx.size == 8) { "KDF context must be 8 bytes" }
        sodium.cryptoKdfDeriveFromKey(out, out.size, subkeyId, ctx, vrk)
        if (cacheKey.isNotEmpty()) {
            if (subkeyCache.size > 96) subkeyCache.clear()
            subkeyCache[cacheKey] = out
        }
        return out
    }

    fun computeBlindIndex(vrk: ByteArray, normalizedPath: String): String {
        val indexKey = deriveSubkey(vrk, 2L, "CLDRINDX")
        val out = ByteArray(GenericHash.BYTES)
        val msg = normalizedPath.toByteArray(Charsets.UTF_8)
        sodium.cryptoGenericHash(out, out.size, msg, msg.size.toLong(), indexKey, indexKey.size)
        return out.joinToString("") { "%02x".format(it) }
    }

    fun aeadEncrypt(key: ByteArray, plaintext: ByteArray, aad: String): String {
        val nonce = randomBytes(AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES)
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

    fun encryptMetadata(
        vrk: ByteArray,
        name: String,
        relativePath: String,
        parentPath: String,
        mimeCategory: String,
        size: Long,
        modifiedAtIso: String,
        entryId: String,
        extraMeta: JSONObject? = null,
    ): String {
        val metaKey = deriveSubkey(vrk, 1L, "CLDRMETA")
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

    fun aeadDecrypt(key: ByteArray, packedB64: String, aad: String): ByteArray {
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

    fun decryptMetadata(vrk: ByteArray, packedB64: String, entryId: String): JSONObject {
        val metaKey = deriveSubkey(vrk, 1L, "CLDRMETA")
        val pt = aeadDecrypt(metaKey, packedB64, "meta:$entryId")
        return JSONObject(String(pt, Charsets.UTF_8))
    }

    fun unlockWithRecovery(recoveryPhrase: String, saltB64: String, wrappedVrk: String): ByteArray {
        val salt = fromB64Url(saltB64)
        val key = ByteArray(32)
        val passBytes = recoveryPhrase.trim().toByteArray(Charsets.UTF_8)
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
        return aeadDecrypt(key, wrappedVrk, "recovery:$saltB64")
    }

    fun createRecoveryEnvelope(recoveryPhrase: String, vrk: ByteArray): Pair<String, String> {
        val salt = randomBytes(PwHash.SALTBYTES)
        val saltB64 = toB64Url(salt)
        val key = ByteArray(32)
        val passBytes = recoveryPhrase.trim().toByteArray(Charsets.UTF_8)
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
        val wrappedVrk = aeadEncrypt(key, vrk, "recovery:$saltB64")
        key.fill(0)
        return saltB64 to wrappedVrk
    }

    fun generateSignPublicKeyB64(): String {
        val pub = ByteArray(Sign.PUBLICKEYBYTES)
        val priv = ByteArray(Sign.SECRETKEYBYTES)
        check(sodium.cryptoSignKeypair(pub, priv)) { "Failed to generate signing keypair" }
        priv.fill(0)
        return toB64Url(pub)
    }

    fun encryptThumbnail(vrk: ByteArray, thumbBytes: ByteArray, entryId: String): String {
        val thumbKey = deriveSubkey(vrk, 3L, "CLDRTHMB")
        return aeadEncrypt(thumbKey, thumbBytes, "thumb:$entryId")
    }

    fun decryptThumbnail(vrk: ByteArray, packedB64: String, entryId: String): ByteArray {
        val thumbKey = deriveSubkey(vrk, 3L, "CLDRTHMB")
        return aeadDecrypt(thumbKey, packedB64, "thumb:$entryId")
    }

    class DecryptStream private constructor(
        private val fileId: String,
        private val keyVersion: Int,
        streamHeaderB64: String,
        fek: ByteArray,
    ) {
        private val state = SecretStream.State()
        var finalized: Boolean = false
            private set

        init {
            val header = fromB64Url(streamHeaderB64)
            require(header.size == SecretStream.HEADERBYTES) { "Invalid secretstream header" }
            check(sodium.cryptoSecretStreamInitPull(state, header, fek)) { "Init pull failed" }
        }

        constructor(
            vrk: ByteArray,
            wrappedFekB64: String,
            streamHeaderB64: String,
            fileId: String,
            keyVersion: Int,
        ) : this(
            fileId = fileId,
            keyVersion = keyVersion,
            streamHeaderB64 = streamHeaderB64,
            fek = unwrapFekBytes(vrk, wrappedFekB64, fileId, keyVersion),
        )

        companion object {
            fun fromFek(
                fek: ByteArray,
                streamHeaderB64: String,
                fileId: String,
                keyVersion: Int,
            ): DecryptStream = DecryptStream(fileId, keyVersion, streamHeaderB64, fek)
        }

        fun decryptChunk(cipherChunk: ByteArray, len: Int, chunkIndex: Int): ByteArray {
            val plain = ByteArray(len - SecretStream.ABYTES)
            val plainLen = longArrayOf(0L)
            val tag = ByteArray(1)
            val ad = "chunk:$fileId:v$keyVersion:$chunkIndex".toByteArray(Charsets.UTF_8)
            val ok = sodium.cryptoSecretStreamPull(
                state,
                plain,
                plainLen,
                tag,
                cipherChunk,
                len.toLong(),
                ad,
                ad.size.toLong(),
            )
            check(ok) { "Chunk $chunkIndex authentication failed" }
            if (tag[0] == SecretStream.TAG_FINAL) finalized = true
            return plain.copyOf(plainLen[0].toInt())
        }
    }

    fun decryptFileBytesWithFek(
        fek: ByteArray,
        streamHeaderB64: String,
        fileId: String,
        keyVersion: Int,
        cipherBytes: ByteArray,
        framePlainSize: Int = PLAIN_CHUNK_SIZE,
    ): ByteArray {
        val header = fromB64Url(streamHeaderB64)
        require(header.size == SecretStream.HEADERBYTES) { "Invalid secretstream header" }
        val state = SecretStream.State()
        check(sodium.cryptoSecretStreamInitPull(state, header, fek)) { "Init pull failed" }

        val maxCipherChunk = (if (framePlainSize > 0) framePlainSize else PLAIN_CHUNK_SIZE) + SecretStream.ABYTES
        val out = java.io.ByteArrayOutputStream()
        var offset = 0
        var chunkIdx = 0
        var finalized = false
        while (offset < cipherBytes.size) {
            val end = minOf(cipherBytes.size, offset + maxCipherChunk)
            val slice = cipherBytes.copyOfRange(offset, end)
            val plain = ByteArray(slice.size - SecretStream.ABYTES)
            val plainLen = longArrayOf(0L)
            val tag = ByteArray(1)
            val ad = "chunk:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
            val ok = sodium.cryptoSecretStreamPull(
                state,
                plain,
                plainLen,
                tag,
                slice,
                slice.size.toLong(),
                ad,
                ad.size.toLong(),
            )
            check(ok) { "Chunk $chunkIdx authentication failed" }
            out.write(plain, 0, plainLen[0].toInt())
            if (tag[0] == SecretStream.TAG_FINAL) finalized = true
            offset = end
            chunkIdx++
        }
        check(finalized) { "Truncated ciphertext: missing TAG_FINAL" }
        return out.toByteArray()
    }

    fun decryptFileBytes(
        vrk: ByteArray,
        wrappedFekB64: String,
        streamHeaderB64: String,
        fileId: String,
        keyVersion: Int,
        cipherBytes: ByteArray,
    ): ByteArray {
        val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
        val fek = aeadDecrypt(wrapKey, wrappedFekB64, "fek:$fileId:v$keyVersion")
        val header = fromB64Url(streamHeaderB64)
        require(header.size == SecretStream.HEADERBYTES) { "Invalid secretstream header" }
        val state = SecretStream.State()
        check(sodium.cryptoSecretStreamInitPull(state, header, fek)) { "Init pull failed" }

        val maxCipherChunk = PLAIN_CHUNK_SIZE + SecretStream.ABYTES
        val out = java.io.ByteArrayOutputStream()
        var offset = 0
        var chunkIdx = 0
        var finalized = false
        while (offset < cipherBytes.size) {
            val end = minOf(cipherBytes.size, offset + maxCipherChunk)
            val slice = cipherBytes.copyOfRange(offset, end)
            val plain = ByteArray(slice.size - SecretStream.ABYTES)
            val plainLen = longArrayOf(0L)
            val tag = ByteArray(1)
            val ad = "chunk:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
            val ok = sodium.cryptoSecretStreamPull(
                state,
                plain,
                plainLen,
                tag,
                slice,
                slice.size.toLong(),
                ad,
                ad.size.toLong(),
            )
            check(ok) { "Chunk $chunkIdx authentication failed" }
            out.write(plain, 0, plainLen[0].toInt())
            if (tag[0] == SecretStream.TAG_FINAL) finalized = true
            offset = end
            chunkIdx++
        }
        check(finalized) { "Truncated ciphertext: missing TAG_FINAL" }
        return out.toByteArray()
    }

    fun wrapFileKey(vrk: ByteArray, fek: ByteArray, fileId: String, keyVersion: Int): String {
        val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
        return aeadEncrypt(wrapKey, fek, "fek:$fileId:v$keyVersion")
    }

    class EncryptStream(
        private val fek: ByteArray,
        private val fileId: String,
        private val keyVersion: Int,
    ) {
        private val state = SecretStream.State()
        val header = ByteArray(SecretStream.HEADERBYTES)
        val headerB64: String

        init {
            val ok = sodium.cryptoSecretStreamInitPush(state, header, fek)
            check(ok) { "Failed to init secretstream push" }
            headerB64 = toB64Url(header)
        }

        fun encryptChunk(plain: ByteArray, plainLen: Int, chunkIndex: Int, isFinal: Boolean): ByteArray {
            val ad = "chunk:$fileId:v$keyVersion:$chunkIndex".toByteArray(Charsets.UTF_8)
            val ct = ByteArray(plainLen + SecretStream.ABYTES)
            val ctLen = longArrayOf(0L)
            val tag = if (isFinal) SecretStream.TAG_FINAL else SecretStream.TAG_MESSAGE
            val ok = sodium.cryptoSecretStreamPush(
                state,
                ct,
                ctLen,
                plain,
                plainLen.toLong(),
                ad,
                ad.size.toLong(),
                tag,
            )
            check(ok) { "Failed to encrypt chunk $chunkIndex" }
            return ct.copyOf(ctLen[0].toInt())
        }
    }

    data class BoxKeyPair(val publicKey: ByteArray, val secretKey: ByteArray, val publicKeyB64: String)

    fun generateBoxKeyPair(): BoxKeyPair {
        val pub = ByteArray(Box.PUBLICKEYBYTES)
        val priv = ByteArray(Box.SECRETKEYBYTES)
        check(sodium.cryptoBoxKeypair(pub, priv)) { "Failed to generate X25519 keypair" }
        return BoxKeyPair(pub, priv, toB64Url(pub))
    }

    fun unwrapFekBytes(vrk: ByteArray, wrappedFekB64: String, fileId: String, keyVersion: Int): ByteArray {
        val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
        return try {
            aeadDecrypt(wrapKey, wrappedFekB64, "fek:$fileId:v$keyVersion")
        } finally {
            wrapKey.fill(0)
        }
    }

    fun deriveTransitKey(clientPriv: ByteArray, clientPub: ByteArray, agentPubB64: String): ByteArray {
        val agentPub = fromB64Url(agentPubB64)
        require(agentPub.size == Box.PUBLICKEYBYTES) { "Invalid agent public key" }
        val shared = ByteArray(Box.BEFORENMBYTES)
        check(sodium.cryptoBoxBeforeNm(shared, agentPub, clientPriv)) { "ECDH key agreement failed" }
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

    fun sealKeyPayloadForAgent(
        transitKey: ByteArray,
        fek: ByteArray,
        streamHeaderB64: String,
        fileId: String,
        keyVersion: Int,
    ): String {
        val payload = JSONObject().apply {
            put("fekB64", toB64Url(fek))
            put("streamHeader", streamHeaderB64)
            put("keyVersion", keyVersion)
        }.toString().toByteArray(Charsets.UTF_8)
        return aeadEncrypt(transitKey, payload, "seal:$fileId")
    }

    fun decryptTransitChunk(transitKey: ByteArray, packedCipher: ByteArray, aad: String): ByteArray {
        val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
        require(packedCipher.size > npub + AEAD.XCHACHA20POLY1305_IETF_ABYTES) {
            "INVALID_FRAME_LENGTH: transit chunk too short"
        }
        val nonce = packedCipher.copyOfRange(0, npub)
        val ct = packedCipher.copyOfRange(npub, packedCipher.size)
        val plain = ByteArray(ct.size - AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val plainLen = longArrayOf(0L)
        val adBytes = aad.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
            plain,
            plainLen,
            null,
            ct,
            ct.size.toLong(),
            adBytes,
            adBytes.size.toLong(),
            nonce,
            transitKey,
        )
        check(ok) { "Transit chunk authentication failed" }
        return plain.copyOf(plainLen[0].toInt())
    }

    fun encryptV2Chunk(
        fek: ByteArray,
        fileId: String,
        keyVersion: Int,
        chunkIndex: Int,
        plain: ByteArray,
        plainLen: Int,
    ): ByteArray {
        val nonce = randomBytes(AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES)
        val ct = ByteArray(plainLen + AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val ctLen = longArrayOf(0L)
        val adBytes = "v2:$fileId:v$keyVersion:$chunkIndex".toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(
            ct,
            ctLen,
            plain,
            plainLen.toLong(),
            adBytes,
            adBytes.size.toLong(),
            null,
            nonce,
            fek,
        )
        check(ok) { "v2 chunk $chunkIndex encryption failed" }
        val packed = ByteArray(nonce.size + ctLen[0].toInt())
        System.arraycopy(nonce, 0, packed, 0, nonce.size)
        System.arraycopy(ct, 0, packed, nonce.size, ctLen[0].toInt())
        return packed
    }

    fun decryptV2Chunk(
        fek: ByteArray,
        fileId: String,
        keyVersion: Int,
        chunkIndex: Int,
        cipherChunk: ByteArray,
        cipherLen: Int = cipherChunk.size,
    ): ByteArray {
        val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
        require(cipherLen > V2_OVERHEAD_BYTES) { "INVALID_FRAME_LENGTH: v2 chunk too short ($cipherLen)" }
        val nonce = cipherChunk.copyOfRange(0, npub)
        val ct = cipherChunk.copyOfRange(npub, cipherLen)
        val plain = ByteArray(ct.size - AEAD.XCHACHA20POLY1305_IETF_ABYTES)
        val plainLen = longArrayOf(0L)
        val adBytes = "v2:$fileId:v$keyVersion:$chunkIndex".toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
            plain,
            plainLen,
            null,
            ct,
            ct.size.toLong(),
            adBytes,
            adBytes.size.toLong(),
            nonce,
            fek,
        )
        check(ok) { "Authentication failed on v2 chunk $chunkIndex" }
        return plain.copyOf(plainLen[0].toInt())
    }

    // -----------------------------------------------------------------------
    // V3 Hierarchical Envelope Encryption (ARK -> Category Vault Keys -> FEK)
    // -----------------------------------------------------------------------

    fun categoryToVaultType(mimeCategory: String): String {
        return when (mimeCategory.lowercase()) {
            "image", "photo", "photos" -> "photos"
            "video", "videos" -> "videos"
            "pdf", "text", "document", "documents" -> "documents"
            else -> "other"
        }
    }

    fun defaultVaultIdForType(vaultType: String): String = "vault_$vaultType"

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

    fun wrapVaultKeyWithArk(
        ark: ByteArray,
        vaultKey: ByteArray,
        userId: String,
        vaultId: String,
        keyVersion: Int,
    ): Pair<String, String> {
        val aad = buildKeyWrapAad("vault-wrap", userId, vaultId, vaultId, keyVersion, E2EE_VERSION_V3)
        return aeadWrapWithNonce(ark, vaultKey, aad)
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

    fun clearHierarchyMemory() {
        activeArk?.fill(0)
        activeArk = null
        activeVaultKeys.values.forEach { it.first.fill(0) }
        activeVaultKeys.clear()
        activeUserId = ""
    }

    /**
     * Resolves an entry FEK seamlessly across e2ee-v3 (compartment vault key + keyWrapNonce),
     * hierarchical v2 (vault key + keyWrapNonce), and legacy v1/v2 (VRK subkey wrap).
     */
    fun resolveEntryFek(
        wrappedFekB64: String,
        fileId: String,
        keyVersion: Int,
        encryptionVersion: String,
        vaultId: String = "",
        keyWrapNonce: String = "",
        vaultKeyVersion: Int = keyVersion,
    ): ByteArray {
        var lastErr: Throwable? = null
        var lockedVault: String? = null
        if (vaultId.isNotBlank() && keyWrapNonce.isNotBlank()) {
            val vEntry = activeVaultKeys[vaultId]
            val uid = activeUserId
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
                        } catch (e: Throwable) {
                            lastErr = e
                        }
                    }
                }
            } else {
                lockedVault = vaultId
            }
        }
        val vrk = activeVrk
        if (vrk != null) {
            for (vTry in listOf(keyVersion, vaultKeyVersion, 1).distinct()) {
                try {
                    return unwrapFekBytes(vrk, wrappedFekB64, fileId, vTry)
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
        }
        if (lockedVault != null) {
            throw IllegalStateException("Vault compartment '$lockedVault' is locked; unlock with your Long Master Password")
        }
        throw lastErr ?: IllegalStateException("E2EE Vault locked: unlock your vault first")
    }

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

    /**
     * Unwraps an X25519 + Blake2b + XChaCha20-Poly1305 device sync envelope sent by an
     * already-enrolled device (e.g. Web Browser "Approve & Sync Keys").
     */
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

    /**
     * Wraps a device sync packet with X25519 + Blake2b + XChaCha20-Poly1305 and, when
     * the target device has an RSA-2048 SPKI public key, also includes `rsaEnvelope`
     * so both WebCrypto browsers and Android TEE devices can unwrap it.
     */
    fun encryptDeviceSyncPayload(
        payload: JSONObject,
        myBoxPriv: ByteArray,
        myBoxPub: ByteArray,
        myDeviceId: String,
        targetDeviceId: String,
        targetBoxPubB64: String,
        targetRsaPubB64: String = "",
        arkVersion: Int = 1,
    ): JSONObject {
        val myBoxPubB64 = toB64Url(myBoxPub)
        val aad = "v3-dev-env:$targetDeviceId:$myDeviceId:$arkVersion:$targetBoxPubB64:$myBoxPubB64"
        val syncKey = deriveSyncEnvelopeKey(myBoxPriv, myBoxPub, targetBoxPubB64)
        val plainBytes = payload.toString().toByteArray(Charsets.UTF_8)
        return try {
            val cipherB64 = aeadEncrypt(syncKey, plainBytes, aad)
            val root = JSONObject().apply {
                put("senderDeviceId", myDeviceId)
                put("senderBoxPublicKey", myBoxPubB64)
                put("arkVersion", arkVersion)
                put("ciphertext", cipherB64)
            }
            if (targetRsaPubB64.isNotBlank()) {
                runCatching {
                    val spkiBytes = Base64.decode(targetRsaPubB64, Base64.DEFAULT)
                    val pubKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(spkiBytes))
                    val ewkRaw = randomBytes(32)
                    val iv = randomBytes(12)
                    try {
                        val rsaCipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
                        val oaepParams = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
                        rsaCipher.init(Cipher.ENCRYPT_MODE, pubKey, oaepParams)
                        val rsaWrapped = rsaCipher.doFinal(ewkRaw)

                        val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
                        aesCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ewkRaw, "AES"), GCMParameterSpec(128, iv))
                        val ct = aesCipher.doFinal(plainBytes)

                        root.put("rsaEnvelope", JSONObject().apply {
                            put("rsaWrappedKeyB64", Base64.encodeToString(rsaWrapped, Base64.NO_WRAP))
                            put("payloadIvB64", Base64.encodeToString(iv, Base64.NO_WRAP))
                            put("payloadCipherB64", Base64.encodeToString(ct, Base64.NO_WRAP))
                        })
                    } finally {
                        ewkRaw.fill(0)
                    }
                }
            }
            root
        } finally {
            plainBytes.fill(0)
            syncKey.fill(0)
        }
    }

    /**
     * Creates Argon2id password-wrapped ARK backup parameters matching frontend e2ee.ts.
     */
    fun createArkPasswordBackup(
        ark: ByteArray,
        password: String,
        userId: String,
        arkVersion: Int,
    ): JSONObject {
        val opsLimit = PwHash.OPSLIMIT_INTERACTIVE
        val memLimit = PwHash.MEMLIMIT_INTERACTIVE
        val salt = randomBytes(PwHash.SALTBYTES)
        val saltB64 = toB64Url(salt)
        val kdfKey = ByteArray(32)
        val passBytes = password.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoPwHash(
            kdfKey,
            kdfKey.size,
            passBytes,
            passBytes.size,
            salt,
            opsLimit,
            memLimit,
            PwHash.Alg.PWHASH_ALG_ARGON2ID13,
        )
        check(ok) { "Argon2id key derivation failed" }
        return try {
            val aad = buildKeyWrapAad("ark-recovery-password", userId, "salt:$saltB64", "ark", arkVersion, E2EE_VERSION_V3)
            val (wrappedB64, nonceB64) = aeadWrapWithNonce(kdfKey, ark, aad)
            JSONObject().apply {
                put("method", "password")
                put("encryptedArkBackup", wrappedB64)
                put("recoveryNonce", nonceB64)
                put("recoverySalt", saltB64)
                put("kdfParameters", JSONObject().apply {
                    put("alg", "argon2id13")
                    put("opsLimit", opsLimit.toLong())
                    put("memLimit", memLimit.toLong())
                    put("saltBytes", PwHash.SALTBYTES)
                })
            }
        } finally {
            kdfKey.fill(0)
        }
    }

    fun createArkRecoverySecretBackup(
        ark: ByteArray,
        secretBytes: ByteArray,
        userId: String,
        arkVersion: Int,
    ): JSONObject {
        val aad = buildKeyWrapAad("ark-recovery-secret", userId, "account-root", "ark", arkVersion, E2EE_VERSION_V3)
        val (wrappedB64, nonceB64) = aeadWrapWithNonce(secretBytes, ark, aad)
        return JSONObject().apply {
            put("method", "recovery_secret")
            put("encryptedArkBackup", wrappedB64)
            put("recoveryNonce", nonceB64)
        }
    }

    /**
     * Generates an Account Master RSA-2048 (OAEP SHA-256) keypair, encrypts { ARK, VRK }
     * with RSA-2048 + AES-256-GCM hybrid, and wraps the Master RSA private key with
     * Argon2id(longMasterPassword) + XChaCha20-Poly1305.
     */
    fun createMasterRsaLock(
        masterPassword: String,
        userId: String,
        ark: ByteArray,
        arkVersion: Int,
        vrk: ByteArray,
        vrkVersion: Int,
    ): JSONObject {
        require(masterPassword.trim().length >= 12) { "Long Master Password must be at least 12 characters" }
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val masterRsaPublicKey = Base64.encodeToString(kp.public.encoded, Base64.NO_WRAP)
        val pkcs8Bytes = kp.private.encoded
        val ewkRaw = randomBytes(32)
        val iv = randomBytes(12)
        val opsLimit = PwHash.OPSLIMIT_INTERACTIVE
        val memLimit = PwHash.MEMLIMIT_INTERACTIVE
        val salt = randomBytes(PwHash.SALTBYTES)
        val saltB64 = toB64Url(salt)
        val kdfKey = ByteArray(32)
        val passBytes = masterPassword.toByteArray(Charsets.UTF_8)
        val ok = sodium.cryptoPwHash(
            kdfKey,
            kdfKey.size,
            passBytes,
            passBytes.size,
            salt,
            opsLimit,
            memLimit,
            PwHash.Alg.PWHASH_ALG_ARGON2ID13,
        )
        check(ok) { "Argon2id key derivation failed" }
        val rootBytes = JSONObject().apply {
            put("arkB64", toB64Url(ark))
            put("arkVersion", arkVersion)
            put("vrkB64", toB64Url(vrk))
            put("vrkVersion", vrkVersion)
        }.toString().toByteArray(Charsets.UTF_8)

        return try {
            val rsaCipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
            val oaepParams = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)
            rsaCipher.init(Cipher.ENCRYPT_MODE, kp.public, oaepParams)
            val rsaWrapped = rsaCipher.doFinal(ewkRaw)

            val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
            aesCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ewkRaw, "AES"), GCMParameterSpec(128, iv))
            val ct = aesCipher.doFinal(rootBytes)

            val aad = buildKeyWrapAad("master-rsa-priv", userId, "salt:$saltB64", "master-rsa", arkVersion, E2EE_VERSION_V3)
            val (wrappedPrivB64, noncePrivB64) = aeadWrapWithNonce(kdfKey, pkcs8Bytes, aad)

            JSONObject().apply {
                put("masterRsaPublicKey", masterRsaPublicKey)
                put("encryptedMasterRsaPriv", wrappedPrivB64)
                put("masterRsaPrivNonce", noncePrivB64)
                put("masterRsaPrivSalt", saltB64)
                put("kdfParameters", JSONObject().apply {
                    put("alg", "argon2id13")
                    put("opsLimit", opsLimit.toLong())
                    put("memLimit", memLimit.toLong())
                    put("saltBytes", PwHash.SALTBYTES)
                })
                put("masterEncryptedRoot", JSONObject().apply {
                    put("rsaWrappedKeyB64", Base64.encodeToString(rsaWrapped, Base64.NO_WRAP))
                    put("payloadIvB64", Base64.encodeToString(iv, Base64.NO_WRAP))
                    put("payloadCipherB64", Base64.encodeToString(ct, Base64.NO_WRAP))
                })
                put("arkVersion", arkVersion)
                put("vrkVersion", vrkVersion)
            }
        } finally {
            pkcs8Bytes.fill(0)
            ewkRaw.fill(0)
            kdfKey.fill(0)
            rootBytes.fill(0)
        }
    }

    /**
     * Unlocks a Master RSA-2048 lock packet using the user's Long Master Password:
     * Argon2id -> decrypt Master RSA-2048 Private Key -> RSA-OAEP-2048 decrypt { ARK, VRK }.
     */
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
}
