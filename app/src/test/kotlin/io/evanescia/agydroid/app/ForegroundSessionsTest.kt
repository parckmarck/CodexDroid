package io.evanescia.agydroid.app

import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import io.evanescia.agydroid.core.runtime.AcpSessionController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.Proxy

class ForegroundSessionsTest {
    private val states = EngineKind.entries.associateWith { MutableStateFlow(UnifiedChatSessionState()) }
    private val ready = UnifiedChatSessionState(connectionState = ConnectionState.READY)
    private val events = mutableListOf<String>()
    private val bridge = object : AcpSessionController.ForegroundServiceBridge {
        override fun onSessionConnected() { events += "connected" }
        override fun onTurnActive(statusText: String) { events += "active" }
        override fun onTurnIdle() { events += "idle" }
        override fun onSessionStopped() { events += "stop" }
    }

    private fun createRouter(initialKind: EngineKind, emitDisconnect: Boolean = true): EngineOrchestrator {
        val engines = states.map { (kind, state) ->
            val type = AgentSessionEngine::class.java
            Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { proxy, method, args ->
                when (method.name) {
                    "getKind" -> kind
                    "getState" -> state
                    "equals" -> proxy === args[0]
                    "disconnect" -> {
                        if (emitDisconnect) state.value = UnifiedChatSessionState()
                        Unit
                    }
                    else -> error("Unexpected engine call: $method")
                }
            } as AgentSessionEngine
        }
        return EngineOrchestrator(engines, initialKind)
    }

    @Test fun activeTurnsKeepOneServiceAcrossApprovalAndStopOnSwitchWithoutDuplicatingAcp() = runBlocking {
        val router = createRouter(EngineKind.AGY_LOCAL)
        val observation = launch(Dispatchers.Unconfined) { router.observeForegroundSessions(bridge) {} }
        try {
            val agy = states.getValue(EngineKind.AGY_LOCAL)
            agy.value = ready.copy(turnPhase = TurnPhase.STREAMING)
            agy.value = ready
            for (kind in listOf(EngineKind.CODEX_LOCAL, EngineKind.CODEX_REMOTE)) {
                router.switchTo(kind).getOrThrow()
                val state = states.getValue(kind)
                state.value = ready
                state.value = ready.copy(turnPhase = TurnPhase.STREAMING)
                state.value = ready.copy(turnPhase = TurnPhase.WAITING_APPROVAL)
                state.value = ready.copy(turnPhase = TurnPhase.STREAMING)
                state.value = ready
                if (kind == EngineKind.CODEX_LOCAL) state.value = UnifiedChatSessionState()
            }
            router.switchTo(EngineKind.AGY_LOCAL).getOrThrow()
            val expected = listOf("connected", "active", "idle", "stop")
            assertEquals(expected + expected, events)
        } finally {
            observation.cancelAndJoin()
        }
    }

    @Test fun crashAndDisconnectStopStreamingAndRefreshOverlayAtEachTransition() = runBlocking {
        val router = createRouter(EngineKind.CODEX_LOCAL)
        val local = states.getValue(EngineKind.CODEX_LOCAL)
        local.value = ready
        val observation = launch(Dispatchers.Unconfined) {
            router.observeForegroundSessions(bridge) { events += "refresh" }
        }
        val expected = listOf("connected", "refresh", "active", "refresh", "stop", "refresh")
        try {
            local.value = ready.copy(turnPhase = TurnPhase.STREAMING)
            local.value = UnifiedChatSessionState(connectionState = ConnectionState.CRASH_CIRCUIT_OPEN)
            assertEquals(expected, events)

            local.value = ready
            local.value = ready.copy(turnPhase = TurnPhase.STREAMING)
            local.value = UnifiedChatSessionState(connectionState = ConnectionState.DISCONNECTED)
            assertEquals(expected + expected, events)
        } finally {
            observation.cancelAndJoin()
        }
        assertEquals(expected + expected, events)
    }

    @Test fun switchBeforeDisconnectEmissionStopsOnceAndReleasesLocalCollector() = runBlocking {
        val router = createRouter(EngineKind.CODEX_LOCAL, emitDisconnect = false)
        val local = states.getValue(EngineKind.CODEX_LOCAL)
        val remote = states.getValue(EngineKind.CODEX_REMOTE)
        val observation = launch(Dispatchers.Unconfined) { router.observeForegroundSessions(bridge) {} }
        val expected = listOf("connected", "active", "idle", "stop")
        try {
            local.value = ready
            local.value = ready.copy(turnPhase = TurnPhase.STREAMING)
            // Switching is allowed as soon as the turn ends, while the service is still running.
            local.value = ready
            router.switchTo(EngineKind.CODEX_REMOTE).getOrThrow()
            assertEquals(ready, local.value)
            assertEquals(0, local.subscriptionCount.value)
            assertEquals(1, remote.subscriptionCount.value)
            assertEquals(expected, events)

            local.value = UnifiedChatSessionState()
            assertEquals(expected, events)
        } finally {
            observation.cancelAndJoin()
        }
        assertEquals(0, remote.subscriptionCount.value)
        assertEquals(expected, events)
    }
}
