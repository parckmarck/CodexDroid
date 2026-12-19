package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.agent.facade.AuthHostFacade
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.AuthStatus
import io.evanescia.agydroid.core.agent.facade.CallbackReplayResult
import io.evanescia.agydroid.core.agent.facade.LogoutResult
import io.evanescia.agydroid.core.agent.facade.ModelHostFacade
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.agent.model.ConfigOptionItem
import io.evanescia.agydroid.core.runtime.AgyAuthManager.OAuthLoginFlowState as AgyLoginState

internal class AgyAuthHostFacade(
    private val manager: AgyAuthManager,
    private val store: RuntimeSecretStore,
) : AuthHostFacade {
    override val supportedModes = setOf(AuthMode.GOOGLE_OAUTH, AuthMode.GEMINI_API_KEY, AuthMode.THIRD_PARTY_API)
    override val apiKeyLabel = "Google AI Studio Gemini API Key"
    override val loginFlowState = MappedStateFlow(manager.loginFlowState) { it.toHostState() }
    override val thirdPartyPresets get() = THIRD_PARTY_PRESETS
    override val thirdPartyApiConfig get() = store.thirdPartyApiConfig
    override val hasSavedThirdPartyApiKey get() = !store.thirdPartyApiKey.isNullOrBlank()

    override fun currentAuthStatus() = manager.currentAuthStatus().toHostStatus()
    override fun hasSavedOAuthCredentials() = manager.hasSavedOAuthCredentials()
    override suspend fun switchToSavedOAuth() = manager.switchToSavedGoogleOAuth().toHostStatus()

    override suspend fun startOAuthLogin(mode: AuthMode) {
        require(mode == AuthMode.GOOGLE_OAUTH) { "Unsupported AGY OAuth mode: $mode" }
        manager.startGoogleOAuthLogin()
    }

    override fun markBrowserLaunched() = manager.markBrowserLaunched()
    override suspend fun onHostActivityResumed() = manager.onHostActivityResumed()
    override suspend fun cancelActiveOAuthLogin() = manager.cancelActiveOAuthLogin()

    override suspend fun replayManualCallbackUrl(rawPastedUrl: String) =
        manager.replayManualCallbackUrl(rawPastedUrl).let { CallbackReplayResult(it.success, it.message) }

    override suspend fun configureApiKey(rawApiKey: String, verifyConnectivity: Boolean) =
        manager.configureGeminiApiKey(rawApiKey, verifyConnectivity).toHostStatus()

    override suspend fun configureThirdPartyApi(
        config: ThirdPartyApiConfig,
        rawApiKey: String?,
        verifyConnectivity: Boolean,
    ) = manager.configureThirdPartyApi(config, rawApiKey, verifyConnectivity).toHostStatus()

    override suspend fun logoutDetailed() = manager.logoutDetailed().let {
        LogoutResult(it.localPurgeVerified, it.fullySucceeded, it.toUserMessage())
    }

    private fun AgyAuthManager.AuthStatus.toHostStatus() =
        AuthStatus(AuthMode.valueOf(mode.name), isAuthenticated, summary)

    private fun AgyLoginState.toHostState(): OAuthLoginFlowState = when (this) {
        AgyLoginState.Idle -> OAuthLoginFlowState.Idle
        is AgyLoginState.StartingProcess -> OAuthLoginFlowState.StartingProcess(message)
        is AgyLoginState.AwaitingBrowserCallback -> OAuthLoginFlowState.AwaitingBrowserCallback(
            authUrl = authUrl,
            statusMessage = statusMessage,
            expectedCallbackPort = expectedCallbackPort,
            deadlineAtEpochMs = deadlineAtEpochMs,
            returnedFromBrowserWithoutCompletion = returnedFromBrowserWithoutCompletion,
            usesStdinCodePrompt = usesStdinCodePrompt,
        )
        is AgyLoginState.Completed -> OAuthLoginFlowState.Completed(AuthMode.valueOf(mode.name), message)
        is AgyLoginState.CancelledOrFailed ->
            OAuthLoginFlowState.CancelledOrFailed(timedOut, cancelledByUser, message)
    }
}

internal class AgyModelHostFacade(
    private val manager: AgyAuthManager,
    private val store: RuntimeSecretStore,
    private val queryModels: suspend () -> List<String>,
) : ModelHostFacade {
    override val selectedModelId get() = store.selectedModelId
    override val selectedEffort get() = ReasoningEffortLevel.fromCliValue(store.selectedEffortLevel)
    override val effortLevels = ReasoningEffortLevel.entries
    override suspend fun queryAvailableModels() = queryModels()

    override fun buildMergedModelChoices(modelOption: ConfigOptionItem?, discoveredModels: List<String>) =
        ModelAndEffortCatalog.buildMergedModelChoices(
            authMode = manager.currentAuthStatus().mode,
            thirdPartyConfig = store.thirdPartyApiConfig,
            acpModelOption = modelOption?.toAcpOption(),
            cliDiscoveredModels = discoveredModels,
        )

    override fun formatActiveModelBadge(modelOption: ConfigOptionItem?) =
        ModelAndEffortCatalog.formatActiveModelBadge(
            authMode = manager.currentAuthStatus().mode,
            selectedModelId = selectedModelId,
            thirdPartyConfig = store.thirdPartyApiConfig,
            acpModelOption = modelOption?.toAcpOption(),
        )
}
