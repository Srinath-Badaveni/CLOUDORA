package com.pocketcloud.agent.security

import java.text.Normalizer

class UnsafePathException(message: String) : IllegalArgumentException(message)

object PathSanitizer {
    private val UNSAFE_CHARS = Regex("[/\\\\\\x00-\\x1f<>:\"|?*]")
    private val RESERVED_NAMES = buildSet {
        addAll(listOf("con", "prn", "aux", "nul"))
        for (i in 1..9) {
            add("com$i")
            add("lpt$i")
        }
    }

    fun normalizeRelativePath(rawPath: String?): List<String> {
        if (rawPath.isNullOrEmpty()) return emptyList()
        if (rawPath.contains('\u0000')) {
            throw UnsafePathException("Null byte in path")
        }
        val forward = rawPath.replace('\\', '/').trimStart('/')
        val segments = mutableListOf<String>()
        for (seg in forward.split('/')) {
            if (seg.isEmpty() || seg == ".") continue
            if (seg == "..") {
                throw UnsafePathException("Path traversal '..' is forbidden")
            }
            segments.add(seg)
        }
        return segments
    }

    fun sanitizeName(rawName: String?, fallback: String = "untitled"): String {
        if (rawName.isNullOrBlank()) return fallback
        var clean = Normalizer.normalize(rawName.trim(), Normalizer.Form.NFC)
            .replace(UNSAFE_CHARS, "_")
            .trim(' ', '.')

        if (clean.isEmpty() || clean == "." || clean == "..") return fallback
        if (clean.lowercase() in RESERVED_NAMES) {
            clean = "_$clean"
        }
        if (clean.length > 200) {
            val dot = clean.lastIndexOf('.')
            clean = if (dot > 0 && clean.length - dot < 32) {
                val ext = clean.substring(dot)
                clean.substring(0, (200 - ext.length).coerceAtLeast(1)) + ext
            } else {
                clean.substring(0, 200)
            }
        }
        return clean
    }

    fun uniqueName(existingNames: Set<String>, desiredName: String): String {
        if (desiredName !in existingNames) return desiredName
        val dot = desiredName.lastIndexOf('.')
        val base = if (dot > 0) desiredName.substring(0, dot) else desiredName
        val ext = if (dot > 0) desiredName.substring(dot) else ""
        var counter = 1
        while (counter < 10_000) {
            val candidate = "$base ($counter)$ext"
            if (candidate !in existingNames) return candidate
            counter++
        }
        return "$base-${System.currentTimeMillis()}$ext"
    }
}
