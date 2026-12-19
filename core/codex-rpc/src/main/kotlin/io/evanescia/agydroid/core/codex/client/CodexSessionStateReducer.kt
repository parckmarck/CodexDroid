package io.evanescia.agydroid.core.codex.client

import io.evanescia.agydroid.core.agent.model.*
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry.*
import io.evanescia.agydroid.core.codex.protocol.*
import io.evanescia.agydroid.core.codex.protocol.CodexMethods as Methods
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.*

class CodexSessionStateReducer(
    private val throttleIntervalMs: Long = 40L,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    data class CrashRecoveryDecision(
        val autoResumeSilently: Boolean,
        val appendInterruptedPendingConfirmationNotice: Boolean,
        val statusBanner: String?,
    )

    private val stateLock = Any()
    private var snapshot = UnifiedChatSessionState()
    private val published = MutableStateFlow(snapshot)
    internal var onTurnPhaseChanged: ((TurnPhase) -> Unit)? = null
    val uiState = published.asStateFlow()
    val state get() = uiState
    private var lastPublish = 0L
    private var pendingPublish: Job? = null
    private var sequence = 0L
    private var owner: Long? = null
    private val turnId get() = snapshot.activeTurnId
    val activeTurnId get() = synchronized(stateLock) { turnId }
    private var optimistic: UserMessage? = null
    private val completedTurnIds = linkedSetOf<String>()
    private var awaitingRevertNotice = false
    private val entryTurns = mutableMapOf<String, String>()
    private val planTextByEntry = mutableMapOf<String, StringBuilder>()
    private val latestTurnDiffByTurnId = mutableMapOf<String, String>()
    private data class Prompt(val approval: PendingApprovalPrompt? = null, val input: PendingUserInputPrompt? = null)
    private val prompts = linkedMapOf<String, Prompt>()

    fun currentSnapshot() = synchronized(stateLock) { snapshot }
    fun lastCompletedTurnId() = synchronized(stateLock) { completedTurnIds.lastOrNull() }
    fun isActiveTurnOwnedBy(token: Long?) = synchronized(stateLock) { token != null && owner == token }

    // Only publication is deferred. A transition always includes every delta received so far.
    private inline fun change(immediate: Boolean = true, block: () -> Unit) = synchronized(stateLock) {
        block()
        // Keep host turn markers in sync before an observer can act on the new phase.
        if (snapshot.turnPhase != published.value.turnPhase) {
            runCatching { onTurnPhaseChanged?.invoke(snapshot.turnPhase) }
        }
        val now = clockMs()
        val elapsed = (now - lastPublish).coerceAtLeast(0L)
        if (immediate || elapsed >= throttleIntervalMs) {
            pendingPublish?.cancel()
            pendingPublish = null
            lastPublish = now
            published.value = snapshot
        } else if (pendingPublish == null) {
            pendingPublish = scope.launch {
                delay(throttleIntervalMs - elapsed)
                synchronized(stateLock) {
                    if (pendingPublish !== coroutineContext[Job]) return@launch
                    pendingPublish = null
                    lastPublish = clockMs()
                    published.value = snapshot
                }
            }
        }
    }

    fun updateConnectionStatus(state: ConnectionState, message: String = "") = change {
        snapshot = snapshot.copy(connectionState = state, connectionMessage = message)
    }

    fun onInitialized(version: String, remote: Boolean) = change {
        snapshot = snapshot.copy(
            agentVersion = version,
            capabilities = EngineCapabilitySet(
                supportsImageInput = true, supportsHistoryLoad = true, supportsInTurnSteer = true,
                supportsInlineCodeReview = true, supportsThreadForkAndRevert = true,
                supportsStructuredPatchApproval = true, supportsRateLimitTelemetry = true, usesRemoteWorkspace = remote,
            ),
        )
    }

    fun onSessionsListed(threads: List<CodexThread>) = change {
        snapshot = snapshot.copy(availableSessions = threads.map {
            SessionSummaryItem(it.id, it.cwd, it.name ?: it.preview, it.updatedAt.toString())
        })
    }

    fun onModelsLoaded(models: List<CodexModelInfo>, selectedModelId: String?, selectedEffort: String?) = change {
        val selected = models.find { it.id == selectedModelId || it.model == selectedModelId }
            ?: models.find { it.isDefault } ?: models.firstOrNull()
        snapshot = snapshot.copy(sessionConfigOptions = listOf(
            ConfigOptionItem(
                "model", "Model", category = "model", currentValue = selectedModelId ?: selected?.id.orEmpty(),
                options = models.map { ConfigOptionChoice(it.id, it.displayName.ifBlank { it.model }, it.description) },
            ),
            ConfigOptionItem(
                "effort", "Reasoning effort", category = "thought_level",
                currentValue = selectedEffort ?: selected?.defaultReasoningEffort.orEmpty(),
                options = selected?.supportedReasoningEfforts.orEmpty().map {
                    ConfigOptionChoice(it.reasoningEffort, it.reasoningEffort, it.description)
                },
            ),
        ))
    }

    fun onRateLimitsUpdated(snapshot: RateLimitSnapshot) = change { rateLimits(snapshot) }

    private fun rateLimits(limits: RateLimitSnapshot) {
        val primary = limits.primary ?: return
        snapshot = snapshot.copy(rateLimit = RateLimitSummary(
            (100.0 - primary.usedPercent).coerceIn(0.0, 100.0),
            primary.resetsAt?.let { if (it < 10_000_000_000L) it * 1000 else it },
            primary.windowDurationMins, limits.planType,
        ))
    }

    fun claimTurnOwner(): Long? {
        var token: Long? = null
        change {
            if (snapshot.turnPhase != TurnPhase.IDLE) return null
            token = ++sequence
            owner = token
            snapshot = snapshot.copy(turnPhase = TurnPhase.STREAMING, lastStopReason = null)
        }
        return token
    }

    fun appendOptimisticUserMessage(text: String, imageSummaries: List<String> = emptyList()) = change {
        val message = UserMessage("user-${++sequence}", text, imageSummaries)
        optimistic = message
        put(message, turnId)
    }

    private fun bindTurn(id: String) {
        if (owner == null) owner = ++sequence
        optimistic?.let { entryTurns[it.entryId] = id }
        snapshot = snapshot.copy(turnPhase = if (prompts.isEmpty()) TurnPhase.STREAMING else TurnPhase.WAITING_APPROVAL,
            activeTurnId = id, lastStopReason = null)
    }

    fun bindStartedTurn(token: Long, id: String) = change {
        if (token != owner || !acceptsTurn(id)) return
        bindTurn(id)
    }

    internal fun acceptsTurn(id: String) = synchronized(stateLock) {
        id.isNotBlank() && id !in completedTurnIds && (turnId == null || turnId == id)
    }

    private fun finish(reason: String?) {
        prompts.clear()
        owner = null
        optimistic = null
        planTextByEntry.clear()
        latestTurnDiffByTurnId.clear()
        snapshot = snapshot.copy(
            activeTurnId = null,
            turnPhase = TurnPhase.IDLE, pendingApproval = null, pendingUserInput = null, lastStopReason = reason,
            timeline = snapshot.timeline.map {
                when {
                    it is AgentMessage && it.isStreaming -> it.copy(isStreaming = false)
                    it is ToolCallCard && it.status in setOf("inProgress", "pending", "in_progress") ->
                        it.copy(status = if (reason == "completed") "completed" else "interrupted")
                    else -> it
                }
            },
        )
    }

    fun clearPendingPromptsAndFinishTurn(reason: String? = null) = change { finish(reason) }

    fun onUnexpectedDisconnect(diagnosticTail: String = ""): CrashRecoveryDecision {
        val interrupted = synchronized(stateLock) {
            val active = snapshot.turnPhase != TurnPhase.IDLE
            change {
                finish(if (active) "disconnected" else snapshot.lastStopReason)
                if (active) banner("warning", INTERRUPTED_CONFIRMATION_MARKER)
                snapshot = snapshot.copy(connectionState = ConnectionState.DISCONNECTED, connectionMessage = diagnosticTail)
            }
            active
        }
        return CrashRecoveryDecision(!interrupted, interrupted, INTERRUPTED_CONFIRMATION_MARKER.takeIf { interrupted })
    }

    internal fun forgetActiveThread() = change {
        snapshot = snapshot.copy(activeSessionId = null, activeSessionTitle = null)
    }

    fun onDisconnected(reason: String, forgetSession: Boolean) = change {
        finish(if (owner != null) "disconnected" else snapshot.lastStopReason)
        if (forgetSession) {
            completedTurnIds.clear()
            entryTurns.clear()
            snapshot = UnifiedChatSessionState()
        }
        snapshot = snapshot.copy(connectionState = ConnectionState.DISCONNECTED, connectionMessage = reason)
    }

    fun onThreadActivated(thread: CodexThread, workspacePath: String, clearTimeline: Boolean) = change {
        if (turnId != null) finish(null)
        planTextByEntry.clear()
        awaitingRevertNotice = false
        if (clearTimeline || snapshot.activeSessionId != thread.id) {
            entryTurns.clear()
            completedTurnIds.clear()
            snapshot = snapshot.copy(timeline = emptyList(), lastStopReason = null)
        }
        snapshot = snapshot.copy(activeSessionId = thread.id, activeSessionTitle = thread.name ?: thread.preview,
            workspacePath = workspacePath)
        // Replay never claims a live turn or grants permission to act on the device.
        for (turn in thread.turns) {
            if (turn.id in completedTurnIds) continue
            turn.items.forEach { item(turn.id, it, completed = true) }
            if (turn.status != "inProgress") completedTurnIds.add(turn.id)
            turn.error?.let { banner("error", it.message, turn.id) }
        }
        latestTurnDiffByTurnId.clear()
    }

    fun revertThrough(beforeTurnId: String) = change {
        if (beforeTurnId !in completedTurnIds) return
        awaitingRevertNotice = true
        trimTurns(beforeTurnId)
    }

    private fun trimTurns(beforeTurnId: String) {
        val removed = completedTurnIds.dropWhile { it != beforeTurnId }.toSet()
        completedTurnIds.removeAll(removed)
        snapshot = snapshot.copy(timeline = snapshot.timeline.filterNot { entryTurns[it.entryId] in removed })
        entryTurns.entries.removeAll { it.value in removed }
        banner("info", "Thread reverted")
    }

    fun onCommandApprovalRequested(id: RpcIdKey, params: CommandExecutionRequestApprovalParams, timeoutMs: Long) =
        enqueueApproval(id, params.threadId, params.turnId, params.itemId, timeoutMs, ApprovalKind.COMMAND,
            "执行命令", listOfNotNull(params.command, params.cwd?.let { "工作目录：$it" }, params.reason),
            params.availableDecisions)

    fun onFileApprovalRequested(id: RpcIdKey, params: FileChangeRequestApprovalParams, timeoutMs: Long) =
        enqueueApproval(id, params.threadId, params.turnId, params.itemId, timeoutMs, ApprovalKind.FILE_PATCH,
            "文件变更", listOfNotNull(params.grantRoot?.let { "授权根目录：$it" }, params.reason),
            params.availableDecisions)

    private fun enqueueApproval(
        id: RpcIdKey, thread: String, turn: String, itemId: String, timeout: Long, kind: ApprovalKind,
        title: String, details: List<String>, decisions: List<JsonElement>,
    ) = change {
        if (!acceptsThread(thread) || !acceptsTurn(turn)) return
        bindTurn(turn)
        val file = kind == ApprovalKind.FILE_PATCH
        val now = clockMs()
        val card = entry(turn, itemId) as? ToolCallCard
        val options = decisions.allowedDecisionIds()?.mapNotNull { decision ->
            APPROVAL_OPTIONS.find { it.optionId == decision }
        } ?: APPROVAL_OPTIONS
        prompts[id.wireKey] = Prompt(approval = PendingApprovalPrompt(
            id.wireKey, thread, itemId, title, kind, options, now, now + timeout,
            toolName = if (file) "fileChange" else "commandExecution", toolKind = if (file) "file_patch" else "command",
            locations = card?.locations.orEmpty(), detailPreview = details.joinToString("\n").ifBlank { null },
            unifiedDiff = if (file) card?.unifiedDiff else null,
            turnUnifiedDiff = if (file && card?.unifiedDiff.isNullOrBlank()) latestTurnDiffByTurnId[turn] else null,
        ))
        showNext()
    }

    fun onUserInputRequested(id: RpcIdKey, params: ToolRequestUserInputParams, timeoutMs: Long) = change {
        if (!acceptsThread(params.threadId) || !acceptsTurn(params.turnId)) return
        bindTurn(params.turnId)
        val now = clockMs()
        prompts[id.wireKey] = Prompt(input = PendingUserInputPrompt(
            id.wireKey, params.threadId, params.turnId, params.itemId, params.isBlocking,
            params.questions.map { q ->
                UserInputQuestionItem(q.id, q.header, q.question, q.isOther, q.isSecret,
                    q.options.orEmpty().map { UserInputOptionItem(it.label, it.description) }, q.multiSelect)
            }, now, now + timeoutMs,
        ))
        showNext()
    }

    private fun showNext() {
        val next = prompts.values.firstOrNull()
        snapshot = snapshot.copy(pendingApproval = next?.approval, pendingUserInput = next?.input,
            turnPhase = when {
                next != null -> TurnPhase.WAITING_APPROVAL
                owner != null -> TurnPhase.STREAMING
                else -> TurnPhase.IDLE
            })
    }

    fun onServerRequestResolved(requestKey: String) = change {
        if (prompts.remove(requestKey) != null) showNext()
    }

    fun resolveApproval(requestKey: String) = onServerRequestResolved(requestKey)
    fun resolveUserInput(requestKey: String) = onServerRequestResolved(requestKey)

    private fun acceptsThread(id: String?) = id == null || snapshot.activeSessionId == null || id == snapshot.activeSessionId
    private fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
    private inline fun <reified T> JsonElement.decode() = CodexJson.decodeFromJsonElement<T>(this)

    fun handleNotification(method: String, params: JsonElement?) = change(immediate = method !in DELTAS) {
        val data = params as? JsonObject ?: JsonObject(emptyMap())
        if (!acceptsThread(data.string("threadId"))) return
        val turn = data.string("turnId")
        if (turn != null && !acceptsTurn(turn) && method != Methods.THREAD_COMPACTED) return
        try {
            when (method) {
                Methods.TURN_STARTED -> {
                    val started = data.decode<TurnStartedNotification>().turn
                    if (acceptsTurn(started.id)) bindTurn(started.id)
                }
                Methods.TURN_COMPLETED -> {
                    val done = data.decode<TurnCompletedNotification>().turn
                    if (!acceptsTurn(done.id)) return
                    optimistic?.let { entryTurns[it.entryId] = done.id }
                    done.items.forEach { item(done.id, it, true) }
                    if (done.status != "inProgress") completedTurnIds.add(done.id)
                    finish(done.status)
                    done.error?.let { banner("error", it.message, done.id) }
                }
                Methods.ITEM_STARTED, Methods.ITEM_COMPLETED ->
                    item(requireNotNull(turn), requireNotNull(data["item"] as? JsonObject), method == Methods.ITEM_COMPLETED)
                in DELTAS -> delta(method, data.decode())
                Methods.ITEM_FILE_CHANGE_PATCH_UPDATED -> {
                    val patch = data.decode<FileChangePatchUpdatedNotification>()
                    patch(patch.turnId, patch.itemId, patch.changes)
                }
                Methods.TURN_DIFF_UPDATED -> {
                    val diff = data.decode<TurnDiffUpdatedNotification>()
                    latestTurnDiffByTurnId[diff.turnId] = diff.diff
                    refreshApprovals(diff.turnId)
                }
                Methods.TURN_PLAN_UPDATED -> {
                    val plan = data.decode<TurnPlanUpdatedNotification>()
                    put(PlanCard("plan:${plan.turnId}", plan.plan.map { PlanStepItem(it.step, status = it.status) }), plan.turnId)
                }
                Methods.SERVER_REQUEST_RESOLVED -> {
                    val id = RpcIdKey.fromJsonElement(data["requestId"])
                    if (id != null && prompts.remove(id.wireKey) != null) showNext()
                }
                Methods.ACCOUNT_RATE_LIMITS_UPDATED -> rateLimits(data.decode<AccountRateLimitsUpdatedNotification>().rateLimits)
                Methods.THREAD_REVERTED -> {
                    // The response and the notification can arrive in either order.
                    if (!awaitingRevertNotice) completedTurnIds.lastOrNull()?.let { trimTurns(it) }
                        ?: banner("info", "Thread reverted")
                    awaitingRevertNotice = false
                }
                Methods.THREAD_COMPACTED -> banner("info", "Thread compacted", turn)
                Methods.ERROR -> {
                    val error = data.decode<CodexErrorNotification>()
                    if (!error.willRetry) banner("error", error.error.message, turn)
                }
                else -> unknown()
            }
        } catch (_: IllegalArgumentException) {
            unknown()
        }
    }

    private fun unknown() {
        snapshot = snapshot.copy(unknownUpdatesCount = snapshot.unknownUpdatesCount + 1)
    }

    private fun key(turn: String, id: String) = "item:${turn.length}:$turn:$id"
    private fun entry(turn: String, id: String): UnifiedTimelineEntry? {
        val entryId = key(turn, id)
        return snapshot.timeline.lastOrNull { it.entryId == entryId }
    }

    private fun put(value: UnifiedTimelineEntry, turn: String?) {
        if (turn != null) entryTurns[value.entryId] = turn
        val index = snapshot.timeline.indexOfLast { it.entryId == value.entryId }
        val timeline = if (index < 0) snapshot.timeline + value
        else snapshot.timeline.toMutableList().also { it[index] = value }
        snapshot = snapshot.copy(timeline = timeline)
    }

    private fun banner(severity: String, text: String, turn: String? = null) =
        put(SystemBanner("banner-${++sequence}", severity, text), turn)

    private fun planSteps(text: CharSequence, completed: Boolean): List<PlanStepItem> =
        text.lineSequence().mapNotNull { line ->
            val step = line.trim().replaceFirst(PLAN_BULLET, "")
            val checkbox = PLAN_CHECKBOX.find(step)
            val content = step.drop(checkbox?.value?.length ?: 0).trim()
            if (content.isEmpty()) return@mapNotNull null
            val checked = checkbox?.groupValues?.get(1).equals("x", ignoreCase = true)
            PlanStepItem(content, status = if (completed || checked) "completed" else "inProgress")
        }.toList()

    private fun toolOutputTail(previous: String, addition: String): String {
        if (addition.length <= MAX_TOOL_OUTPUT_CHARS - previous.length) return previous + addition
        val room = MAX_TOOL_OUTPUT_CHARS - TRUNCATED_PREFIX.length
        val tail = if (addition.length >= room) addition.takeLast(room)
            else previous.takeLast(room - addition.length) + addition
        // Avoid starting the retained text halfway through a UTF-16 surrogate pair.
        return TRUNCATED_PREFIX + if (tail.first().isLowSurrogate()) tail.drop(1) else tail
    }

    private fun delta(method: String, event: ItemDeltaNotification) {
        val id = key(event.turnId, event.itemId)
        val old = entry(event.turnId, event.itemId)
        when (method) {
            Methods.ITEM_PLAN_DELTA -> {
                val text = planTextByEntry.getOrPut(id) { StringBuilder() }.append(event.delta)
                put(PlanCard(id, planSteps(text, completed = false)), event.turnId)
            }
            Methods.ITEM_COMMAND_EXECUTION_OUTPUT_DELTA, Methods.ITEM_FILE_CHANGE_OUTPUT_DELTA -> {
                val file = method == Methods.ITEM_FILE_CHANGE_OUTPUT_DELTA
                val type = if (file) "fileChange" else "commandExecution"
                val card = old as? ToolCallCard ?: ToolCallCard(id, event.itemId, type, type,
                    if (file) "file_patch" else "command", "inProgress")
                put(card.copy(detailText = toolOutputTail(card.detailText.orEmpty(), event.delta)), event.turnId)
            }
            else -> {
                val agent = old as? AgentMessage ?: AgentMessage(id, event.itemId, "", isStreaming = true)
                val reasoning = method == Methods.ITEM_REASONING_SUMMARY_TEXT_DELTA || method == Methods.ITEM_REASONING_TEXT_DELTA
                put(if (reasoning) agent.copy(thoughtText = agent.thoughtText + event.delta)
                    else agent.copy(text = agent.text + event.delta), event.turnId)
            }
        }
    }

    private fun item(turn: String, data: JsonObject, completed: Boolean) {
        val id = data.string("id") ?: return unknown()
        val key = key(turn, id)
        val old = entry(turn, id)
        when (val type = data.string("type") ?: return unknown()) {
            "userMessage" -> {
                if (old != null) return
                val content = (data["content"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
                val text = content.mapNotNull { it.string("text") }.joinToString("\n")
                val pending = optimistic
                if (pending != null && (turnId == null || turnId == turn)) {
                    snapshot = snapshot.copy(timeline = snapshot.timeline.map {
                        if (it.entryId == pending.entryId) pending.copy(entryId = key) else it
                    })
                    entryTurns.remove(pending.entryId)
                    entryTurns[key] = turn
                    optimistic = null
                } else {
                    val images = content.filter { it.string("type") in setOf("image", "localImage") }
                    put(UserMessage(key, text, images.map { it.string("path") ?: "Image" }), turn)
                }
            }
            "plan" -> {
                val text = data.string("text")?.takeIf { it.isNotBlank() }
                if (!completed && text != null) planTextByEntry[key] = StringBuilder(text)
                val raw = text ?: planTextByEntry[key]
                if (completed) planTextByEntry.remove(key)
                // A turn summary can repeat a completed item without its text.
                if (raw == null && old is PlanCard) return
                put(PlanCard(key, planSteps(raw ?: "", completed)), turn)
            }
            "agentMessage", "reasoning" -> {
                val previous = old as? AgentMessage
                val thought = previous?.thoughtText.orEmpty().ifEmpty {
                    listOf("summary", "content").flatMap { (data[it] as? JsonArray).orEmpty() }
                        .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.joinToString("\n")
                }
                val text = data.string("text")?.takeIf { it.isNotEmpty() } ?: previous?.text.orEmpty()
                put(AgentMessage(key, id, text, thought, !completed), turn)
            }
            "commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "webSearch" -> {
                val previous = old as? ToolCallCard
                val title = data.string("command") ?: data.string("tool") ?: data.string("query") ?: previous?.title ?: type
                val status = data.string("status") ?: if (completed) "completed" else "inProgress"
                val kind = when (type) {
                    "commandExecution" -> "command"
                    "fileChange" -> "file_patch"
                    else -> type
                }
                val detail = data.string("aggregatedOutput")?.takeIf { it.isNotEmpty() }
                    ?.let { toolOutputTail("", it) } ?: previous?.detailText
                val exit = data.string("exitCode")?.let { "Exit code: $it" }
                val output = if (exit != null && detail?.endsWith(exit) != true) {
                    toolOutputTail(detail.orEmpty(), if (detail == null) exit else "\n$exit")
                } else detail
                put(ToolCallCard(key, id, title, data.string("tool") ?: type, kind, status,
                    previous?.locations.orEmpty(), output, previous?.unifiedDiff), turn)
                if (type == "fileChange") {
                    val changes = (data["changes"] as? JsonArray).orEmpty().mapNotNull { change ->
                        try {
                            change.decode<FileUpdateChange>()
                        } catch (_: IllegalArgumentException) {
                            unknown()
                            null
                        }
                    }
                    if (changes.isNotEmpty()) patch(turn, id, changes)
                }
            }
            "enteredReviewMode", "exitedReviewMode", "contextCompaction" -> {
                val message = when (type) {
                    "enteredReviewMode" -> "Review started"
                    "exitedReviewMode" -> data.string("review") ?: "Review finished"
                    else -> "Context compacted"
                }
                put(SystemBanner(key, "info", message), turn)
            }
            else -> unknown()
        }
    }

    private fun patch(turn: String, id: String, changes: List<FileUpdateChange>) {
        val diff = changes.filterNot { it.diff.isNullOrBlank() }.joinToString("\n") { change ->
            val from = if (change.kind.type == "add") "/dev/null" else "a/${change.path}"
            val to = if (change.kind.type == "delete") "/dev/null" else "b/${change.kind.movePath ?: change.path}"
            "--- $from\n+++ $to\n${change.diff}"
        }
        val card = entry(turn, id) as? ToolCallCard ?: ToolCallCard(key(turn, id), id, "File changes",
            "fileChange", "file_patch", "inProgress")
        put(card.copy(unifiedDiff = diff.ifBlank { null }, locations = changes.map { ToolCallLocationRef(it.path) }), turn)
        refreshApprovals(turn)
    }

    private fun refreshApprovals(turn: String) {
        for (queued in prompts.entries) {
            val approval = queued.value.approval ?: continue
            if (approval.kind != ApprovalKind.FILE_PATCH) continue
            val card = entry(turn, approval.toolCallId) as? ToolCallCard
            queued.setValue(Prompt(approval = approval.copy(
                unifiedDiff = card?.unifiedDiff,
                turnUnifiedDiff = if (card?.unifiedDiff.isNullOrBlank()) latestTurnDiffByTurnId[turn] else null,
                locations = card?.locations.orEmpty(),
            )))
        }
        showNext()
    }

    companion object {
        const val INTERRUPTED_CONFIRMATION_MARKER = "[已中断 - 工具执行结果待确认]"
        private const val MAX_TOOL_OUTPUT_CHARS = 16_384
        private const val TRUNCATED_PREFIX = "[仅预览末尾，前文已省略]\n"
        private val PLAN_BULLET = Regex("""^(?:[-*+]|\d+[.)])\s+""")
        private val PLAN_CHECKBOX = Regex("""^\[([ xX])]\s*""")
        private val APPROVAL_OPTIONS = listOf(
            ApprovalOptionItem("accept", "允许一次", "allow_once"),
            ApprovalOptionItem("acceptForSession", "本会话允许", "allow_always"),
            ApprovalOptionItem("decline", "拒绝但继续", "reject_once"),
            ApprovalOptionItem("cancel", "拒绝并中断本轮", "reject_always"),
        )
        private val DELTAS = setOf(
            Methods.ITEM_AGENT_MESSAGE_DELTA, Methods.ITEM_REASONING_SUMMARY_TEXT_DELTA,
            Methods.ITEM_REASONING_TEXT_DELTA, Methods.ITEM_PLAN_DELTA,
            Methods.ITEM_COMMAND_EXECUTION_OUTPUT_DELTA, Methods.ITEM_FILE_CHANGE_OUTPUT_DELTA,
        )
    }
}
