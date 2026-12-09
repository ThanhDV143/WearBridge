package com.wearos.ancsbridge.ancs

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal object BridgeDiagnostics {
    data class Snapshot(
        val connection: String = "Idle",
        val mediaAvailable: Boolean = false,
        val hfpMatches: Int = 0,
        val hfpCallCapabilities: Int = 0,
        val hfpRoute: Int? = null,
        val batteryService: Boolean? = null,
        val classic: String = "not_run",
        val pbap: String = "not_run",
        val events: Long = 0,
        val posted: Long = 0,
        val dropped: Long = 0,
        val timeouts: Long = 0,
        val lastPostElapsedMs: Long? = null,
        val recentLatencyMs: List<Long> = emptyList()
    ) {
        fun report(): String = buildString {
            appendLine("WearBridge diagnostics")
            appendLine("connection=$connection media_available=$mediaAvailable")
            appendLine("hfp_selected_account_calls=$hfpMatches hfp_call_capabilities=$hfpCallCapabilities")
            appendLine("hfp_system_route=${hfpRoute ?: "unknown"} battery_service=${batteryService ?: "unknown"}")
            appendLine("classic_sdp=$classic pbap_sample=$pbap")
            appendLine("ancs_events=$events notification_posts=$posted dropped_attributes=$dropped timeouts=$timeouts")
            val samples = recentLatencyMs.sorted()
            if (samples.isNotEmpty()) {
                for (percentile in listOf(50, 95, 99)) {
                    appendLine("post_p${percentile}_ms=${samples[(samples.size * percentile + 99) / 100 - 1]}")
                }
                appendLine("post_latency_samples=${samples.size}")
            }
        }
    }

    private val _state = MutableStateFlow(Snapshot())
    val state = _state.asStateFlow()

    fun connection(name: String) = _state.update { it.copy(connection = name) }
    fun media(available: Boolean) = _state.update { it.copy(mediaAvailable = available) }
    fun hfp(matches: Int, capabilities: Int, route: Int? = null) =
        _state.update { it.copy(hfpMatches = matches, hfpCallCapabilities = capabilities, hfpRoute = route) }
    fun batteryService(available: Boolean?) = _state.update { it.copy(batteryService = available) }
    fun clearClassic() = _state.update { it.copy(classic = "not_run", pbap = "not_run", hfpMatches = 0, hfpCallCapabilities = 0, hfpRoute = null) }
    fun classic(result: String) = _state.update { it.copy(classic = result) }
    fun pbap(result: String) = _state.update { it.copy(pbap = result) }
    fun event() = _state.update { it.copy(events = it.events + 1) }
    fun drop() = _state.update { it.copy(dropped = it.dropped + 1) }
    fun timeout() = _state.update { it.copy(timeouts = it.timeouts + 1) }
    fun posted(startedAt: Long) {
        val now = SystemClock.elapsedRealtime()
        _state.update {
            it.copy(posted = it.posted + 1, lastPostElapsedMs = now,
                recentLatencyMs = (it.recentLatencyMs + (now - startedAt).coerceAtLeast(0)).takeLast(100))
        }
    }
}
