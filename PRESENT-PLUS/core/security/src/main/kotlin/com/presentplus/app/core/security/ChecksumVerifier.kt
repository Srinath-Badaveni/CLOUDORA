package com.presentplus.app.core.security

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

object ChecksumVerifier {

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { fis ->
            val buffer = ByteArray(8192)
            var read = fis.read(buffer)
            while (read != -1) {
                digest.update(buffer, 0, read)
                read = fis.read(buffer)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verifySha256(file: File, expectedHex: String): Boolean {
        val normalizedExpected = expectedHex.trim().lowercase().substringBefore(" ")
        if (normalizedExpected.isBlank()) return false
        val actual = sha256Hex(file).lowercase()
        return MessageDigest.isEqual(actual.toByteArray(), normalizedExpected.toByteArray())
    }
}
