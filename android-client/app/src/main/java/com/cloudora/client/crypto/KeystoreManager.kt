package com.cloudora.client.crypto

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec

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
        }
    }
}
