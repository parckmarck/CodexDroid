package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.agent.engine.AgentSessionEngine
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.facade.AuthHostFacade
import io.evanescia.agydroid.core.agent.facade.DeviceControlHostFacade
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.facade.LocalRuntimeHostFacade
import io.evanescia.agydroid.core.agent.facade.ModelHostFacade
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile

class HostEngineBinding(
    val engine: AgentSessionEngine,
    val auth: AuthHostFacade,
    val models: ModelHostFacade,
)

class MultiEngineHostWorkspaceFacade(
    override val productProfile: ProductProfile,
    private val store: HostSecretStore,
    engines: Collection<HostEngineBinding>,
    override val deviceControl: DeviceControlHostFacade,
    override val localRuntime: LocalRuntimeHostFacade? = null,
) : HostWorkspaceFacade {
    private val bindings = engines.associateBy { it.engine.kind }
    override val engineOrchestrator: EngineOrchestrator

    init {
        val kinds = when (productProfile) {
            ProductProfile.STUDIO_DUAL_ENGINE -> listOf(EngineKind.AGY_LOCAL, EngineKind.CODEX_LOCAL, EngineKind.CODEX_REMOTE)
            ProductProfile.CODEX_STANDALONE_FULL -> listOf(EngineKind.CODEX_LOCAL, EngineKind.CODEX_REMOTE)
            ProductProfile.CODEX_REMOTE_ONLY -> listOf(EngineKind.CODEX_REMOTE)
        }
        require(engines.size == kinds.size && bindings.keys == kinds.toSet()) { "Invalid engine set for $productProfile" }
        require((localRuntime != null) == kinds.any { it.isLocal }) { "Invalid runtime for $productProfile" }
        val saved = store.lastActiveEngineKind
        val initial = kinds.firstOrNull { it.name == saved && isEngineReady(it) }
            ?: kinds.firstOrNull(::isEngineReady) ?: kinds.first()
        engineOrchestrator = EngineOrchestrator(kinds.map { bindings.getValue(it).engine }, initial) {
            store.lastActiveEngineKind = it.name
        }
    }

    override var httpProxyUrl: String? by store::httpProxyUrl
    override var onboardingCompleted: Boolean by store::onboardingCompleted

    override fun isOnboardingSatisfied(): Boolean =
        onboardingCompleted && engineOrchestrator.availableKinds.any(::isEngineReady)

    override fun isEngineReady(kind: EngineKind): Boolean {
        val engine = bindings[kind]?.engine ?: return false
        if (!kind.isLocal) return engine.remoteEndpointCapability?.endpoint?.value?.hasSavedToken == true
        return localRuntime != null && localRuntime.isBootstrapInstalled() &&
            localRuntime.binaries[kind]?.isInstalled() == true && authFor(kind).currentAuthStatus().isAuthenticated
    }

    override fun workspacePathFor(kind: EngineKind): String {
        val engine = requireNotNull(engineOrchestrator.engineFor(kind)) { "Unregistered engine: $kind" }
        if (kind.isLocal) return checkNotNull(localRuntime).workspaceSettings().effectiveWorkspacePath
        return engine.remoteEndpointCapability?.endpoint?.value?.workspacePath.orEmpty()
            .ifBlank { store.codexRemoteWorkspacePath.orEmpty() }
    }

    override fun authFor(kind: EngineKind) = requireNotNull(bindings[kind]) { "Unregistered engine: $kind" }.auth
    override fun modelsFor(kind: EngineKind) = requireNotNull(bindings[kind]) { "Unregistered engine: $kind" }.models
}
