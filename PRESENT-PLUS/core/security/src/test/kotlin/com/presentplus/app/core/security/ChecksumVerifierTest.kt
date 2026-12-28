package com.presentplus.app.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChecksumVerifierTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun verifySha256_validatesMatchingChecksumAndRejectsMismatch() {
        val file = tempFolder.newFile("sample.apk")
        file.writeText("PRESENT-PLUS-APK-PAYLOAD")

        val expected = ChecksumVerifier.sha256Hex(file)
        assertEquals(64, expected.length)
        assertTrue(ChecksumVerifier.verifySha256(file, expected))
        assertFalse(ChecksumVerifier.verifySha256(file, "00000000000000000000000000000000"))
        assertFalse(ChecksumVerifier.verifySha256(file, ""))
    }
}
