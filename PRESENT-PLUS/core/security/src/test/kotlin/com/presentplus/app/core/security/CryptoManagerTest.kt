package com.presentplus.app.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoManagerTest {

    private val cryptoManager = CryptoManager()

    @Test
    fun pinHashing_verifiesCorrectPinAndRejectsWrongPin() {
        val hash = cryptoManager.hashPin("2468")
        assertTrue(cryptoManager.verifyPin("2468", hash))
        assertFalse(cryptoManager.verifyPin("1357", hash))
        assertFalse(cryptoManager.verifyPin("2468", ""))
    }

    @Test
    fun passphraseEncryption_roundTripsPlaintext() {
        val secret = "{\"tasks\":[{\"title\":\"Test offline task\"}]}"
        val passphrase = "strong-offline-passphrase"
        val encrypted = cryptoManager.encryptWithPassphrase(secret, passphrase)
        val decrypted = cryptoManager.decryptWithPassphrase(encrypted, passphrase)
        assertEquals(secret, decrypted)
    }

    @Test(expected = Exception::class)
    fun passphraseDecryption_failsWithWrongPassphrase() {
        val encrypted = cryptoManager.encryptWithPassphrase("sensitive-data", "correct-pass")
        cryptoManager.decryptWithPassphrase(encrypted, "wrong-pass")
    }
}
