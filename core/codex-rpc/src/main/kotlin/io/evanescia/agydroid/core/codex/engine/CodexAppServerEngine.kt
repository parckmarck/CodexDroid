package io.evanescia.agydroid.core.codex.engine

import io.evanescia.agydroid.core.agent.engine.*
import io.evanescia.agydroid.core.agent.model.*
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.client.CodexSessionStateReducer
import io.evanescia.agydroid.core.codex.protocol.*
import io.evanescia.agydroid.core.codex.protocol.CodexMethods as Methods
import io.evanescia.agydroid.core.codex.transport.*
import io.evanescia.agydroid.core.runtime.EmergencyStopTelemetry
import io.evanescia.agydroid.core.runtime.HostSecretStore
import io.evanescia.agydroid.core.runtime.InMemoryHostSecretStore
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import io.evanescia.agydroid.core.runtime.StopTriggerSource
import io.evanescia.agydroid.core.runtime.codex.CodexEnginePreferences
import io.evanescia.agydroid.core.runtime.executeStopPipeline
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient

data class RemoteEndpointConfig(val url: String, val bearerToken: String, val workspacePath: String) {
    override fun toString() = "RemoteEndpointConfig(redacted)"
}

data class ConnectedCodexTransport(
    val frameTransport: JsonRpcFrameTransport,
    val localMcpConfigProvider: (suspend (isOpen: () -> Boolean) -> JsonObject?)? = null,
    val forceAbortTransport: (() -> Unit)? = null,
)

fun interface CodexTransportConnector {
    suspend fun connect(workspacePath: String, remoteEndpoint: RemoteEndpointConfig?): ConnectedCodexTransport
    suspend fun cleanup() {}
}

private val sharedClient by lazy { OkHttpClient() }

class CodexAppServerEngine(
    override val kind: EngineKind,
    private val transportConnector: CodexTransportConnector? = null,
    private val secretStore: HostSecretStore = InMemoryHostSecretStore(),
    private val dynamicToolBridge: DynamicToolDeviceBridge? = null,
    private val reducer: CodexSessionStateReducer = CodexSessionStateReducer(),
    private val reconnectBackoff: ReconnectBackoffPolicy = ReconnectBackoffPolicy(),
    private val emergencyStopTelemetry: EmergencyStopTelemetry? = null,
    private val driverCancelTimeoutMs: Long = 500L,
    private val requestTimeoutMs: Long = CodexRpcConnection.DEFAULT_REQUEST_TIMEOUT_MS,
    private val turnIdleTimeoutMs: Long = 180_000L,
    private val approvalTimeoutMs: Long = CodexRpcConnection.DEFAULT_APPROVAL_TIMEOUT_MS,
    private val defaultSandboxMode: String? = if (kind == EngineKind.CODEX_LOCAL) "danger-full-access" else null,
    private val defaultApprovalPolicy: String? = "on-request",
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val clientVersion: String = "1.0",
    private val okHttpClient: OkHttpClient = sharedClient,
    private val pingIntervalMs: Long = 20_000L,
    override val binaryRollbackCapability: BinaryRollbackCapability? = null,
    onTurnPhaseChanged: ((TurnPhase) -> Unit)? = null,
    private val onAccountLoginCompleted: (suspend (AccountLoginCompletedNotification) -> Unit)? = null,
) : AgentSessionEngine, SteerableTurnCapability, ReviewAndHistoryCapability, RemoteEndpointCapability, UserInputCapability {
    private val remote = kind == EngineKind.CODEX_REMOTE
    init {
        require(remote || kind == EngineKind.CODEX_LOCAL)
        require(requestTimeoutMs > 0 && turnIdleTimeoutMs > 0 && approvalTimeoutMs > 0)
        reducer.onTurnPhaseChanged = onTurnPhaseChanged
    }

    override val state = reducer.uiState
    override val steerCapability: SteerableTurnCapability get() = this
    override val reviewAndHistoryCapability: ReviewAndHistoryCapability get() = this
    override val userInputCapability: UserInputCapability get() = this
    override val remoteEndpointCapability: RemoteEndpointCapability? get() = if (remote) this else null
    private val endpointStatus = MutableStateFlow(restoreEndpoint())
    override val endpoint = endpointStatus.asStateFlow()

    /** A replacement bearer can identify a different account even at the same URL. */
    @Volatile var onRemoteEndpointChanged: (() -> Unit)? = null

    private fun restoreEndpoint(): RemoteEndpointStatus? {
        if (!remote) return null
        val url = secretStore.codexRemoteEndpointUrl?.takeIf { it.isNotBlank() } ?: return null
        val validated = runCatching { RemoteWsSecurityPolicy.validateEndpointUrl(url) }.getOrNull() ?: return null
        if (!validBearer(secretStore.codexRemoteBearerToken, validated.normalizedUrl)) return null
        return RemoteEndpointStatus(validated.normalizedUrl, secretStore.codexRemoteWorkspacePath.orEmpty(), true)
    }

    private fun validBearer(token: String?, url: String) =
        !token.isNullOrBlank() && token.all { it in '!'..'~' } && token !in url

    private class Link(val transport: ConnectedCodexTransport, val rpc: CodexRpcConnection) {
        var initialized = false
        var ready = false
    }

    private class Turn(val owner: Long, val epoch: Long) {
        var lease: Long? = null
        var sent = false
        var stopping = false
        val started = CompletableDeferred<String>()
        val finished = CompletableDeferred<String?>()
    }

    // Serialize handshakes and thread switches, but never block the RPC reader or stop button
    // on the lifecycle mutex. The short lock pins every callback to its original link and turn.
    private val lifecycleMutex = Mutex()
    private val lock = Any()
    private var lifecycleEpoch = 0L
    private var toolsRevision = 0L
    private var threadToolsRevision = 0L
    private var resetting = 0
    private var switching = false
    private var stopping = false
    private var reconnectJob: Job? = null
    private var connectingJob: Job? = null
    private var link: Link? = null
    private var active: Turn? = null
    private var models = emptyList<CodexModelInfo>()
    private val preferences = CodexEnginePreferences(secretStore, kind)
    private var selectedModel = preferences.selectedModelId
    private var selectedEffort = preferences.selectedEffortLevel

    init {
        if (remote) secretStore.onRemoteSecretsCleared = {
            endpointStatus.value = null
            onRemoteEndpointChanged?.invoke()
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                disconnect("Remote credentials cleared", forgetSession = true)
            }
        }
    }

    private suspend inline fun <T> result(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(safeError(e))
    }

    private fun safeError(e: Exception): Exception {
        if (!remote || e is InsecurePlaintextWebSocketException || e is CodexRpcTimeoutException) return e
        // A peer or connector can echo an Authorization header, including inside a nested cause.
        return if (e is CodexRpcRemoteException) CodexRpcRemoteException(e.code, "Codex rejected the request")
        else IllegalStateException("Codex remote operation failed")
    }

    private suspend inline fun <reified T> CodexRpcConnection.read(method: String, params: JsonElement? = null): T =
        CodexJson.decodeFromJsonElement(requireNotNull(sendRequest(method, params)))

    private inline fun <reified T> T.json(): JsonElement = CodexJson.encodeToJsonElement(this)

    private fun ready(): Link = synchronized(lock) {
        checkNotNull(link?.takeIf { it.ready && it.rpc.isAttachedAndOpen }) { "Codex is not connected" }
    }

    private fun initializedLink(): Link = synchronized(lock) {
        checkNotNull(link?.takeIf { it.initialized && it.rpc.isAttachedAndOpen }) { "Codex RPC is not initialized" }
    }

    private suspend fun connectTransport(path: String): ConnectedCodexTransport {
        val config = if (remote) {
            val status = checkNotNull(endpoint.value) { "Configure a remote endpoint first" }
            val token = secretStore.codexRemoteBearerToken
            check(validBearer(token, status.url) && restoreEndpoint()?.url == status.url)
            RemoteEndpointConfig(status.url, checkNotNull(token), path)
        } else null
        transportConnector?.let { return it.connect(path, config) }
        checkNotNull(config) { "Local Codex requires a stdio transport connector" }
        val ws = OkHttpWebSocketFrameTransport.connect(config.url, config.bearerToken, okHttpClient, pingIntervalMs)
        return ConnectedCodexTransport(ws, forceAbortTransport = ws::forceAbort)
    }

    override suspend fun configureEndpoint(url: String, bearerToken: String, workspacePath: String) = result {
        val validated = RemoteWsSecurityPolicy.validateEndpointUrl(url)
        check(remote)
        require(validBearer(bearerToken, validated.normalizedUrl)) { "需要有效的 Capability Bearer Token" }
        reset("Endpoint changed", forgetSession = true) {
            // A partially persisted host change must never send the old host's bearer to its replacement.
            secretStore.codexRemoteBearerToken = null
            secretStore.codexRemoteEndpointUrl = validated.normalizedUrl
            secretStore.codexRemoteWorkspacePath = workspacePath
            secretStore.codexRemoteBearerToken = bearerToken
            onRemoteEndpointChanged?.invoke()
            endpointStatus.value = RemoteEndpointStatus(validated.normalizedUrl, workspacePath, true)
        }
    }

    override suspend fun selectWorkspace(workspacePath: String) = result {
        checkNotNull(endpoint.value)
        require(workspacePath.isNotBlank())
        reset("Workspace changed", forgetSession = true) {
            val status = checkNotNull(endpoint.value)
            secretStore.codexRemoteWorkspacePath = workspacePath
            endpointStatus.value = status.copy(workspacePath = workspacePath, latencyMs = null)
        }
    }

    override suspend fun clearEndpoint() {
        check(remote)
        reset("Endpoint cleared", forgetSession = true) {
            secretStore.codexRemoteBearerToken = null
            secretStore.codexRemoteEndpointUrl = null
            secretStore.codexRemoteWorkspacePath = null
            onRemoteEndpointChanged?.invoke()
            endpointStatus.value = null
        }
    }

    override suspend fun probeLatencyMs() = result {
        lifecycleMutex.withLock {
            coroutineScope {
                val job = currentCoroutineContext().job
                val status = checkNotNull(endpoint.value)
                val current = synchronized(lock) {
                    check(resetting == 0)
                    connectingJob = job
                    link
                }
                try {
                    val start = System.nanoTime()
                    if (current != null) {
                        current.rpc.sendRequest(Methods.ACCOUNT_READ, GetAccountParams(false).json())
                    } else {
                        val transport = connectTransport(status.workspacePath)
                        CodexRpcConnection(requestTimeoutMs, approvalTimeoutMs).use { rpc ->
                            rpc.attach(transport.frameTransport, scope)
                            handshake(rpc)
                        }
                    }
                    job.ensureActive()
                    val elapsed = elapsedMs(start)
                    endpointStatus.compareAndSet(status, status.copy(latencyMs = elapsed))
                    elapsed
                } finally {
                    synchronized(lock) { connectingJob = null }
                }
            }
        }
    }

    /** Account operations can run before the server will authorize a thread. */
    suspend fun ensureRpcInitialized(workspacePath: String = ""): Result<Unit> = result {
        establish(workspacePath, rpcOnly = true)
        Unit
    }

    override suspend fun ensureConnected(workspacePath: String) = result { connect(workspacePath) }

    override suspend fun startNewSession(workspacePath: String) = result {
        connect(workspacePath, newThread = true)
    }

    override suspend fun loadSession(sessionId: String, workspacePath: String) = result {
        require(sessionId.isNotBlank())
        connect(workspacePath, resume = sessionId)
        Unit
    }

    override suspend fun manualReconnect(workspacePath: String): Result<String> {
        disconnect("Reconnecting")
        return ensureConnected(workspacePath)
    }

    /** Dynamic tools are fixed at thread/start. Never resume a thread with the old grant. */
    internal suspend fun invalidateDynamicTools() {
        check(remote)
        val idle = synchronized(lock) {
            toolsRevision++
            active?.let(::revokeTurnTools)
            active == null
        }
        if (idle) disconnect("V2 手机操控配置已更新，下次对话自动刷新工具", forgetSession = true)
    }

    /** Keep launches out of the paired swap and let a concurrent engine switch veto the reconnect. */
    suspend fun reconnectAfterLocalRollback(workspacePath: String, restorePair: suspend () -> Boolean) = result {
        check(!remote)
        val epoch = reset("Rolling back Codex", forgetSession = false) { ticket ->
            check(restorePair()) { "No verified Codex binary pair could be restored" }
            ticket
        }
        connect(workspacePath, expectedEpoch = epoch)
    }

    private suspend fun connect(
        path: String, resume: String? = null, newThread: Boolean = false,
        expectedEpoch: Long = synchronized(lock) { lifecycleEpoch },
        claimant: Turn? = null,
    ): String = checkNotNull(establish(path, resume, newThread, expectedEpoch, claimant, rpcOnly = false))

    private suspend fun establish(
        path: String, resume: String? = null, newThread: Boolean = false,
        expectedEpoch: Long = synchronized(lock) { lifecycleEpoch },
        claimant: Turn? = null, rpcOnly: Boolean,
    ): String? = lifecycleMutex.withLock {
        coroutineScope {
            val job = currentCoroutineContext().job
            val previous = reducer.currentSnapshot()
            val workspace = path.ifBlank { endpoint.value?.workspacePath.orEmpty() }
            val revision: Long
            val target: String?
            val existing = synchronized(lock) {
                check(expectedEpoch == lifecycleEpoch && resetting == 0 && !stopping)
                revision = toolsRevision
                target = resume ?: previous.activeSessionId?.takeIf {
                    !newThread && previous.workspacePath == workspace && threadToolsRevision == revision
                }
                if (claimant != null) check(active === claimant)
                link?.let {
                    check(it.initialized && it.rpc.isAttachedAndOpen) { "Codex RPC is not initialized" }
                    if (rpcOnly) return@coroutineScope null
                    if (!newThread && resume == null && it.ready && target != null) return@coroutineScope target
                }
                check(active == null || active === claimant) { "A turn is active" }
                switching = true
                connectingJob = job
                if (!rpcOnly && link?.ready != true) reducer.updateConnectionStatus(ConnectionState.CONNECTING)
                link
            }
            var current = existing
            try {
                if (current == null) {
                    val transport = connectTransport(workspace)
                    val fresh = Link(transport, CodexRpcConnection(requestTimeoutMs, approvalTimeoutMs))
                    current = fresh
                    synchronized(lock) {
                        link = fresh
                        listen(fresh)
                        fresh.rpc.attach(transport.frameTransport, scope)
                        check(expectedEpoch == lifecycleEpoch && job.isActive) { "Connection superseded" }
                    }
                    initialize(fresh)
                    synchronized(lock) {
                        check(link === fresh && fresh.rpc.isAttachedAndOpen)
                        fresh.initialized = true
                    }
                }
                if (rpcOnly) return@coroutineScope null
                val session = requestThread(current, workspace, target)
                if (target != null) check(session.thread.id == target)
                if (remote && dynamicToolBridge != null && !dynamicToolBridge.securityGuard.isHalted) {
                    dynamicToolBridge.resetSession()
                }
                synchronized(lock) {
                    check(link === current && lifecycleEpoch == expectedEpoch && current.rpc.isAttachedAndOpen)
                    if (target == null) threadToolsRevision = revision
                    activate(session, workspace, clear = target == null || resume != null || previous.activeSessionId != session.thread.id)
                    current.ready = true
                    switching = false
                    reducer.updateConnectionStatus(ConnectionState.READY)
                }
                session.thread.id
            } catch (failure: Throwable) {
                if (existing == null || !existing.rpc.isAttachedAndOpen || (!remote && !existing.ready)) {
                    // This is a rejected handshake, not an interrupted turn. The caller owns
                    // the prompt claim and must report the failure after verified teardown.
                    current?.rpc?.disconnectListener = null
                    current?.rpc?.close()
                    withContext(NonCancellable) { cleanupSession() }
                    synchronized(lock) { if (link === current) link = null }
                }
                synchronized(lock) {
                    if (lifecycleEpoch == expectedEpoch && state.value.connectionState == ConnectionState.CONNECTING) {
                        reducer.updateConnectionStatus(ConnectionState.DISCONNECTED)
                    }
                }
                throw failure
            } finally {
                synchronized(lock) {
                    switching = false
                    connectingJob = null
                }
            }
        }
    }

    private suspend fun handshake(rpc: CodexRpcConnection): InitializeResponse {
        val response = rpc.read<InitializeResponse>(Methods.INITIALIZE,
            InitializeParams(ClientInfo("codexdroid", "CodexDroid", clientVersion), InitializeCapabilities(true)).json())
        check(response.userAgent.isNotBlank()) { "Invalid Codex initialize response" }
        rpc.sendNotification(Methods.INITIALIZED)
        return response
    }

    private suspend fun <T> pages(fetch: suspend (String?) -> Pair<List<T>, String?>): List<T> {
        val rows = mutableListOf<T>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        repeat(20) {
            val (items, next) = fetch(cursor)
            rows.addAll(items)
            if (next.isNullOrBlank() || !seen.add(next)) return rows
            cursor = next
        }
        return rows
    }

    private suspend fun fetchModels(rpc: CodexRpcConnection) = pages { cursor ->
        val page = rpc.read<ModelListResponse>(Methods.MODEL_LIST, ModelListParams(cursor = cursor).json())
        page.data to page.nextCursor
    }.distinctBy { it.id }

    private suspend fun initialize(current: Link) {
        val rpc = current.rpc
        val response = handshake(rpc)
        val listed = result { fetchModels(rpc) }.getOrNull()
        val limits = result { rpc.read<GetAccountRateLimitsResponse>(Methods.ACCOUNT_RATE_LIMITS_READ) }.getOrNull()
        synchronized(lock) {
            check(link === current)
            reducer.onInitialized(response.userAgent, remote)
            selectedModel = preferences.selectedModelId
            selectedEffort = preferences.selectedEffortLevel
            models = listed.orEmpty()
            limits?.let { reducer.onRateLimitsUpdated(it.rateLimits) }
        }
    }

    private suspend fun requestThread(current: Link, path: String, target: String?): ThreadSessionResponse {
        val rpc = current.rpc
        val model = synchronized(lock) { selectedModel }
        val config = if (remote) null else current.transport.localMcpConfigProvider?.let { provider ->
            withContext(Dispatchers.IO) {
                provider { synchronized(lock) { link === current && resetting == 0 && rpc.isAttachedAndOpen } }
            }
        }
        val cwd = path.takeIf { it.isNotBlank() }
        return if (target != null) {
            rpc.read(Methods.THREAD_RESUME, ThreadResumeParams(target, cwd, model,
                defaultApprovalPolicy, defaultSandboxMode, config).json())
        } else {
            val tools = if (remote) dynamicToolBridge?.exportDynamicTools()?.ifEmpty { null } else null
            rpc.read(Methods.THREAD_START, ThreadStartParams(model = model, cwd = cwd,
                approvalPolicy = defaultApprovalPolicy, sandbox = defaultSandboxMode, config = config,
                dynamicTools = tools).json())
        }
    }

    private fun activate(session: ThreadSessionResponse, path: String, clear: Boolean) {
        selectedModel = selectedModel ?: session.model
        selectedEffort = selectedEffort ?: session.reasoningEffort
        reducer.onThreadActivated(session.thread, path, clear)
        reducer.onModelsLoaded(models, selectedModel, selectedEffort)
    }

    private fun listen(current: Link) {
        val rpc = current.rpc
        rpc.notificationListener = CodexRpcConnection.NotificationListener { method, params ->
            synchronized(lock) {
                if (link !== current || resetting != 0) return@NotificationListener
                val turn = active
                val data = params as? JsonObject
                if (method == Methods.ACCOUNT_LOGIN_COMPLETED && onAccountLoginCompleted != null) {
                    if (data == null) return@NotificationListener
                    val notification = runCatching {
                        CodexJson.decodeFromJsonElement<AccountLoginCompletedNotification>(data)
                    }.getOrNull() ?: return@NotificationListener
                    // Login can still hold the auth mutex waiting for its RPC reply. Never block the reader.
                    scope.launch {
                        if (synchronized(lock) { link !== current }) return@launch
                        try {
                            onAccountLoginCompleted.invoke(notification)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            // Auth persistence failure must not tear down the session or expose credentials.
                        }
                    }
                    return@NotificationListener
                }
                val thread = (data?.get("threadId") as? JsonPrimitive)?.contentOrNull
                if (method == Methods.TURN_STARTED || method == Methods.TURN_COMPLETED) {
                    val id = ((data?.get("turn") as? JsonObject)?.get("id") as? JsonPrimitive)?.contentOrNull
                    if (id == null || !matches(current, thread, id)) return@NotificationListener
                    // An IDLE observer must never see the preceding device lease still active.
                    if (method == Methods.TURN_COMPLETED && turn != null) revokeTurnTools(turn)
                }
                reducer.handleNotification(method, params)
                if (turn != null) {
                    reducer.activeTurnId?.let { turn.started.complete(it) }
                    if (method == Methods.ERROR && data != null) {
                        val error = runCatching { CodexJson.decodeFromJsonElement<CodexErrorNotification>(data) }.getOrNull()
                        if (error != null && !error.willRetry && matches(current, error.threadId, error.turnId)) {
                            failTurn(turn)
                        }
                    }
                    if (!reducer.isActiveTurnOwnedBy(turn.owner)) releaseTurn(turn)
                }
            }
        }
        rpc.commandApprovalListener = { id, p ->
            synchronized(lock) {
                if (matches(current, p.threadId, p.turnId) && active?.stopping == false) {
                    reducer.onCommandApprovalRequested(id, p, approvalTimeoutMs)
                    active?.started?.complete(p.turnId)
                } else rpc.completeApprovalDecision(id.wireKey, "cancel")
            }
        }
        rpc.fileApprovalListener = { id, p ->
            synchronized(lock) {
                if (matches(current, p.threadId, p.turnId) && active?.stopping == false) {
                    reducer.onFileApprovalRequested(id, p, approvalTimeoutMs)
                    active?.started?.complete(p.turnId)
                } else rpc.completeApprovalDecision(id.wireKey, "cancel")
            }
        }
        rpc.userInputListener = { id, p ->
            synchronized(lock) {
                if (matches(current, p.threadId, p.turnId) && active?.stopping == false) {
                    reducer.onUserInputRequested(id, p, approvalTimeoutMs)
                    active?.started?.complete(p.turnId)
                } else rpc.cancelUserInput(id.wireKey)
            }
        }
        rpc.promptFinishedListener = { key ->
            synchronized(lock) { if (link === current) reducer.onServerRequestResolved(key) }
        }
        if (remote && dynamicToolBridge != null) {
            rpc.dynamicToolCallHandler = { _, params ->
                val lease = synchronized(lock) {
                    active?.takeIf {
                        !it.stopping && matches(current, params.threadId, params.turnId) && reducer.activeTurnId == params.turnId
                    }?.lease
                }
                if (lease != null) dynamicToolBridge.handleToolCall(params, lease)
                else {
                    val guard = dynamicToolBridge.securityGuard
                    val reason = when {
                        guard.isHalted -> "[HALTED] Emergency stop circuit breaker is active"
                        !guard.isDeviceControlAuthorized -> "[UNAUTHORIZED] Device control is disabled"
                        else -> "[NO_ACTIVE_TURN] Tool call does not belong to this turn"
                    }
                    DynamicToolCallResponse(false, listOf(DynamicToolCallOutputContentItem.inputText(reason)))
                }
            }
        }
        rpc.disconnectListener = CodexRpcConnection.DisconnectListener { unexpected, _, diagnosticTail ->
            dropped(current, unexpected, diagnosticTail)
        }
    }

    private fun matches(current: Link, thread: String?, turn: String): Boolean =
        link === current && active?.sent == true && thread == state.value.activeSessionId &&
            reducer.acceptsTurn(turn)

    private fun sanitizeDiagnostic(tail: String): String {
        if (tail.isBlank()) return ""
        // Fail closed if encrypted storage is unavailable, without interrupting turn cleanup.
        return runCatching {
            val token = secretStore.codexRemoteBearerToken?.takeIf { it.isNotBlank() }
            val masked = if (token == null) tail else tail.replace(token, "[REDACTED]")
            SensitiveLogSanitizer.redact(masked).takeUnless { token != null && token in it }.orEmpty()
        }.getOrDefault("")
    }

    private fun dropped(current: Link, unexpected: Boolean, diagnosticTail: String = "") {
        val epoch: Long
        val resume: Boolean
        val path: String
        synchronized(lock) {
            if (link !== current || resetting != 0) return
            link = null
            epoch = lifecycleEpoch
            path = state.value.workspacePath
            active?.let(::revokeTurnTools)
            val recovery = reducer.onUnexpectedDisconnect(sanitizeDiagnostic(diagnosticTail))
            resume = unexpected && current.ready && recovery.autoResumeSilently && !stopping
            // The existing connect() caller owns cleanup and remaining attempts until READY.
            if (!current.ready) return
            active?.let { releaseTurn(it, current) }
            reconnectJob?.cancel()
            reconnectJob = scope.launch {
                lifecycleMutex.withLock {
                    if (synchronized(lock) { lifecycleEpoch != epoch || link != null }) return@launch
                    cleanupSession()
                }
                if (!resume) return@launch
                for (attempt in 0 until reconnectBackoff.maxAttempts) {
                    delay(reconnectBackoff.delayForAttempt(attempt) ?: break)
                    if (synchronized(lock) { lifecycleEpoch != epoch || link != null || active != null }) return@launch
                    if (result { connect(path, expectedEpoch = epoch) }.isSuccess) return@launch
                }
            }
        }
    }

    override suspend fun disconnect(reason: String, forgetSession: Boolean) = reset(reason, forgetSession) {}

    private suspend fun cleanupSession() {
        transportConnector?.cleanup()
        dynamicToolBridge?.closeSession()
    }

    private suspend fun <T> reset(reason: String, forgetSession: Boolean, update: suspend (Long) -> T) = withContext(NonCancellable) {
        val epoch: Long
        val previous = synchronized(lock) {
            resetting++
            epoch = ++lifecycleEpoch
            reconnectJob?.cancel()
            reconnectJob = null
            connectingJob?.cancel()
            active?.let(::revokeTurnTools)
            // A second reset may supersede a rollback after its transport was already reaped.
            if (link == null && connectingJob == null) reducer.onDisconnected(reason, forgetSession)
            link
        }
        try {
            previous?.rpc?.close()
            lifecycleMutex.withLock {
                // A connector cancelled before publishing its link may have finished launching.
                val retiring = synchronized(lock) { link }
                retiring?.rpc?.close()
                cleanupSession()
                synchronized(lock) {
                    link = null
                    if (forgetSession) models = emptyList()
                    reducer.onDisconnected(reason, forgetSession)
                    active?.let { releaseTurn(it, retiring) }
                }
                update(epoch)
            }
        } finally {
            synchronized(lock) { resetting-- }
        }
    }

    private fun claim(): Turn? = synchronized(lock) {
        if (resetting != 0 || switching || stopping || active != null || !scope.isActive) return null
        val token = reducer.claimTurnOwner() ?: return null
        Turn(token, lifecycleEpoch).also { active = it }
    }

    private fun input(text: String, images: List<ImageAttachmentPayload>) = buildList {
        if (text.isNotBlank()) add(CodexUserInput.text(text))
        images.forEach { add(CodexUserInput.image("data:${it.mimeType};base64,${it.base64Data}")) }
    }

    override fun submitPrompt(
        text: String, images: List<ImageAttachmentPayload>, workspacePath: String, onError: ((Throwable) -> Unit)?,
    ): Boolean {
        if (text.isBlank() && images.isEmpty()) return false
        val turn = claim() ?: return false
        scope.launch {
            try {
                val thread = connect(workspacePath, expectedEpoch = turn.epoch, claimant = turn)
                val current = ready()
                val params = synchronized(lock) {
                    startTurn(current, turn)
                    reducer.appendOptimisticUserMessage(text, images.map { it.fileName })
                    TurnStartParams(thread, input(text, images), cwd = state.value.workspacePath.takeIf { it.isNotBlank() },
                        model = selectedModel, effort = selectedEffort, approvalPolicy = defaultApprovalPolicy)
                }
                val response = current.rpc.read<TurnStartResponse>(Methods.TURN_START, params.json())
                started(turn, response.turn)
            } catch (e: Exception) {
                if (failTurn(turn)) onError?.invoke(safeError(e))
                currentCoroutineContext().ensureActive()
            }
        }.invokeOnCompletion { if (it != null) failTurn(turn) }
        return true
    }

    private fun startTurn(current: Link, turn: Turn) {
        check(link === current && active === turn && !turn.stopping)
        dynamicToolBridge?.let { bridge ->
            val guard = bridge.securityGuard
            if (threadToolsRevision == toolsRevision && guard.isDeviceControlAuthorized && !guard.isHalted) {
                turn.lease = guard.beginPromptTurn()
                if (!remote && bridge.onTurnBoundary(abortDrivers = false)) cancelDriversAsync(bridge)
            }
        }
        turn.sent = true
        current.rpc.startTurnIdleWatchdog(turnIdleTimeoutMs) {
            synchronized(lock) {
                if (link !== current || active !== turn || turn.stopping) return@startTurnIdleWatchdog
                turn.stopping = true
                revokeTurnTools(turn)
            }
            abort(current)
        }
    }

    private fun started(turn: Turn, response: CodexTurn) = synchronized(lock) {
        if (active !== turn) return@synchronized
        check(reducer.acceptsTurn(response.id))
        reducer.bindStartedTurn(turn.owner, response.id)
        turn.started.complete(response.id)
        if (response.status != "inProgress") {
            revokeTurnTools(turn)
            reducer.handleNotification(Methods.TURN_COMPLETED,
                TurnCompletedNotification(checkNotNull(state.value.activeSessionId), response).json())
            releaseTurn(turn)
        }
    }

    private fun failTurn(turn: Turn): Boolean = synchronized(lock) {
        if (active !== turn) return false
        revokeTurnTools(turn)
        reducer.clearPendingPromptsAndFinishTurn("failed")
        releaseTurn(turn)
        true
    }

    private fun releaseTurn(turn: Turn, current: Link? = link) {
        if (active !== turn) return
        current?.rpc?.apply {
            stopTurnIdleWatchdog()
            cancelAllPendingApprovals()
            cancelAllPendingUserInputs()
        }
        active = null
        if (threadToolsRevision != toolsRevision) reducer.forgetActiveThread()
        turn.finished.complete(state.value.lastStopReason)
    }

    private fun endLease(turn: Turn, bridge: DynamicToolDeviceBridge): Boolean {
        val lease = turn.lease ?: return false
        turn.lease = null
        return bridge.securityGuard.endPromptTurn(lease) && bridge.onTurnBoundary(abortDrivers = false)
    }

    private fun revokeTurnTools(turn: Turn) {
        val bridge = dynamicToolBridge ?: return
        if (endLease(turn, bridge)) cancelDriversAsync(bridge)
    }

    private fun cancelDriversAsync(bridge: DynamicToolDeviceBridge) {
        scope.launch(Dispatchers.IO) {
            bridge.deviceRouter.cancelDriversForHalt(driverCancelTimeoutMs)
        }
    }

    override suspend fun steerActiveTurn(text: String, images: List<ImageAttachmentPayload>) = result {
        require(text.isNotBlank() || images.isNotEmpty())
        val (current, turn, params) = synchronized(lock) {
            val turn = checkNotNull(active)
            check(!turn.stopping && state.value.turnPhase == TurnPhase.STREAMING)
            Triple(ready(), turn, TurnSteerParams(checkNotNull(state.value.activeSessionId),
                checkNotNull(reducer.activeTurnId), input(text, images)))
        }
        val reply = current.rpc.read<TurnSteerResponse>(Methods.TURN_STEER, params.json())
        synchronized(lock) {
            check(link === current && active === turn && !turn.stopping && reply.turnId == params.expectedTurnId &&
                reducer.activeTurnId == params.expectedTurnId) { "Turn ended while steering" }
        }
    }

    override suspend fun startCodeReview(targetSpec: ReviewTargetSpec) = result {
        val target = when (targetSpec) {
            ReviewTargetSpec.UncommittedChanges -> CodexReviewTarget.uncommittedChanges()
            is ReviewTargetSpec.BaseBranch -> CodexReviewTarget.baseBranch(targetSpec.branch)
            is ReviewTargetSpec.Commit -> CodexReviewTarget.commit(targetSpec.sha, targetSpec.title)
            is ReviewTargetSpec.Custom -> CodexReviewTarget.custom(targetSpec.instructions)
        }
        val current = ready()
        val turn = checkNotNull(claim())
        try {
            val thread = synchronized(lock) {
                startTurn(current, turn)
                checkNotNull(state.value.activeSessionId)
            }
            val params = ReviewStartParams(thread, target, delivery = "inline")
            val reply = current.rpc.read<ReviewStartResponse>(Methods.REVIEW_START, params.json())
            started(turn, reply.turn)
        } catch (failure: Throwable) {
            failTurn(turn)
            throw failure
        }
    }

    private suspend fun <T> history(block: suspend (Link, String) -> T): Result<T> = result {
        lifecycleMutex.withLock {
            val current = ready()
            val thread = synchronized(lock) {
                check(active == null && link === current && !stopping)
                val id = checkNotNull(state.value.activeSessionId)
                switching = true
                id
            }
            try {
                block(current, thread)
            } finally {
                synchronized(lock) { switching = false }
            }
        }
    }

    override suspend fun forkCurrentSession() = history { current, thread ->
        val path = state.value.workspacePath
        val params = ThreadForkParams(thread, path, selectedModel, defaultApprovalPolicy, defaultSandboxMode)
        val response = current.rpc.read<ThreadSessionResponse>(Methods.THREAD_FORK, params.json())
        synchronized(lock) {
            check(link === current)
            activate(response, path, clear = true)
        }
        response.thread.id
    }

    override suspend fun compactCurrentSession() = history { current, thread ->
        current.rpc.sendRequest(Methods.THREAD_COMPACT_START, ThreadCompactStartParams(thread).json())
        Unit
    }

    override suspend fun revertLastTurn() = history { current, thread ->
        val before = checkNotNull(reducer.lastCompletedTurnId())
        current.rpc.sendRequest(Methods.THREAD_REVERT, ThreadRevertParams(thread, before).json())
        synchronized(lock) {
            check(link === current)
            reducer.revertThrough(before)
        }
    }

    override suspend fun listSessions(workspacePath: String) = result {
        if (synchronized(lock) { link?.ready != true }) connect(workspacePath)
        val current = ready()
        val threads = pages { cursor ->
            val page = current.rpc.read<ThreadListResponse>(Methods.THREAD_LIST,
                ThreadListParams(cursor = cursor, cwd = workspacePath).json())
            page.data to page.nextCursor
        }
        synchronized(lock) {
            check(link === current)
            reducer.onSessionsListed(threads.distinctBy { it.id })
        }
    }

    override suspend fun selectModel(modelId: String) = result {
        require(modelId.isNotBlank())
        synchronized(lock) {
            preferences.selectedModelId = modelId
            selectedModel = modelId
            reducer.onModelsLoaded(models, selectedModel, selectedEffort)
        }
        modelId
    }

    override suspend fun selectEffort(effortCliValue: String) = result {
        synchronized(lock) {
            selectedEffort = effortCliValue.takeIf { it.isNotBlank() }
            preferences.selectedEffortLevel = selectedEffort
            reducer.onModelsLoaded(models, selectedModel, selectedEffort)
        }
        effortCliValue
    }

    override fun submitApprovalDecision(requestKey: String, optionId: String) {
        synchronized(lock) { link?.rpc?.completeApprovalDecision(requestKey, optionId) }
    }

    override fun cancelApprovalPrompt(requestKey: String) = submitApprovalDecision(requestKey, "cancel")

    override fun submitUserInputAnswers(requestKey: String, answersByQuestionId: Map<String, List<String>>) {
        synchronized(lock) { link?.rpc?.completeUserInput(requestKey, answersByQuestionId) }
    }

    override fun cancelUserInputPrompt(requestKey: String) {
        synchronized(lock) { link?.rpc?.cancelUserInput(requestKey) }
    }

    suspend fun readAccount(refreshToken: Boolean = false): Result<GetAccountResponse> = result {
        initializedLink().rpc.read(Methods.ACCOUNT_READ, GetAccountParams(refreshToken).json())
    }

    suspend fun startAccountLogin(params: LoginAccountParams): Result<LoginAccountResponse> = result {
        initializedLink().rpc.read(Methods.ACCOUNT_LOGIN_START, params.json())
    }

    suspend fun cancelAccountLogin(loginId: String): Result<Unit> = result {
        initializedLink().rpc.sendRequest(Methods.ACCOUNT_LOGIN_CANCEL, CancelLoginAccountParams(loginId).json())
        Unit
    }

    suspend fun logoutAccount(): Result<Unit> = result {
        initializedLink().rpc.sendRequest(Methods.ACCOUNT_LOGOUT)
        Unit
    }

    suspend fun readRateLimits(): Result<RateLimitSnapshot> = result {
        val current = initializedLink()
        val limits = current.rpc.read<GetAccountRateLimitsResponse>(Methods.ACCOUNT_RATE_LIMITS_READ).rateLimits
        synchronized(lock) { if (link === current) reducer.onRateLimitsUpdated(limits) }
        limits
    }

    suspend fun listAvailableModelIds(): List<String> = refreshModels(force = false)

    suspend fun refreshModels(force: Boolean): List<String> {
        val current = synchronized(lock) {
            link?.takeIf { (force || models.isEmpty()) && it.initialized && it.rpc.isAttachedAndOpen }
        }
        if (current == null && force) {
            // initialize already fetches model/list. Discovery must not create a conversation.
            ensureRpcInitialized(if (remote) "" else state.value.workspacePath)
        } else if (current != null) {
            val listed = result { fetchModels(current.rpc) }.getOrNull()
            synchronized(lock) {
                if (link === current && listed != null) {
                    models = listed
                    if (current.ready) reducer.onModelsLoaded(models, selectedModel, selectedEffort)
                }
            }
        }
        return synchronized(lock) { models }.filterNot { it.hidden }.map { it.id }.distinct()
    }

    override fun cancelActiveTurn() {
        val turn = synchronized(lock) { active?.takeUnless { it.stopping }?.also { it.stopping = true } } ?: return
        scope.launch { interrupt(turn, 2_000L) }
    }

    private fun abort(current: Link) {
        try {
            current.transport.forceAbortTransport?.invoke()
        } finally {
            current.rpc.close()
        }
    }

    private suspend fun interrupt(turn: Turn, timeoutMs: Long): StopOutcome {
        val current = synchronized(lock) {
            if (active !== turn) return StopOutcome.NO_ACTIVE_TURN
            turn.stopping = true
            revokeTurnTools(turn)
            if (!turn.sent) {
                reducer.clearPendingPromptsAndFinishTurn("interrupted")
                releaseTurn(turn)
                return StopOutcome.COOPERATIVE_CANCELLED
            }
            checkNotNull(link)
        }
        // Some servers emit turn/completed before answering turn/interrupt. A blocked stdio
        // write must not prevent the deadline from reaching the physical abort callback.
        val request = scope.async(Dispatchers.IO) {
            result {
                current.rpc.cancelAllPendingApprovals()
                current.rpc.cancelAllPendingUserInputs()
                val id = turn.started.await()
                val thread = synchronized(lock) {
                    check(active === turn && link === current)
                    checkNotNull(state.value.activeSessionId)
                }
                current.rpc.sendRequest(Methods.TURN_INTERRUPT, TurnInterruptParams(thread, id).json(), timeoutMs)
            }
        }
        val outcome = try {
            withTimeoutOrNull(timeoutMs) {
                val reason = select {
                    turn.finished.onAwait { it }
                    request.onAwait { it.getOrThrow(); turn.finished.await() }
                }
                if (reason == "interrupted") StopOutcome.COOPERATIVE_CANCELLED else StopOutcome.HARD_KILLED_UNCONFIRMED
            } ?: StopOutcome.HARD_KILLED_TIMEOUT
        } catch (_: CodexRpcTimeoutException) {
            StopOutcome.HARD_KILLED_TIMEOUT
        } catch (_: Exception) {
            StopOutcome.HARD_KILLED_UNCONFIRMED
        } finally {
            request.cancel()
        }
        if (outcome != StopOutcome.COOPERATIVE_CANCELLED) {
            val shouldAbort = synchronized(lock) { link !== current || active === turn || active == null }
            if (shouldAbort) abort(current)
        }
        return outcome
    }

    override suspend fun emergencyStop(timeoutMs: Long, stopBackend: Boolean): StopOutcome {
        val bridge = dynamicToolBridge ?: return stopBackendAfterHalt(timeoutMs, stopBackend)
        return executeStopPipeline(
            System.nanoTime(), StopTriggerSource.API, bridge.securityGuard, bridge.mcpServer, bridge.deviceRouter,
            emergencyStopTelemetry, {}, driverCancelTimeoutMs,
        ) { stopBackendAfterHalt(timeoutMs, stopBackend) }.acpOutcome
    }

    internal suspend fun stopBackendAfterHalt(timeoutMs: Long, stopBackend: Boolean): StopOutcome {
        val turn = synchronized(lock) {
            stopping = true
            active
        }
        return try {
            val outcome = if (turn == null) StopOutcome.NO_ACTIVE_TURN else interrupt(turn, timeoutMs)
            if (!remote || stopBackend || outcome == StopOutcome.HARD_KILLED_TIMEOUT || outcome == StopOutcome.HARD_KILLED_UNCONFIRMED) {
                disconnect("Emergency stop")
            }
            outcome
        } finally {
            synchronized(lock) { stopping = false }
        }
    }

    private fun elapsedMs(start: Long) = (System.nanoTime() - start) / 1_000_000L
}
