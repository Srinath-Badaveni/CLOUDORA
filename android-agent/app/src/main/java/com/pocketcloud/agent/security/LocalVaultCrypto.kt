package com.pocketcloud.agent.security

import android.util.Base64
import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid
import com.goterl.lazysodium.interfaces.AEAD
import com.goterl.lazysodium.interfaces.Box
import com.goterl.lazysodium.interfaces.GenericHash
import com.goterl.lazysodium.interfaces.PwHash
import com.goterl.lazysodium.interfaces.SecretStream
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

object LocalVaultCrypto {
    private val sodium = LazySodiumAndroid(SodiumAndroid())
    private val rng = SecureRandom()

    private const val PLAIN_CHUNK_SIZE = 4 * 1024 * 1024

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

    private fun aeadDecrypt(key: ByteArray, packedB64: String, aad: String): ByteArray {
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
        vrk: ByteArray,
        wrappedFekB64: String,
        streamHeaderB64: String,
        fileId: String,
        keyVersion: Int,
        cipherIn: InputStream,
        plainOut: OutputStream,
    ) {
        val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
        val fek = try {
            aeadDecrypt(wrapKey, wrappedFekB64, "fek:$fileId:v$keyVersion")
        } finally {
            wrapKey.fill(0)
        }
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
        vrk: ByteArray,
        wrappedFekB64: String,
        fileId: String,
        keyVersion: Int,
        cipherIn: InputStream,
        plainOut: OutputStream,
    ) {
        val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
        val fek = try {
            aeadDecrypt(wrapKey, wrappedFekB64, "fek:$fileId:v$keyVersion")
        } finally {
            wrapKey.fill(0)
        }
        try {
            val npub = AEAD.XCHACHA20POLY1305_IETF_NPUBBYTES
            val overhead = npub + AEAD.XCHACHA20POLY1305_IETF_ABYTES
            val maxCipherChunk = (1024 * 1024) + overhead
            val buf = ByteArray(maxCipherChunk)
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
                val ad = "v2:$fileId:v$keyVersion:$chunkIdx".toByteArray(Charsets.UTF_8)
                val ok = sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(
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
                check(ok) { "Authentication failed on v2 chunk $chunkIdx" }
                plainOut.write(plain, 0, plainLen[0].toInt())
                chunkIdx++
            }
        } finally {
            fek.fill(0)
        }
    }

    fun encryptV2FileStream(
        vrk: ByteArray,
        wrappedFekB64: String,
        fileId: String,
        keyVersion: Int,
        plainIn: InputStream,
        cipherOut: OutputStream,
    ) {
        val wrapKey = deriveSubkey(vrk, 4L, "CLDRFEKW")
        val fek = try {
            aeadDecrypt(wrapKey, wrappedFekB64, "fek:$fileId:v$keyVersion")
        } finally {
            wrapKey.fill(0)
        }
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
}
