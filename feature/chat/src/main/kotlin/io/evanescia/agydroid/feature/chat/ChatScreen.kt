package io.evanescia.agydroid.feature.chat

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.engine.BinaryRollbackCapability
import io.evanescia.agydroid.core.agent.engine.ReviewAndHistoryCapability
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ImageAttachmentPayload
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.EvanesciaScreenBackdrop
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.designsystem.RulerTickDivider
import io.evanescia.agydroid.core.runtime.PowerKeepAliveHelper
import io.evanescia.agydroid.core.runtime.ReasoningEffortLevel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val MAX_CLIPBOARD_UTF8_BYTES = 256 * 1024

internal fun exceedsClipboardLimit(text: String): Boolean =
    text.length > MAX_CLIPBOARD_UTF8_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_CLIPBOARD_UTF8_BYTES

internal fun copyOrExport(content: String, copy: (String) -> Unit, export: (String) -> Boolean): String {
    val oversized = exceedsClipboardLimit(content)
    if (!oversized) {
        try {
            copy(content)
            return "已复制"
        } catch (_: Exception) {
            // Binder can reject even a small clip when the shared buffer is busy.
        }
    }
    if (!export(content)) return "导出失败"
    return if (oversized) "内容过长，已打开导出" else "复制失败，已打开导出"
}

// Retain the exact tapped snapshot across rotation, never in a saved-state Bundle.
internal class ChatExportState : ViewModel() {
    var pending: String? = null
}

private val LocalExport = staticCompositionLocalOf<(String) -> Boolean> { error("Missing chat export handler") }

@Composable
private fun rememberChatExport(): (String) -> Boolean {
    val state = viewModel<ChatExportState>()
    val context = LocalContext.current.applicationContext
    fun report(message: String) = Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        val content = state.pending
        state.pending = null
        if (uri != null) {
            state.viewModelScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        checkNotNull(content)
                        checkNotNull(context.contentResolver.openOutputStream(uri))
                            .bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                    }
                    report("已导出完整内容")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    report("导出失败")
                }
            }
        }
    }
    return remember(launcher, state) {
        export@{ content ->
            if (state.pending != null) return@export false
            state.pending = content
            try {
                launcher.launch("对话内容.md")
                true
            } catch (_: RuntimeException) {
                state.pending = null
                false
            }
        }
    }
}

internal fun restoreFailedDraft(
    currentText: String,
    currentImages: MutableList<ImageAttachmentPayload>,
    textSnapshot: String,
    imagesSnapshot: List<ImageAttachmentPayload>,
): String {
    imagesSnapshot.forEach { if (it !in currentImages) currentImages.add(it) }
    return currentText.ifBlank { textSnapshot }
}

@Composable
fun ChatScreen(hostFacade: HostWorkspaceFacade) {
    val activeEngine by hostFacade.engineOrchestrator.activeEngine.collectAsStateWithLifecycle()
    CompositionLocalProvider(LocalExport provides rememberChatExport()) {
        key(activeEngine) {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                ChatContent(hostFacade, activeEngine, maxHeight)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChatContent(hostFacade: HostWorkspaceFacade, activeEngine: AgentSessionEngine, availableHeight: Dp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState: UnifiedChatSessionState by activeEngine.state.collectAsStateWithLifecycle()
    val auth = hostFacade.authFor(activeEngine.kind)
    val models = hostFacade.modelsFor(activeEngine.kind)
    val rollback: BinaryRollbackCapability? = activeEngine.binaryRollbackCapability
    val binary = hostFacade.localRuntime?.binaries?.get(activeEngine.kind)
    val remoteCapability = activeEngine.remoteEndpointCapability
    val remoteEndpoint = remoteCapability?.endpoint?.collectAsStateWithLifecycle()?.value
    val orchestrator = hostFacade.engineOrchestrator
    val topBarMode = remember(hostFacade.productProfile, orchestrator, remoteEndpoint) {
        ChatAdaptivePolicy.resolveTopBarMode(
            hostFacade.productProfile, orchestrator.availableKinds, activeEngine.kind, remoteEndpoint,
        )
    }
    val composerMode = ChatAdaptivePolicy.resolveComposerMode(
        uiState.turnPhase, uiState.capabilities, activeEngine.steerCapability != null,
        hasActiveTurnId = !uiState.activeTurnId.isNullOrBlank(),
    )
    fun workspacePath() = hostFacade.workspacePathFor(activeEngine.kind)

    suspend fun <T> onEngine(action: suspend (AgentSessionEngine) -> Result<T>): Result<T> {
        return try {
            // A single-engine host can claim a prompt immediately even during lazy connection.
            if (orchestrator.availableKinds.size == 1) action(activeEngine)
            else orchestrator.withActiveEngine(activeEngine.kind, action)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    val listState = rememberLazyListState()

    var inputText by remember { mutableStateOf("") }
    val pendingImages = remember { mutableStateListOf<ImageAttachmentPayload>() }
    var composerFeedback by remember { mutableStateOf<String?>(null) }
    var switching by remember { mutableStateOf(false) }
    var probing by remember { mutableStateOf(false) }
    var quickActionRunning by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var compressingImage by remember { mutableStateOf(false) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var showModelDialog by remember { mutableStateOf(false) }
    var showEffortDialog by remember { mutableStateOf(false) }

    var authStatus by remember { mutableStateOf(auth.currentAuthStatus()) }
    var selectedModelId by remember { mutableStateOf(models.selectedModelId) }
    var thirdPartyConfig by remember { mutableStateOf(auth.thirdPartyApiConfig) }
    var selectedEffort by remember { mutableStateOf(models.selectedEffort) }
    var cliDiscoveredModels by remember { mutableStateOf<List<String>>(emptyList()) }
    var probingCliModels by remember { mutableStateOf(false) }

    var ignoringBatteryOpt by remember {
        mutableStateOf(PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context))
    }
    var notificationsEnabled by remember {
        mutableStateOf(PowerKeepAliveHelper.areNotificationsEnabled(context))
    }

    fun switchEngine(kind: EngineKind) {
        if (switching) return
        if (uiState.turnPhase != TurnPhase.IDLE) {
            composerFeedback = "请先停止当前提问，再切换引擎。"
            return
        }
        switching = true
        scope.launch {
            try {
                orchestrator.switchTo(kind).onFailure { composerFeedback = "切换引擎失败：${it.message}" }
            } finally {
                switching = false
            }
        }
    }

    fun probeLatency() {
        if (remoteCapability == null || probing) return
        probing = true
        scope.launch {
            try {
                onEngine { remoteCapability.probeLatencyMs() }
                    .onFailure { composerFeedback = "测速失败：${it.message}" }
            } finally {
                probing = false
            }
        }
    }

    fun quickAction(label: String, success: String, action: suspend ReviewAndHistoryCapability.() -> Result<*>) {
        if (quickActionRunning) return
        quickActionRunning = true
        composerFeedback = "$label…"
        scope.launch {
            try {
                onEngine { engine ->
                    val state = engine.state.value
                    check(state.turnPhase == TurnPhase.IDLE && state.connectionState == ConnectionState.READY) {
                        "请等待当前操作完成并连接引擎"
                    }
                    checkNotNull(engine.reviewAndHistoryCapability) { "当前会话不支持此操作" }.action()
                }.onSuccess { composerFeedback = success }
                    .onFailure { composerFeedback = "$label 失败：${it.message}" }
            } finally {
                quickActionRunning = false
            }
        }
    }

    fun submitDraft(steer: Boolean) {
        if (submitting) return
        val textSnapshot = inputText
        val imagesSnapshot = pendingImages.toList()
        val label = if (steer) "追加引导" else "发送"
        var failed = false
        fun onError(error: Throwable) {
            scope.launch {
                failed = true
                inputText = restoreFailedDraft(inputText, pendingImages, textSnapshot, imagesSnapshot)
                composerFeedback = "$label 失败：${ChatAdaptivePolicy.redactStatus(error.message.orEmpty())}"
            }
        }
        composerFeedback = null
        submitting = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                onEngine { engine ->
                    if (inputText != textSnapshot || pendingImages.toList() != imagesSnapshot) {
                        return@onEngine Result.success(false)
                    }
                    if (steer) {
                        val capability = engine.steerCapability
                            ?: return@onEngine Result.failure(IllegalStateException("当前会话不支持追加引导"))
                        val state = engine.state.value
                        check(state.turnPhase == TurnPhase.STREAMING && !state.activeTurnId.isNullOrBlank()) {
                            "当前输出已结束"
                        }
                        capability.steerActiveTurn(textSnapshot, imagesSnapshot).map { true }
                    } else {
                        Result.success(engine.submitPrompt(
                            text = textSnapshot,
                            images = imagesSnapshot,
                            workspacePath = workspacePath(),
                            onError = ::onError,
                        ))
                    }
                }.onSuccess { accepted ->
                    if (accepted && !failed) {
                        // A steer RPC can finish after the user starts drafting the next message.
                        if (inputText == textSnapshot) inputText = ""
                        pendingImages.removeAll { image -> imagesSnapshot.any { it === image } }
                        if (steer) composerFeedback = "已追加引导。"
                    }
                }.onFailure(::onError)
            } finally {
                submitting = false
            }
        }
    }

    fun syncModelAndEffortState() {
        authStatus = auth.currentAuthStatus()
        selectedModelId = models.selectedModelId
        thirdPartyConfig = auth.thirdPartyApiConfig
        selectedEffort = models.selectedEffort
    }

    LaunchedEffect(Unit) {
        syncModelAndEffortState()
    }

    DisposableEffect(context) {
        val owner = context as? LifecycleOwner
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                ignoringBatteryOpt = PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context)
                notificationsEnabled = PowerKeepAliveHelper.areNotificationsEnabled(context)
                syncModelAndEffortState()
            }
        }
        owner?.lifecycle?.addObserver(observer)
        onDispose { owner?.lifecycle?.removeObserver(observer) }
    }

    LaunchedEffect(activeEngine) {
        val connect = ChatAdaptivePolicy.shouldAutoConnect(
            connectionState = activeEngine.state.value.connectionState,
            isLocalEngine = activeEngine.kind.isLocal,
            isLocalBinaryInstalled = binary?.isInstalled() == true,
            isAuthenticated = authStatus.isAuthenticated,
            hasRemoteEndpoint = remoteEndpoint != null,
        )
        if (connect) {
            onEngine { it.ensureConnected(workspacePath()) }.onFailure {
                composerFeedback = "连接失败：${it.message}"
            }
        }
    }

    // Keep the reader's position while selecting text or reading earlier messages.
    val lastEntry = uiState.timeline.lastOrNull()
    LaunchedEffect(lastEntry?.entryId) {
        val last = lastEntry ?: return@LaunchedEffect
        val visibleEnd = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index
        if (last is UnifiedTimelineEntry.UserMessage ||
            visibleEnd == null || visibleEnd >= uiState.timeline.lastIndex - 1
        ) {
            listState.scrollToItem(uiState.timeline.lastIndex)
        }
    }

    val streamingEntry = (lastEntry as? UnifiedTimelineEntry.AgentMessage)?.takeIf { it.isStreaming }
    LaunchedEffect(streamingEntry?.entryId) {
        val id = streamingEntry?.entryId ?: return@LaunchedEffect
        var previousHeight = 0
        snapshotFlow { listState.layoutInfo }.collect { layout ->
            val item = layout.visibleItemsInfo.lastOrNull()?.takeIf { it.key == id }
            val height = item?.size ?: 0
            if (item != null && previousHeight > 0 && height > previousHeight && !listState.isScrollInProgress) {
                val bottom = layout.viewportEndOffset - layout.afterContentPadding
                if (item.offset + previousHeight <= bottom && item.offset + height > bottom) {
                    listState.scrollBy((item.offset + height - bottom).toFloat())
                }
            }
            previousHeight = height
        }
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 4),
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        compressingImage = true
        composerFeedback = null
        scope.launch {
            for (uri in uris) {
                runCatching {
                    ChatImageProcessor.compressUriToAttachment(context, uri)
                }.onSuccess { attachment ->
                    pendingImages.add(attachment)
                }.onFailure { err ->
                    composerFeedback = "图片处理失败：${err.message}"
                }
            }
            compressingImage = false
        }
    }

    EvanesciaScreenBackdrop {
        Column(modifier = Modifier.fillMaxSize()) {
            // ==================== Top Session & Capability Header ====================
            Surface(
                color = EvanesciaPalette.VelvetSurface.copy(alpha = 0.94f),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.heightIn(max = availableHeight * 0.4f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    ChatEngineHeader(
                        title = uiState.activeSessionTitle?.takeIf { it.isNotBlank() }
                            ?: ChatAdaptivePolicy.defaultHeaderTitle(hostFacade.productProfile, activeEngine.kind),
                        mode = topBarMode,
                        connectionState = uiState.connectionState,
                        connectionMessage = uiState.connectionMessage,
                        rateLimit = uiState.rateLimit?.takeIf { uiState.capabilities.supportsRateLimitTelemetry },
                        remoteEndpoint = remoteEndpoint,
                        probing = probing,
                        onProbe = if (remoteCapability != null) ::probeLatency else null,
                        onSwitch = ::switchEngine,
                    )

                    val activeModelBadge = remember(authStatus.mode, selectedModelId, thirdPartyConfig, uiState.modelConfigOption) {
                        models.formatActiveModelBadge(uiState.modelConfigOption)
                    }

                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FeiyingOutlinedButton(
                            enabled = uiState.turnPhase == TurnPhase.IDLE,
                            highlighted = true,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            onClick = {
                                syncModelAndEffortState()
                                showModelDialog = true
                            },
                        ) {
                            Text("模型: $activeModelBadge ▾", style = MaterialTheme.typography.labelMedium)
                        }

                        FeiyingOutlinedButton(
                            enabled = uiState.turnPhase == TurnPhase.IDLE,
                            highlighted = selectedEffort != ReasoningEffortLevel.DEFAULT,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            onClick = {
                                syncModelAndEffortState()
                                showEffortDialog = true
                            },
                        ) {
                            Text("思考: ${selectedEffort.shortBadge} ▾", style = MaterialTheme.typography.labelMedium)
                        }

                        FeiyingOutlinedButton(
                            enabled = uiState.turnPhase == TurnPhase.IDLE,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                            onClick = {
                                scope.launch {
                                    onEngine { it.startNewSession(workspacePath()) }.onFailure { err ->
                                        composerFeedback = "新建会话失败：${err.message}"
                                    }
                                }
                            },
                        ) {
                            Text("新建会话", style = MaterialTheme.typography.labelMedium)
                        }

                        if (uiState.supportsHistoryLoad) {
                            FeiyingOutlinedButton(
                                enabled = uiState.turnPhase == TurnPhase.IDLE,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    scope.launch {
                                        onEngine { it.listSessions(workspacePath()) }.onSuccess {
                                            showHistoryDialog = true
                                        }.onFailure { composerFeedback = "读取历史会话失败：${it.message}" }
                                    }
                                },
                            ) {
                                Text("历史会话", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (uiState.connectionState != ConnectionState.READY &&
                            uiState.connectionState != ConnectionState.CONNECTING
                        ) {
                            FeiyingBladeButton(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    scope.launch {
                                        onEngine { it.manualReconnect(workspacePath()) }.onFailure { err ->
                                            composerFeedback = "重连失败：${err.message}"
                                        }
                                    }
                                },
                            ) {
                                Text("手动重连", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (!notificationsEnabled) {
                            FeiyingOutlinedButton(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    PowerKeepAliveHelper.openNotificationSettings(context)
                                },
                            ) {
                                Text("开启常驻通知", style = MaterialTheme.typography.labelMedium)
                            }
                        }

                        if (!ignoringBatteryOpt) {
                            FeiyingOutlinedButton(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                onClick = {
                                    PowerKeepAliveHelper.requestIgnoreBatteryOptimizations(context)
                                },
                            ) {
                                Text("锁屏保活白名单", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }

                    val reviewCapability = activeEngine.reviewAndHistoryCapability
                    if (ChatAdaptivePolicy.shouldShowQuickActions(uiState.capabilities, reviewCapability != null)) {
                        CodexQuickActionsBar(
                            capabilities = uiState.capabilities,
                            enabled = uiState.turnPhase == TurnPhase.IDLE &&
                                uiState.connectionState == ConnectionState.READY && !quickActionRunning && !switching,
                            onReview = { spec -> quickAction("代码审查", "已启动代码审查。") { startCodeReview(spec) } },
                            onFork = { quickAction("Fork", "已创建并切换到分支会话。") { forkCurrentSession() } },
                            onCompact = { quickAction("Compact", "已请求压缩当前会话上下文。") { compactCurrentSession() } },
                            onRevert = { quickAction("Revert", "已撤销上一轮变更。") { revertLastTurn() } },
                        )
                    }
                    RulerTickDivider()
                }
            }

        if (uiState.turnPhase != TurnPhase.IDLE ||
            uiState.connectionState == ConnectionState.CONNECTING
        ) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }

        // ==================== Incompatible Protocol / 60s 3-Crash Circuit Breaker Card ====================
        if (uiState.connectionState == ConnectionState.INCOMPATIBLE_PROTOCOL ||
            uiState.connectionState == ConnectionState.CRASH_CIRCUIT_OPEN
        ) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Column(
                    modifier = Modifier.heightIn(max = availableHeight * 0.25f)
                        .verticalScroll(rememberScrollState()).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = ChatAdaptivePolicy.redactStatus(uiState.connectionMessage),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Button(
                            onClick = {
                                scope.launch { onEngine { it.manualReconnect(workspacePath()) } }
                            },
                        ) {
                            Text("重置熔断并手动重连")
                        }
                        if (uiState.canRollbackBinary && rollback != null) {
                            val backupLabel = binary?.backupLabel ?: "上一可用版本"
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        onEngine { rollback.rollbackBinaryAndReconnect(workspacePath()) }.onSuccess {
                                            composerFeedback = "已回滚至 $backupLabel 并重新连接。"
                                        }.onFailure { err ->
                                            composerFeedback = "回滚重连失败：${err.message}"
                                        }
                                    }
                                },
                            ) {
                                Text("回滚至 $backupLabel")
                            }
                        }
                    }
                }
            }
        }

        // ==================== Timeline Message Stream ====================
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (uiState.timeline.isEmpty()) {
                item(key = "empty-placeholder") {
                    FeiyingCard(
                        accentColor = EvanesciaPalette.ArbiterGold,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "开始与 ${activeEngine.kind.displayName} 对话",
                                style = MaterialTheme.typography.titleSmall,
                                color = EvanesciaPalette.SakuraSoft,
                            )
                            Text(
                                text = "当前工作区：${uiState.workspacePath.ifBlank { workspacePath() }}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            items(
                items = uiState.timeline,
                key = { it.entryId },
            ) { entry ->
                // Selection must not span recycled LazyColumn items.
                SelectionContainer {
                    when (entry) {
                        is UnifiedTimelineEntry.UserMessage -> UserMessageBubble(entry)
                        is UnifiedTimelineEntry.AgentMessage -> AgentMessageBubble(entry)
                        is UnifiedTimelineEntry.ToolCallCard -> ToolCallTimelineCard(entry)
                        is UnifiedTimelineEntry.PlanCard -> PlanTimelineCard(entry)
                        is UnifiedTimelineEntry.SystemBanner -> SystemBannerCard(entry)
                    }
                }
            }
        }

        // ==================== Composer & Image Attachment Strip ====================
        Surface(
            tonalElevation = 3.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier.heightIn(max = availableHeight * 0.5f)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val steering = composerMode == ComposerActionMode.STEER_AND_STOP
                val imageAllowed = uiState.connectionState != ConnectionState.READY || uiState.supportsImageInput
                // Keep the stop button reachable when the keyboard leaves little room for the draft.
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    composerFeedback?.let { msg ->
                        Text(
                            text = remember(msg) { ChatAdaptivePolicy.redactStatus(msg) },
                            modifier = Modifier.fillMaxWidth()
                                .background(EvanesciaPalette.ArbiterGoldContainer, RoundedCornerShape(6.dp))
                                .clickable { composerFeedback = null }
                                .semantics { liveRegion = LiveRegionMode.Polite }
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }

                    if (!imageAllowed) {
                        Text(
                            text = "当前引擎会话不支持图片输入。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    if (pendingImages.isNotEmpty()) {
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            pendingImages.forEach { img ->
                                AssistChip(
                                    onClick = { pendingImages.remove(img) },
                                    label = { Text("${img.fileName} (${img.compressedBytes / 1024}KB) ×") },
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = inputText,
                        onValueChange = { inputText = it },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 5,
                        placeholder = {
                            Text(if (steering) "输入追加引导 (Steer) 指令，实时微调当前输出..." else "输入指令或问题...")
                        },
                    )
                }

                val acceptsDraft = composerMode != ComposerActionMode.STOP_ONLY
                val canSend = acceptsDraft && !compressingImage && !submitting && !switching &&
                    (imageAllowed || pendingImages.isEmpty()) &&
                    (inputText.isNotBlank() || pendingImages.isNotEmpty())
                val buttonPadding = PaddingValues(horizontal = if (steering) 8.dp else 16.dp, vertical = 8.dp)

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FeiyingOutlinedButton(
                        enabled = acceptsDraft && imageAllowed && !compressingImage,
                        contentPadding = buttonPadding,
                        onClick = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                            )
                        },
                    ) {
                        Text(if (compressingImage) "压缩中..." else "添加图片", style = MaterialTheme.typography.labelMedium)
                    }

                    if (acceptsDraft) {
                        FeiyingBladeButton(
                            enabled = canSend,
                            contentPadding = buttonPadding,
                            onClick = { submitDraft(steering) },
                        ) {
                            Text(if (steering) "追加引导 (Steer)" else "发送", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                    if (composerMode != ComposerActionMode.SEND) {
                        FeiyingBladeButton(
                            isDanger = true,
                            contentPadding = buttonPadding,
                            onClick = { activeEngine.cancelActiveTurn() },
                        ) {
                            Text("停止生成", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
        }
    }

    uiState.pendingApproval?.let { prompt ->
        PermissionApprovalDialog(
            prompt = prompt,
            onSelectOption = { optionId -> activeEngine.submitApprovalDecision(prompt.requestKey, optionId) },
            onCancel = { activeEngine.cancelApprovalPrompt(prompt.requestKey) },
        )
    }
    uiState.pendingUserInput?.let { prompt ->
        activeEngine.userInputCapability?.let { capability ->
            UserInputPromptDialog(
                prompt = prompt,
                onSubmit = { answers -> capability.submitUserInputAnswers(prompt.requestKey, answers) },
                onCancel = { capability.cancelUserInputPrompt(prompt.requestKey) },
            )
        }
    }

    // ==================== Session History Picker Dialog ====================
    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text("恢复历史对话") },
            text = {
                if (uiState.availableSessions.isEmpty()) {
                    Text("当前工作区暂无可恢复的历史会话记录。", style = MaterialTheme.typography.bodySmall)
                } else {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        uiState.availableSessions.forEach { session ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showHistoryDialog = false
                                        scope.launch {
                                            onEngine { it.loadSession(session.sessionId, workspacePath()) }.onFailure { err ->
                                                composerFeedback = "恢复会话失败：${err.message}"
                                            }
                                        }
                                    },
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = session.title?.takeIf { it.isNotBlank() } ?: session.sessionId,
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    session.updatedAt?.let { ts ->
                                        Text(text = ts, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHistoryDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    // ==================== Model Selection Dialog ====================
    if (showModelDialog) {
        val choices = remember(authStatus.mode, thirdPartyConfig, uiState.modelConfigOption, cliDiscoveredModels) {
            models.buildMergedModelChoices(uiState.modelConfigOption, cliDiscoveredModels)
        }
        val activeValue = uiState.modelConfigOption?.currentValue?.trim()?.takeIf { it.isNotEmpty() }
            ?: thirdPartyConfig?.modelId?.trim()?.takeIf { authStatus.mode == AuthMode.THIRD_PARTY_API && it.isNotEmpty() }
            ?: selectedModelId.orEmpty()
        var customModelInput by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showModelDialog = false },
            title = { Text("选择对话模型") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "当前接入模式：${authStatus.summary}",
                        style = MaterialTheme.typography.labelSmall,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    FeiyingOutlinedButton(
                        enabled = !probingCliModels,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        onClick = {
                            probingCliModels = true
                            scope.launch {
                                try {
                                    onEngine { Result.success(models.queryAvailableModels()) }
                                        .onSuccess { cliDiscoveredModels = it }
                                        .onFailure { composerFeedback = "刷新模型失败：${it.message}" }
                                } finally {
                                    probingCliModels = false
                                }
                            }
                        },
                    ) {
                        Text(
                            if (probingCliModels) "正在刷新模型列表..." else "刷新可用模型",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }

                    choices.forEach { item ->
                        val isSelected = item.value == activeValue
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) {
                                    EvanesciaPalette.SakuraContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showModelDialog = false
                                    scope.launch {
                                        onEngine { it.selectModel(item.value) }.onSuccess { msg ->
                                            syncModelAndEffortState()
                                            composerFeedback = msg
                                        }.onFailure { err ->
                                            composerFeedback = "切换模型失败：${err.message}"
                                        }
                                    }
                                },
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "${if (isSelected) "✦ " else ""}${item.label}  [${item.sourceTag}]",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected) EvanesciaPalette.ArbiterGoldBright else EvanesciaPalette.FrostText,
                                )
                                Text(
                                    text = item.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = customModelInput,
                        onValueChange = { customModelInput = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("自定义模型 ID") },
                    )
                    if (customModelInput.isNotBlank()) {
                        FeiyingBladeButton(
                            onClick = {
                                val target = customModelInput.trim()
                                showModelDialog = false
                                scope.launch {
                                    onEngine { it.selectModel(target) }.onSuccess { msg ->
                                        syncModelAndEffortState()
                                        composerFeedback = msg
                                    }.onFailure { err ->
                                        composerFeedback = "切换自定义模型失败：${err.message}"
                                    }
                                }
                            },
                        ) {
                            Text("应用自定义模型")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    // ==================== Reasoning Effort Selection Dialog ====================
    if (showEffortDialog) {
        AlertDialog(
            onDismissRequest = { showEffortDialog = false },
            title = { Text("选择思考程度 (Reasoning Effort)") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = if (hostFacade.productProfile == ProductProfile.CODEX_REMOTE_ONLY) {
                            "设置将用于远程聊天，实际可选档位取决于模型。"
                        } else "设置将用于聊天和终端，实际可选档位取决于模型。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    models.effortLevels.forEach { level ->
                        val isSelected = level == selectedEffort
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (isSelected) {
                                    EvanesciaPalette.SakuraContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showEffortDialog = false
                                    scope.launch {
                                        onEngine { it.selectEffort(level.cliValue) }.onSuccess { msg ->
                                            syncModelAndEffortState()
                                            composerFeedback = msg
                                        }.onFailure { err ->
                                            composerFeedback = "切换思考程度失败：${err.message}"
                                        }
                                    }
                                },
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = "${if (isSelected) "✦ " else ""}${level.title}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (isSelected) EvanesciaPalette.ArbiterGoldBright else EvanesciaPalette.FrostText,
                                )
                                Text(
                                    text = level.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showEffortDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }
}

@Composable
internal fun CopyButton(text: String, label: String = "复制") {
    val content = copyableText(text) ?: return
    val context = LocalContext.current
    val export = LocalExport.current
    var feedback by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(attempt) {
        if (attempt > 0) {
            delay(1_800)
            feedback = null
        }
    }
    DisableSelection {
        TextButton(
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            onClick = {
                feedback = copyOrExport(content, copy = { value ->
                    checkNotNull(context.getSystemService(ClipboardManager::class.java))
                        .setPrimaryClip(ClipData.newPlainText("对话内容", value))
                }, export = export)
                if (feedback != "已复制") {
                    Toast.makeText(context, feedback, Toast.LENGTH_SHORT).show()
                }
                attempt++
            },
        ) { Text(feedback ?: label) }
    }
}

@Composable
private fun UserMessageBubble(entry: UnifiedTimelineEntry.UserMessage) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.End,
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
            modifier = Modifier.fillMaxWidth(0.88f),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                entry.imageSummaries.forEach { imgDesc ->
                    Text(
                        text = "[附图] $imgDesc",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                if (entry.text.isNotEmpty()) {
                    Text(
                        text = entry.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    CopyButton(entry.text)
                }
            }
        }
    }
}

@Composable
private fun AgentMessageBubble(entry: UnifiedTimelineEntry.AgentMessage) {
    val parsedDoc = remember(entry.entryId, entry.text) {
        MarkdownBlockParser.parse(entry.text)
    }
    var showThought by remember(entry.entryId) { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (entry.thoughtText.isNotBlank()) {
                DisableSelection {
                    TextButton(onClick = { showThought = !showThought }) {
                        Text(if (showThought) "收起思考过程" else "展开思考过程")
                    }
                }
                if (showThought) {
                    Text(
                        text = entry.thoughtText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    CopyButton(entry.thoughtText, "复制思考过程")
                }
            }

            parsedDoc.blocks.forEach { block ->
                when (block) {
                    is MarkdownBlockParser.Block.Heading -> {
                        val headingStyle = when (block.level) {
                            1 -> MaterialTheme.typography.titleLarge
                            2 -> MaterialTheme.typography.titleMedium
                            else -> MaterialTheme.typography.titleSmall
                        }
                        Text(text = renderInlineMarkdown(block.text), style = headingStyle)
                    }

                    is MarkdownBlockParser.Block.CodeBlock -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shape = RoundedCornerShape(8.dp),
                                )
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                DisableSelection {
                                    Text(
                                        text = block.language.ifBlank { "code" },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                    )
                                }
                                CopyButton(block.code)
                            }
                            Text(
                                text = block.code,
                                fontFamily = FontFamily.Monospace,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }

                    is MarkdownBlockParser.Block.ListItem -> {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(text = block.bullet, style = MaterialTheme.typography.bodyMedium)
                            Text(text = renderInlineMarkdown(block.text), style = MaterialTheme.typography.bodyMedium)
                        }
                    }

                    is MarkdownBlockParser.Block.Quote -> {
                        Text(
                            text = "│ ${block.text}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    is MarkdownBlockParser.Block.Paragraph -> {
                        Text(
                            text = renderInlineMarkdown(block.text),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CopyButton(entry.text, "复制全文")
                if (entry.isStreaming) {
                    DisableSelection {
                        Text(
                            text = "▍生成中...",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolCallTimelineCard(entry: UnifiedTimelineEntry.ToolCallCard) {
    var expanded by remember(entry.entryId) { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "${toolKindBadge(entry.kind)} ${entry.title}  [${toolStatusLabel(entry.status)}]",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            if (entry.locations.isNotEmpty()) {
                val locText = entry.locations.joinToString(", ") { loc ->
                    if (loc.line != null) "${loc.path}:${loc.line}" else loc.path
                }
                Text(
                    text = locText,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            entry.unifiedDiff?.takeIf { it.isNotBlank() }?.let { diff ->
                var showDiff by remember(entry.entryId) { mutableStateOf(false) }
                val document = remember(diff) { UnifiedDiffParser.parse(diff) }
                DisableSelection {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { showDiff = !showDiff }, modifier = Modifier.weight(1f)) {
                            Text("${if (showDiff) "收起" else "展开"}补丁  +${document.addedCount} -${document.removedCount}")
                        }
                        CopyButton(diff, "复制补丁")
                    }
                }
                if (showDiff) UnifiedDiffBlock(document)
            }
            entry.detailText?.takeIf { it.isNotBlank() && it != entry.unifiedDiff }?.let { details ->
                DisableSelection {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(if (expanded) "收起详情" else "展开详情")
                    }
                }
                if (expanded) {
                    Text(
                        text = details,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    CopyButton(details, "复制详情")
                }
            }
        }
    }
}

@Composable
private fun PlanTimelineCard(entry: UnifiedTimelineEntry.PlanCard) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            DisableSelection { Text(text = "执行计划", style = MaterialTheme.typography.titleSmall) }
            val plan = remember(entry.entries) { planText(entry.entries) }
            Text(text = plan, style = MaterialTheme.typography.bodySmall)
            CopyButton(plan, "复制计划")
        }
    }
}

@Composable
private fun SystemBannerCard(entry: UnifiedTimelineEntry.SystemBanner) {
    val container = if (entry.severity == "error") {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = if (entry.severity == "error") {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = container),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            text = entry.text,
            style = MaterialTheme.typography.bodySmall,
            color = contentColor,
            modifier = Modifier.padding(12.dp),
        )
        CopyButton(entry.text, "复制")
    }
}

private fun renderInlineMarkdown(raw: String): AnnotatedString = buildAnnotatedString {
    var i = 0
    while (i < raw.length) {
        when {
            raw.startsWith("**", i) -> {
                val close = raw.indexOf("**", i + 2)
                if (close > i + 2) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                        append(raw.substring(i + 2, close))
                    }
                    i = close + 2
                } else {
                    append("**")
                    i += 2
                }
            }
            raw[i] == '`' -> {
                val close = raw.indexOf('`', i + 1)
                if (close > i + 1) {
                    withStyle(SpanStyle(fontFamily = FontFamily.Monospace)) {
                        append(raw.substring(i + 1, close))
                    }
                    i = close + 1
                } else {
                    append('`')
                    i++
                }
            }
            else -> {
                append(raw[i])
                i++
            }
        }
    }
}

internal fun toolKindBadge(kind: String): String =
    when (kind) {
        "read" -> "[读取]"
        "edit" -> "[编辑]"
        "delete" -> "[删除]"
        "move" -> "[移动]"
        "search" -> "[搜索]"
        "execute" -> "[命令执行]"
        "fetch" -> "[网络请求]"
        "think" -> "[推理]"
        else -> "[工具]"
    }

private fun toolStatusLabel(status: String): String =
    when (status) {
        "pending" -> "等待中"
        "in_progress", "inProgress" -> "执行中"
        "completed" -> "已完成"
        "cancelled" -> "已取消"
        "interrupted" -> "异常中断待确认"
        "failed" -> "失败"
        else -> status
    }
