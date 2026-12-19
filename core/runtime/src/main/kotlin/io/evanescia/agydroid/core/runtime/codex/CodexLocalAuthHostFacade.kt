package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.facade.AuthHostFacade
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.AuthStatus
import io.evanescia.agydroid.core.agent.facade.CallbackReplayResult
import io.evanescia.agydroid.core.agent.facade.LogoutResult
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.runtime.HostSecretStore
import io.evanescia.agydroid.core.runtime.MappedStateFlow
import io.evanescia.agydroid.core.runtime.THIRD_PARTY_PRESETS
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import kotlinx.coroutines.flow.StateFlow

class CodexLocalAuthHostFacade(
    private val codexAuthManager: CodexAuthManager,
    private val engine: CodexAppServerEngine,
    private val store: HostSecretStore,
    private val workspacePathProvider: () -> String,
) : AuthHostFacade {
    init { require(engine.kind == EngineKind.CODEX_LOCAL) }

    private val rpc = CodexAuthRpcAdapter.fromEngine(engine)
    override val supportedModes = setOf(
        AuthMode.CHATGPT_DEVICE_CODE, AuthMode.CHATGPT_OAUTH, AuthMode.OPENAI_API_KEY, AuthMode.THIRD_PARTY_API,
    )
    override val apiKeyLabel = "OpenAI API Key (本地透明密钥桥保护)"
    override val supportsOnlineApiKeyVerification = false
    override val thirdPartyPresets = THIRD_PARTY_PRESETS.filter {
        it.protocol == ThirdPartyProtocol.OPENAI_COMPATIBLE
    }
    override val thirdPartyApiConfig get() = store.codexThirdPartyApiConfig
    override val hasSavedThirdPartyApiKey get() = !store.codexThirdPartyApiKey.isNullOrBlank()
    override val loginFlowState: StateFlow<OAuthLoginFlowState> =
        MappedStateFlow(codexAuthManager.loginFlowState) { it.toHostState() }

    override fun currentAuthStatus() = codexAuthManager.currentAuthStatus().toHostStatus()
    override fun hasSavedOAuthCredentials() = false
    override suspend fun switchToSavedOAuth() = refreshAccountStatus()

    override suspend fun refreshAccountStatus(): AuthStatus {
        engine.ensureRpcInitialized(workspacePathProvider()).getOrThrow()
        return codexAuthManager.refreshAccountStatus(rpc).toHostStatus()
    }

    override suspend fun startOAuthLogin(mode: AuthMode) {
        require(mode == AuthMode.CHATGPT_DEVICE_CODE || mode == AuthMode.CHATGPT_OAUTH)
        engine.ensureRpcInitialized(workspacePathProvider()).getOrThrow()
        if (mode == AuthMode.CHATGPT_DEVICE_CODE) codexAuthManager.startChatGptDeviceCodeLogin(rpc)
        else codexAuthManager.startChatGptBrowserOAuthLogin(rpc)
    }

    // Codex signals completion through account/login/completed, not the activity lifecycle.
    override fun markBrowserLaunched() = Unit
    override suspend fun onHostActivityResumed() = Unit
    override suspend fun cancelActiveOAuthLogin() {
        codexAuthManager.cancelActiveLogin(rpc)
    }

    override suspend fun replayManualCallbackUrl(rawPastedUrl: String) =
        codexAuthManager.replayManualOAuthCallback(rawPastedUrl).let { CallbackReplayResult(it.success, it.message) }

    override suspend fun configureApiKey(rawApiKey: String, verifyConnectivity: Boolean): AuthStatus {
        val status = codexAuthManager.configureOfficialOpenAiApiKey(rawApiKey, useLocalProxy = true)
        return applyProxyChange(status)
    }

    override suspend fun configureThirdPartyApi(
        config: ThirdPartyApiConfig,
        rawApiKey: String?,
        verifyConnectivity: Boolean,
    ): AuthStatus {
        val key = rawApiKey ?: requireNotNull(store.codexThirdPartyApiKey) { "请先输入第三方 API Key" }
        return applyProxyChange(codexAuthManager.configureThirdPartyProvider(config, key, verifyConnectivity))
    }

    private suspend fun applyProxyChange(status: CodexAuthStatus): AuthStatus {
        if (engine.state.value.turnPhase == TurnPhase.IDLE) engine.disconnect("Codex 密钥桥配置已更新")
        return status.toHostStatus()
    }

    override suspend fun logoutDetailed(): LogoutResult {
        val result = codexAuthManager.logout(
            rpcAdapter = rpc,
            stopActiveSession = { engine.disconnect("正在退出 Codex 账号", forgetSession = true) },
        )
        val message = when {
            result.fullySucceeded -> "已退出 Codex 账号并清除本地凭据。"
            result.localPurgeVerified -> "已清除本地 Codex 凭据，未确认服务器登出。"
            else -> "未能完全清除本地 Codex 凭据。"
        }
        return LogoutResult(result.localPurgeVerified, result.fullySucceeded, message)
    }
}

private fun CodexAuthMode.toHostMode() = when (this) {
    CodexAuthMode.THIRD_PARTY_PROXY -> AuthMode.THIRD_PARTY_API
    else -> AuthMode.valueOf(name)
}

private fun CodexAuthStatus.toHostStatus() =
    AuthStatus(mode.toHostMode(), isAuthenticated, listOfNotNull(summary, accountEmail, planType).joinToString(" · "))

private fun CodexLoginFlowState.toHostState(): OAuthLoginFlowState = when (this) {
    CodexLoginFlowState.Idle -> OAuthLoginFlowState.Idle
    is CodexLoginFlowState.Starting -> OAuthLoginFlowState.StartingProcess(message)
    is CodexLoginFlowState.AwaitingDeviceCode -> OAuthLoginFlowState.AwaitingDeviceCode(
        verificationUrl, userCode, startedAtEpochMs + CODEX_LOGIN_WINDOW_MS,
    )
    is CodexLoginFlowState.AwaitingBrowserOAuth -> OAuthLoginFlowState.AwaitingBrowserCallback(
        authUrl, "等待 ChatGPT 浏览器授权", expectedCallbackPort, startedAtEpochMs + CODEX_LOGIN_WINDOW_MS,
    )
    is CodexLoginFlowState.Completed -> OAuthLoginFlowState.Completed(mode.toHostMode(), message)
    is CodexLoginFlowState.CancelledOrFailed -> OAuthLoginFlowState.CancelledOrFailed(false, cancelledByUser, message)
}
