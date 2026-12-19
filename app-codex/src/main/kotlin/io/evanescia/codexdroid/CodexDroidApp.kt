package io.evanescia.codexdroid

import android.app.Application
import io.evanescia.agydroid.core.agent.engine.observeCodexForegroundSessions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class CodexDroidApp : Application() {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    lateinit var hostProvider: CodexHostProvider
        private set
    val hostFacade get() = hostProvider.hostFacade

    override fun onCreate() {
        super.onCreate()
        hostProvider = CodexHostProvider(this)
        val bridge = CodexSessionBridge(hostFacade.productProfile) { action ->
            CodexSessionService.dispatch(this, action)
        }
        appScope.launch {
            hostFacade.engineOrchestrator.observeCodexForegroundSessions(
                bridge, hostFacade.deviceControl::refreshEmergencyOverlay,
            )
        }
    }
}
