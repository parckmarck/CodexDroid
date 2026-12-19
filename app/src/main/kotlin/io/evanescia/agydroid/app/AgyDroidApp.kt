package io.evanescia.agydroid.app

import android.app.Application
import io.evanescia.agydroid.app.service.AgySessionService
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.engine.observeCodexForegroundSessions
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.runtime.AcpSessionController
import io.evanescia.agydroid.core.runtime.RuntimeEnvManager
import io.evanescia.agydroid.core.runtime.RuntimePaths
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AgyDroidApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var runtimeEnvManager: RuntimeEnvManager
        private set
    val hostFacade: HostWorkspaceFacade get() = runtimeEnvManager.hostFacade

    override fun onCreate() {
        super.onCreate()
        val runtimePaths = RuntimePaths.fromAppDataDir(
            appDataDir = filesDir.parentFile ?: filesDir,
            nativeLibraryDir = applicationInfo.nativeLibraryDir,
        )
        runtimeEnvManager = RuntimeEnvManager(
            context = this,
            paths = runtimePaths,
        )
        val bridge = SessionServiceBridge(this)
        runtimeEnvManager.acpSessionController.foregroundBridge = object : AcpSessionController.ForegroundServiceBridge by bridge {
            override fun onSessionStopped() {
                if (hostFacade.engineOrchestrator.activeEngine.value.kind == EngineKind.AGY_LOCAL) bridge.onSessionStopped()
            }
        }
        appScope.launch {
            hostFacade.engineOrchestrator.observeForegroundSessions(bridge, runtimeEnvManager::refreshEmergencyOverlay)
        }
    }
}

internal suspend fun EngineOrchestrator.observeForegroundSessions(
    bridge: AcpSessionController.ForegroundServiceBridge,
    refreshOverlay: () -> Unit,
) = observeCodexForegroundSessions(bridge, refreshOverlay)

private class SessionServiceBridge(private val app: Application) : AcpSessionController.ForegroundServiceBridge {
    override fun onSessionConnected() {
        AgySessionService.dispatchServiceAction(app, AgySessionService.ACTION_SESSION_CONNECTED, null, requireForegroundStart = true)
    }

    override fun onTurnActive(statusText: String) {
        AgySessionService.dispatchServiceAction(app, AgySessionService.ACTION_TURN_ACTIVE, statusText, requireForegroundStart = true)
    }

    override fun onTurnIdle() {
        AgySessionService.dispatchServiceAction(app, AgySessionService.ACTION_TURN_IDLE, null, requireForegroundStart = false)
    }

    override fun onSessionStopped() {
        AgySessionService.dispatchServiceAction(app, AgySessionService.ACTION_STOP_SERVICE, null, requireForegroundStart = false)
    }
}
