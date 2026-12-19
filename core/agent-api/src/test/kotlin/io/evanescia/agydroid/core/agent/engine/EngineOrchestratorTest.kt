package io.evanescia.agydroid.core.agent.engine

import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.EngineKind.AGY_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_REMOTE
import io.evanescia.agydroid.core.agent.model.ImageAttachmentPayload
import io.evanescia.agydroid.core.agent.model.StopOutcome
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class EngineOrchestratorTest {
    private class FakeEngine(override val kind: EngineKind) : AgentSessionEngine {
        override val state = MutableStateFlow(UnifiedChatSessionState())
        var disconnects = 0
        var teardown: suspend () -> Unit = {}

        override suspend fun disconnect(reason: String, forgetSession: Boolean) {
            assertFalse(forgetSession)
            disconnects++
            teardown()
        }

        override suspend fun ensureConnected(workspacePath: String): Nothing = error("Eager connect")
        override suspend fun startNewSession(workspacePath: String): Nothing = error("Eager start")
        override suspend fun loadSession(sessionId: String, workspacePath: String): Nothing = error("Unexpected load")
        override suspend fun listSessions(workspacePath: String): Nothing = error("Unexpected list")
        override fun submitPrompt(
            text: String,
            images: List<ImageAttachmentPayload>,
            workspacePath: String,
            onError: ((Throwable) -> Unit)?,
        ): Boolean {
            state.value = state.value.copy(turnPhase = TurnPhase.STREAMING)
            return true
        }
        override fun cancelActiveTurn(): Unit = error("Unexpected cancel")
        override suspend fun emergencyStop(timeoutMs: Long, stopBackend: Boolean): StopOutcome = error("Unexpected stop")
        override suspend fun selectModel(modelId: String): Nothing = error("Unexpected model")
        override suspend fun selectEffort(effortCliValue: String): Nothing = error("Unexpected effort")
        override fun submitApprovalDecision(requestKey: String, optionId: String): Unit = error("Unexpected approval")
        override fun cancelApprovalPrompt(requestKey: String): Unit = error("Unexpected cancellation")
    }

    private val agy = FakeEngine(AGY_LOCAL)
    private val local = FakeEngine(CODEX_LOCAL)
    private val remote = FakeEngine(CODEX_REMOTE)
    private val orchestrator = EngineOrchestrator(listOf(agy, local, remote), AGY_LOCAL)

    @Test
    fun localToLocalAndLocalToRemoteAlwaysTearDownBeforePublication() = runTest {
        agy.teardown = { assertSame(agy, orchestrator.activeEngine.value) }
        local.teardown = { assertSame(local, orchestrator.activeEngine.value) }
        assertSame(local, orchestrator.switchTo(CODEX_LOCAL).getOrThrow())
        assertEquals(1, agy.disconnects)
        assertSame(remote, orchestrator.switchTo(CODEX_REMOTE).getOrThrow())
        assertEquals(1, local.disconnects)
        assertSame(remote, orchestrator.activeEngine.value)
        assertEquals(0, remote.disconnects)
    }

    @Test
    fun busyOrAwaitingApprovalNeverDisconnects() = runTest {
        for (phase in listOf(TurnPhase.STREAMING, TurnPhase.WAITING_APPROVAL)) {
            agy.state.value = agy.state.value.copy(turnPhase = phase)
            for (kind in listOf(CODEX_LOCAL, CODEX_REMOTE)) {
                assertTrue(orchestrator.switchTo(kind).exceptionOrNull() is IllegalStateException)
            }
        }
        assertSame(agy, orchestrator.activeEngine.value)
        assertEquals(0, agy.disconnects)
    }

    @Test
    fun validatesRegistrationAndNeverDisconnectsOnNoOpOrUnknownKind() = runTest {
        assertThrows(IllegalArgumentException::class.java) { EngineOrchestrator(listOf(agy, agy), AGY_LOCAL) }
        assertThrows(IllegalArgumentException::class.java) { EngineOrchestrator(listOf(agy), CODEX_LOCAL) }
        val single = EngineOrchestrator(listOf(remote), CODEX_REMOTE)
        assertSame(remote, single.switchTo(CODEX_REMOTE).getOrThrow())
        assertTrue(single.switchTo(AGY_LOCAL).isFailure)
        assertEquals(0, remote.disconnects)
    }

    @Test
    fun concurrentSwitchesSerializeAndCannotStartStaleEngine() = runTest {
        val release = CompletableDeferred<Unit>()
        agy.teardown = { release.await() }
        val first = async(start = CoroutineStart.UNDISPATCHED) { orchestrator.switchTo(CODEX_LOCAL) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { orchestrator.switchTo(CODEX_REMOTE) }
        var staleActionRan = false
        val stale = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { orchestrator.withActiveEngine(AGY_LOCAL) { staleActionRan = true } }
        }
        assertSame(agy, orchestrator.activeEngine.value)
        assertEquals(1, agy.disconnects)
        assertFalse(second.isCompleted)
        assertFalse(stale.isCompleted)
        release.complete(Unit)
        assertSame(local, first.await().getOrThrow())
        assertSame(remote, second.await().getOrThrow())
        assertTrue(stale.await().isFailure)
        assertFalse(staleActionRan)
        assertEquals(1, local.disconnects)
        assertSame(remote, orchestrator.activeEngine.value)
    }

    @Test
    fun hostOperationResolvesTheEngineOnlyAfterSwitchCompletes() = runTest {
        val release = CompletableDeferred<Unit>()
        agy.teardown = { release.await() }
        val switching = async(start = CoroutineStart.UNDISPATCHED) { orchestrator.switchTo(CODEX_LOCAL) }
        val operation = async(start = CoroutineStart.UNDISPATCHED) {
            orchestrator.withActiveEngine { it }
        }
        assertFalse(operation.isCompleted)
        release.complete(Unit)
        assertSame(local, switching.await().getOrThrow())
        assertSame(local, operation.await())
    }

    @Test
    fun switchRechecksTurnAfterAnInFlightCommandClaimsIt() = runTest {
        val release = CompletableDeferred<Unit>()
        val command = async(start = CoroutineStart.UNDISPATCHED) {
            orchestrator.withActiveEngine(AGY_LOCAL) {
                release.await()
                it.submitPrompt("test", workspacePath = "/")
            }
        }
        val switch = async(start = CoroutineStart.UNDISPATCHED) { orchestrator.switchTo(CODEX_REMOTE) }
        assertFalse(switch.isCompleted)
        release.complete(Unit)
        assertTrue(command.await())
        assertTrue(switch.await().isFailure)
        assertEquals(0, agy.disconnects)
    }

    @Test
    fun survivingGroupMemberKeepsPreviousEngineUntilVerifiedRetry() = runTest {
        var survivor = true
        val published = mutableListOf<EngineKind>()
        val router = EngineOrchestrator(listOf(local, remote), CODEX_LOCAL) { published += it }
        local.teardown = { check(!survivor) { "Agent process group did not exit after SIGKILL" } }
        assertTrue(router.switchTo(CODEX_REMOTE).exceptionOrNull() is IllegalStateException)
        assertSame(local, router.activeEngine.value)
        assertTrue(published.isEmpty())
        survivor = false
        assertSame(remote, router.switchTo(CODEX_REMOTE).getOrThrow())
        assertEquals(2, local.disconnects)
        assertEquals(listOf(CODEX_REMOTE), published)
    }

    @Test
    fun failedOrCancelledDisconnectNeverActivatesNextEngine() = runTest {
        val failed = IOException("process group still alive")
        agy.teardown = { throw failed }
        assertSame(failed, orchestrator.switchTo(CODEX_LOCAL).exceptionOrNull())
        assertSame(agy, orchestrator.activeEngine.value)
        val cancelled = CancellationException("cancelled")
        agy.teardown = { throw cancelled }
        assertSame(cancelled, runCatching { orchestrator.switchTo(CODEX_REMOTE) }.exceptionOrNull())
        assertSame(agy, orchestrator.activeEngine.value)
    }
}
