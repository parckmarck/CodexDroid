package io.evanescia.agydroid.feature.settings

import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.BackendStatusSnapshot
import io.evanescia.agydroid.core.agent.facade.DeviceControlMode
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.designsystem.EvanesciaCrestBanner
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.EvanesciaScreenBackdrop
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.runtime.PowerKeepAliveHelper
import io.evanescia.agydroid.core.runtime.ReasoningEffortLevel
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import io.evanescia.agydroid.core.runtime.StopTriggerSource
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    hostFacade: HostWorkspaceFacade,
    onNavigateToOnboarding: () -> Unit,
) {
    val activeEngine by hostFacade.engineOrchestrator.activeEngine.collectAsStateWithLifecycle()
    key(activeEngine) { SettingsContent(hostFacade, activeEngine, onNavigateToOnboarding) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsContent(
    hostFacade: HostWorkspaceFacade,
    activeEngine: AgentSessionEngine,
    onNavigateToOnboarding: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val orchestrator = hostFacade.engineOrchestrator
    val localRuntime = hostFacade.localRuntime
    val workspaceRuntime = localRuntime?.takeIf { activeEngine.kind.isLocal }
    val binaryManager = localRuntime?.binaries?.get(activeEngine.kind)
    val remote = activeEngine.remoteEndpointCapability
    val authManager = hostFacade.authFor(activeEngine.kind)
    val models = hostFacade.modelsFor(activeEngine.kind)
    val deviceControl = hostFacade.deviceControl
    val session by activeEngine.state.collectAsStateWithLifecycle()
    val login by authManager.loginFlowState.collectAsStateWithLifecycle()
    val pendingLogin = login is OAuthLoginFlowState.StartingProcess ||
        login is OAuthLoginFlowState.AwaitingBrowserCallback || login is OAuthLoginFlowState.AwaitingDeviceCode
    val idle = session.turnPhase == TurnPhase.IDLE
    val modelOption by remember { derivedStateOf { session.modelConfigOption } }

    var resetting by remember { mutableStateOf(false) }
    var showResetConfirmation by remember { mutableStateOf(false) }
    var resetResult by remember { mutableStateOf<String?>(null) }
    var showWipeWorkspaceDialog by remember { mutableStateOf(false) }
    var showLogoutConfirmDialog by remember { mutableStateOf(false) }

    var canRollback by remember { mutableStateOf(binaryManager?.canRollback() == true) }
    var binaryInstalled by remember { mutableStateOf(binaryManager?.isInstalled() == true) }
    var activeMeta by remember { mutableStateOf(binaryManager?.activeMetadata()) }
    var binaryChecking by remember { mutableStateOf(false) }
    var binaryActionMessage by remember { mutableStateOf<String?>(null) }

    var authStatus by remember { mutableStateOf(authManager.currentAuthStatus()) }
    var hasSavedOAuth by remember { mutableStateOf(authManager.hasSavedOAuthCredentials()) }
    var authActionMessage by remember { mutableStateOf<String?>(null) }
    var authActionIsError by remember { mutableStateOf(false) }
    var accountBusy by remember { mutableStateOf(false) }
    val visibility = SettingsProfileModel.resolve(
        profile = hostFacade.productProfile,
        availableKinds = orchestrator.availableKinds,
        activeKind = activeEngine.kind,
        hasLocalRuntime = localRuntime != null,
        hasBinaryManager = binaryManager != null,
        hasRemoteCapability = remote != null,
        supportsRateLimitTelemetry = session.capabilities.supportsRateLimitTelemetry,
        hasRateLimit = session.rateLimit != null,
        authSupportedModes = authManager.supportedModes,
        hasSavedOAuthCredentials = hasSavedOAuth,
    )

    // Model & Effort state
    var selectedModelId by remember { mutableStateOf(models.selectedModelId) }
    var selectedEffort by remember { mutableStateOf(models.selectedEffort) }
    var showModelPickerDialog by remember { mutableStateOf(false) }
    var showEffortPickerDialog by remember { mutableStateOf(false) }
    var modelEffortNotice by remember { mutableStateOf<String?>(null) }

    // Third-Party API configuration state
    var savedThirdParty by remember { mutableStateOf(authManager.thirdPartyApiConfig) }
    val protocols = authManager.thirdPartyPresets.map { it.protocol }.distinct()
    val initialTp = remember { savedThirdParty?.takeIf { it.protocol in protocols } ?: ThirdPartyApiConfig() }
    var tpPresetId by remember { mutableStateOf(initialTp.presetId) }
    var tpProtocol by remember { mutableStateOf(initialTp.protocol) }
    var tpBaseUrl by remember { mutableStateOf(initialTp.baseUrl) }
    var tpModelId by remember { mutableStateOf(initialTp.modelId) }
    var tpDisplayLabel by remember { mutableStateOf(initialTp.displayLabel) }
    var tpApiKeyInput by remember { mutableStateOf("") }
    var tpHasSavedKey by remember { mutableStateOf(authManager.hasSavedThirdPartyApiKey) }
    var tpSupportsImages by remember { mutableStateOf(initialTp.supportsImages) }
    var tpSupportsThinking by remember { mutableStateOf(initialTp.supportsThinking) }
    var tpVerifyOnline by remember { mutableStateOf(true) }
    var tpBusy by remember { mutableStateOf(false) }
    var tpFeedback by remember { mutableStateOf<String?>(null) }

    var workspace by remember { mutableStateOf(workspaceRuntime?.workspaceSettings()) }
    var storageActionMessage by remember { mutableStateOf<String?>(null) }

    var ignoringBatteryOpt by remember {
        mutableStateOf(PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context))
    }
    var notificationsEnabled by remember {
        mutableStateOf(PowerKeepAliveHelper.areNotificationsEnabled(context))
    }

    // V2 Host MCP & Security Guard state
    var security by remember { mutableStateOf(deviceControl.securitySnapshot()) }
    var v2BackendSnapshot by remember { mutableStateOf<BackendStatusSnapshot?>(null) }
    var v2CustomPkgInput by remember { mutableStateOf("") }
    var v2Busy by remember { mutableStateOf(false) }
    var v2ActionMessage by remember { mutableStateOf<String?>(null) }
    val connected by deviceControl.accessibilityConnected.collectAsStateWithLifecycle()
    val ballVisible by deviceControl.emergencyOverlayVisible.collectAsStateWithLifecycle()
    val stopStats by deviceControl.emergencyStopStats.collectAsStateWithLifecycle()
    var showStopDiagnostics by remember { mutableStateOf(false) }
    val canOpenWizard = idle && !accountBusy && !binaryChecking && !tpBusy && !resetting && !v2Busy
    val canConfigure = canOpenWizard && !pendingLogin
    var readyKinds by remember { mutableStateOf(orchestrator.availableKinds.filter(hostFacade::isEngineReady)) }

    fun refreshAccount() {
        authStatus = authManager.currentAuthStatus()
        hasSavedOAuth = authManager.hasSavedOAuthCredentials()
        savedThirdParty = authManager.thirdPartyApiConfig
        tpHasSavedKey = authManager.hasSavedThirdPartyApiKey
        readyKinds = orchestrator.availableKinds.filter(hostFacade::isEngineReady)
    }

    fun refreshBinary() {
        binaryInstalled = binaryManager?.isInstalled() == true
        canRollback = binaryManager?.canRollback() == true
        activeMeta = if (binaryInstalled) binaryManager?.activeMetadata() else null
    }

    fun resetRuntime() {
        if (localRuntime == null || !canConfigure) return
        resetting = true
        resetResult = null
        binaryActionMessage = null
        scope.launch {
            try {
                val summary = localRuntime.ensureRuntimeReady(forceReset = true)
                resetResult = "底座重置完成：已提取 ${summary.extractedFiles} 个文件、重建 ${summary.createdSymlinks} 条软链。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                resetResult = "底座重置失败：${SensitiveLogSanitizer.redact(e.message.orEmpty())}"
            } finally {
                resetting = false
                refreshBinary()
                refreshAccount()
            }
        }
    }

    suspend fun <T> withIdleEngine(action: suspend (AgentSessionEngine) -> T): T =
        orchestrator.withActiveEngine(activeEngine.kind) { engine ->
            check(engine.state.value.turnPhase == TurnPhase.IDLE) { "请先停止当前对话" }
            action(engine)
        }

    fun accountAction(logout: Boolean) {
        accountBusy = true
        authActionMessage = null
        scope.launch {
            try {
                if (logout) {
                    val result = withIdleEngine { authManager.logoutDetailed() }
                    authActionIsError = !result.fullySucceeded
                    authActionMessage = result.message
                    tpApiKeyInput = ""
                    tpFeedback = null
                    security = deviceControl.securitySnapshot()
                } else {
                    val status = withIdleEngine { authManager.refreshAccountStatus() }
                    authActionIsError = false
                    authActionMessage = "已刷新：${status.summary}"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                authActionIsError = true
                authActionMessage = if (remote != null) "远程账号操作失败，请检查连接与授权。"
                    else SensitiveLogSanitizer.redact(e.message ?: "账号操作失败")
            } finally {
                refreshAccount()
                accountBusy = false
            }
        }
    }

    suspend fun refreshPassiveBackendStatus() {
        v2BackendSnapshot = runCatching {
            deviceControl.probeBackendStatus(allowInteractiveRootProbe = false)
        }.getOrNull()
    }

    LaunchedEffect(security.overlayPermissionGranted) { deviceControl.refreshEmergencyOverlay() }
    LaunchedEffect(connected, security.accessibilityEnabled) { refreshPassiveBackendStatus() }

    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                refreshBinary()
                refreshAccount()
                selectedModelId = models.selectedModelId
                selectedEffort = models.selectedEffort
                workspace = workspaceRuntime?.workspaceSettings()
                ignoringBatteryOpt = PowerKeepAliveHelper.isIgnoringBatteryOptimizations(context)
                notificationsEnabled = PowerKeepAliveHelper.areNotificationsEnabled(context)
                security = deviceControl.securitySnapshot()
                delay(1_500L)
            }
        }
    }

    fun applyWorkspace(mount: Boolean, useSdcard: Boolean, message: String) {
        if (workspaceRuntime == null || !canConfigure) return
        scope.launch {
            storageActionMessage = runCatching {
                workspaceRuntime.configureWorkspace(mountSdcardEnabled = mount, useSdcardWorkspace = useSdcard)
                message
            }.getOrElse { SensitiveLogSanitizer.redact(it.message.orEmpty()) }
            workspace = workspaceRuntime.workspaceSettings()
        }
    }

    val storagePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val allGranted = grants.values.isNotEmpty() && grants.values.all { it }
        val current = workspaceRuntime?.workspaceSettings() ?: return@rememberLauncherForActivityResult
        workspace = current
        if (allGranted || current.hasExternalStoragePermission) {
            applyWorkspace(true, current.useSdcardWorkspace, "已授予 /sdcard 共享存储读写权限，并自动开启 proot /sdcard 挂载。")
        } else {
            storageActionMessage = "未获得完整存储权限：若系统未弹窗，请点击「前往应用详情开启存储权限」。"
        }
    }

    val switchColors = SwitchDefaults.colors(
        checkedThumbColor = EvanesciaPalette.OnSakuraDark,
        checkedTrackColor = EvanesciaPalette.SakuraPrimary,
        uncheckedThumbColor = EvanesciaPalette.BlossomMutedText,
        uncheckedTrackColor = Color(0xFF2E2140),
    )

    val activeModelBadge = remember(authStatus.mode, selectedModelId, savedThirdParty, modelOption) {
        models.formatActiveModelBadge(modelOption)
    }

    fun selectModel(modelId: String, failurePrefix: String) {
        showModelPickerDialog = false
        scope.launch {
            try {
                // A model change can reconnect the backend. Serialize it with engine switches.
                modelEffortNotice = withIdleEngine {
                    it.selectModel(modelId).getOrThrow()
                }
                selectedModelId = models.selectedModelId
                savedThirdParty = authManager.thirdPartyApiConfig
                savedThirdParty?.let { updatedTp ->
                    tpModelId = updatedTp.modelId
                    tpDisplayLabel = updatedTp.displayLabel
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                modelEffortNotice = "$failurePrefix${SensitiveLogSanitizer.redact(e.message.orEmpty())}"
            }
        }
    }

    EvanesciaScreenBackdrop {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            EvanesciaCrestBanner(
                title = visibility.headerTitle,
                subtitle = visibility.headerSubtitle,
                badgeText = visibility.headerBadge,
            )
            if (visibility.showEngineSelectorCard) {
                SettingsEngineSelectorCard(orchestrator, activeEngine.kind, readyKinds, canConfigure)
            }
            if (!idle) Text("当前对话进行中，停止后可更改引擎配置。", style = MaterialTheme.typography.bodySmall)
            if (pendingLogin) Text("登录进行中，请在登录向导中完成或取消。", style = MaterialTheme.typography.bodySmall)
            if (visibility.showRemoteEndpointCard && remote != null) {
                SettingsRemoteEndpointCard(orchestrator, activeEngine.kind, remote, canConfigure) {
                    authActionMessage = null
                    refreshAccount()
                }
            }
            if (visibility.showRateLimitCard) session.rateLimit?.let { SettingsRateLimitCard(it) }

            // ==================== 1. Model & Thinking Effort Preferences ====================
            if (visibility.showModelAndEffortCard) FeiyingCard(
                accentColor = EvanesciaPalette.ArbiterGold,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "模型与思考程度设置",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "当前生效模型：$activeModelBadge  |  思考程度：${selectedEffort.title}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = "当前引擎：${activeEngine.kind.displayName}。可用的思考档位取决于所选模型。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = canConfigure,
                            onClick = { showModelPickerDialog = true },
                        ) {
                            Text("选择模型 ($activeModelBadge)")
                        }
                        FeiyingOutlinedButton(
                            enabled = canConfigure,
                            highlighted = selectedEffort != ReasoningEffortLevel.DEFAULT,
                            onClick = { showEffortPickerDialog = true },
                        ) {
                            Text("思考程度 (${selectedEffort.shortBadge})")
                        }
                    }
                    modelEffortNotice?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 2. Third-Party API Integration ====================
            if (visibility.showThirdPartyApiCard) FeiyingCard(
                accentColor = EvanesciaPalette.SakuraPrimary,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "第三方 API 接入",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = (if (activeEngine.kind == EngineKind.CODEX_LOCAL) {
                            "Codex 通过本地回环凭据桥接接入 OpenAI Responses API（wire_api = \"responses\"）。"
                        } else {
                            "OpenAI 兼容与 Gemini 兼容接口均通过本地回环桥接注入凭据。"
                        }) + "密钥由 Android Keystore 加密保存，切换服务地址时需重新输入。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        authManager.thirdPartyPresets.forEach { preset ->
                            FilterChip(
                                enabled = canConfigure,
                                selected = tpPresetId == preset.id,
                                onClick = {
                                    tpApiKeyInput = ""
                                    tpPresetId = preset.id
                                    tpProtocol = preset.protocol
                                    tpBaseUrl = preset.defaultBaseUrl
                                    tpModelId = preset.defaultModelId
                                    tpDisplayLabel = "${preset.name} (${preset.defaultModelId})"
                                    tpSupportsImages = preset.supportsImagesByDefault
                                    tpSupportsThinking = preset.supportsThinkingByDefault
                                },
                                label = { Text(preset.name) },
                            )
                        }
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        protocols.forEach { protocol ->
                            FilterChip(
                                enabled = canConfigure,
                                selected = tpProtocol == protocol,
                                onClick = { tpProtocol = protocol },
                                label = { Text(SettingsProfileModel.protocolLabel(activeEngine.kind, protocol)) },
                            )
                        }
                    }

                    OutlinedTextField(
                        value = tpBaseUrl,
                        enabled = canConfigure,
                        onValueChange = {
                            tpBaseUrl = it
                            tpApiKeyInput = ""
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("API Base URL (如 https://api.deepseek.com/v1)") },
                    )

                    OutlinedTextField(
                        value = tpModelId,
                        enabled = canConfigure,
                        onValueChange = {
                            tpModelId = it
                            val matchedPreset = authManager.thirdPartyPresets.firstOrNull { p -> p.id == tpPresetId }
                            if (matchedPreset != null) {
                                tpDisplayLabel = "${matchedPreset.name} (${it.trim()})"
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("第三方模型 ID (如 deepseek-chat / deepseek-reasoner)") },
                    )

                    val activePreset = authManager.thirdPartyPresets.firstOrNull { it.id == tpPresetId }
                    if (activePreset != null && activePreset.suggestedModels.size > 1) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            activePreset.suggestedModels.forEach { suggested ->
                                FeiyingOutlinedButton(
                                    enabled = canConfigure,
                                    highlighted = tpModelId.trim() == suggested,
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                    onClick = {
                                        tpModelId = suggested
                                        tpDisplayLabel = "${activePreset.name} ($suggested)"
                                    },
                                ) {
                                    Text(suggested, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = tpDisplayLabel,
                        enabled = canConfigure,
                        onValueChange = { tpDisplayLabel = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("显示名称 (可选)") },
                    )

                    val canReuseKey = tpHasSavedKey && savedThirdParty?.baseUrl == tpBaseUrl.trim()
                    OutlinedTextField(
                        value = tpApiKeyInput,
                        enabled = canConfigure,
                        onValueChange = { tpApiKeyInput = it },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        label = {
                            Text(
                                if (canReuseKey) {
                                    "第三方 API Key (已加密保存密钥，留空则沿用现有密钥)"
                                } else {
                                    "输入第三方 API Key (如 sk-...)"
                                },
                            )
                        },
                    )

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = tpSupportsImages,
                            onCheckedChange = { tpSupportsImages = it },
                            enabled = canConfigure,
                        )
                        Text("模型支持多模态图片理解", style = MaterialTheme.typography.bodySmall)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = tpSupportsThinking,
                            onCheckedChange = { tpSupportsThinking = it },
                            enabled = canConfigure,
                        )
                        Text("支持透传思考程度预算 (reasoning_effort)", style = MaterialTheme.typography.bodySmall)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = tpVerifyOnline,
                            onCheckedChange = { tpVerifyOnline = it },
                            enabled = canConfigure,
                        )
                        Text("启用前在线测试第三方 API 连通性", style = MaterialTheme.typography.bodySmall)
                    }

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = canConfigure && tpProtocol in protocols && tpBaseUrl.isNotBlank() &&
                                tpModelId.isNotBlank() && (tpApiKeyInput.isNotBlank() || canReuseKey),
                            onClick = {
                                tpBusy = true
                                tpFeedback = null
                                scope.launch {
                                    val cfg = ThirdPartyApiConfig(
                                        presetId = tpPresetId,
                                        protocol = tpProtocol,
                                        baseUrl = tpBaseUrl.trim(),
                                        modelId = tpModelId.trim(),
                                        displayLabel = tpDisplayLabel.ifBlank { tpModelId },
                                        supportsImages = tpSupportsImages,
                                        supportsThinking = tpSupportsThinking,
                                    )
                                    runCatching {
                                        withIdleEngine {
                                            authManager.configureThirdPartyApi(
                                                config = cfg,
                                                rawApiKey = tpApiKeyInput.takeIf { it.isNotBlank() },
                                                verifyConnectivity = tpVerifyOnline,
                                            )
                                        }
                                    }.onSuccess { status ->
                                        tpApiKeyInput = ""
                                        tpHasSavedKey = true
                                        savedThirdParty = authManager.thirdPartyApiConfig
                                        authStatus = status
                                        tpFeedback = "第三方 API 已启用：${status.summary}"
                                        refreshAccount()
                                    }.onFailure { err ->
                                        if (err is CancellationException) throw err
                                        tpFeedback = "第三方 API 启用失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                    }
                                    tpBusy = false
                                }
                            },
                        ) {
                            Text(
                                if (authStatus.mode == AuthMode.THIRD_PARTY_API) {
                                    "更新并启用第三方 API"
                                } else if (tpVerifyOnline) {
                                    "验证并启用第三方 API"
                                } else "启用第三方 API",
                            )
                        }

                        if (visibility.showGoogleOAuthSwitchBack && authStatus.mode != AuthMode.GOOGLE_OAUTH) {
                            FeiyingOutlinedButton(
                                enabled = canConfigure,
                                onClick = {
                                    tpBusy = true
                                    scope.launch {
                                        runCatching { withIdleEngine { authManager.switchToSavedOAuth() } }
                                            .onSuccess { status ->
                                                authStatus = status
                                                refreshAccount()
                                                tpFeedback = "已切回本地已保存的 Google OAuth 账号授权模式。"
                                            }
                                            .onFailure { err ->
                                                if (err is CancellationException) throw err
                                                tpFeedback = "切回 Google OAuth 失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                            }
                                        tpBusy = false
                                    }
                                },
                            ) {
                                Text("切回已登录的 Google 账号")
                            }
                        }
                    }

                    if (tpBusy) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    tpFeedback?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 3. Account & Logout Cleanup ====================
            if (visibility.showAccountCard) FeiyingCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "${activeEngine.kind.displayName} · 账号",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "当前认证状态：${authStatus.summary}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingOutlinedButton(enabled = canConfigure, onClick = { accountAction(logout = false) }) {
                            Text("刷新账号状态")
                        }
                        FeiyingOutlinedButton(enabled = canOpenWizard, onClick = onNavigateToOnboarding) {
                            Text("打开配置与登录向导")
                        }
                        if (authStatus.isAuthenticated) {
                            FeiyingBladeButton(
                                isDanger = true,
                                enabled = canConfigure,
                                onClick = { showLogoutConfirmDialog = true },
                            ) {
                                Text("退出登录")
                            }
                        }
                    }
                    if (accountBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    authActionMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (authActionIsError) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                        )
                    }
                }
            }

            // ==================== 4. /sdcard Shared Storage & Workspace ====================
            val workspaceSettings = workspace
            if (visibility.showLocalWorkspaceCard && workspaceRuntime != null && workspaceSettings != null) FeiyingCard(
                accentColor = EvanesciaPalette.MoonViolet,
                modifier = Modifier.fillMaxWidth(),
            ) {
                val hasStoragePerm = workspaceSettings.hasExternalStoragePermission
                val mountSdcardEnabled = workspaceSettings.mountSdcardEnabled
                val useSdcardWorkspace = workspaceSettings.useSdcardWorkspace
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "工作区与 /sdcard 共享存储权限",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "当前生效工作区：${workspaceSettings.effectiveWorkspacePath}",
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        text = "共享存储权限 (READ/WRITE_EXTERNAL_STORAGE)：${if (hasStoragePerm) "已授权" else "未授权（默认仅使用应用私有目录）"}",
                        style = MaterialTheme.typography.bodyMedium,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (!hasStoragePerm) {
                            FeiyingBladeButton(
                                onClick = {
                                    storagePermLauncher.launch(workspaceRuntime.storagePermissions.toTypedArray())
                                },
                            ) {
                                Text("动态申请 /sdcard 读写权限")
                            }
                            FeiyingOutlinedButton(
                                onClick = { PowerKeepAliveHelper.openAppDetailsSettings(context) },
                            ) {
                                Text("前往应用详情开启存储权限")
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("在 proot 中挂载 /sdcard", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                "允许会话读写共享存储，需要先授予存储权限。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = mountSdcardEnabled && hasStoragePerm,
                            enabled = canConfigure && hasStoragePerm,
                            colors = switchColors,
                            onCheckedChange = { checked ->
                                val message = if (checked) {
                                    "已开启 /sdcard 挂载（新建终端标签或下次对话将自动生效）。"
                                } else {
                                    "已关闭 /sdcard 挂载，新会话默认使用私有工作区。"
                                }
                                applyWorkspace(checked, checked && useSdcardWorkspace, message)
                            },
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                "默认使用共享存储工作区",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                "便于使用外部编辑器协同查看项目文件",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = useSdcardWorkspace && mountSdcardEnabled && hasStoragePerm,
                            enabled = canConfigure && hasStoragePerm && mountSdcardEnabled,
                            colors = switchColors,
                            onCheckedChange = { checked ->
                                val message = if (checked) {
                                    "已切换默认工作区至 ${workspaceSettings.virtualSdcardWorkspacePath}。"
                                } else {
                                    "已切回应用私有工作区 files/home/workspace。"
                                }
                                applyWorkspace(mountSdcardEnabled, checked, message)
                            },
                        )
                    }

                    storageActionMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 4.5 V2 Device Control & Security ====================
            if (visibility.showDeviceControlCard) FeiyingCard(
                accentColor = EvanesciaPalette.SakuraPrimary,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "V2 手机操控与安全护栏",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "禁止截屏或操控 ${visibility.appTitle}、系统授权弹窗和受保护的支付、银行与密码应用。截图只在内存中处理。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val modeItems = listOf(
                            DeviceControlMode.DISABLED to "已关闭 (默认)",
                            DeviceControlMode.OBSERVE_ONLY to "仅观察 (截屏/UI树)",
                            DeviceControlMode.FULL_CONTROL to "完全控制 (触控/中文输入)",
                        )
                        modeItems.forEach { (targetMode, label) ->
                            FilterChip(
                                selected = security.mode == targetMode,
                                enabled = !v2Busy,
                                onClick = {
                                    v2Busy = true
                                    scope.launch {
                                        runCatching {
                                            deviceControl.configureV2DeviceControlMode(targetMode)
                                        }.onSuccess {
                                            security = deviceControl.securitySnapshot()
                                            refreshPassiveBackendStatus()
                                            v2ActionMessage = when (targetMode) {
                                                DeviceControlMode.DISABLED -> "已关闭 V2 手机操控并撤销工具授权。"
                                                DeviceControlMode.OBSERVE_ONLY -> "已开启 V2 仅观察模式。"
                                                DeviceControlMode.FULL_CONTROL -> "已开启 V2 完全控制模式。"
                                            }
                                        }.onFailure { err ->
                                            v2ActionMessage = "切换 V2 模式失败：${SensitiveLogSanitizer.redact(err.message.orEmpty())}"
                                        }
                                        v2Busy = false
                                    }
                                },
                                label = { Text(label) },
                            )
                        }
                    }

                    Text(
                        text = buildString {
                            if (activeEngine.kind == EngineKind.CODEX_REMOTE) {
                                append("远程会话通过 WebSocket 注册 dynamicTools，由本机 HostSecurityGuard 审核每次调用。")
                            } else {
                                append("本地 MCP Streamable HTTP：")
                                append(security.redactedMcpEndpoint ?: if (security.mode == DeviceControlMode.DISABLED) {
                                    "未监听"
                                } else "待命（对话启动时按需监听）")
                            }
                            append("\n熔断器状态：")
                            append(if (security.isHalted) "已触发急停熔断（拒绝一切工具调用）" else "正常守护中（仅活跃提问轮次内开放，单轮上限 ${security.maxStepsPerTurn} 步）")
                        },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )

                    Text(
                        text = "驱动后端状态：${v2BackendSnapshot?.summary ?: "正在检测驱动能力..."}",
                        style = MaterialTheme.typography.bodyMedium,
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingOutlinedButton(
                            enabled = !v2Busy,
                            onClick = {
                                v2Busy = true
                                scope.launch {
                                    refreshPassiveBackendStatus()
                                    v2ActionMessage = v2BackendSnapshot?.let { snap ->
                                        "免提权状态已刷新：Shizuku在线=${snap.shizukuBinderAlive}, Shizuku已授权=${snap.shizukuGranted}, Root状态=${snap.rootProbeState.name}, 无障碍=${snap.accessibilityEnabled}, 无障碍连接=${snap.accessibilityServiceConnected}"
                                    } ?: "驱动探测未返回结果"
                                    v2Busy = false
                                }
                            },
                        ) {
                            Text("刷新状态 (免提权)")
                        }

                        if (security.mode != DeviceControlMode.DISABLED &&
                            v2BackendSnapshot?.shizukuGranted != true
                        ) {
                            FeiyingOutlinedButton(
                                enabled = !v2Busy,
                                onClick = {
                                    v2Busy = true
                                    scope.launch {
                                        v2BackendSnapshot = runCatching {
                                            deviceControl.probeBackendStatus(
                                                allowInteractiveRootProbe = true,
                                            )
                                        }.getOrNull()
                                        v2ActionMessage = if (v2BackendSnapshot?.rootGranted == true) {
                                            "Root (su) 权限验证通过，已就绪。"
                                        } else {
                                            "未获得 Root (su) 权限，请在 Magisk / KernelSU / APatch 中授权或改用 Shizuku。"
                                        }
                                        v2Busy = false
                                    }
                                },
                            ) {
                                Text("检测 Root (su) 权限")
                            }
                        }

                        if (v2BackendSnapshot?.shizukuBinderAlive == true && v2BackendSnapshot?.shizukuGranted != true) {
                            FeiyingBladeButton(
                                onClick = {
                                    val requested = deviceControl.requestShizukuPermission()
                                    v2ActionMessage = if (requested) {
                                        "已发起 Shizuku 授权请求，请在弹窗中点击允许后刷新探测。"
                                    } else {
                                        "无法发起 Shizuku 授权，请确认 Shizuku 服务正在运行且版本 >= v11。"
                                    }
                                },
                            ) {
                                Text("申请 Shizuku 授权")
                            }
                        }

                        if (security.isHalted) {
                            FeiyingBladeButton(
                                onClick = {
                                    deviceControl.resetEmergencyHalt()
                                    security = deviceControl.securitySnapshot()
                                    v2ActionMessage = "已解除本地熔断器锁定。"
                                },
                            ) {
                                Text("复位急停熔断器")
                            }
                        } else {
                            FeiyingBladeButton(
                                isDanger = true,
                                onClick = {
                                    scope.launch {
                                        val metrics = deviceControl.executeThreeTierEmergencyStop(triggerSource = StopTriggerSource.SETTINGS_UI)
                                        security = deviceControl.securitySnapshot()
                                        v2ActionMessage = if (metrics.driverCancelSucceeded) {
                                            "已急停，已阻断新调用并取消驱动操作。"
                                        } else "已熔断，部分驱动取消失败：${metrics.driverCancelError}"
                                    }
                                },
                            ) {
                                Text("立即触发急停熔断")
                            }
                        }
                    }

                    val statusStyle = MaterialTheme.typography.bodySmall
                    val metricsStyle = statusStyle.copy(fontFamily = FontFamily.Monospace)
                    Text("无障碍兜底：${if (security.accessibilityEnabled) "系统已启用" else "系统未启用"} · ${if (connected) "服务已连接" else "服务未连接"}", style = statusStyle)
                    Text(if (Build.VERSION.SDK_INT >= 30) "支持内存截屏、UI 树和操作" else "API 28–29：仅 UI 树和操作，不支持无障碍截屏", style = statusStyle)
                    FeiyingOutlinedButton(onClick = deviceControl::openAccessibilitySettings) { Text("打开无障碍设置") }
                    if (Build.VERSION.SDK_INT >= 33 && !security.accessibilityEnabled) {
                        RestrictedSettingsGuide(visibility.appTitle) {
                            PowerKeepAliveHelper.openAppDetailsSettings(context)
                        }
                    }
                    Text("全局悬浮急停球 · ${if (security.overlayPermissionGranted) "已授权" else "未授权"} · ${if (ballVisible) "已显示" else "未显示"}", style = statusStyle)
                    if (security.overlayPermissionGranted) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("启用急停球", Modifier.weight(1f), style = statusStyle)
                            Switch(colors = switchColors, checked = security.emergencyOverlayEnabled, onCheckedChange = {
                                deviceControl.setEmergencyOverlayEnabled(it)
                                security = deviceControl.securitySnapshot()
                            })
                        }
                    } else FeiyingOutlinedButton(onClick = deviceControl::openOverlayPermissionSettings) { Text("授予悬浮窗权限") }
                    stopStats.lastEvent?.let { last ->
                        val status = when {
                            !last.driverCancelSucceeded -> "驱动取消失败"
                            last.withinLocalSla500Ms -> "达标"
                            else -> "超时"
                        }
                        Text("最近急停：本地 ${last.totalLocalStopMs}ms（$status） · 引擎 ${last.acpOutcome}", style = statusStyle)
                        TextButton(onClick = { showStopDiagnostics = !showStopDiagnostics }) {
                            Text(if (showStopDiagnostics) "收起急停诊断" else "展开急停诊断")
                        }
                        if (showStopDiagnostics) {
                            Text("${last.triggerSource}：熔断 ${last.guardHaltLatencyMs}ms · 清队列 ${last.mcpAbortLatencyMs}ms · 驱动 ${last.driverKillLatencyMs}ms · 引擎 ${last.acpCancelLatencyMs}ms", style = metricsStyle)
                            Text("最近 P50 ${stopStats.localStopP50Ms}ms / P95 ${stopStats.localStopP95Ms}ms · 累计最大 ${stopStats.localStopMaxMs}ms · 达标率 ${"%.1f".format(stopStats.slaPassRate * 100)}%", style = metricsStyle)
                        }
                    } ?: Text("尚无急停延迟记录", style = metricsStyle)

                    Text(
                        text = "自定义追加敏感应用黑名单（内置 ${security.protectedPackageCount} 个核心保护包名不可移除）",
                        style = MaterialTheme.typography.labelLarge,
                        color = EvanesciaPalette.ArbiterGoldBright,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = v2CustomPkgInput,
                            onValueChange = { v2CustomPkgInput = it },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            label = { Text("输入追加拦截包名 (如 com.tencent.mm)") },
                        )
                        FeiyingOutlinedButton(
                            enabled = v2CustomPkgInput.isNotBlank(),
                            onClick = {
                                val candidate = v2CustomPkgInput.trim()
                                if (!deviceControl.isValidAndroidPackageName(candidate)) {
                                    v2ActionMessage = "包名格式无效：$candidate（示例：com.example.app）"
                                } else {
                                    deviceControl.updateV2UserBlockedPackages(security.userBlockedPackages + candidate)
                                    security = deviceControl.securitySnapshot()
                                    v2CustomPkgInput = ""
                                    v2ActionMessage = "已将 $candidate 加入宿主敏感包名黑名单（即时生效）。"
                                }
                            },
                        ) {
                            Text("添加")
                        }
                    }

                    if (security.userBlockedPackages.isNotEmpty()) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            security.userBlockedPackages.sorted().forEach { pkg ->
                                FilterChip(
                                    selected = true,
                                    onClick = {
                                        deviceControl.updateV2UserBlockedPackages(security.userBlockedPackages - pkg)
                                        security = deviceControl.securitySnapshot()
                                        v2ActionMessage = "已移除自定义黑名单包名：$pkg"
                                    },
                                    label = { Text("$pkg  ✕") },
                                )
                            }
                        }
                    }

                    v2ActionMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 5. Binary Health Check & One-Tap Rollback ====================
            if (visibility.showBinaryRollbackCard && binaryManager != null) FeiyingCard(
                accentColor = EvanesciaPalette.ArbiterGold,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "${binaryManager.displayName} 版本与一键回滚",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = activeMeta?.let {
                            "当前版本：${it.version} (SHA-256: ${it.sha256.take(16)}...)"
                        } ?: if (binaryInstalled) "已安装 ${binaryManager.displayName}" else "尚未安装 ${binaryManager.displayName}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        text = if (canRollback) {
                            "可用备份：${binaryManager.backupLabel}"
                        } else {
                            "暂无可用的 ${binaryManager.backupLabel}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingOutlinedButton(
                            enabled = canConfigure && binaryInstalled,
                            onClick = {
                                binaryChecking = true
                                scope.launch {
                                    binaryActionMessage = runCatching {
                                        withIdleEngine { binaryManager.verifyInstalledBinaryOrRollback() }
                                    }.getOrElse { "自检失败：${SensitiveLogSanitizer.redact(it.message.orEmpty())}" }
                                    refreshBinary()
                                    binaryChecking = false
                                }
                            },
                        ) {
                            Text(if (binaryChecking) "自检中..." else "运行 ${binaryManager.displayName} 健康自检")
                        }
                        FeiyingBladeButton(
                            enabled = canRollback && canConfigure,
                            onClick = {
                                binaryChecking = true
                                scope.launch {
                                    binaryActionMessage = runCatching {
                                        if (withIdleEngine { binaryManager.rollbackToBackup() }) "已恢复上一可用版本。"
                                        else "未找到可用的 ${binaryManager.backupLabel}。"
                                    }.getOrElse { "回滚失败：${SensitiveLogSanitizer.redact(it.message.orEmpty())}" }
                                    refreshBinary()
                                    binaryChecking = false
                                }
                            },
                        ) {
                            Text("回滚至 ${binaryManager.backupLabel}")
                        }
                    }
                    binaryActionMessage?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 6. Runtime Bootstrap Reset & Workspace Wipe ====================
            if (visibility.showBootstrapResetCard && localRuntime != null) FeiyingCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "运行时底座与工作区维护",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = "修复本地运行时底座将重建 files/usr、loader-lib 与 shims，保留工作区和历史会话。proot 仅映射路径，不是安全隔离沙盒。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = canConfigure,
                            onClick = {
                                if (localRuntime.binaries[EngineKind.CODEX_LOCAL]?.isInstalled() == true) {
                                    showResetConfirmation = true
                                } else resetRuntime()
                            },
                        ) {
                            Text("修复 / 重置运行时底座")
                        }

                        if (visibility.showLocalWorkspaceCard) FeiyingOutlinedButton(
                            enabled = canConfigure,
                            onClick = { showWipeWorkspaceDialog = true },
                        ) {
                            Text("清除全部工作区数据...")
                        }
                    }
                    if (resetting) {
                        CircularProgressIndicator(color = EvanesciaPalette.SakuraPrimary)
                    }
                    resetResult?.let { msg ->
                        Text(text = msg, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            // ==================== 7. Background & Screen-Off Keep-Alive ====================
            if (visibility.showKeepAliveCard) FeiyingCard(
                accentColor = EvanesciaPalette.MoonViolet,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "后台与锁屏防断流保护",
                        style = MaterialTheme.typography.titleMedium,
                        color = EvanesciaPalette.SakuraSoft,
                    )
                    Text(
                        text = buildString {
                            append("电池白名单：")
                            append(if (ignoringBatteryOpt) "已开启" else "未开启")
                            append(" | 常驻通知：")
                            append(if (notificationsEnabled) "已允许" else "未允许")
                            append("\n提示：在 ColorOS / OxygenOS / MIUI 等国产 ROM 上执行锁屏长任务，除系统电池白名单外，还需在「应用详情 -> 耗电管理」开启「完全允许后台行为」，防止 ROM 冻结器在息屏后代理回收 WakeLock。")
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FeiyingBladeButton(
                            enabled = !ignoringBatteryOpt,
                            onClick = {
                                PowerKeepAliveHelper.requestIgnoreBatteryOptimizations(context)
                            },
                        ) {
                            Text(if (ignoringBatteryOpt) "已开启电池白名单" else "申请忽略电池优化")
                        }
                        if (!notificationsEnabled) {
                            FeiyingOutlinedButton(
                                onClick = { PowerKeepAliveHelper.openNotificationSettings(context) },
                            ) {
                                Text("开启通知权限")
                            }
                        }
                        FeiyingOutlinedButton(
                            onClick = { PowerKeepAliveHelper.openAppDetailsSettings(context) },
                        ) {
                            Text("打开应用详情 (开启完全后台行为)")
                        }
                    }
                }
            }

            // ==================== 8. Android 12+ Process Limits ====================
            if (visibility.showPhantomProcessGuideCard && localRuntime != null) SystemCompatibilityGuideCard(
                onOpenDeveloperOptions = {
                    localRuntime.openDeveloperOptionsSettings()
                },
            )
        }
    }

    if (showModelPickerDialog) {
        val choices = remember(authStatus.mode, savedThirdParty, modelOption) {
            models.buildMergedModelChoices(modelOption)
        }
        val curValue = modelOption?.currentValue?.trim()?.takeIf { it.isNotEmpty() }
            ?: savedThirdParty?.modelId?.takeIf { authStatus.mode == AuthMode.THIRD_PARTY_API && it.isNotBlank() }
            ?: selectedModelId.orEmpty()
        var customInput by remember { mutableStateOf("") }

        AlertDialog(
            onDismissRequest = { showModelPickerDialog = false },
            title = { Text("设置默认模型") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    choices.forEach { item ->
                        val isSelected = item.value == curValue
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
                                    selectModel(item.value, "设置模型失败：")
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
                        value = customInput,
                        onValueChange = { customInput = it },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("输入自定义模型标识") },
                    )
                    if (customInput.isNotBlank()) {
                        FeiyingBladeButton(
                            onClick = {
                                selectModel(customInput.trim(), "设置自定义模型失败：")
                            },
                        ) {
                            Text("保存自定义模型")
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showModelPickerDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    if (showEffortPickerDialog) {
        AlertDialog(
            onDismissRequest = { showEffortPickerDialog = false },
            title = { Text("设置思考程度") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
                                    showEffortPickerDialog = false
                                    scope.launch {
                                        try {
                                            modelEffortNotice = withIdleEngine {
                                                it.selectEffort(level.cliValue).getOrThrow()
                                            }
                                            selectedEffort = level
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            modelEffortNotice = "设置思考程度失败：${SensitiveLogSanitizer.redact(e.message.orEmpty())}"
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
                TextButton(onClick = { showEffortPickerDialog = false }) {
                    Text("关闭")
                }
            },
        )
    }

    if (showLogoutConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showLogoutConfirmDialog = false },
            title = { Text("退出 ${activeEngine.kind.displayName} 账号？") },
            text = {
                Text(if (remote != null) {
                    "仅退出远程开发机上的 Codex 账号，不会清除本机登录凭据、本地文件或远程连接配置。"
                } else {
                    "将停止相关会话并清除该引擎的本地登录凭据和 API Key。项目及历史对话文件会保留。"
                })
            },
            confirmButton = {
                FeiyingBladeButton(
                    isDanger = true,
                    enabled = canConfigure,
                    onClick = {
                        showLogoutConfirmDialog = false
                        accountAction(logout = true)
                    },
                ) {
                    Text(if (remote != null) "确认退出远程账号" else "确认退出并清除凭据")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLogoutConfirmDialog = false }) {
                    Text("取消")
                }
            },
        )
    }

    if (showResetConfirmation) {
        AlertDialog(
            onDismissRequest = { showResetConfirmation = false },
            title = { Text("重置运行时底座？") },
            text = {
                Text("重建 usr/ 将清除已安装的 codex 和通过 apt 安装的软件包，重置后需要重新安装。工作区和历史会话将保留。")
            },
            confirmButton = {
                FeiyingBladeButton(enabled = canConfigure, isDanger = true, onClick = {
                    showResetConfirmation = false
                    resetRuntime()
                }) { Text("确认重置") }
            },
            dismissButton = { TextButton(onClick = { showResetConfirmation = false }) { Text("取消") } },
        )
    }

    if (showWipeWorkspaceDialog && workspaceRuntime != null) {
        AlertDialog(
            onDismissRequest = { showWipeWorkspaceDialog = false },
            title = { Text("危险操作：清除全部工作区数据？") },
            text = {
                Text("此操作将永久删除应用私有工作区 (files/home/workspace) 内的所有代码文件以及本地历史会话记录，不可恢复！是否确认删除？")
            },
            confirmButton = {
                FeiyingBladeButton(
                    isDanger = true,
                    enabled = canConfigure,
                    onClick = {
                        showWipeWorkspaceDialog = false
                        resetting = true
                        scope.launch {
                            resetResult = runCatching {
                                val deleted = workspaceRuntime.clearPrivateWorkspaceAndConversationHistory()
                                "已清除 $deleted 项私有工作区与历史会话条目。底座、引擎文件及软链外部目标均已保留。"
                            }.getOrElse { err ->
                                "清理工作区时发生异常：${SensitiveLogSanitizer.redact(err.message ?: err::class.simpleName.orEmpty())}"
                            }
                            resetting = false
                        }
                    },
                ) {
                    Text("确认永久清空")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWipeWorkspaceDialog = false }) {
                    Text("取消")
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SystemCompatibilityGuideCard(
    onOpenDeveloperOptions: () -> Unit,
) {
    val sdk = Build.VERSION.SDK_INT
    val needsPhantomGuide = sdk >= Build.VERSION_CODES.S

    FeiyingCard(
        accentColor = EvanesciaPalette.ArbiterGold,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(
                text = "Android 12+ 子进程限制",
                style = MaterialTheme.typography.titleMedium,
                color = EvanesciaPalette.SakuraSoft,
            )
            Surface(
                color = EvanesciaPalette.MoonVioletContainer,
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    text = "当前设备系统：Android ${Build.VERSION.RELEASE} (API $sdk) | 子进程限制引导：${if (needsPhantomGuide) "适用本机" else "本机无需"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = EvanesciaPalette.OnMoonVioletContainer,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            Surface(
                color = Color(0xFF1A1127),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "解除 Android 12+ 幻影进程限制",
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.bodyMedium,
                        color = EvanesciaPalette.ArbiterGoldBright,
                    )
                    GuideStepRow(
                        stepNumber = "1",
                        title = "启用开发者选项",
                        detail = "前往「系统设置 -> 关于本机 -> 版本号」，连续点击版本号 7 次开启开发者模式。",
                    )
                    GuideStepRow(
                        stepNumber = "2",
                        title = "定位功能开关",
                        detail = "进入「开发者选项」，搜索关键字「子进程」或下滑至「应用」分组。",
                    )
                    GuideStepRow(
                        stepNumber = "3",
                        title = "开启「停用子进程限制」",
                        detail = "打开「停用子进程限制」(Disable child process restrictions)，避免构建大型项目时触发信号 9 强杀。",
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FeiyingOutlinedButton(onClick = onOpenDeveloperOptions) {
                            Text("一键打开开发者选项")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RestrictedSettingsGuide(appTitle: String, onOpenAppDetails: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    TextButton(onClick = { expanded = !expanded }) {
        Text(if (expanded) "收起受限设置指南" else "无障碍开关置灰？展开受限设置指南")
    }
    if (expanded) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            GuideStepRow(
                stepNumber = "1",
                title = "查看系统提示",
                detail = "在无障碍服务列表中点按 $appTitle，查看系统的受限设置提示。",
            )
            GuideStepRow(
                stepNumber = "2",
                title = "打开应用详情菜单",
                detail = "进入 $appTitle「应用详情」，点击右上角的更多设置图标。",
            )
            GuideStepRow(
                stepNumber = "3",
                title = "选择「允许受限设置」",
                detail = "确认信任此安装来源后，按系统提示完成身份验证。",
            )
            FeiyingOutlinedButton(onClick = onOpenAppDetails) { Text("打开应用详情") }
        }
    }
}

@Composable
private fun GuideStepRow(
    stepNumber: String,
    title: String,
    detail: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .size(22.dp)
                .background(
                    EvanesciaPalette.SakuraPrimary,
                    CutCornerShape(topStart = 6.dp, bottomEnd = 6.dp),
                ),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stepNumber,
                color = EvanesciaPalette.OnSakuraDark,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
