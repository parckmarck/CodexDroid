package io.evanescia.agydroid.core.codex.transport

import io.evanescia.agydroid.core.agent.transport.FrameTooLargeException
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.agent.transport.TransportClosedException
import io.evanescia.agydroid.core.codex.protocol.ApprovalDecisionResponse
import io.evanescia.agydroid.core.codex.protocol.allowedDecisionIds
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.protocol.CodexMethods
import io.evanescia.agydroid.core.codex.protocol.CodexRpcError
import io.evanescia.agydroid.core.codex.protocol.CodexRpcNotification
import io.evanescia.agydroid.core.codex.protocol.CodexRpcRequest
import io.evanescia.agydroid.core.codex.protocol.CodexRpcResponse
import io.evanescia.agydroid.core.codex.protocol.CommandExecutionRequestApprovalParams
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallParams
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallResponse
import io.evanescia.agydroid.core.codex.protocol.FileChangeRequestApprovalParams
import io.evanescia.agydroid.core.codex.protocol.RpcIdKey
import io.evanescia.agydroid.core.codex.protocol.ToolRequestUserInputAnswer
import io.evanescia.agydroid.core.codex.protocol.ToolRequestUserInputParams
import io.evanescia.agydroid.core.codex.protocol.ToolRequestUserInputResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong

class CodexRpcRemoteException(
    val code: Int,
    override val message: String,
    val errorData: JsonElement? = null,
) : RuntimeException(message)

class CodexRpcTimeoutException(val method: String, val timeoutMs: Long) :
    RuntimeException("Codex request '$method' timed out after ${timeoutMs}ms")

class CodexRpcConnection(
    val defaultRequestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    val approvalTimeoutMs: Long = DEFAULT_APPROVAL_TIMEOUT_MS,
) : Closeable {
    fun interface NotificationListener {
        fun onNotification(method: String, params: JsonElement?)
    }

    fun interface DisconnectListener {
        fun onDisconnected(unexpected: Boolean, cause: Throwable?, diagnosticTail: String)
    }

    @Volatile var notificationListener: NotificationListener? = null
    @Volatile var disconnectListener: DisconnectListener? = null
    @Volatile var commandApprovalListener: ((RpcIdKey, CommandExecutionRequestApprovalParams) -> Unit)? = null
    @Volatile var fileApprovalListener: ((RpcIdKey, FileChangeRequestApprovalParams) -> Unit)? = null
    @Volatile var userInputListener: ((RpcIdKey, ToolRequestUserInputParams) -> Unit)? = null
    @Volatile var promptFinishedListener: ((String) -> Unit)? = null
    @Volatile var dynamicToolCallHandler: (suspend (RpcIdKey, DynamicToolCallParams) -> DynamicToolCallResponse)? = null

    private class Prompt(val id: RpcIdKey, val timer: Job, val allowedDecisions: List<String>?)

    // Each attachment owns its calls and timers. A late callback cannot target a new transport.
    private class Session(val transport: JsonRpcFrameTransport, parent: CoroutineScope) {
        // Cancel through disconnect(), not through the reader: a blocking stdio read needs close()
        // to wake it, and prompt/tool jobs must outlive the disconnect callback.
        val parentLink = Job(parent.coroutineContext[Job])
        val scope = CoroutineScope(parent.coroutineContext + SupervisorJob())
        val pendingCalls = mutableMapOf<RpcIdKey, CompletableDeferred<JsonElement>>()
        val activeApprovalJobs = mutableMapOf<String, Prompt>()
        val activeUserInputJobs = mutableMapOf<String, Prompt>()
        val waitingForUserInputCount get() = activeApprovalJobs.size + activeUserInputJobs.size
        val activity = Channel<Unit>(Channel.CONFLATED)
        var watchdog: Job? = null
        @Volatile var closing = false
    }

    private val lock = Any()
    private val idCounter = AtomicLong(1L)
    @Volatile private var session: Session? = null
    @Volatile var hasDisconnectedUnexpectedly = false
        private set

    val isAttachedAndOpen: Boolean get() = session?.let { !it.closing && !it.transport.isClosed } == true
    val waitingForUserInputCount: Int get() = synchronized(lock) { session?.waitingForUserInputCount ?: 0 }

    fun attach(
        transport: JsonRpcFrameTransport,
        parentScope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    ) {
        val current = synchronized(lock) {
            check(session == null) { "Codex connection already attached" }
            hasDisconnectedUnexpectedly = false
            Session(transport, parentScope).also { session = it }
        }
        current.parentLink.invokeOnCompletion { cause ->
            if (cause != null) disconnect(current, unexpected = false, cause = cause)
        }
        // Observe read failures here, not via the parent's uncaught-exception handler.
        current.scope.async {
            while (isActive) {
                val frame = transport.readNextFrame() ?: break
                if (session !== current) break
                current.activity.trySend(Unit)
                val envelope = runCatching { CodexJson.parseToJsonElement(frame) as? JsonObject }.getOrNull()
                if (envelope != null) dispatch(current, envelope)
            }
        }.invokeOnCompletion { cause ->
            disconnect(current, unexpected = cause !is CancellationException, cause = cause)
        }
    }

    private fun attached(): Session = session?.takeUnless { it.closing }
        ?: throw TransportClosedException("Codex connection is not attached")

    suspend fun sendRequest(
        method: String,
        params: JsonElement? = null,
        timeoutMs: Long = defaultRequestTimeoutMs,
        id: RpcIdKey = RpcIdKey(false, idCounter.getAndIncrement().toString()),
    ): JsonElement? {
        val wireId = id.toJsonPrimitive()
        require(RpcIdKey.fromJsonElement(wireId) == id) { "Non-canonical Codex request ID" }
        val waiter = CompletableDeferred<JsonElement>()
        val current = synchronized(lock) {
            val current = attached()
            require(id !in current.pendingCalls) { "Duplicate Codex request ID" }
            current.pendingCalls[id] = waiter
            current
        }
        try {
            return withTimeoutOrNull(timeoutMs) {
                write(current, CodexJson.encodeToString(CodexRpcRequest(wireId, method, params)))
                waiter.await()
            } ?: throw CodexRpcTimeoutException(method, timeoutMs)
        } finally {
            synchronized(lock) { current.pendingCalls.remove(id, waiter) }
        }
    }

    suspend fun sendNotification(method: String, params: JsonElement? = null) {
        write(attached(), CodexJson.encodeToString(CodexRpcNotification(method, params)))
    }

    private suspend fun write(current: Session, payload: String) {
        try {
            current.transport.writeFrame(payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e !is FrameTooLargeException || current.transport.isClosed) disconnect(current, true, e)
            throw e
        }
    }

    fun startTurnIdleWatchdog(idleTimeoutMs: Long, onIdleTimeout: () -> Unit) {
        require(idleTimeoutMs > 0)
        val current = attached()
        val job = current.scope.launch(start = CoroutineStart.LAZY) {
            while (isActive) {
                // A conflated pulse restarts the full interval without wall-clock polling.
                if (synchronized(lock) { current.waitingForUserInputCount > 0 }) {
                    current.activity.receive()
                } else if (withTimeoutOrNull(idleTimeoutMs) { current.activity.receive() } == null) {
                    val fire = synchronized(lock) {
                        if (session !== current || current.watchdog !== coroutineContext[Job]) return@launch
                        (current.waitingForUserInputCount == 0 && current.activity.tryReceive().isFailure)
                    }
                    if (fire) {
                        onIdleTimeout()
                        return@launch
                    }
                }
            }
        }
        synchronized(lock) {
            current.watchdog?.cancel()
            current.watchdog = job
        }
        job.start()
    }

    fun stopTurnIdleWatchdog() {
        synchronized(lock) {
            session?.watchdog?.cancel()
            session?.watchdog = null
        }
    }

    private fun dispatch(current: Session, envelope: JsonObject) {
        val rawId = envelope["id"]
        val id = RpcIdKey.fromJsonElement(rawId)
        if (rawId != null && rawId !is JsonNull && id == null) return
        val method = (envelope["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val params = envelope["params"]
        when {
            method != null && id != null -> handleServerRequest(current, id, method, params)
            method != null -> {
                if (method == CodexMethods.SERVER_REQUEST_RESOLVED) {
                    val resolved = RpcIdKey.fromJsonElement((params as? JsonObject)?.get("requestId"))
                    if (resolved != null) finishPrompt(current, resolved.wireKey, null)
                }
                runCatching { notificationListener?.onNotification(method, params) }
            }
            id != null && "method" !in envelope && ("result" in envelope || "error" in envelope) -> {
                val waiter = synchronized(lock) {
                    if (session !== current) return
                    current.pendingCalls.remove(id)
                } ?: return
                val error = envelope["error"]
                if (error == null || error is JsonNull) {
                    waiter.complete(envelope["result"] ?: JsonNull)
                } else {
                    val parsed = runCatching { CodexJson.decodeFromJsonElement<CodexRpcError>(error) }
                        .getOrElse { CodexRpcError(-32603, "Malformed Codex error") }
                    waiter.completeExceptionally(CodexRpcRemoteException(parsed.code, parsed.message, parsed.data))
                }
            }
        }
    }

    private fun handleServerRequest(current: Session, id: RpcIdKey, method: String, params: JsonElement?) {
        fun error(code: Int, message: String) = reply(current, id, error = CodexRpcError(code, message))
        fun unsupported() = error(-32601, "Method not supported by client: $method")
        fun invalid() = error(-32602, "Invalid params for $method")

        when (method) {
            CodexMethods.ITEM_COMMAND_EXECUTION_REQUEST_APPROVAL -> {
                val command = decodeParams<CommandExecutionRequestApprovalParams>(params) ?: return invalid()
                registerPrompt(current, id, false, command.availableDecisions.allowedDecisionIds()) {
                    commandApprovalListener?.invoke(id, command)
                }
            }
            CodexMethods.ITEM_FILE_CHANGE_REQUEST_APPROVAL -> {
                val change = decodeParams<FileChangeRequestApprovalParams>(params) ?: return invalid()
                registerPrompt(current, id, false, change.availableDecisions.allowedDecisionIds()) {
                    fileApprovalListener?.invoke(id, change)
                }
            }
            CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT -> {
                val input = decodeParams<ToolRequestUserInputParams>(params) ?: return invalid()
                registerPrompt(current, id, userInput = true) { userInputListener?.invoke(id, input) }
            }
            CodexMethods.ITEM_TOOL_CALL -> {
                val handler = dynamicToolCallHandler ?: return unsupported()
                if (params !is JsonObject || "arguments" !in params) return invalid()
                val call = decodeParams<DynamicToolCallParams>(params) ?: return invalid()
                current.scope.launch {
                    if (session !== current) return@launch
                    val result = try {
                        handler(id, call)
                    } catch (_: Exception) {
                        currentCoroutineContext().ensureActive()
                        return@launch error(-32603, "Dynamic tool call failed")
                    }
                    reply(current, id, CodexJson.encodeToJsonElement(result))
                }
            }
            else -> unsupported()
        }
    }

    private inline fun <reified T> decodeParams(params: JsonElement?): T? =
        if (params !is JsonObject) null else runCatching { requestJson.decodeFromJsonElement<T>(params) }.getOrNull()

    // Register synchronously: a serverRequest/resolved frame may already be queued behind this one.
    private fun registerPrompt(
        current: Session, id: RpcIdKey, userInput: Boolean, allowedDecisions: List<String>? = null, notify: () -> Unit,
    ) {
        val key = id.wireKey
        val fallback = if (userInput) emptyAnswers else cancelled
        val timer = synchronized(lock) {
            if (session !== current || key in current.activeApprovalJobs || key in current.activeUserInputJobs) return
            val timer = current.scope.launch(start = CoroutineStart.LAZY) {
                delay(approvalTimeoutMs)
                finishPrompt(current, key, fallback, expectedTimer = coroutineContext[Job])
            }
            val jobs = if (userInput) current.activeUserInputJobs else current.activeApprovalJobs
            jobs[key] = Prompt(id, timer, allowedDecisions)
            timer
        }
        runCatching(notify).onFailure { finishPrompt(current, key, fallback, expectedTimer = timer) }
        timer.start()
    }

    fun completeApprovalDecision(requestKey: String, decision: String): Boolean {
        require(decision in setOf("accept", "acceptForSession", "decline", "cancel"))
        val result = CodexJson.encodeToJsonElement(ApprovalDecisionResponse(decision))
        return finishPrompt(session ?: return false, requestKey, result, userInput = false, decision = decision)
    }

    fun completeUserInput(requestKey: String, answers: Map<String, List<String>>): Boolean {
        val response = ToolRequestUserInputResponse(answers.mapValues { ToolRequestUserInputAnswer(it.value) })
        return finishPrompt(session ?: return false, requestKey, CodexJson.encodeToJsonElement(response), userInput = true)
    }

    fun cancelUserInput(requestKey: String): Boolean = completeUserInput(requestKey, emptyMap())

    fun dismissServerRequest(requestId: JsonPrimitive): Boolean {
        val key = RpcIdKey.fromJsonElement(requestId) ?: return false
        return finishPrompt(session ?: return false, key.wireKey, null)
    }

    fun cancelAllPendingApprovals() = cancelPrompts(userInput = false)

    fun cancelAllPendingUserInputs() = cancelPrompts(userInput = true)

    private fun cancelPrompts(userInput: Boolean) {
        val current = session ?: return
        val prompts = synchronized(lock) {
            (if (userInput) current.activeUserInputJobs else current.activeApprovalJobs).values.toList()
        }
        for (prompt in prompts) {
            finishPrompt(current, prompt.id.wireKey, if (userInput) emptyAnswers else cancelled, userInput, prompt.timer)
        }
    }

    // Timeout, explicit completion and dismissal compete for a single removal. Null means no reply.
    private fun finishPrompt(
        current: Session,
        key: String,
        result: JsonElement?,
        userInput: Boolean? = null,
        expectedTimer: Job? = null,
        decision: String? = null,
    ): Boolean {
        val prompt = synchronized(lock) {
            if (session !== current) return false
            val isInput = userInput ?: (key in current.activeUserInputJobs)
            val jobs = if (isInput) current.activeUserInputJobs else current.activeApprovalJobs
            val prompt = jobs[key] ?: return false
            if (expectedTimer != null && prompt.timer !== expectedTimer) return false
            if (decision != null && decision != "cancel" && prompt.allowedDecisions?.contains(decision) == false) return false
            jobs.remove(key)
            prompt
        }
        prompt.timer.cancel()
        current.activity.trySend(Unit)
        runCatching { promptFinishedListener?.invoke(key) }
        if (result != null) reply(current, prompt.id, result)
        return true
    }

    private fun reply(current: Session, id: RpcIdKey, result: JsonElement? = null, error: CodexRpcError? = null) {
        current.scope.launch {
            if (session !== current) return@launch
            val wire = CodexJson.encodeToString(CodexRpcResponse(id.toJsonPrimitive(), result, error))
            try {
                current.transport.writeFrame(wire)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                disconnect(current, true, e)
            }
        }
    }

    private fun disconnect(current: Session, unexpected: Boolean, cause: Throwable?, explicit: Boolean = false) {
        // A reader EOF can race a host switch. Wait for the same physical close without
        // holding the pending-call lock. A failed close stays attached for explicit retry.
        val closeFailure = synchronized(current) {
            if (session !== current || (current.closing && !explicit)) return
            current.closing = true
            try {
                current.transport.close()
                synchronized(lock) {
                    session = null
                    hasDisconnectedUnexpectedly = unexpected
                }
                null
            } catch (failure: Exception) {
                failure
            }
        }
        val tail = runCatching { current.transport.recentDiagnosticTail().lines().takeLast(15).joinToString("\n") }
            .getOrDefault("")
        // Consumers must observe the interrupted turn before any call or prompt unwinds.
        if (closeFailure == null) runCatching { disconnectListener?.onDisconnected(unexpected, cause, tail) }
        val failure = closeFailure ?: cause ?: TransportClosedException("Codex connection closed")
        val waiters = synchronized(lock) {
            current.activeApprovalJobs.clear()
            current.activeUserInputJobs.clear()
            current.pendingCalls.values.toList().also { current.pendingCalls.clear() }
        }
        waiters.forEach { it.completeExceptionally(failure) }
        current.scope.cancel()
        current.parentLink.complete()
        if (explicit && closeFailure != null) throw closeFailure
    }

    override fun close() {
        session?.let { disconnect(it, unexpected = false, cause = null, explicit = true) }
    }

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000L
        const val DEFAULT_APPROVAL_TIMEOUT_MS = 300_000L

        // Do not coerce numeric or boolean identity fields to strings on server requests.
        private val requestJson = Json(CodexJson) { isLenient = false }
        private val cancelled = CodexJson.encodeToJsonElement(ApprovalDecisionResponse("cancel"))
        private val emptyAnswers = CodexJson.encodeToJsonElement(ToolRequestUserInputResponse(emptyMap()))
    }
}
