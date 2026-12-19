package io.evanescia.agydroid.core.agent.engine

import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One per host. Register dormant engines; activation never starts a backend eagerly. */
class EngineOrchestrator(
    engines: Collection<AgentSessionEngine>,
    initialKind: EngineKind,
    private val onEngineSwitched: (EngineKind) -> Unit = {},
) {
    private val mutex = Mutex()
    private val registry = engines.associateBy { it.kind }
    private val current = MutableStateFlow(requireNotNull(registry[initialKind]) { "Unregistered engine: $initialKind" })

    init {
        require(registry.size == engines.size) { "Duplicate engine kind" }
    }

    val availableKinds: List<EngineKind> = registry.keys.toList()
    val activeEngine: StateFlow<AgentSessionEngine> = current.asStateFlow()

    fun engineFor(kind: EngineKind): AgentSessionEngine? = registry[kind]

    /** Host-wide operations follow whichever engine is active after acquiring the switch lock. */
    suspend fun <T> withActiveEngine(action: suspend (AgentSessionEngine) -> T): T = mutex.withLock {
        action(current.value)
    }

    /** Serialize commands that can start a process or claim a turn with engine switches. */
    suspend fun <T> withActiveEngine(
        expectedKind: EngineKind,
        action: suspend (AgentSessionEngine) -> T,
    ): T = withActiveEngine { engine ->
        check(engine.kind == expectedKind) { "引擎已切换，请重试" }
        action(engine)
    }

    suspend fun switchTo(kind: EngineKind): Result<AgentSessionEngine> = mutex.withLock {
        val previous = current.value
        val next = registry[kind] ?: return Result.failure(IllegalArgumentException("Unregistered engine: $kind"))
        if (previous !== next && previous.state.value.turnPhase != TurnPhase.IDLE) {
            return Result.failure(IllegalStateException("请先停止当前提问，再切换引擎"))
        }

        // Even a disconnected local session may own a -pgid or have a reconnect pending.
        // Do not publish the next engine until teardown has completed successfully.
        try {
            if (previous !== next) previous.disconnect(reason = "切换至 ${kind.displayName}")
            onEngineSwitched(kind)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Result.failure(e)
        }
        current.value = next
        Result.success(next)
    }
}
