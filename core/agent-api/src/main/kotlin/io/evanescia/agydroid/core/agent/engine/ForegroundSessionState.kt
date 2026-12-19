package io.evanescia.agydroid.core.agent.engine

import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState

class ForegroundSessionState {
    enum class Command { ACTIVE, IDLE, STOP, CANCEL, HALT }
    enum class Decision { ACTIVE, IDLE, STOP, HALT }

    var acceptedGeneration = 0L
        private set
    private var handledGeneration = 0L
    private var stopThrough = 0L
    private var stoppedGeneration = 0L

    @Synchronized fun dispatch(command: Command, foreground: Boolean = command != Command.STOP, send: (Long) -> Boolean) {
        if (!foreground && acceptedGeneration <= stoppedGeneration) return
        val target = if (foreground) acceptedGeneration + 1 else acceptedGeneration
        if (command == Command.STOP) stopThrough = maxOf(stopThrough, target)
        if (!send(target)) return
        if (foreground) acceptedGeneration = target
    }

    @Synchronized fun onStartCommand(
        command: Command?, generation: Long, profile: ProductProfile, session: UnifiedChatSessionState,
    ): Decision {
        handledGeneration = maxOf(handledGeneration, generation.takeIf { it > 0L } ?: acceptedGeneration)
        if (command == Command.HALT) {
            stoppedGeneration = acceptedGeneration
            return Decision.HALT
        }
        if (command == Command.STOP) stopThrough = maxOf(stopThrough, generation)
        val live = session.connectionState == ConnectionState.CONNECTING || session.connectionState == ConnectionState.READY
        val active = session.turnPhase != TurnPhase.IDLE
        return when {
            stoppedGeneration > 0L && acceptedGeneration <= stoppedGeneration -> Decision.STOP
            (command == null || command == Command.CANCEL) && !live -> Decision.STOP
            active -> Decision.ACTIVE
            command == null || !live || profile == ProductProfile.CODEX_REMOTE_ONLY -> Decision.STOP
            acceptedGeneration <= stopThrough -> Decision.STOP
            else -> Decision.IDLE
        }
    }

    @Synchronized fun onTimeout() {
        stoppedGeneration = acceptedGeneration
    }

    @Synchronized fun onDestroy() {
        stoppedGeneration = maxOf(stoppedGeneration, handledGeneration)
    }
}
