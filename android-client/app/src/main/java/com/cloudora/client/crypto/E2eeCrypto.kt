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
import java.security.SecureRandom

object E2eeCrypto {
    private val sodium = LazySodiumAndroid(SodiumAndroid())
    private val rng = SecureRandom()

    @Volatile
    var activeVrk: ByteArray? = null

    const val E2EE_VERSION = "e2ee-v1"
    const val E2EE_VERSION_V2 = "e2ee-v2"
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
        val out = ByteArray(32)
        val ctx = context8.toByteArray(Charsets.UTF_8)
        require(ctx.size == 8) { "KDF context must be 8 bytes" }
        sodium.cryptoKdfDeriveFromKey(out, out.size, subkeyId, ctx, vrk)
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
    ): String {
        val metaKey = deriveSubkey(vrk, 1L, "CLDRMETA")
        val json = JSONObject().apply {
            put("name", name)
            put("relativePath", relativePath)
            put("parentPath", parentPath)
            put("mimeCategory", mimeCategory)
            put("size", size)
            put("modifiedAt", modifiedAtIso)
        }.toString().toByteArray(Charsets.UTF_8)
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

    class DecryptStream(
        vrk: ByteArray,
        wrappedFekB64: String,
        streamHeaderB64: String,
        private val fileId: String,
        private val keyVersion: Int,
    ) {
        private val state = SecretStream.State()
        var finalized: Boolean = false
            private set

        init {
            val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
            val fek = aeadDecrypt(wrapKey, wrappedFekB64, "fek:$fileId:v$keyVersion")
            val header = fromB64Url(streamHeaderB64)
            require(header.size == SecretStream.HEADERBYTES) { "Invalid secretstream header" }
            check(sodium.cryptoSecretStreamInitPull(state, header, fek)) { "Init pull failed" }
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
}
