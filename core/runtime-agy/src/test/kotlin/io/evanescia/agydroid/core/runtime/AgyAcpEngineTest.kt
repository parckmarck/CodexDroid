package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.protocol.AgentCapabilities
import io.evanescia.agydroid.core.acp.protocol.AgentInfo
import io.evanescia.agydroid.core.acp.protocol.ContentBlock
import io.evanescia.agydroid.core.acp.protocol.InitializeResult
import io.evanescia.agydroid.core.acp.protocol.ParsedSessionUpdate
import io.evanescia.agydroid.core.acp.protocol.PermissionOption
import io.evanescia.agydroid.core.acp.protocol.PermissionToolCallDescriptor
import io.evanescia.agydroid.core.acp.protocol.PlanEntryItem
import io.evanescia.agydroid.core.acp.protocol.PromptCapabilities
import io.evanescia.agydroid.core.acp.protocol.RequestPermissionParams
import io.evanescia.agydroid.core.acp.protocol.RequestPermissionResult
import io.evanescia.agydroid.core.acp.protocol.SessionConfigOption
import io.evanescia.agydroid.core.acp.protocol.SessionConfigParser
import io.evanescia.agydroid.core.acp.protocol.SessionConfigSelectItem
import io.evanescia.agydroid.core.acp.protocol.SessionInfoItem
import io.evanescia.agydroid.core.acp.protocol.ToolCallLocation
import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.model.ApprovalKind
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ImageAttachmentPayload
import io.evanescia.agydroid.core.agent.model.StopOutcome
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class AgyAcpEngineTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths.fromAppDataDir(temp.root, "/system/lib64") }
    private val store = InMemoryRuntimeSecretStore()
    private val binaries by lazy { AgyBinaryManager(paths, store, smokeTester = scriptSmokeTester(paths)) }

    private fun TestScope.controller() = AgyAcpEngine(
        paths, ProotCommandBuilder(paths), store, binaries,
        repository = SessionRepository(scope = backgroundScope, clockMs = { testScheduler.currentTime }),
        scope = backgroundScope,
        primaryAbiProvider = { "x86_64" },
    )

    @Test
    fun valueUsesLiveSnapshotWhileCollectorsKeepTheRepositoryThrottle() = runTest {
        val controller = controller()
        val engine: AgentSessionEngine = controller
        val repo = controller.repository
        val events = mutableListOf<UnifiedChatSessionState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.state.collect { events.add(it) }
        }
        assertEquals(EngineKind.AGY_LOCAL, engine.kind)
        repo.updateConnectionStatus(SessionRepository.ConnectionState.CONNECTING, "connecting")
        assertEquals(ConnectionState.CONNECTING, events.last().connectionState)
        repo.onInitialized(
            InitializeResult(1, AgentCapabilities(true, PromptCapabilities(image = true)), AgentInfo("agy", "1.2")),
            "/work", canRollbackBinary = true,
        )
        repo.onSessionActivated("s", "/work", true, "Test")
        repo.updateAvailableSessions(listOf(SessionInfoItem("s", "/work", "Test")))
        repo.updateSessionConfigOptions(listOf(
            SessionConfigOption(SessionConfigParser.LEGACY_MODEL_CONFIG_ID, "Model", currentValue = "m",
                options = listOf(SessionConfigSelectItem("m", "Model M", "info", "Group"))),
            SessionConfigOption("effort", "Effort", currentValue = "high"),
        ))
        repo.beginUserPromptTurn("hello", listOf(
            SessionRepository.ImageAttachmentPreview("a.jpg", "image/jpeg", 20, 10, 1024, "data"),
        ))
        val initial = events.last()
        assertEquals(ConnectionState.READY, initial.connectionState)
        assertEquals(TurnPhase.STREAMING, initial.turnPhase)
        assertTrue(initial.supportsHistoryLoad && initial.supportsImageInput && initial.canRollbackBinary)
        assertEquals("1.2", initial.agentVersion)
        assertEquals("Test", initial.availableSessions.single().title)
        assertEquals("model", initial.modelConfigOption?.category)
        assertEquals("Group", initial.modelConfigOption?.options?.single()?.groupName)
        assertEquals("high", initial.thoughtLevelConfigOption?.currentValue)
        val user = initial.timeline.single() as UnifiedTimelineEntry.UserMessage
        assertEquals(listOf("a.jpg (20x10, 1KB)"), user.imageSummaries)

        val count = events.size
        repo.applySessionUpdate(ParsedSessionUpdate.AgentMessageChunk("s", "m", ContentBlock.text("a")))
        repo.applySessionUpdate(ParsedSessionUpdate.AgentThoughtChunk("s", "m", "thought"))
        repo.applySessionUpdate(ParsedSessionUpdate.AgentMessageChunk("s", "m", ContentBlock.text("b")))
        val live = engine.state.value.timeline.last() as UnifiedTimelineEntry.AgentMessage
        assertEquals("ab", live.text)
        assertEquals("thought", live.thoughtText)
        assertTrue(live.isStreaming)
        assertEquals(engine.state.value, engine.state.replayCache.single())
        advanceTimeBy(39)
        runCurrent()
        assertEquals(count, events.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(count + 1, events.size)
        assertEquals(live, events.last().timeline.last())
        repo.applySessionUpdate(ParsedSessionUpdate.PlanUpdated("s", listOf(PlanEntryItem("step"))))
        repo.completePromptTurn("end_turn")
        assertEquals(TurnPhase.IDLE, events.last().turnPhase)
        assertEquals("end_turn", events.last().lastStopReason)
        assertEquals("step", (events.last().timeline.last() as UnifiedTimelineEntry.PlanCard).entries.single().content)
    }

    @Test
    fun approvalQueueUsesOriginalKeysAndCancelsAtFiveMinutes() = runTest {
        val controller = controller()
        val engine: AgentSessionEngine = controller
        val repo = controller.repository
        val events = mutableListOf<UnifiedChatSessionState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.state.collect { events.add(it) }
        }
        repo.onSessionActivated("s", "/work", true)
        repo.beginUserPromptTurn("hello")
        fun request(kind: String) = async(start = CoroutineStart.UNDISPATCHED) {
            repo.awaitUserPermissionDecision(JsonPrimitive(7), RequestPermissionParams(
                "s", PermissionToolCallDescriptor("tool", title = "Run", kind = kind),
                listOf(PermissionOption("yes", "Yes", "allow_once")),
            ))
        }
        val one = request("execute")
        val two = request("edit")
        val first = requireNotNull(engine.state.value.pendingApproval)
        assertEquals(first, events.last().pendingApproval)
        assertEquals(TurnPhase.WAITING_APPROVAL, engine.state.value.turnPhase)
        assertEquals(ApprovalKind.COMMAND, first.kind)
        assertEquals(300_000L, first.expiresAtEpochMs - first.createdAtEpochMs)
        engine.submitApprovalDecision(first.requestKey, first.options.single().optionId)
        assertEquals(RequestPermissionResult.selected("yes"), one.await())
        val second = requireNotNull(engine.state.value.pendingApproval)
        assertEquals(second, events.last().pendingApproval)
        assertEquals(ApprovalKind.FILE_PATCH, second.kind)
        assertEquals("edit", second.toolKind)
        assertNull(second.unifiedDiff)
        engine.submitApprovalDecision(first.requestKey, "yes")
        runCurrent()
        assertFalse(two.isCompleted)
        engine.cancelApprovalPrompt(second.requestKey)
        assertEquals(RequestPermissionResult.cancelled(), two.await())
        assertNull(engine.state.value.pendingApproval)
        val timed = request("read")
        advanceTimeBy(299_999)
        runCurrent()
        assertFalse(timed.isCompleted)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(RequestPermissionResult.cancelled(), timed.await())
        assertEquals(TurnPhase.STREAMING, engine.state.value.turnPhase)
        repo.completePromptTurn("end_turn")
    }

    @Test
    fun interruptedToolIsNeverReplayedAndManualReconnectResetsCircuit() = runTest {
        val controller = controller()
        val engine: AgentSessionEngine = controller
        val repo = controller.repository
        repo.onSessionActivated("s", "/work", true)
        repo.beginUserPromptTurn("hello")
        repo.applySessionUpdate(ParsedSessionUpdate.ToolCallCreated(
            "s", "t", "Write", "write", "edit", "in_progress", listOf(ToolCallLocation("a.kt", 3)), "detail",
        ))
        val pending = async(start = CoroutineStart.UNDISPATCHED) {
            repo.awaitUserPermissionDecision(JsonPrimitive(1), RequestPermissionParams(
                "s", PermissionToolCallDescriptor("t"), listOf(PermissionOption("no", "No", "reject_once")),
            ))
        }
        assertEquals("detail", engine.state.value.pendingApproval?.detailPreview)
        assertEquals(60_000L, controller.circuitBreaker.windowMs)
        repeat(2) { assertFalse(controller.circuitBreaker.recordUnexpectedExit()) }
        repo.handleUnexpectedProcessExit(controller.circuitBreaker.recordUnexpectedExit(), "crash", true)
        val state = engine.state.value
        assertEquals(ConnectionState.CRASH_CIRCUIT_OPEN, state.connectionState)
        assertEquals(TurnPhase.IDLE, state.turnPhase)
        assertNull(state.pendingApproval)
        assertEquals(RequestPermissionResult.cancelled(), pending.await())
        val tool = state.timeline.filterIsInstance<UnifiedTimelineEntry.ToolCallCard>().single()
        assertEquals("interrupted", tool.status)
        assertEquals(3, tool.locations.single().line)
        assertTrue((state.timeline.last() as UnifiedTimelineEntry.SystemBanner).text.contains("[已中断 - 工具执行结果待确认]"))
        assertTrue(engine.manualReconnect("/work").isFailure) // no ARM runtime in the fixture
        assertFalse(controller.circuitBreaker.isOpen)
        assertEquals(1, engine.state.value.timeline.filterIsInstance<UnifiedTimelineEntry.UserMessage>().size)
        assertTrue(requireNotNull(engine.binaryRollbackCapability).rollbackBinaryAndReconnect("/work").isFailure)
        assertFalse(engine.state.value.canRollbackBinary)
    }

    @Test
    fun orchestratorSeesClaimBeforeLaunchAndDisconnectsBeforeSwitch() = runTest {
        val engine: AgentSessionEngine = controller()
        val remote = object : AgentSessionEngine by engine { override val kind = EngineKind.CODEX_REMOTE }
        val orchestrator = EngineOrchestrator(listOf(engine, remote), engine.kind)
        val image = ImageAttachmentPayload("a.jpg", "image/jpeg", 1, 1, 3, "YWJj")
        assertTrue(orchestrator.withActiveEngine(engine.kind) { it.submitPrompt("", listOf(image), "/work") })
        assertEquals(TurnPhase.STREAMING, engine.state.value.turnPhase)
        var failure: Throwable? = null
        assertFalse(engine.submitPrompt("second", workspacePath = "/work") { failure = it })
        assertTrue(failure is PromptTurnBusyException)
        assertTrue(orchestrator.switchTo(remote.kind).isFailure)
        engine.cancelActiveTurn()
        assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
        assertSame(remote, orchestrator.switchTo(remote.kind).getOrThrow())
        assertTrue(engine.state.value.connectionMessage.contains(remote.kind.displayName))
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
    }

    @Test
    fun switchCannotProceedWhileStreamingLockCannotBeRemoved() = runTest {
        val engine: AgentSessionEngine = controller()
        val remote = object : AgentSessionEngine by engine { override val kind = EngineKind.CODEX_REMOTE }
        val orchestrator = EngineOrchestrator(listOf(engine, remote), engine.kind)
        val marker = paths.activeAcpStreamingMarker
        marker.mkdirs()
        val blocker = File(marker, "blocked")
        blocker.writeText("fixture")
        assertTrue(orchestrator.switchTo(remote.kind).isFailure)
        assertSame(engine, orchestrator.activeEngine.value)
        blocker.delete()
        assertSame(remote, orchestrator.switchTo(remote.kind).getOrThrow())
        assertFalse(marker.exists())
    }

    @Test
    fun emergencyStopThroughEngineCancelsPeerAndReleasesLease() = runBlocking {
        paths.binDir.mkdirs()
        paths.agyBinary.writeText("test")
        paths.agyBinary.setExecutable(true)
        val marker = File(temp.root, "received")
        val leases = CopyOnWriteArrayList<Long>()
        val peer = Phase6AcpPeer::class.java
        val peerClasspath = File(requireNotNull(peer.protectionDomain).codeSource.location.toURI()).path
        val engine: AgentSessionEngine = AgyAcpEngine(
            paths, ProotCommandBuilder(paths), store, binaries,
            primaryAbiProvider = { "arm64-v8a" },
            processGroupStarter = {
                ProcessGroupLauncher.startInNewProcessGroup(
                    listOf(File(System.getProperty("java.home"), "bin/java").path, "-cp",
                        peerClasspath, peer.name, "cooperate", marker.path),
                    System.getenv(), temp.root,
                )
            },
            onTurnLeaseAcquireHook = { leases.add(42L); 42L },
            onTurnLeaseReleaseHook = { leases.add(-it) },
        )
        try {
            assertTrue(engine.submitPrompt("test", workspacePath = temp.root.path))
            withTimeout(5_000) { while (!marker.exists()) delay(5) }
            assertEquals(StopOutcome.COOPERATIVE_CANCELLED, engine.emergencyStop(stopBackend = true))
            assertEquals(listOf(42L, -42L), leases)
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertFalse(paths.activeAcpStreamingMarker.exists())
        } finally {
            engine.disconnect("finished", forgetSession = true)
        }
        assertTrue(engine.state.value.timeline.isEmpty())
    }
}
