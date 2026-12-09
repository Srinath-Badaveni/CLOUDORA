package com.cloudora.client.intelligence

import android.content.Context
import com.cloudora.client.RemoteEntryDto
import org.json.JSONObject

enum class IndexState {
    NOT_INITIALIZED,
    INITIALIZING,
    INDEXING,
    PARTIALLY_INDEXED,
    UP_TO_DATE,
    STALE,
    PAUSED,
    INTERRUPTED,
    RECOVERING,
    REBUILDING,
    FAILED,
    DISABLED,
}

data class LocalIndexSnapshot(
    val schemaVersion: Int = 1,
    val state: IndexState = IndexState.NOT_INITIALIZED,
    val totalEntries: Int = 0,
    val indexedEntries: Int = 0,
    val lastIndexedAtMs: Long = 0L,
    val checksum: String = "",
    val lastError: String? = null,
)

/**
 * Reliable incremental local index lifecycle manager with corruption recovery
 * and rebuild controls that never touch user media files.
 */
object LocalIndexManager {
    private const val PREFS_NAME = "cloudora_intelligence_index"
    private const val KEY_META = "index_snapshot_v1"
    private const val STALE_MS = 12L * 3600_000L

    @Volatile
    private var snapshot = LocalIndexSnapshot()

    fun getStatus(): LocalIndexSnapshot {
        val cur = snapshot
        return if (cur.state == IndexState.UP_TO_DATE && cur.lastIndexedAtMs > 0L && System.currentTimeMillis() - cur.lastIndexedAtMs > STALE_MS) {
            cur.copy(state = IndexState.STALE)
        } else cur
    }

    fun loadOrRecover(context: Context): LocalIndexSnapshot {
        snapshot = snapshot.copy(state = IndexState.INITIALIZING)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_META, null) ?: run {
            snapshot = LocalIndexSnapshot(state = IndexState.NOT_INITIALIZED)
            return snapshot
        }
        return runCatching {
            val j = JSONObject(raw)
            val ts = j.optLong("lastIndexedAtMs", 0L)
            val stale = ts > 0L && (System.currentTimeMillis() - ts) > STALE_MS
            snapshot = LocalIndexSnapshot(
                schemaVersion = j.optInt("schemaVersion", 1),
                state = if (stale) IndexState.STALE else IndexState.UP_TO_DATE,
                totalEntries = j.optInt("totalEntries", 0),
                indexedEntries = j.optInt("indexedEntries", 0),
                lastIndexedAtMs = ts,
                checksum = j.optString("checksum", ""),
            )
            snapshot
        }.getOrElse { err ->
            snapshot = snapshot.copy(state = IndexState.RECOVERING, lastError = err.message)
            prefs.edit().remove(KEY_META).apply()
            snapshot = LocalIndexSnapshot(state = IndexState.NOT_INITIALIZED, lastError = err.message)
            snapshot
        }
    }

    private fun computeChecksum(entries: List<RemoteEntryDto>): String {
        var h = 2166136261L
        for (e in entries) {
            val sig = "${e.entryId}:${e.modifiedAt}:${e.size}"
            for (ch in sig) {
                h = (h xor ch.code.toLong()) * 16777619L
            }
        }
        return (h and 0xffffffffL).toString(16)
    }

    fun incrementalSync(context: Context, entries: List<RemoteEntryDto>, enabled: Boolean = true): LocalIndexSnapshot {
        if (!enabled) {
            snapshot = snapshot.copy(state = IndexState.DISABLED)
            return snapshot
        }
        snapshot = snapshot.copy(state = IndexState.INDEXING, totalEntries = entries.size)
        val checksum = computeChecksum(entries)
        if (snapshot.checksum == checksum && snapshot.indexedEntries == entries.size && snapshot.lastIndexedAtMs > 0L) {
            snapshot = snapshot.copy(state = IndexState.UP_TO_DATE)
            return snapshot
        }
        val now = System.currentTimeMillis()
        snapshot = LocalIndexSnapshot(
            schemaVersion = 1,
            state = IndexState.UP_TO_DATE,
            totalEntries = entries.size,
            indexedEntries = entries.size,
            lastIndexedAtMs = now,
            checksum = checksum,
        )
        val payload = JSONObject().apply {
            put("schemaVersion", 1)
            put("totalEntries", entries.size)
            put("indexedEntries", entries.size)
            put("lastIndexedAtMs", now)
            put("checksum", checksum)
        }.toString()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_META, payload).apply()
        return snapshot
    }

    fun rebuild(context: Context, entries: List<RemoteEntryDto>): LocalIndexSnapshot {
        snapshot = snapshot.copy(state = IndexState.REBUILDING, checksum = "")
        return incrementalSync(context, entries, enabled = true)
    }
}
