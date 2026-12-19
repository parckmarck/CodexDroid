package io.evanescia.agydroid.app.service

import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState.Command
import io.evanescia.agydroid.core.agent.engine.ForegroundSessionState.Decision
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.ProductProfile.STUDIO_DUAL_ENGINE
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class AgySessionServiceTest {
    private val state = ForegroundSessionState()
    private val ready = UnifiedChatSessionState(connectionState = ConnectionState.READY)
    private val active = ready.copy(turnPhase = TurnPhase.WAITING_APPROVAL)
    private val offline = UnifiedChatSessionState()

    private fun deliver(action: String?, session: UnifiedChatSessionState, generation: Long = 0) =
        state.onStartCommand(AgySessionService.commandFor(action), generation, STUDIO_DUAL_ENGINE, session)

    @Test fun rejectedStartAndIdleUpdateLeaveTheAcceptedStopTargetIntact() {
        state.dispatch(Command.IDLE) { true }
        assertThrows(IllegalStateException::class.java) {
            state.dispatch(Command.ACTIVE) { error("background start denied") }
        }
        state.dispatch(Command.IDLE, foreground = false) { true }
        var target = 0L
        state.dispatch(Command.STOP) { target = it; true }
        assertEquals(1L, target)
        assertEquals(Decision.STOP, deliver(AgySessionService.ACTION_STOP_SERVICE, ready, target))
        state.onDestroy()
        state.dispatch(Command.STOP) { error("already stopped") }
    }

    @Test fun activeAndStopMayArriveBackToBackOrReordered() {
        val commands = listOf(AgySessionService.ACTION_TURN_ACTIVE, AgySessionService.ACTION_STOP_SERVICE)
        for (order in listOf(commands, commands.reversed())) {
            state.dispatch(Command.ACTIVE) { true }
            val generation = state.acceptedGeneration
            state.dispatch(Command.STOP) { true }
            order.forEach { assertEquals(Decision.STOP, deliver(it, ready, generation)) }
            assertEquals(Decision.ACTIVE, deliver(AgySessionService.ACTION_STOP_SERVICE, active, generation))
            state.dispatch(Command.ACTIVE) { true }
            state.onDestroy()
            assertEquals(Decision.IDLE, deliver(AgySessionService.ACTION_STOP_SERVICE, ready, generation))
            assertEquals(Decision.ACTIVE, deliver(AgySessionService.ACTION_TURN_IDLE, active, generation + 1))
        }
    }

    @Test fun idleAndCancelledSessionsNeedALiveEngine() {
        state.dispatch(Command.IDLE) { true }
        val connecting = ready.copy(connectionState = ConnectionState.CONNECTING)
        assertEquals(Decision.IDLE, deliver(AgySessionService.ACTION_SESSION_CONNECTED, connecting, 1))
        assertEquals(Decision.IDLE, deliver(AgySessionService.ACTION_CANCEL_TURN, ready))
        assertEquals(Decision.ACTIVE, deliver(AgySessionService.ACTION_CANCEL_TURN, active))
        assertEquals(Decision.STOP, deliver(AgySessionService.ACTION_TURN_IDLE, offline, 1))
        assertEquals(Decision.STOP, deliver(null, offline))
        assertEquals(Decision.STOP, deliver("unknown", offline))
        state.onDestroy()
        assertEquals(Decision.STOP, deliver(AgySessionService.ACTION_CANCEL_TURN, offline))
        assertEquals(Decision.STOP, deliver(null, offline))
    }

    @Test fun haltAndTimeoutDoNotResurrectQueuedStarts() {
        state.dispatch(Command.ACTIVE) { true }
        assertEquals(Decision.HALT, deliver(AgySessionService.ACTION_EMERGENCY_STOP, active))
        assertEquals(Decision.STOP, deliver(AgySessionService.ACTION_TURN_ACTIVE, active, 1))
        state.dispatch(Command.ACTIVE) { true }
        assertEquals(Decision.ACTIVE, deliver(AgySessionService.ACTION_TURN_ACTIVE, active, 2))
        state.onTimeout()
        state.dispatch(Command.STOP) { error("already timed out") }
        assertEquals(Decision.STOP, deliver(AgySessionService.ACTION_TURN_IDLE, ready, 2))
    }
}
