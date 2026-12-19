package io.evanescia.agydroid.core.runtime

import android.content.Context
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.facade.LocalBinaryHostFacade
import io.evanescia.agydroid.core.agent.facade.LocalRuntimeHostFacade
import io.evanescia.agydroid.core.agent.facade.LocalWorkspaceSettings
import io.evanescia.agydroid.core.agent.facade.RuntimeInstallSummary
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.runtime.codex.CodexLocalBinaryHostFacade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class AgyLocalRuntimeHostFacade(
    private val runtime: LocalRuntimeEnvManager,
    private val context: Context,
    studioBinary: LocalBinaryHostFacade?,
) : LocalRuntimeHostFacade {
    private val store get() = runtime.secretStore
    override val lockedBootstrapVersion = LocalRuntimeEnvManager.LOCKED_BOOTSTRAP_VERSION
    override val binaries = buildMap<EngineKind, LocalBinaryHostFacade> {
        if (studioBinary != null) put(EngineKind.AGY_LOCAL, studioBinary)
        put(EngineKind.CODEX_LOCAL, CodexLocalBinaryHostFacade(runtime.codexRuntimeInstaller, runtime.paths, store) {
            runtime.localCodexEngine.disconnect("正在更新 Codex 配对文件")
        })
    }
    override val storagePermissions get() = StorageWorkspaceHelper.LEGACY_STORAGE_PERMISSIONS.toList()

    override fun isBootstrapInstalled() = runtime.bootstrapInstaller.isInstalled(lockedBootstrapVersion)

    override suspend fun ensureRuntimeReady(forceReset: Boolean) = runtime.ensureRuntimeReady(forceReset).let {
        RuntimeInstallSummary(it.skippedAlreadyCurrent, it.extractedFiles, it.createdSymlinks)
    }

    override suspend fun runRuntimeDiagnostics() = runtime.runRuntimeDiagnostics().summary()

    override suspend fun runFourChannelProbe(httpProxyUrl: String?, browserExplicitlyVerified: Boolean) =
        runtime.runFourChannelProbe(httpProxyUrl, browserExplicitlyVerified).toPlainTextSummary()

    override fun workspaceSettings() = LocalWorkspaceSettings(
        hasExternalStoragePermission = StorageWorkspaceHelper.hasExternalStoragePermission(context),
        mountSdcardEnabled = store.mountSdcardEnabled,
        useSdcardWorkspace = store.useSdcardWorkspace,
        effectiveWorkspacePath = StorageWorkspaceHelper.resolveEffectiveWorkspaceHostDir(context, runtime.paths, store).path,
        virtualSdcardWorkspacePath = StorageWorkspaceHelper.VIRTUAL_SDCARD_WORKSPACE_PATH,
    )

    override fun openDeveloperOptionsSettings() = StorageWorkspaceHelper.openDeveloperOptionsSettings(context)

    override suspend fun configureWorkspace(mountSdcardEnabled: Boolean, useSdcardWorkspace: Boolean) =
        runtime.hostFacade.engineOrchestrator.configureLocalWorkspace(store, mountSdcardEnabled, useSdcardWorkspace)

    override suspend fun clearPrivateWorkspaceAndConversationHistory(): Int =
        runtime.hostFacade.engineOrchestrator.clearLocalWorkspace(runtime.paths) {
            runtime.terminalSessionCleanupHook?.invoke()
        }
}

suspend fun EngineOrchestrator.configureLocalWorkspace(
    store: HostSecretStore,
    mountSdcardEnabled: Boolean,
    useSdcardWorkspace: Boolean,
) = withActiveEngine { engine ->
    val useExternal = mountSdcardEnabled && useSdcardWorkspace
    if (store.mountSdcardEnabled == mountSdcardEnabled && store.useSdcardWorkspace == useExternal) {
        return@withActiveEngine
    }
    if (engine.kind.isLocal) {
        engine.disconnect("工作区设置已变更，下次对话自动按新目录和挂载启动")
    }
    store.mountSdcardEnabled = mountSdcardEnabled
    store.useSdcardWorkspace = useExternal
}

suspend fun EngineOrchestrator.clearLocalWorkspace(
    paths: RuntimePaths,
    stopTerminals: suspend () -> Unit,
): Int = withActiveEngine {
    stopTerminals()
    for (kind in availableKinds.filter { it.isLocal }) {
        checkNotNull(engineFor(kind)).disconnect("正在清空工作区数据...", forgetSession = true)
    }
    withContext(Dispatchers.IO) {
        StorageWorkspaceHelper.clearPrivateWorkspaceAndConversationHistory(paths).deletedEntries
    }
}
