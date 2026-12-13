package com.pocketcloud.agent.network

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

internal fun normalizeServerBaseUrl(raw: String): String {
    val trimmed = raw.trim()
    val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
        trimmed
    } else {
        "https://$trimmed"
    }
    val url = withScheme.toHttpUrlOrNull()
        ?: throw IllegalArgumentException("Enter a valid server URL, such as https://your-app.onrender.com")
    val builder = url.newBuilder().query(null).fragment(null)
    val apiIndex = url.encodedPathSegments.indexOfFirst { it.equals("api", ignoreCase = true) }

    if (apiIndex >= 0) {
        for (index in url.encodedPathSegments.lastIndex downTo apiIndex) {
            builder.removePathSegment(index)
        }
    }

    return builder.build().toString().trimEnd('/')
}

internal fun serverApiErrorMessage(action: String, statusCode: Int, responseBody: String): String {
    val serverMessage = runCatching {
        JSONObject(responseBody).optString("error").takeIf { it.isNotBlank() }
    }.getOrNull()

    if (statusCode == 404 &&
        (serverMessage == null || serverMessage.equals("Not Found", ignoreCase = true) || serverMessage.startsWith("Cannot "))
    ) {
        return "Cloudora backend endpoint not found (404). Check that the Server URL is your backend base URL (for example https://your-app.onrender.com), not the frontend URL or a URL ending in /api/auth/login."
    }
    if (serverMessage != null) return serverMessage
    return "$action failed ($statusCode)"
}
