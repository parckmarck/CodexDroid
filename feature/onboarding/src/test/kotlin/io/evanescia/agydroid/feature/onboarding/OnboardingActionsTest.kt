package io.evanescia.agydroid.feature.onboarding

import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_REMOTE
import io.evanescia.agydroid.core.agent.model.ImageAttachmentPayload
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class OnboardingActionsTest {
    private class FakeEngine(override val kind: EngineKind) : AgentSessionEngine {
        override val state = MutableStateFlow(UnifiedChatSessionState())
        override suspend fun disconnect(reason: String, forgetSession: Boolean) = Unit

        override suspend fun ensureConnected(workspacePath: String): Nothing = error("Unexpected connect")
        override suspend fun startNewSession(workspacePath: String): Nothing = error("Unexpected start")
        override suspend fun loadSession(sessionId: String, workspacePath: String): Nothing = error("Unexpected load")
        override suspend fun listSessions(workspacePath: String): Nothing = error("Unexpected list")
        override fun submitPrompt(
            text: String,
            images: List<ImageAttachmentPayload>,
            workspacePath: String,
            onError: ((Throwable) -> Unit)?,
        ): Nothing = error("Unexpected prompt")
        override fun cancelActiveTurn(): Nothing = error("Unexpected cancel")
        override suspend fun emergencyStop(timeoutMs: Long, stopBackend: Boolean): Nothing = error("Unexpected stop")
        override suspend fun selectModel(modelId: String): Nothing = error("Unexpected model")
        override suspend fun selectEffort(effortCliValue: String): Nothing = error("Unexpected effort")
        override fun submitApprovalDecision(requestKey: String, optionId: String): Nothing = error("Unexpected approval")
        override fun cancelApprovalPrompt(requestKey: String): Nothing = error("Unexpected cancellation")
    }

    private val local = FakeEngine(CODEX_LOCAL)
    private val remote = FakeEngine(CODEX_REMOTE)
    private val orchestrator = EngineOrchestrator(listOf(local, remote), CODEX_LOCAL)

    @Test
    fun guardedClearsBusyAndAdvancesRevisionOnSuccessAndFailure() = runTest {
        val actions = OnboardingActions(this, orchestrator, CODEX_LOCAL)
        assertFalse(actions.busy)
        assertEquals(0, actions.revision)
        val result = actions.guarded {
            assertTrue(actions.busy)
            assertEquals(0, actions.revision)
            "done"
        }
        assertEquals("done", result)
        assertFalse(actions.busy)
        assertEquals(1, actions.revision)

        val failure = IllegalArgumentException("failed")
        val thrown = runCatching {
            actions.guarded<Unit> {
                assertTrue(actions.busy)
                assertEquals(1, actions.revision)
                throw failure
            }
        }.exceptionOrNull()
        assertSame(failure, thrown)
        assertFalse(actions.busy)
        assertEquals(2, actions.revision)
    }

    private suspend fun assertRejected(actions: OnboardingActions) {
        val failure = runCatching { actions.guarded { fail("Rejected action ran") } }.exceptionOrNull()
        assertTrue("Expected guard rejection, got $failure", failure is IllegalStateException)
    }

    @Test
    fun guardedRejectsStreamingAndApprovalTurns() = runTest {
        val actions = OnboardingActions(this, orchestrator, CODEX_LOCAL)
        for (phase in listOf(TurnPhase.STREAMING, TurnPhase.WAITING_APPROVAL)) {
            local.state.value = local.state.value.copy(turnPhase = phase)
            assertRejected(actions)
            assertFalse(actions.busy)
        }
        assertEquals(2, actions.revision)
    }

    @Test
    fun guardedRejectsActionsBoundToThePreviousEngine() = runTest {
        val actions = OnboardingActions(this, orchestrator, CODEX_LOCAL)
        assertSame(remote, orchestrator.switchTo(CODEX_REMOTE).getOrThrow())
        assertRejected(actions)
        assertFalse(actions.busy)
        assertEquals(1, actions.revision)
    }

    @Test
    fun overlappingActionIsRejectedImmediatelyWithoutFinishingTheFirst() = runTest {
        val actions = OnboardingActions(this, orchestrator, CODEX_LOCAL)
        val release = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) {
            actions.guarded { release.await() }
        }
        assertTrue(actions.busy)
        val second = async(start = CoroutineStart.UNDISPATCHED) { assertRejected(actions) }
        assertTrue("Second action queued behind the engine lock", second.isCompleted)
        second.await()
        assertFalse(first.isCompleted)
        assertTrue(actions.busy)
        assertEquals(0, actions.revision)

        release.complete(Unit)
        first.await()
        assertFalse(actions.busy)
        assertEquals(1, actions.revision)
    }

    @Test
    fun launchRedactsBothSecretsBeforeReportingFailure() = runTest {
        val actions = OnboardingActions(this, orchestrator, CODEX_LOCAL)
        val failures = mutableListOf<String>()
        actions.launch(onFailure = { failures += it }) {
            error("Failed sk-1234567890abcdef123456 Bearer xyz")
        }
        testScheduler.runCurrent()
        assertEquals(listOf("Failed sk-[REDACTED] Bearer [REDACTED]"), failures)
        assertFalse(actions.busy)
        assertEquals(1, actions.revision)
    }

    @Test
    fun deviceControlCanAcquireTheOrchestratorLockItself() = runTest {
        val actions = OnboardingActions(this, orchestrator, CODEX_LOCAL)
        var acquired: AgentSessionEngine? = null
        actions.launchDeviceControl(onFailure = { fail(it) }) {
            orchestrator.withActiveEngine { engine ->
                assertTrue(actions.busy)
                acquired = engine
            }
        }
        testScheduler.runCurrent()
        assertSame(local, acquired)
        assertFalse(actions.busy)
        assertEquals(1, actions.revision)
    }
}
