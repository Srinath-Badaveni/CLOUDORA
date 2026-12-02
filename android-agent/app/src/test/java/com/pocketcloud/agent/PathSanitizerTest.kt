package com.pocketcloud.agent

import com.pocketcloud.agent.security.PathSanitizer
import com.pocketcloud.agent.security.UnsafePathException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PathSanitizerTest {
    @Test
    fun blocksPathTraversalAndNullBytes() {
        assertThrows(UnsafePathException::class.java) {
            PathSanitizer.normalizeRelativePath("../secret")
        }
        assertThrows(UnsafePathException::class.java) {
            PathSanitizer.normalizeRelativePath("photos/../../etc/passwd")
        }
        assertThrows(UnsafePathException::class.java) {
            PathSanitizer.normalizeRelativePath("file\u0000.txt")
        }
    }

    @Test
    fun normalizesValidRelativePaths() {
        assertEquals(listOf("DCIM", "Camera"), PathSanitizer.normalizeRelativePath("/DCIM\\Camera/"))
        assertEquals(emptyList<String>(), PathSanitizer.normalizeRelativePath(""))
    }

    @Test
    fun sanitizesReservedAndUnsafeFilenames() {
        assertEquals("_CON", PathSanitizer.sanitizeName("CON"))
        assertEquals("my_file_.txt", PathSanitizer.sanitizeName("my:file?.txt"))
        assertEquals("untitled", PathSanitizer.sanitizeName("   ...  "))
    }

    @Test
    fun generatesUniqueDuplicateSafeNames() {
        val existing = setOf("photo.jpg", "photo (1).jpg")
        assertEquals("photo (2).jpg", PathSanitizer.uniqueName(existing, "photo.jpg"))
        assertEquals("video.mp4", PathSanitizer.uniqueName(existing, "video.mp4"))
    }
}
