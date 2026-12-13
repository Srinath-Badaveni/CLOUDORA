package com.pocketcloud.agent

import com.pocketcloud.agent.network.normalizeServerBaseUrl
import com.pocketcloud.agent.network.serverApiErrorMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerApiTest {
    @Test
    fun normalizesServerUrlsWithAnApiSuffix() {
        assertEquals(
            "https://cloudora.example",
            normalizeServerBaseUrl(" https://cloudora.example/api/ "),
        )
        assertEquals(
            "https://cloudora.example/cloudora",
            normalizeServerBaseUrl("https://cloudora.example/cloudora/api"),
        )
    }

    @Test
    fun explainsMissingBackendEndpointsAndPreservesServerErrors() {
        val notFound = serverApiErrorMessage("Login", 404, "<!doctype html>")
        assertTrue(notFound.contains("backend base URL"))
        assertTrue(serverApiErrorMessage("Login", 404, """{"error":"Not Found"}""").contains("backend base URL"))
        assertEquals(
            "Invalid email or password",
            serverApiErrorMessage("Login", 401, """{"error":"Invalid email or password"}"""),
        )
        assertEquals("Login failed (503)", serverApiErrorMessage("Login", 503, ""))
    }
}
