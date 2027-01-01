package com.cloudora.client.features.capsule

import com.cloudora.client.ClientPrefs
import com.cloudora.client.crypto.E2eeCrypto
import org.json.JSONObject

/**
 * Zero-knowledge Time Capsule cryptography:
 * - Generates a fresh 256-bit CapsuleKey (CK) per capsule.
 * - Encrypts capsule text/voice-note/attachment manifest with XChaCha20-Poly1305.
 * - Wraps CK with creator's VRK for personal/future-self recovery, or with recipient
 *   X25519 + RSA-2048 keys for Family/Friends/Collaborative capsules.
 */
object CapsuleCrypto {
    fun generateCapsuleKey(): ByteArray = E2eeCrypto.generateFileKey()

    fun encryptCapsulePayload(
        capsuleId: String,
        version: Long,
        capsuleKey: ByteArray,
        payload: JSONObject,
    ): String {
        val aad = "capsule:$capsuleId:v$version"
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        return try {
            E2eeCrypto.aeadEncrypt(capsuleKey, bytes, aad)
        } finally {
            bytes.fill(0)
        }
    }

    fun decryptCapsulePayload(
        capsuleId: String,
        version: Long,
        capsuleKey: ByteArray,
        cipherB64: String,
    ): JSONObject {
        val aad = "capsule:$capsuleId:v$version"
        val pt = E2eeCrypto.aeadDecrypt(capsuleKey, cipherB64, aad)
        return try {
            JSONObject(String(pt, Charsets.UTF_8))
        } finally {
            pt.fill(0)
        }
    }

    fun wrapKeyForSelf(
        vrk: ByteArray,
        capsuleId: String,
        userId: String,
        capsuleKey: ByteArray,
    ): String {
        val aad = "capsule-self:$capsuleId:$userId"
        return E2eeCrypto.aeadEncrypt(vrk, capsuleKey, aad)
    }

    fun unwrapKeyForSelf(
        vrk: ByteArray,
        capsuleId: String,
        userId: String,
        wrappedB64: String,
    ): ByteArray {
        val aad = "capsule-self:$capsuleId:$userId"
        return E2eeCrypto.aeadDecrypt(vrk, wrappedB64, aad)
    }

    fun wrapKeyForRecipientDevice(
        prefs: ClientPrefs,
        capsuleId: String,
        capsuleKey: ByteArray,
        targetDeviceId: String,
        targetBoxPubB64: String,
        targetRsaPubB64: String = "",
    ): String {
        val myDev = prefs.getOrCreateClientV3DeviceIdentity()
        val myBoxPub = E2eeCrypto.fromB64Url(myDev.boxPublicKey)
        return try {
            val payload = JSONObject().apply {
                put("capsuleId", capsuleId)
                put("capsuleKeyB64", E2eeCrypto.toB64Url(capsuleKey))
            }
            E2eeCrypto.encryptDeviceSyncPayload(
                payload = payload,
                myBoxPriv = myDev.boxSecretKey,
                myBoxPub = myBoxPub,
                myDeviceId = myDev.deviceId,
                targetDeviceId = targetDeviceId,
                targetBoxPubB64 = targetBoxPubB64,
                targetRsaPubB64 = targetRsaPubB64,
                arkVersion = E2eeCrypto.activeArkVersion,
            ).toString()
        } finally {
            myDev.boxSecretKey.fill(0)
        }
    }
}
