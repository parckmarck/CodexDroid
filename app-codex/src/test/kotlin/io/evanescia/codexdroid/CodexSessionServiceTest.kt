package io.evanescia.codexdroid

import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState.Decision
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.ProductProfile.CODEX_REMOTE_ONLY
import io.evanescia.agydroid.core.agent.model.ProductProfile.CODEX_STANDALONE_FULL
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CodexSessionServiceTest {
    private val profiles = listOf(CODEX_STANDALONE_FULL, CODEX_REMOTE_ONLY)
    private val ready = UnifiedChatSessionState(connectionState = ConnectionState.READY)
    private val active = ready.copy(turnPhase = TurnPhase.STREAMING)
    private val offline = UnifiedChatSessionState()

    @Test fun rejectedStartDoesNotMoveTheStopTarget() {
        for (profile in profiles) {
            val state = ForegroundSessionState()
            state.dispatch(SessionAction.ACTIVE) { true }
            assertThrows(IllegalStateException::class.java) {
                state.dispatch(SessionAction.ACTIVE) { error("background start denied") }
            }
            state.dispatch(SessionAction.IDLE) { false }
            var target = 0L
            state.dispatch(SessionAction.STOP) { target = it; true }
            assertEquals(1L, target)
            assertEquals(Decision.STOP, state.onStartCommand(SessionAction.STOP, target, profile, ready))
            state.onDestroy()
            state.dispatch(SessionAction.STOP) { error("already stopped") }
        }
    }

    @Test fun immediateStopWinsInEitherOrderButCannotStopANewTurn() {
        for (profile in profiles) {
            val commands = listOf(SessionAction.ACTIVE, SessionAction.STOP)
            for (order in listOf(commands, commands.reversed())) {
                val state = ForegroundSessionState()
                commands.forEach { state.dispatch(it) { true } }
                for (action in order) {
                    assertEquals(Decision.STOP, state.onStartCommand(action, 1, profile, ready))
                }
                assertEquals(Decision.ACTIVE, state.onStartCommand(SessionAction.STOP, 1, profile, active))
                state.dispatch(SessionAction.ACTIVE) { true }
                state.onDestroy()
                assertEquals(Decision.ACTIVE, state.onStartCommand(SessionAction.STOP, 1, profile, active))
                val idle = if (profile == CODEX_STANDALONE_FULL) Decision.IDLE else Decision.STOP
                assertEquals(idle, state.onStartCommand(SessionAction.IDLE, 2, profile, ready))
            }
        }
    }

    @Test fun lateNotificationAndRestartCannotOrphanAForegroundService() {
        for (profile in profiles) {
            val state = ForegroundSessionState()
            state.dispatch(SessionAction.ACTIVE) { true }
            state.onStartCommand(SessionAction.STOP, 1, profile, offline)
            state.onDestroy()
            for (action in listOf("io.evanescia.codexdroid.CANCEL", null, "unexpected", "IDLE")) {
                assertEquals(Decision.STOP, state.onStartCommand(CodexSessionService.commandFor(action), 0, profile, offline))
            }
            state.dispatch(SessionAction.ACTIVE) { true }
            val idle = if (profile == CODEX_STANDALONE_FULL) Decision.IDLE else Decision.STOP
            assertEquals(idle, state.onStartCommand(SessionAction.CANCEL, 0, profile, ready))
            assertEquals(Decision.STOP, state.onStartCommand(null, 0, profile, offline))
        }
    }

    @Test fun haltAndTimeoutRetireTheCurrentGeneration() {
        for (profile in profiles) {
            val state = ForegroundSessionState()
            state.dispatch(SessionAction.ACTIVE) { true }
            val halt = CodexSessionService.commandFor("io.evanescia.codexdroid.EMERGENCY_STOP")
            assertEquals(Decision.HALT, state.onStartCommand(halt, 0, profile, active))
            assertEquals(Decision.STOP, state.onStartCommand(SessionAction.ACTIVE, 1, profile, active))
            state.dispatch(SessionAction.ACTIVE) { true }
            assertEquals(Decision.ACTIVE, state.onStartCommand(SessionAction.ACTIVE, 2, profile, active))
            state.onTimeout()
            state.dispatch(SessionAction.STOP) { error("already timed out") }
            assertEquals(Decision.STOP, state.onStartCommand(SessionAction.IDLE, 2, profile, ready))
        }
    }
}
