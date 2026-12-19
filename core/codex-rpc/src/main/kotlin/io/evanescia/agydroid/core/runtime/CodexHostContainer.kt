package io.evanescia.agydroid.core.runtime

import android.content.Context
import io.evanescia.agydroid.core.agent.facade.DeviceControlHostFacade
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.service.EmergencyStopOverlay
import io.evanescia.agydroid.core.mcp.DeviceToolRegistry
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.codex.CodexModelHostFacade
import io.evanescia.agydroid.core.runtime.codex.CodexRemoteAuthHostFacade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Studio and Full start HTTP MCP on demand for local engines. Remote uses WebSocket dynamic tools. */
abstract class CodexHostContainer<S : HostSecretStore>(
    protected val context: Context,
    val secretStore: S,
) {
    abstract val hostFacade: HostWorkspaceFacade
    protected val deviceControl: DeviceControlHostFacade = RemoteDeviceControlHostFacade(this, context)

    val hostSecurityGuard: HostSecurityGuard = HostSecurityGuard(
        userBlockedPackages = secretStore.v2UserBlockedPackages,
    ).apply {
        setAuthorizationMode(parseSavedV2Mode(secretStore.v2DeviceControlMode))
    }

    val deviceControlRouter: DeviceControlRouter = DeviceControlRouter(context)
    val emergencyStopTelemetry = EmergencyStopTelemetry()
    private val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var localStopMs: Long? = null
    val emergencyStopOverlay = EmergencyStopOverlay {
        stopScope.launch(start = CoroutineStart.UNDISPATCHED) {
            executeThreeTierEmergencyStop(triggerSource = StopTriggerSource.OVERLAY_BALL)
        }
    }

    val localMcpServer: LocalMcpServer = LocalMcpServer(
        securityGuard = hostSecurityGuard,
        deviceRouter = deviceControlRouter,
    )

    protected fun onHostTurnBoundary() {
        if (localMcpServer.onTurnBoundary(abortDrivers = false)) {
            stopScope.launch { deviceControlRouter.cancelDriversForHalt(500L) }
        }
        refreshEmergencyOverlay()
    }

    private val remoteCodexAuth by lazy { CodexRemoteAuthHostFacade(remoteCodexEngine) }
    val remoteCodexEngine: CodexAppServerEngine by lazy {
        CodexAppServerEngine(
            kind = EngineKind.CODEX_REMOTE,
            secretStore = secretStore,
            dynamicToolBridge = DynamicToolDeviceBridge(localMcpServer),
            emergencyStopTelemetry = null,
            onAccountLoginCompleted = { remoteCodexAuth.onAccountLoginCompleted(it) },
        )
    }

    protected fun remoteBinding() = HostEngineBinding(
        remoteCodexEngine, remoteCodexAuth, CodexModelHostFacade(remoteCodexEngine, secretStore),
    )

    init {
        if (hostSecurityGuard.isDeviceControlAuthorized) refreshEmergencyOverlay()
    }

    fun setEmergencyOverlayEnabled(enabled: Boolean) {
        secretStore.v2EmergencyOverlayEnabled = enabled
        refreshEmergencyOverlay()
    }

    @Synchronized fun refreshEmergencyOverlay() {
        if (hostSecurityGuard.isDeviceControlAuthorized &&
            secretStore.v2EmergencyOverlayEnabled && EmergencyStopOverlay.canDrawOverlays(context)) {
            val state = when {
                hostSecurityGuard.isHalted -> EmergencyStopOverlay.State.HALTED
                hostSecurityGuard.isPromptTurnActive -> EmergencyStopOverlay.State.ACTIVE_TURN
                else -> EmergencyStopOverlay.State.IDLE
            }
            emergencyStopOverlay.show(context, state, localStopMs)
        } else emergencyStopOverlay.hide()
    }

    fun resetEmergencyHalt() {
        hostSecurityGuard.resetEmergencyHalt()
        localStopMs = null
        refreshEmergencyOverlay()
    }

    suspend fun configureV2DeviceControlMode(
        mode: HostSecurityGuard.AuthorizationMode,
    ): LocalMcpServer.RunningMcpEndpoint? {
        val changed = hostSecurityGuard.currentAuthorizationMode() != mode
        hostSecurityGuard.setAuthorizationMode(mode)
        secretStore.v2DeviceControlMode = if (mode == HostSecurityGuard.AuthorizationMode.DISABLED) {
            null
        } else {
            mode.name
        }
        if (mode != HostSecurityGuard.AuthorizationMode.DISABLED) {
            resetEmergencyHalt()
        } else {
            refreshEmergencyOverlay()
            localMcpServer.stop()
        }

        // Rebuild the MCP configuration or the remote dynamic tool set at the next connection.
        hostFacade.engineOrchestrator.withActiveEngine { engine ->
            if (changed) remoteCodexEngine.invalidateDynamicTools()
            val snap = engine.state.value
            if (engine.kind.isLocal && snap.connectionState == ConnectionState.READY && snap.turnPhase == TurnPhase.IDLE) {
                engine.disconnect("V2 手机操控配置已更新，下次对话自动刷新工具")
            }
        }
        return localMcpServer.currentEndpoint()
    }

    fun updateV2UserBlockedPackages(packages: Set<String>): Set<String> {
        val cleaned = packages.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && DeviceToolRegistry.isValidAndroidPackageName(it) }
            .toSet()
        secretStore.v2UserBlockedPackages = cleaned
        hostSecurityGuard.updateUserBlockedPackages(cleaned)
        return cleaned
    }

    /**
     * Executes the V2 3-tier emergency halt sequence:
     * 1. Trip local `HostSecurityGuard` circuit breaker & drain pending queue (`<= 50ms`)
     * 2. Force-kill active privileged driver (`Shizuku` / `Root` / `Accessibility`) operations (`<= 500ms`)
     * 3. Interrupt the active engine, with its own process or transport abort fallback.
     */
    suspend fun executeThreeTierEmergencyStop(acpTimeoutMs: Long = 2_000L,
        triggerSource: StopTriggerSource = StopTriggerSource.API,
        stopProcessAfterCooperativeCancel: Boolean = false,
        onLocalStopCompleted: ((Long) -> Unit)? = null): EmergencyStopMetrics {
        val triggerStartNs = System.nanoTime()
        return hostFacade.engineOrchestrator.executeStopPipeline(
            triggerStartNs, triggerSource, localMcpServer, emergencyStopTelemetry,
            timeoutMs = acpTimeoutMs, stopBackend = stopProcessAfterCooperativeCancel,
        ) { ms ->
            localStopMs = ms
            refreshEmergencyOverlay()
            onLocalStopCompleted?.invoke(ms)
        }
    }

    companion object {
        internal fun parseSavedV2Mode(raw: String?): HostSecurityGuard.AuthorizationMode =
            when (raw?.trim()?.uppercase()) {
                HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY.name -> HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY
                HostSecurityGuard.AuthorizationMode.FULL_CONTROL.name -> HostSecurityGuard.AuthorizationMode.FULL_CONTROL
                else -> HostSecurityGuard.AuthorizationMode.DISABLED
            }
    }
}

class RemoteCodexHostContainer(
    context: Context,
    secretStore: HostSecretStore = AndroidEncryptedHostSecretStore(context),
) : CodexHostContainer<HostSecretStore>(context, secretStore) {
    override val hostFacade: HostWorkspaceFacade by lazy {
        MultiEngineHostWorkspaceFacade(
            productProfile = ProductProfile.CODEX_REMOTE_ONLY,
            store = secretStore,
            engines = listOf(remoteBinding()),
            deviceControl = deviceControl,
            localRuntime = null,
        )
    }
}
