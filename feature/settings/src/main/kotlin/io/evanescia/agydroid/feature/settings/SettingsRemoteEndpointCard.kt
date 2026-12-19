package io.evanescia.agydroid.feature.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.engine.RemoteEndpointCapability
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.designsystem.RemoteEndpointForm

@Composable
internal fun SettingsRemoteEndpointCard(
    orchestrator: EngineOrchestrator,
    kind: EngineKind,
    capability: RemoteEndpointCapability,
    enabled: Boolean,
    onEndpointChanged: () -> Unit,
) {
    val endpoint by capability.endpoint.collectAsStateWithLifecycle()
    suspend fun <T> guarded(block: suspend () -> T) = orchestrator.withActiveEngine(kind) { engine ->
        check(engine.state.value.turnPhase == TurnPhase.IDLE)
        block()
    }
    RemoteEndpointForm(
        title = "远程开发机",
        hostLabel = SettingsProfileModel.sanitizeRemoteHost(endpoint?.url),
        savedUrl = endpoint?.url,
        savedWorkspace = endpoint?.workspacePath.orEmpty(),
        hasSavedToken = endpoint?.hasSavedToken == true,
        latencyMs = endpoint?.latencyMs,
        enabled = enabled,
        probeAfterSave = false,
        onConfigure = { url, token, path ->
            guarded { capability.configureEndpoint(url, token, path).getOrThrow() }
            onEndpointChanged()
        },
        onWorkspace = { guarded { capability.selectWorkspace(it).getOrThrow() } },
        onProbe = { guarded { capability.probeLatencyMs().getOrThrow() } },
        onClear = {
            guarded { capability.clearEndpoint() }
            onEndpointChanged()
        },
    )
}
