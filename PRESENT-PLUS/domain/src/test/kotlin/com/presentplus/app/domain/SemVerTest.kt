package com.presentplus.app.domain

import com.presentplus.app.domain.model.SemVer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SemVerTest {

    @Test
    fun isNewer_comparesSemanticVersionsCorrectly() {
        assertTrue(SemVer.isNewer("1.1.0", "1.0.0"))
        assertTrue(SemVer.isNewer("v1.0.1", "1.0.0"))
        assertTrue(SemVer.isNewer("2.0.0", "1.9.9"))
        assertFalse(SemVer.isNewer("1.0.0", "1.0.0"))
        assertFalse(SemVer.isNewer("1.0.0-beta.1", "1.0.0"))
        assertTrue(SemVer.isNewer("1.0.1-beta.1", "1.0.0"))
    }
}
