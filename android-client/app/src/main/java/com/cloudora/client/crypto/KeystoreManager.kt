package com.cloudora.client.crypto

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Hardware-backed AndroidKeyStore wrapping manager for sealing the client's
 * Account Root Key and Vault Keys locally at rest.
 *
 * Uses StrongBox when available on API 28+, falling back cleanly to TEE or
 * software-backed AndroidKeyStore without breaking devices lacking StrongBox.
 */
object KeystoreManager {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "cloudora_e2ee_v3_device_wrapping_key"
    private const val RSA_KEY_ALIAS = "cloudora_e2ee_v3_device_rsa2048"
    private const val GCM_TAG_BITS = 128

    private fun getOrCreateWrappingKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val strongBoxSpec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setIsStrongBoxBacked(true)
                    .build()
                keyGen.init(strongBoxSpec)
                return keyGen.generateKey()
            } catch (_: Throwable) {
                // StrongBox unavailable or refused; fall through to TEE/standard Keystore
            }
        }

        val standardSpec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(standardSpec)
        return keyGen.generateKey()
    }

    /**
     * Reports honest hardware backing status based on KeyInfo inspection rather
     * than assuming StrongBox/TEE on all Android devices.
     */
    fun hardwareSecurityLevel(): String {
        return try {
            val key = getOrCreateWrappingKey()
            val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
            val info = factory.getKeySpec(key, KeyInfo::class.java) as? KeyInfo
                ?: return "software_keystore_aes256"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                when (info.securityLevel) {
                    KeyProperties.SECURITY_LEVEL_STRONGBOX -> "strongbox_keystore_aes256"
                    KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "tee_keystore_aes256"
                    else -> "software_keystore_aes256"
                }
            } else {
                @Suppress("DEPRECATION")
                if (info.isInsideSecureHardware) "tee_keystore_aes256" else "software_keystore_aes256"
            }
        } catch (_: Throwable) {
            "software_keystore_aes256"
        }
    }

    /**
     * Encrypts [plaintext] using AndroidKeyStore AES-256-GCM and returns a
     * self-contained JSON string containing the random IV and ciphertext.
     */
    fun sealBytes(plaintext: ByteArray): String {
        val key = getOrCreateWrappingKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ciphertext = cipher.doFinal(plaintext)
        val iv = cipher.iv
        return JSONObject().apply {
            put("v", 1)
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("ct", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
        }.toString()
    }

    /**
     * Decrypts a payload previously created by [sealBytes].
     */
    fun unsealBytes(sealedJson: String): ByteArray {
        val obj = JSONObject(sealedJson)
        val iv = Base64.decode(obj.getString("iv"), Base64.NO_WRAP)
        val ct = Base64.decode(obj.getString("ct"), Base64.NO_WRAP)
        val key = getOrCreateWrappingKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ct)
    }

    fun deleteWrappingKey() {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(KEY_ALIAS)) {
                ks.deleteEntry(KEY_ALIAS)
            }
            if (ks.containsAlias(RSA_KEY_ALIAS)) {
                ks.deleteEntry(RSA_KEY_ALIAS)
            }
        }
    }

    /**
     * Loads or generates a hardware-backed RSA-2048 keypair in AndroidKeyStore
     * (StrongBox on API 28+ when supported, falling back to TEE/software Keystore).
     * Private key material never leaves the AndroidKeyStore hardware boundary.
     */
    private fun getOrCreateRsaEntry(): KeyStore.PrivateKeyEntry {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = runCatching { ks.getEntry(RSA_KEY_ALIAS, null) as? KeyStore.PrivateKeyEntry }.getOrNull()
        if (existing != null) return existing

        val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val sbSpec = KeyGenParameterSpec.Builder(
                    RSA_KEY_ALIAS,
                    KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_ENCRYPT
                )
                    .setKeySize(2048)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .setIsStrongBoxBacked(true)
                    .build()
                kpg.initialize(sbSpec)
                kpg.generateKeyPair()
                ks.load(null)
                return ks.getEntry(RSA_KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
            } catch (_: Throwable) {
                // StrongBox unavailable or refused; fall back cleanly to TEE/standard Keystore
            }
        }

        val stdSpec = KeyGenParameterSpec.Builder(
            RSA_KEY_ALIAS,
            KeyProperties.PURPOSE_DECRYPT or KeyProperties.PURPOSE_ENCRYPT
        )
            .setKeySize(2048)
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .build()
        kpg.initialize(stdSpec)
        kpg.generateKeyPair()
        ks.load(null)
        return ks.getEntry(RSA_KEY_ALIAS, null) as KeyStore.PrivateKeyEntry
    }

    /**
     * Exports the X.509 SPKI public key (standard Base64) matching WebCrypto `spki`.
     */
    fun getRsaPublicKeySpkiB64(): String {
        val entry = getOrCreateRsaEntry()
        val spki = entry.certificate.publicKey.encoded
        return Base64.encodeToString(spki, Base64.NO_WRAP)
    }

    /**
     * Unwraps a hybrid RSA-OAEP-2048 (SHA-256) + AES-256-GCM device sync payload
     * directly inside AndroidKeyStore without ever exposing the RSA private key.
     */
    fun rsaUnwrapHybrid(
        rsaWrappedKeyB64: String,
        payloadIvB64: String,
        payloadCipherB64: String,
    ): ByteArray {
        val privKey: PrivateKey = getOrCreateRsaEntry().privateKey
        val rsaBytes = Base64.decode(rsaWrappedKeyB64, Base64.DEFAULT)
        val ewkRaw = try {
            val cipher = Cipher.getInstance("RSA/ECB/OAEPPadding")
            val oaepParams = OAEPParameterSpec(
                "SHA-256",
                "MGF1",
                MGF1ParameterSpec.SHA256,
                PSource.PSpecified.DEFAULT,
            )
            cipher.init(Cipher.DECRYPT_MODE, privKey, oaepParams)
            cipher.doFinal(rsaBytes)
        } catch (_: Throwable) {
            val fallbackCipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
            fallbackCipher.init(Cipher.DECRYPT_MODE, privKey)
            fallbackCipher.doFinal(rsaBytes)
        }
        return try {
            val iv = Base64.decode(payloadIvB64, Base64.DEFAULT)
            val ct = Base64.decode(payloadCipherB64, Base64.DEFAULT)
            val aesCipher = Cipher.getInstance("AES/GCM/NoPadding")
            aesCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(ewkRaw, "AES"), GCMParameterSpec(GCM_TAG_BITS, iv))
            aesCipher.doFinal(ct)
        } finally {
            ewkRaw.fill(0)
        }
    }
}
