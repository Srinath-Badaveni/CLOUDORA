package com.cloudora.client

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DiagnosticEvent(
    val id: Long,
    val timestampMs: Long,
    val mode: String,
    val target: String,
    val bytes: Long,
    val durationMs: Long,
    val ok: Boolean,
    val detail: String,
) {
    val speedMBps: Double
        get() = if (bytes > 0L && durationMs > 0L) {
            (bytes.toDouble() / (1024.0 * 1024.0)) / (durationMs.toDouble() / 1000.0)
        } else 0.0
}

/**
 * Lightweight thread-safe ring buffer tracking real LAN probes, direct transfers,
 * video chunk speeds (MB/s), latencies (ms), and errors for live debugging.
 */
object TransferDiagnosticsLog {
    private const val MAX_EVENTS = 120
    private var nextId = 1L
    private val lock = Any()
    private val buffer = ArrayDeque<DiagnosticEvent>(MAX_EVENTS)

    private val _events = MutableStateFlow<List<DiagnosticEvent>>(emptyList())
    val events: StateFlow<List<DiagnosticEvent>> = _events.asStateFlow()

    fun record(
        mode: String,
        target: String,
        bytes: Long = 0L,
        durationMs: Long = 0L,
        ok: Boolean = true,
        detail: String = "",
    ) {
        synchronized(lock) {
            if (buffer.size >= MAX_EVENTS) buffer.removeLast()
            buffer.addFirst(
                DiagnosticEvent(
                    id = nextId++,
                    timestampMs = System.currentTimeMillis(),
                    mode = mode,
                    target = target,
                    bytes = bytes,
                    durationMs = durationMs,
                    ok = ok,
                    detail = detail,
                )
            )
            _events.value = buffer.toList()
        }
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _events.value = emptyList()
        }
    }

    fun formatReport(nsdDevices: List<DiscoveredLanDevice>): String {
        val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder()
        sb.append("=== Cloudora LAN & Speed Diagnostics ===\n")
        sb.append("NSD Discovered Peers (${nsdDevices.size}):\n")
        if (nsdDevices.isEmpty()) {
            sb.append("  (none)\n")
        } else {
            nsdDevices.forEach { d ->
                sb.append("  - ${d.serviceName} | id=${d.deviceId} | ${d.baseUrl} | caps=${d.capabilities}\n")
            }
        }
        sb.append("\nRecent Events (${_events.value.size}):\n")
        _events.value.take(50).forEach { ev ->
            val time = fmt.format(Date(ev.timestampMs))
            val status = if (ev.ok) "OK" else "ERR"
            val spd = if (ev.speedMBps > 0.0) String.format(Locale.US, " %.2f MB/s", ev.speedMBps) else ""
            val sizeStr = if (ev.bytes > 0L) " ${ev.bytes / 1024}KB" else ""
            sb.append("[$time] $status [${ev.mode}] ${ev.durationMs}ms$sizeStr$spd | ${ev.target}")
            if (ev.detail.isNotBlank()) sb.append(" | ${ev.detail}")
            sb.append('\n')
        }
        return sb.toString()
    }
}
