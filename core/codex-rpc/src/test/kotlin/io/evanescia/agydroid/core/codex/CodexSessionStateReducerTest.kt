package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.agent.model.*
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry.*
import io.evanescia.agydroid.core.codex.client.CodexSessionStateReducer
import io.evanescia.agydroid.core.codex.protocol.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CodexSessionStateReducerTest {
    private val reducer = CodexSessionStateReducer(throttleIntervalMs = 0, clockMs = { 100L })
    private val state get() = reducer.uiState.value
    private val command = CommandExecutionRequestApprovalParams("th", "t", "cmd", command = "git status")
    private val file = FileChangeRequestApprovalParams("th", "t", "patch")
    private val input = ToolRequestUserInputParams("th", "t", "ask", questions = listOf(
        ToolRequestUserInputQuestion("q", "Color", "Choose", true, true, listOf(ToolRequestUserInputOption("Blue"))),
    ))
    private val commandId = RpcIdKey(false, "7")
    private val fileId = RpcIdKey(true, "7")
    private val inputId = RpcIdKey(true, "ask")

    private fun replay(frame: String) {
        val notification = CodexJson.decodeFromString<CodexRpcNotification>(frame)
        reducer.handleNotification(notification.method, notification.params)
    }

    private fun event(method: String, fields: String) {
        replay("""{"method":"$method","params":{"threadId":"th","turnId":"t",$fields}}""")
    }

    @Test
    fun missingItemDiffRetainsPathsButNeverReusesAnotherPatch() {
        reducer.onFileApprovalRequested(fileId, file, 300)
        event("turn/diff/updated", """"diff":"whole turn"""")
        event("item/fileChange/patchUpdated",
            """"itemId":"patch","changes":[{"path":"a","kind":{"type":"add"},"diff":"+first"}]""")
        assertTrue(state.pendingApproval!!.unifiedDiff!!.contains("+first"))
        event("item/fileChange/patchUpdated",
            """"itemId":"patch","changes":[{"path":"b","kind":{"type":"update"}}]""")
        assertEquals("b", state.pendingApproval!!.locations.single().path)
        assertNull(state.pendingApproval!!.unifiedDiff)
        assertEquals("whole turn", state.pendingApproval!!.turnUnifiedDiff)
        event("item/fileChange/patchUpdated",
            """"itemId":"other","changes":[{"path":"c","kind":{"type":"add"},"diff":"+other"}]""")
        assertNull(state.pendingApproval!!.unifiedDiff)
    }

    @Test
    fun approvalChoicesAndContextFollowTheRequest() {
        reducer.onCommandApprovalRequested(commandId, command.copy(cwd = "/project", reason = "inspect",
            availableDecisions = listOf(JsonPrimitive("decline"), JsonObject(emptyMap()), JsonPrimitive("accept"))), 300)
        assertEquals(listOf("decline", "accept"), state.pendingApproval!!.options.map { it.optionId })
        assertEquals("git status\n工作目录：/project\ninspect", state.pendingApproval!!.detailPreview)
        reducer.resolveApproval(commandId.wireKey)
        reducer.onFileApprovalRequested(fileId, file.copy(grantRoot = "/root", reason = "edit",
            availableDecisions = listOf(JsonPrimitive("unknown"))), 300)
        assertTrue(state.pendingApproval!!.options.isEmpty())
        assertEquals("授权根目录：/root\nedit", state.pendingApproval!!.detailPreview)
        assertNull(state.pendingApproval!!.unifiedDiff)
        reducer.resolveApproval(fileId.wireKey)
        val question = CodexJson.decodeFromString<ToolRequestUserInputQuestion>(
            """{"id":"q","header":"Pick","question":"Which?","multiSelect":true}""")
        reducer.onUserInputRequested(inputId, input.copy(questions = listOf(question)), 300)
        assertTrue(state.pendingUserInput!!.questions.single().multiSelect)
    }

    @Test
    fun replayRealStartupAndUserEchoThenStreamReasoningPlanCommandsAndPatches() {
        // Captured from codex-cli 0.174.0 app-server stdio. Host/installation and item IDs abbreviated.
        replay("""{"method":"configWarning","params":{"summary":"Codex could not find bubblewrap on PATH. Install bubblewrap with your OS package manager. See the sandbox prerequisites: https://developers.openai.com/codex/concepts/sandboxing#prerequisites. Codex will use the bundled bubblewrap in the meantime.","details":null},"emittedAtMs":1797511197693}""")
        replay("""{"method":"remoteControl/status/changed","params":{"status":"disabled","serverName":"host","installationId":"redacted","environmentId":null},"emittedAtMs":1797511197693}""")
        assertEquals(2, state.unknownUpdatesCount)
        reducer.onThreadActivated(CodexThread("th"), "/work", true)
        val owner = reducer.claimTurnOwner()
        reducer.appendOptimisticUserMessage("hello")
        assertNull(state.activeTurnId)
        replay("""{"method":"turn/started","params":{"threadId":"th","turn":{"id":"t","rootTurnId":"t","items":[],"itemsView":"notLoaded","status":"inProgress","error":null,"startedAt":1797511656,"completedAt":null,"durationMs":null}},"emittedAtMs":1797511656090}""")
        replay("""{"method":"item/started","params":{"item":{"type":"userMessage","id":"u","clientId":null,"content":[{"type":"text","text":"hello","text_elements":[]}],"startedAtMs":1797511656128,"completedAtMs":null},"threadId":"th","turnId":"t","startedAtMs":1797511656128},"emittedAtMs":1797511656128}""")
        replay("""{"method":"item/completed","params":{"item":{"type":"userMessage","id":"u","clientId":null,"content":[{"type":"text","text":"hello","text_elements":[]}],"startedAtMs":1797511656128,"completedAtMs":1797511656128},"threadId":"th","turnId":"t","contentTokenCount":null,"completedAtMs":1797511656128},"emittedAtMs":1797511656128}""")
        assertEquals("hello", (state.timeline.single() as UserMessage).text)
        assertTrue(reducer.isActiveTurnOwnedBy(owner))
        assertEquals("t", reducer.activeTurnId)
        assertEquals("t", state.activeTurnId)
        event("item/started", """"item":{"type":"reasoning","id":"r","summary":[],"content":[]}""")
        event("item/reasoning/summaryTextDelta", """"itemId":"r","summaryIndex":0,"delta":"first"""")
        event("item/reasoning/textDelta", """"itemId":"r","contentIndex":0,"delta":" second"""")
        event("item/completed", """"item":{"id":"r","type":"reasoning","summary":["first"],"content":["second"]}""")
        assertEquals("first second", (state.timeline.last() as AgentMessage).thoughtText)
        event("item/agentMessage/delta", """"itemId":"a","delta":"partial"""")
        event("item/completed", """"item":{"type":"agentMessage","id":"a","text":"final"}""")
        assertEquals("final", (state.timeline.last() as AgentMessage).text)
        event("turn/plan/updated", """"plan":[{"step":"Check","status":"inProgress"}]""")
        assertEquals(PlanStepItem("Check", status = "inProgress"), (state.timeline.last() as PlanCard).entries.single())
        event("item/started", """"item":{"id":"cmd","type":"commandExecution","command":"git status","status":"inProgress"}""")
        event("item/commandExecution/outputDelta", """"itemId":"cmd","delta":"working"""")
        assertEquals("working", (state.timeline.last() as ToolCallCard).detailText)
        reducer.onCommandApprovalRequested(commandId, command, 300)
        assertEquals(ApprovalKind.COMMAND, state.pendingApproval?.kind)
        assertEquals(400L, state.pendingApproval?.expiresAtEpochMs)
        val options = state.pendingApproval!!.options
        assertEquals(listOf("accept", "acceptForSession", "decline", "cancel"), options.map { it.optionId })
        assertEquals(listOf("allow_once", "allow_always", "reject_once", "reject_always"), options.map { it.kind })
        assertEquals(listOf("允许一次", "本会话允许", "拒绝但继续", "拒绝并中断本轮"), options.map { it.name })
        event("turn/diff/updated", """"diff":"fallback"""")
        event("item/started", """"item":{"id":"patch","type":"fileChange","changes":[],"status":"inProgress"}""")
        reducer.onFileApprovalRequested(fileId, file, 300)
        reducer.onUserInputRequested(inputId, input, 300)
        assertEquals("i:7", state.pendingApproval?.requestKey)
        assertNull(state.pendingUserInput)
        replay("""{"method":"serverRequest/resolved","params":{"threadId":"th","requestId":7}}""")
        assertEquals("s:7", state.pendingApproval?.requestKey)
        assertEquals(options, state.pendingApproval!!.options)
        assertNull(state.pendingApproval?.unifiedDiff)
        assertEquals("fallback", state.pendingApproval?.turnUnifiedDiff)
        event("item/fileChange/patchUpdated", """"itemId":"patch","changes":[{"path":"a.kt","kind":{"type":"update","move_path":"b.kt"},"diff":"@@\n+new"}]""")
        val patch = state.timeline.last() as ToolCallCard
        assertEquals("--- a/a.kt\n+++ b/b.kt\n@@\n+new", patch.unifiedDiff)
        assertEquals(patch.unifiedDiff, state.pendingApproval?.unifiedDiff)
        assertNull(state.pendingApproval?.turnUnifiedDiff)
        assertEquals("a.kt", state.pendingApproval!!.locations.single().path)
        event("item/completed", """"item":{"type":"fileChange","id":"patch","status":"completed","changes":[{"path":"new.kt","kind":{"type":"add"},"diff":"+done"}]}""")
        assertTrue(state.pendingApproval!!.unifiedDiff!!.contains("+done"))
        reducer.resolveApproval(fileId.wireKey)
        val question = state.pendingUserInput!!.questions.single()
        assertTrue(question.isOther && question.isSecret)
        assertEquals("Blue", question.options.single().label)
        reducer.resolveUserInput(inputId.wireKey)
        assertEquals(TurnPhase.STREAMING, state.turnPhase)
        event("item/completed", """"item":{"type":"commandExecution","id":"cmd","status":"completed","aggregatedOutput":"clean","exitCode":0}""")
        assertEquals("clean\nExit code: 0", state.timeline.filterIsInstance<ToolCallCard>().first().detailText)
        replay("""{"method":"account/rateLimits/updated","params":{"rateLimits":{"planType":"plus","primary":{"usedPercent":22.5,"resetsAt":1234567890,"windowDurationMins":300}}}}""")
        assertEquals(RateLimitSummary(77.5, 1234567890000L, 300, "plus"), state.rateLimit)
        reducer.onRateLimitsUpdated(RateLimitSnapshot(primary = RateLimitWindow(120.0, 1234567890000L)))
        assertEquals(RateLimitSummary(0.0, 1234567890000L), state.rateLimit)
        reducer.onUserInputRequested(inputId, input, 300)
        event("item/agentMessage/delta", """"itemId":"last","delta":"done"""")
        event("turn/completed", """"turn":{"id":"t","status":"completed"}""")
        assertNull(state.pendingUserInput)
        assertEquals("completed", state.lastStopReason)
        assertEquals("t", reducer.lastCompletedTurnId())
        assertEquals(TurnPhase.IDLE, state.turnPhase)
        assertNull(state.activeTurnId)
        assertFalse(reducer.isActiveTurnOwnedBy(owner))
        assertTrue(state.timeline.filterIsInstance<AgentMessage>().none { it.isStreaming })
    }

    @Test
    fun deltasShareOneFortyMillisecondWindowButTransitionsFlushImmediately() = runTest {
        val r = CodexSessionStateReducer(scope = backgroundScope, clockMs = { testScheduler.currentTime })
        val token = r.claimTurnOwner()!!
        r.bindStartedTurn(token, "t")
        fun delta(method: String, id: String) =
            r.handleNotification(method, CodexJson.encodeToJsonElement(ItemDeltaNotification("th", "t", id, "x")))
        repeat(10) { delta("item/agentMessage/delta", "msg") }
        assertEquals("x".repeat(10), (r.currentSnapshot().timeline.single() as AgentMessage).text)
        advanceTimeBy(39)
        assertTrue(r.uiState.value.timeline.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(r.currentSnapshot(), r.uiState.value)
        delta("item/plan/delta", "p")
        delta("item/reasoning/summaryTextDelta", "r")
        delta("item/reasoning/textDelta", "r")
        assertEquals(1, r.uiState.value.timeline.size)
        r.onCommandApprovalRequested(commandId, command, 1000)
        assertEquals(TurnPhase.WAITING_APPROVAL, r.uiState.value.turnPhase)
        assertEquals(3, r.uiState.value.timeline.size)
        assertEquals(PlanStepItem("x", status = "inProgress"), (r.uiState.value.timeline[1] as PlanCard).entries.single())
        r.resolveApproval(commandId.wireKey)
        r.handleNotification("item/started", CodexJson.parseToJsonElement(
            """{"threadId":"th","turnId":"t","item":{"id":"cmd","type":"commandExecution","command":"ls"}}"""))
        assertEquals("inProgress", (r.uiState.value.timeline.last() as ToolCallCard).status)
        delta("item/commandExecution/outputDelta", "cmd")
        delta("item/fileChange/outputDelta", "patch")
        assertNull((r.uiState.value.timeline.last() as ToolCallCard).detailText)
        r.handleNotification("item/completed", CodexJson.parseToJsonElement(
            """{"threadId":"th","turnId":"t","item":{"id":"cmd","type":"commandExecution","status":"completed"}}"""))
        assertEquals("completed", r.uiState.value.timeline.filterIsInstance<ToolCallCard>().first().status)
        assertEquals(r.currentSnapshot(), r.uiState.value)
        delta("item/agentMessage/delta", "msg")
        r.clearPendingPromptsAndFinishTurn("interrupted")
        advanceTimeBy(100)
        assertEquals(TurnPhase.IDLE, r.uiState.value.turnPhase)
        assertEquals("x".repeat(11), (r.uiState.value.timeline.first() as AgentMessage).text)
    }

    @Test
    fun planItemsPublishImmediatelyAndDeltasReassembleMarkdownPerItemAfterFortyMs() = runTest {
        val r = CodexSessionStateReducer(scope = backgroundScope, clockMs = { testScheduler.currentTime })
        fun delta(id: String, text: String) = r.handleNotification("item/plan/delta",
            CodexJson.encodeToJsonElement(ItemDeltaNotification("th", "t", id, text)))
        fun plan(method: String, id: String, text: String) = r.handleNotification(method, buildJsonObject {
            put("threadId", "th")
            put("turnId", "t")
            putJsonObject("item") {
                put("type", "plan")
                put("id", id)
                put("text", text)
            }
        })
        plan("item/started", "p", "- [x] Read")
        val initial = r.uiState.value.timeline.single() as PlanCard
        assertEquals(listOf(PlanStepItem("Read", status = "completed")), initial.entries)
        delta("p", " files\n\n * [")
        delta("other", "[X] Separate")
        delta("p", " ] Edit\n1. Run tests\n[ ] Verify\n")
        advanceTimeBy(39)
        runCurrent()
        assertEquals(listOf(initial), r.uiState.value.timeline)
        advanceTimeBy(1)
        runCurrent()
        val cards = r.uiState.value.timeline
        assertEquals(2, cards.size)
        val first = cards.first() as PlanCard
        assertEquals(initial.entryId, first.entryId)
        assertEquals(listOf("Read files", "Edit", "Run tests", "Verify"), first.entries.map { it.content })
        assertEquals(listOf("completed", "inProgress", "inProgress", "inProgress"), first.entries.map { it.status })
        assertEquals(PlanStepItem("Separate", status = "completed"), (cards.last() as PlanCard).entries.single())

        delta("p", "- Finish")
        plan("item/completed", "p", "")
        val done = r.uiState.value.timeline.first() as PlanCard
        assertEquals("Finish", done.entries.last().content)
        assertTrue(done.entries.all { it.status == "completed" })
        plan("item/completed", "other", "1. Final text")
        assertEquals(listOf(PlanStepItem("Final text", status = "completed")),
            (r.uiState.value.timeline.last() as PlanCard).entries)
        assertTrue(r.uiState.value.timeline.all { it is PlanCard })
    }

    @Test
    fun toolOutputRetainsOnlyTheNewestTailIncludingTruncationMarkerAndExitCode() {
        val limit = 16_384
        val prefix = "[仅预览末尾，前文已省略]\n"
        val full = "a".repeat(limit)
        val oversized = "b".repeat(limit + 500) + "newest"
        for (type in listOf("commandExecution", "fileChange")) {
            fun delta(text: String) = reducer.handleNotification("item/$type/outputDelta",
                CodexJson.encodeToJsonElement(ItemDeltaNotification("th", "t", type, text)))
            fun detail() = (state.timeline.last() as ToolCallCard).detailText!!
            delta(full)
            assertEquals(full, detail())
            delta("!")
            assertEquals(prefix + (full + "!").takeLast(limit - prefix.length), detail())
            delta(oversized)
            delta(" tail")
            assertEquals(limit, detail().length)
            assertEquals(prefix + (oversized + " tail").takeLast(limit - prefix.length), detail())
            event("item/completed", """"item":{"id":"$type","type":"$type","aggregatedOutput":"$oversized","exitCode":7}""")
            assertEquals(prefix + (oversized + "\nExit code: 7").takeLast(limit - prefix.length), detail())
        }
    }

    @Test
    fun disconnectOnlyAllowsSilentRecoveryWhenIdle() {
        val idle = reducer.onUnexpectedDisconnect()
        assertTrue(idle.autoResumeSilently)
        assertFalse(idle.appendInterruptedPendingConfirmationNotice)
        for (waiting in listOf(false, true)) {
            reducer.claimTurnOwner()
            event("item/agentMessage/delta", """"itemId":"a","delta":"unfinished"""")
            if (waiting) {
                reducer.onUserInputRequested(inputId, input, 100)
                reducer.onCommandApprovalRequested(commandId, command, 100)
            }
            val decision = reducer.onUnexpectedDisconnect()
            assertFalse(decision.autoResumeSilently)
            assertTrue(decision.appendInterruptedPendingConfirmationNotice)
            assertEquals("[已中断 - 工具执行结果待确认]", (state.timeline.last() as SystemBanner).text)
            assertEquals("disconnected", state.lastStopReason)
            assertNull(state.pendingApproval)
            assertNull(state.pendingUserInput)
            assertEquals(TurnPhase.IDLE, state.turnPhase)
            assertTrue(state.timeline.filterIsInstance<AgentMessage>().none { it.isStreaming })
        }
    }

    @Test
    fun historyHydratesWithoutReopeningTurnsAndRevertRemovesOnlyLastTurn() {
        val past = CodexThread("th", turns = listOf(
            CodexTurn("one", "completed", listOf(CodexJson.parseToJsonElement(
                """{"type":"reasoning","id":"r","summary":["summary"],"content":["detail"]}""").jsonObject)),
            CodexTurn("two", "failed", listOf(CodexJson.parseToJsonElement(
                """{"type":"agentMessage","id":"r","text":"second"}""").jsonObject), CodexTurnError("failure")),
        ))
        reducer.onThreadActivated(past, "/work", true)
        reducer.onThreadActivated(past, "/work", false)
        assertEquals(3, state.timeline.size)
        assertEquals("summary\ndetail", (state.timeline.first() as AgentMessage).thoughtText)
        assertEquals("two", reducer.lastCompletedTurnId())
        assertEquals(TurnPhase.IDLE, state.turnPhase)
        reducer.revertThrough("two")
        replay("""{"method":"thread/reverted","params":{"threadId":"th"}}""")
        assertEquals("one", reducer.lastCompletedTurnId())
        assertEquals(2, state.timeline.size)
        replay("""{"method":"thread/compacted","params":{"threadId":"th","turnId":"one"}}""")
        assertTrue((state.timeline.last() as SystemBanner).text.contains("compacted"))
        event("error", """"error":{"message":"retrying"},"willRetry":true""")
        assertEquals(3, state.timeline.size)
        event("error", """"error":{"message":"fatal"},"willRetry":false""")
        assertEquals("fatal", (state.timeline.last() as SystemBanner).text)
        replay("""{"method":"item/started","params":{}}""")
        assertEquals(1, state.unknownUpdatesCount)
    }
}
