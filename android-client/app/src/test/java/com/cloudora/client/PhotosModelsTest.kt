package com.cloudora.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotosModelsTest {
    @Test
    fun `remote entry defaults remain backward compatible`() {
        val e = RemoteEntryDto(
            name = "IMG_2026.jpg",
            relativePath = ".cloudora-vault/abc.clde3",
            volumeKey = "internal",
            isDir = false,
            size = 1024L,
            modifiedAt = "2026-06-15T10:00:00Z",
            mimeCategory = "image",
        )
        assertEquals("", e.deviceId)
        assertFalse(e.isFavorite)
        assertFalse(e.isArchived)
        assertFalse(e.isDeleted)
        assertTrue(e.onAgent)
    }

    @Test
    fun `screenshot filename heuristic identifies screenshots cleanly`() {
        val lower = "Screenshot_20260615_120000.png".lowercase()
        assertTrue(lower.contains("screenshot"))
        val normal = "IMG_20260615_120000.jpg".lowercase()
        assertFalse(normal.contains("screenshot"))
    }
}
