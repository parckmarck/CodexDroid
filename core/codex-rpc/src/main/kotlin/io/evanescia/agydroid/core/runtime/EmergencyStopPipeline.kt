package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

typealias AcpStopOutcome = BackendStopOutcome

suspend fun EngineOrchestrator.executeStopPipeline(
    startNs: Long,
    source: StopTriggerSource,
    server: LocalMcpServer,
    telemetry: EmergencyStopTelemetry,
    timeoutMs: Long,
    stopBackend: Boolean,
    onLocalStopCompleted: (Long) -> Unit,
): EmergencyStopMetrics {
    val engine = activeEngine.value
    return executeStopPipeline(startNs, source, server.securityGuard, server, server.deviceRouter, telemetry, onLocalStopCompleted) {
        if (engine is CodexAppServerEngine) engine.stopBackendAfterHalt(timeoutMs, stopBackend)
        else engine.emergencyStop(timeoutMs = timeoutMs, stopBackend = stopBackend)
    }
}

suspend fun executeStopPipeline(startNs: Long, source: StopTriggerSource, guard: HostSecurityGuard,
    server: LocalMcpServer, router: DeviceControlRouter, telemetry: EmergencyStopTelemetry?,
    onLocalStopCompleted: (Long) -> Unit, driverCancelTimeoutMs: Long = 500L,
    stopAcp: suspend () -> AcpStopOutcome): EmergencyStopMetrics {
    val timestamp = System.currentTimeMillis()
    guard.triggerEmergencyHalt()
    val guardEnd = System.nanoTime()
    server.onTurnBoundary(abortDrivers = false)
    val mcpEnd = System.nanoTime()
    val immediateFailures = router.abortAccessibilityOperationsSync()
    return withContext(NonCancellable + Dispatchers.IO) {
        supervisorScope {
            val backend = async {
                val start = System.nanoTime()
                stopAcp() to (System.nanoTime() - start) / 1_000_000
            }
            val failures = immediateFailures + router.cancelDriversForHalt(driverCancelTimeoutMs)
            val localEnd = System.nanoTime()
            val total = (localEnd - startNs) / 1_000_000
            runCatching { onLocalStopCompleted(total) }
            val (outcome, backendMs) = backend.await()
            EmergencyStopMetrics(source, timestamp, (guardEnd - startNs) / 1_000_000, (mcpEnd - guardEnd) / 1_000_000,
                (localEnd - mcpEnd) / 1_000_000, total, backendMs, outcome,
                driverCancelSucceeded = failures.isEmpty(),
                driverCancelError = failures.takeIf { it.isNotEmpty() }?.distinct()?.joinToString("; "),
            ).also { telemetry?.record(it) }
        }
    }
}
