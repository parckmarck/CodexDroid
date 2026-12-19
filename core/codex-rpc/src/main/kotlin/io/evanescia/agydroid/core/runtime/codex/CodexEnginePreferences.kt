package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.runtime.HostSecretStore

// Retain the original preference keys for local installations.
internal class CodexEnginePreferences(store: HostSecretStore, kind: EngineKind) {
    private val remote = kind == EngineKind.CODEX_REMOTE
    var selectedModelId: String? by (if (remote) store::codexRemoteSelectedModelId else store::codexSelectedModelId)
    var selectedEffortLevel: String? by (if (remote) store::codexRemoteSelectedEffortLevel else store::codexSelectedEffortLevel)
}
