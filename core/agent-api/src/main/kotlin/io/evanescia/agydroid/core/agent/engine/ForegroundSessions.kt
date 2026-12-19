package io.evanescia.agydroid.core.agent.engine

import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

interface ForegroundSessionBridge {
    fun onSessionConnected()
    fun onTurnActive(statusText: String)
    fun onTurnIdle()
    fun onSessionStopped()
}

private enum class ServiceState { ACTIVE, IDLE, STOPPED }

suspend fun EngineOrchestrator.observeCodexForegroundSessions(
    bridge: ForegroundSessionBridge,
    refreshOverlay: () -> Unit,
) = activeEngine.collectLatest { engine ->
    // ACP already drives this bridge directly, including its approval-specific notification.
    if (engine.kind == EngineKind.AGY_LOCAL) return@collectLatest
    var running = false
    try {
        engine.state.map { snapshot ->
            when {
                snapshot.turnPhase != TurnPhase.IDLE -> ServiceState.ACTIVE
                snapshot.connectionState == ConnectionState.READY -> ServiceState.IDLE
                else -> ServiceState.STOPPED
            }
        }.distinctUntilChanged().collect { state ->
            when (state) {
                ServiceState.ACTIVE -> bridge.onTurnActive("正在执行对话与工具任务（后台防断流保护中）")
                ServiceState.IDLE -> if (running) bridge.onTurnIdle() else bridge.onSessionConnected()
                ServiceState.STOPPED -> if (running) bridge.onSessionStopped()
            }
            running = state != ServiceState.STOPPED
            refreshOverlay()
        }
    } finally {
        // Switching can cancel collection before the old engine's DISCONNECTED emission is delivered.
        if (running) bridge.onSessionStopped()
    }
}
