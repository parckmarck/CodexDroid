package io.evanescia.agydroid.core.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.ceil

enum class StopTriggerSource { OVERLAY_BALL, NOTIFICATION, SETTINGS_UI, API }
enum class BackendStopOutcome { NO_ACTIVE_TURN, COOPERATIVE_CANCELLED, HARD_KILLED_UNCONFIRMED, HARD_KILLED_TIMEOUT }

data class EmergencyStopMetrics(
    val triggerSource: StopTriggerSource,
    val triggeredAtEpochMs: Long,
    val guardHaltLatencyMs: Long,
    val mcpAbortLatencyMs: Long,
    val driverKillLatencyMs: Long,
    val totalLocalStopMs: Long,
    val acpCancelLatencyMs: Long,
    val acpOutcome: BackendStopOutcome,
    val driverCancelSucceeded: Boolean = true,
    val driverCancelError: String? = null,
) {
    val withinLocalSla500Ms get() = driverCancelSucceeded && totalLocalStopMs <= 500
}

data class EmergencyStopStats(
    val totalTriggers: Long = 0,
    val slaPassCount: Long = 0,
    val slaPassRate: Double = 0.0,
    val localStopAvgMs: Double = 0.0,
    val localStopP50Ms: Long = 0,
    val localStopP95Ms: Long = 0,
    val localStopMaxMs: Long = 0,
    val lastEvent: EmergencyStopMetrics? = null,
    val recentEvents: List<EmergencyStopMetrics> = emptyList(),
)

class EmergencyStopTelemetry(private val capacity: Int = 100) {
    init { require(capacity > 0) }
    private val state = MutableStateFlow(EmergencyStopStats())
    val stats = state.asStateFlow()

    /** Percentiles use nearest rank over recent triggers; counts, mean and max are lifetime values. */
    @Synchronized fun record(event: EmergencyStopMetrics) {
        val old = state.value
        val events = (old.recentEvents + event).sortedBy { it.triggeredAtEpochMs }.takeLast(capacity)
        val values = events.map { it.totalLocalStopMs }.sorted()
        fun percentile(p: Double) = values[ceil(p * values.size).toInt() - 1]
        val n = old.totalTriggers + 1
        val passes = old.slaPassCount + if (event.withinLocalSla500Ms) 1 else 0
        state.value = EmergencyStopStats(
            totalTriggers = n,
            slaPassCount = passes,
            slaPassRate = passes.toDouble() / n,
            localStopAvgMs = old.localStopAvgMs + (event.totalLocalStopMs - old.localStopAvgMs) / n,
            localStopP50Ms = percentile(.50),
            localStopP95Ms = percentile(.95),
            localStopMaxMs = maxOf(old.localStopMaxMs, event.totalLocalStopMs),
            lastEvent = events.last(),
            recentEvents = events,
        )
    }
}
