package io.evanescia.agydroid.feature.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.evanescia.agydroid.core.agent.engine.RemoteEndpointCapability
import io.evanescia.agydroid.core.designsystem.RemoteEndpointForm

@Composable
internal fun OnboardingRemoteEndpointCard(
    capability: RemoteEndpointCapability,
    actions: OnboardingActions,
    enabled: Boolean,
) {
    val endpoint by capability.endpoint.collectAsStateWithLifecycle()
    RemoteEndpointForm(
        title = "1. 连接远程开发机",
        hostLabel = OnboardingProfileModel.sanitizeRemoteHost(endpoint?.url),
        savedUrl = endpoint?.url,
        savedWorkspace = endpoint?.workspacePath.orEmpty(),
        hasSavedToken = endpoint?.hasSavedToken == true,
        latencyMs = endpoint?.latencyMs,
        enabled = enabled,
        probeAfterSave = true,
        onConfigure = { url, token, path ->
            actions.guarded { capability.configureEndpoint(url, token, path).getOrThrow() }
        },
        onWorkspace = { actions.guarded { capability.selectWorkspace(it).getOrThrow() } },
        onProbe = { actions.guarded { capability.probeLatencyMs().getOrThrow() } },
        onClear = { actions.guarded { capability.clearEndpoint() } },
    )
}
