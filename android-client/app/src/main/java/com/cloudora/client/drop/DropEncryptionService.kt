package com.cloudora.client.drop

import com.cloudora.client.crypto.E2eeCrypto
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * Client-side E2EE for Cloudora Drop using X25519 key agreement + XChaCha20-Poly1305
 * 1 MiB authenticated chunks. Zero plaintext keys ever touch Google Drive.
 */
object DropEncryptionService {
    const val CHUNK_PLAIN_SIZE = E2eeCrypto.V2_PLAIN_CHUNK_SIZE
    const val CHUNK_OVERHEAD = E2eeCrypto.V2_OVERHEAD_BYTES

    data class WrappedTransferEnvelope(
        val transferKey: ByteArray,
        val senderEphemeralPubB64: String,
        val wrappedTransferKeyB64: String,
    )

    fun generateDeviceKeyPair(): E2eeCrypto.BoxKeyPair = E2eeCrypto.generateBoxKeyPair()

    fun createTransferEnvelope(
        transferId: String,
        receiverPublicKeyX25519B64: String,
    ): WrappedTransferEnvelope {
        val transferKey = E2eeCrypto.generateFileKey()
        val eph = E2eeCrypto.generateBoxKeyPair()
        val kek = E2eeCrypto.deriveTransitKey(
            clientPriv = eph.secretKey,
            clientPub = eph.publicKey,
            agentPubB64 = receiverPublicKeyX25519B64,
        )
        return try {
            val wrapped = E2eeCrypto.aeadEncrypt(
                key = kek,
                plaintext = transferKey,
                aad = "drop-key:$transferId",
            )
            WrappedTransferEnvelope(
                transferKey = transferKey,
                senderEphemeralPubB64 = eph.publicKeyB64,
                wrappedTransferKeyB64 = wrapped,
            )
        } finally {
            kek.fill(0)
            eph.secretKey.fill(0)
        }
    }

    fun wrapExistingTransferKey(
        transferId: String,
        transferKey: ByteArray,
        receiverPublicKeyX25519B64: String,
    ): Pair<String, String> {
        val eph = E2eeCrypto.generateBoxKeyPair()
        val kek = E2eeCrypto.deriveTransitKey(
            clientPriv = eph.secretKey,
            clientPub = eph.publicKey,
            agentPubB64 = receiverPublicKeyX25519B64,
        )
        return try {
            val wrapped = E2eeCrypto.aeadEncrypt(
                key = kek,
                plaintext = transferKey,
                aad = "drop-key:$transferId",
            )
            eph.publicKeyB64 to wrapped
        } finally {
            kek.fill(0)
            eph.secretKey.fill(0)
        }
    }

    fun unwrapTransferKey(
        transferId: String,
        receiverPriv: ByteArray,
        receiverPub: ByteArray,
        senderEphemeralPubB64: String,
        wrappedTransferKeyB64: String,
    ): ByteArray {
        val kek = E2eeCrypto.deriveTransitKey(
            clientPriv = receiverPriv,
            clientPub = receiverPub,
            agentPubB64 = senderEphemeralPubB64,
        )
        return try {
            E2eeCrypto.aeadDecrypt(
                key = kek,
                packedB64 = wrappedTransferKeyB64,
                aad = "drop-key:$transferId",
            )
        } finally {
            kek.fill(0)
        }
    }

    /**
     * Streams plaintext -> 1 MiB XChaCha20-Poly1305 authenticated chunks without loading whole file into RAM.
     * Returns Pair(plainSha256Hex, cipherBytesWritten).
     */
    fun encryptStream(
        transferKey: ByteArray,
        fileId: String,
        plainIn: InputStream,
        cipherOut: OutputStream,
    ): Pair<String, Long> {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(CHUNK_PLAIN_SIZE)
        var chunkIdx = 0
        var cipherTotal = 0L
        while (true) {
            var readTotal = 0
            while (readTotal < buf.size) {
                val n = plainIn.read(buf, readTotal, buf.size - readTotal)
                if (n < 0) break
                readTotal += n
            }
            if (readTotal <= 0 && chunkIdx > 0) break
            if (readTotal > 0) md.update(buf, 0, readTotal)
            val ct = E2eeCrypto.encryptV2Chunk(
                fek = transferKey,
                fileId = "drop_$fileId",
                keyVersion = 1,
                chunkIndex = chunkIdx,
                plain = buf,
                plainLen = readTotal,
            )
            cipherOut.write(ct)
            cipherTotal += ct.size
            chunkIdx++
            if (readTotal < buf.size) break
        }
        cipherOut.flush()
        val shaHex = md.digest().joinToString("") { "%02x".format(it) }
        return Pair(shaHex, cipherTotal)
    }

    fun decryptStream(
        transferKey: ByteArray,
        fileId: String,
        cipherIn: InputStream,
        plainOut: OutputStream,
    ): String {
        val md = MessageDigest.getInstance("SHA-256")
        val maxCt = CHUNK_PLAIN_SIZE + CHUNK_OVERHEAD
        val buf = ByteArray(maxCt)
        var chunkIdx = 0
        while (true) {
            var readTotal = 0
            while (readTotal < buf.size) {
                val n = cipherIn.read(buf, readTotal, buf.size - readTotal)
                if (n < 0) break
                readTotal += n
            }
            if (readTotal <= 0) break
            val slice = if (readTotal == buf.size) buf else buf.copyOf(readTotal)
            val plain = E2eeCrypto.decryptV2Chunk(
                fek = transferKey,
                fileId = "drop_$fileId",
                keyVersion = 1,
                chunkIndex = chunkIdx,
                cipherChunk = slice,
            )
            if (plain.isNotEmpty()) {
                md.update(plain)
                plainOut.write(plain)
            }
            chunkIdx++
            if (readTotal < buf.size) break
        }
        plainOut.flush()
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
