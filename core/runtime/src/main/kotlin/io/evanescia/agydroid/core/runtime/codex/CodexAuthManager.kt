package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.codex.protocol.AccountLoginCompletedNotification
import io.evanescia.agydroid.core.codex.protocol.LoginAccountParams
import io.evanescia.agydroid.core.runtime.ApiKeyValidationException
import io.evanescia.agydroid.core.runtime.HostSecretStore
import io.evanescia.agydroid.core.runtime.InMemoryHostSecretStore
import io.evanescia.agydroid.core.runtime.OAuthBridgeServer
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

data class CodexAuthStatus(
    val mode: CodexAuthMode,
    val isAuthenticated: Boolean,
    val summary: String,
    val accountEmail: String? = null,
    val planType: String? = null,
)

data class EffectiveCodexSessionEnv(
    val proxyBridgeToken: String? = null,
    val proxyBaseUrl: String? = null,
    val modelId: String? = null,
) {
    override fun toString() = "EffectiveCodexSessionEnv(proxyBridgeToken=[REDACTED], proxyBaseUrl=$proxyBaseUrl, modelId=$modelId)"
}

sealed interface CodexLoginFlowState {
    data object Idle : CodexLoginFlowState
    data class Starting(val message: String) : CodexLoginFlowState
    data class AwaitingDeviceCode(
        val loginId: String, val userCode: String, val verificationUrl: String, val startedAtEpochMs: Long,
    ) : CodexLoginFlowState {
        override fun toString() = "AwaitingDeviceCode(startedAtEpochMs=$startedAtEpochMs)"
    }
    data class AwaitingBrowserOAuth(
        val loginId: String, val authUrl: String, val expectedCallbackPort: Int?, val startedAtEpochMs: Long,
    ) : CodexLoginFlowState {
        override fun toString() = "AwaitingBrowserOAuth(expectedCallbackPort=$expectedCallbackPort, startedAtEpochMs=$startedAtEpochMs)"
    }
    data class Completed(val mode: CodexAuthMode, val message: String) : CodexLoginFlowState
    data class CancelledOrFailed(val cancelledByUser: Boolean, val message: String) : CodexLoginFlowState
}

data class CodexLogoutResult(
    val authFileDeleted: Boolean,
    val remainingCredentialFiles: List<String>,
    val secretsCleared: Boolean,
    val proxyStopped: Boolean,
    val configCleaned: Boolean,
    val rpcLogoutAttempted: Boolean,
    val rpcLogoutSucceeded: Boolean,
    val rpcLogoutSkipped: Boolean = false,
    val rpcLogoutMessage: String? = null,
    val cleanupErrors: List<String> = emptyList(),
) {
    val localPurgeVerified: Boolean
        get() = authFileDeleted && remainingCredentialFiles.isEmpty() && secretsCleared && proxyStopped &&
            configCleaned && cleanupErrors.isEmpty()
    val fullySucceeded: Boolean
        get() = localPurgeVerified && !rpcLogoutSkipped && (!rpcLogoutAttempted || rpcLogoutSucceeded)
}

class CodexAuthManager(
    private val paths: RuntimePaths,
    private val secretStore: HostSecretStore = InMemoryHostSecretStore(),
    val localBearerProxy: LocalBearerInjectionProxy = LocalBearerInjectionProxy(),
    private val oauthBridgeServer: OAuthBridgeServer = OAuthBridgeServer(),
) {
    private val files = CodexAuthFiles(paths)
    private val authMutex = Mutex()
    private val flow = MutableStateFlow<CodexLoginFlowState>(CodexLoginFlowState.Idle)
    val loginFlowState = flow.asStateFlow()
    private var loggingOut = false
    private var account: CodexAuthStatus? = null
    private val mode: CodexAuthMode
        get() = CodexAuthMode.entries.firstOrNull { it.name == secretStore.codexAuthModeName }
            ?: CodexAuthMode.UNAUTHENTICATED

    private fun activeLoginId() = when (val state = flow.value) {
        is CodexLoginFlowState.AwaitingDeviceCode -> state.loginId
        is CodexLoginFlowState.AwaitingBrowserOAuth -> state.loginId
        else -> null
    }

    @Synchronized fun currentAuthStatus(): CodexAuthStatus {
        val current = mode
        account?.takeIf { it.mode == current }?.let { return it }
        val summary = when (current) {
            CodexAuthMode.CHATGPT_DEVICE_CODE, CodexAuthMode.CHATGPT_OAUTH -> "ChatGPT"
            CodexAuthMode.OPENAI_API_KEY -> "OpenAI API key".takeUnless { secretStore.codexOpenAiApiKey.isNullOrBlank() }
            CodexAuthMode.THIRD_PARTY_PROXY -> "OpenAI-compatible provider".takeUnless {
                secretStore.codexThirdPartyApiKey.isNullOrBlank() || secretStore.codexThirdPartyApiConfig == null
            }
            CodexAuthMode.UNAUTHENTICATED -> null
        }
        return if (summary == null) CodexAuthStatus(CodexAuthMode.UNAUTHENTICATED, false, "Signed out")
        else CodexAuthStatus(current, true, summary)
    }

    suspend fun startChatGptDeviceCodeLogin(rpcAdapter: CodexAuthRpcAdapter): CodexLoginFlowState =
        startLogin(rpcAdapter, LoginAccountParams.chatgptDeviceCode())

    suspend fun startChatGptBrowserOAuthLogin(rpcAdapter: CodexAuthRpcAdapter): CodexLoginFlowState =
        startLogin(rpcAdapter, LoginAccountParams.chatgpt())

    private suspend fun startLogin(rpc: CodexAuthRpcAdapter, params: LoginAccountParams): CodexLoginFlowState =
        authMutex.withLock {
            check(activeLoginId() == null) { "Cancel the current Codex login first" }
            flow.value = CodexLoginFlowState.Starting("Starting ChatGPT login")
            flow.value = try {
                val response = rpc.startAccountLogin(params).getOrThrow()
                require(response.type == params.type)
                val id = requireNotNull(response.loginId?.takeIf { it.isNotBlank() })
                val now = System.currentTimeMillis()
                if (response.type == "chatgptDeviceCode") {
                    val code = requireNotNull(response.userCode?.takeIf { it.isNotBlank() })
                    val url = requireNotNull(response.verificationUrl)
                    oauthBridgeServer.parseAndValidateOutboundAuthUrl(url)
                    CodexLoginFlowState.AwaitingDeviceCode(id, code, url, now)
                } else {
                    val payload = oauthBridgeServer.parseAndValidateOutboundAuthUrl(requireNotNull(response.authUrl))
                    CodexLoginFlowState.AwaitingBrowserOAuth(id, payload.authUrl, payload.expectedCallbackPort, now)
                }
            } catch (e: CancellationException) {
                flow.value = CodexLoginFlowState.Idle
                throw e
            } catch (_: Exception) {
                CodexLoginFlowState.CancelledOrFailed(false, "Could not start ChatGPT login")
            }
            flow.value
        }

    suspend fun replayManualOAuthCallback(rawCallbackUrl: String): OAuthBridgeServer.CallbackReplayResult {
        val state = flow.value as? CodexLoginFlowState.AwaitingBrowserOAuth ?: error("No pending browser login")
        val payload = oauthBridgeServer.parseAndValidateOutboundAuthUrl(state.authUrl)
        val result = oauthBridgeServer.replayManualCallbackUrl(rawCallbackUrl, state.expectedCallbackPort, payload.expectedState)
        return result.copy(message = if (result.success) "Callback delivered to Codex" else "Codex callback failed")
    }

    suspend fun onAccountLoginCompleted(notification: AccountLoginCompletedNotification): Boolean = authMutex.withLock {
        if (notification.loginId == null || notification.loginId != activeLoginId()) return@withLock false
        if (!notification.success) {
            flow.value = CodexLoginFlowState.CancelledOrFailed(false, "ChatGPT login failed")
            return@withLock false
        }
        val selected = if (flow.value is CodexLoginFlowState.AwaitingDeviceCode) CodexAuthMode.CHATGPT_DEVICE_CODE
            else CodexAuthMode.CHATGPT_OAUTH
        withContext(Dispatchers.IO) { selectAccount(selected) }
        flow.value = CodexLoginFlowState.Completed(selected, "Signed in to ChatGPT")
        true
    }

    suspend fun cancelActiveLogin(rpcAdapter: CodexAuthRpcAdapter): Boolean = authMutex.withLock {
        val id = activeLoginId() ?: return@withLock false
        flow.value = CodexLoginFlowState.CancelledOrFailed(true, "Login cancelled")
        rpcAdapter.cancelAccountLogin(id).isSuccess
    }

    suspend fun refreshAccountStatus(rpcAdapter: CodexAuthRpcAdapter, refreshToken: Boolean = false): CodexAuthStatus =
        authMutex.withLock {
            val response = rpcAdapter.readAccount(refreshToken).getOrNull() ?: return@withLock currentAuthStatus()
            val remote = response.account
            withContext(Dispatchers.IO) {
                synchronized(this@CodexAuthManager) {
                    // A proxy session need not have any app-server account.
                    if (activeLoginId() == null && mode != CodexAuthMode.THIRD_PARTY_PROXY &&
                        !(mode == CodexAuthMode.OPENAI_API_KEY && files.hasProxyConfig())
                    ) {
                        val selected = when (remote?.type) {
                            "chatgpt" -> if (mode == CodexAuthMode.CHATGPT_DEVICE_CODE) mode else CodexAuthMode.CHATGPT_OAUTH
                            "apiKey" -> CodexAuthMode.OPENAI_API_KEY
                            else -> CodexAuthMode.UNAUTHENTICATED
                        }
                        if (selected != mode) selectAccount(selected)
                        account = if (selected == CodexAuthMode.UNAUTHENTICATED) null else CodexAuthStatus(
                            selected, true, if (remote?.type == "apiKey") "OpenAI API key" else "ChatGPT",
                            remote?.email, remote?.planType,
                        )
                    }
                    currentAuthStatus()
                }
            }
        }

    @Synchronized private fun selectAccount(selected: CodexAuthMode, officialKey: String? = null) {
        val keys = storedKeys()
        persist(selected, officialKey, null)
        localBearerProxy.stop()
        files.sync(null, null, DEFAULT_WIRE_API, keys + storedKeys())
    }

    private fun persist(selected: CodexAuthMode, key: String?, config: ThirdPartyApiConfig?) {
        val committed = secretStore.persistCodexAuthState(
            selected.name,
            key.takeIf { selected == CodexAuthMode.OPENAI_API_KEY },
            key.takeIf { selected == CodexAuthMode.THIRD_PARTY_PROXY },
            config,
        )
        if (!committed) throw IOException("Could not persist Codex credentials")
        account = null
    }

    suspend fun configureOfficialOpenAiApiKey(
        apiKey: String,
        useLocalProxy: Boolean = true,
        rpcAdapter: CodexAuthRpcAdapter? = null,
    ): CodexAuthStatus = withContext(Dispatchers.IO) {
        authMutex.withLock {
            check(activeLoginId() == null) { "Cancel the current Codex login first" }
            val key = LocalBearerInjectionProxy.validatedKey(apiKey)
            if (useLocalProxy) {
                configureLocal(key, null)
            } else {
                val rpc = requireNotNull(rpcAdapter) { "Remote login requires a Codex RPC adapter" }
                val accepted = try {
                    rpc.startAccountLogin(LoginAccountParams.apiKey(key)).getOrThrow().type == "apiKey"
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                }
                if (!accepted) throw ApiKeyValidationException("Codex rejected the API key")
                selectAccount(CodexAuthMode.OPENAI_API_KEY, key)
            }
            completedStatus()
        }
    }

    suspend fun configureThirdPartyProvider(
        config: ThirdPartyApiConfig,
        apiKey: String,
        verifyConnection: Boolean = true,
    ): CodexAuthStatus = withContext(Dispatchers.IO) {
        authMutex.withLock {
            check(activeLoginId() == null) { "Cancel the current Codex login first" }
            require(config.protocol == ThirdPartyProtocol.OPENAI_COMPATIBLE) { "Expected an OpenAI-compatible provider" }
            val base = LocalBearerInjectionProxy.normalizeBaseUrl(config.baseUrl)
            val key = LocalBearerInjectionProxy.validatedKey(apiKey)
            CodexAuthFiles.quoted(config.modelId)
            CodexAuthFiles.checkPublic(config.modelId, listOf(key))
            if (verifyConnection) localBearerProxy.verifyUpstreamConnectivity(base, key, secretStore.httpProxyUrl)
            configureLocal(key, config.copy(baseUrl = base, modelId = config.modelId.trim()))
            completedStatus()
        }
    }

    private fun completedStatus(): CodexAuthStatus = currentAuthStatus().also {
        flow.value = CodexLoginFlowState.Completed(it.mode, it.summary)
    }

    @Synchronized private fun configureLocal(key: String, config: ThirdPartyApiConfig?) {
        val keys = storedKeys() + key
        val selected = if (config == null) CodexAuthMode.OPENAI_API_KEY else CodexAuthMode.THIRD_PARTY_PROXY
        persist(selected, key, config)
        localBearerProxy.stop()
        startProxy(config, keys)
    }

    @Synchronized private fun keyFor(config: ThirdPartyApiConfig?) = when {
        config == null && mode == CodexAuthMode.OPENAI_API_KEY -> secretStore.codexOpenAiApiKey
        config != null && mode == CodexAuthMode.THIRD_PARTY_PROXY &&
            config == secretStore.codexThirdPartyApiConfig -> secretStore.codexThirdPartyApiKey
        else -> null
    }

    private fun startProxy(config: ThirdPartyApiConfig?, keys: List<String> = storedKeys()): EffectiveCodexSessionEnv {
        val base = config?.baseUrl ?: OPENAI_BASE_URL
        val endpoint = localBearerProxy.ensureStarted(
            upstreamBaseUrlProvider = { base },
            apiKeyProvider = { keyFor(config) },
            httpProxyProvider = { secretStore.httpProxyUrl },
        )
        try {
            val env = EffectiveCodexSessionEnv(endpoint.bridgeToken, endpoint.baseUrl, config?.modelId)
            listOfNotNull(env.proxyBridgeToken, env.proxyBaseUrl, env.modelId).forEach { CodexAuthFiles.checkPublic(it, keys) }
            files.sync(endpoint.baseUrl, env.modelId, DEFAULT_WIRE_API, keys)
            return env
        } catch (e: Exception) {
            localBearerProxy.stop()
            throw e
        }
    }

    private fun storedKeys() = listOfNotNull(secretStore.codexOpenAiApiKey, secretStore.codexThirdPartyApiKey)

    @Synchronized fun syncConfigToml(
        proxyBaseUrl: String? = null,
        modelId: String? = null,
        wireApi: String = DEFAULT_WIRE_API,
    ) {
        check(!loggingOut || proxyBaseUrl == null) { "Codex logout in progress" }
        if (!loggingOut && proxyBaseUrl == null && wireApi == DEFAULT_WIRE_API && files.hasProxyConfig()) {
            resolveEffectiveSessionEnv()
            return
        }
        files.sync(proxyBaseUrl, modelId, wireApi, storedKeys())
    }

    @Synchronized fun resolveEffectiveSessionEnv(): EffectiveCodexSessionEnv {
        check(!loggingOut) { "Codex logout in progress" }
        val config = secretStore.codexThirdPartyApiConfig
        when (mode) {
            CodexAuthMode.THIRD_PARTY_PROXY -> {
                val key = secretStore.codexThirdPartyApiKey
                if (config != null && !key.isNullOrBlank()) return startProxy(config)
            }
            CodexAuthMode.OPENAI_API_KEY -> {
                val key = secretStore.codexOpenAiApiKey
                if (!key.isNullOrBlank() && files.hasProxyConfig()) return startProxy(null)
            }
            else -> Unit
        }
        localBearerProxy.stop()
        files.sync(null, null, DEFAULT_WIRE_API, storedKeys())
        return EffectiveCodexSessionEnv()
    }

    suspend fun logout(
        rpcAdapter: CodexAuthRpcAdapter? = null,
        stopActiveSession: suspend () -> Unit = {},
    ): CodexLogoutResult = authMutex.withLock {
        withContext(NonCancellable + Dispatchers.IO) {
            synchronized(this@CodexAuthManager) { loggingOut = true }
            try {
                purge(rpcAdapter, stopActiveSession)
            } finally {
                synchronized(this@CodexAuthManager) { loggingOut = false }
            }
        }
    }

    private suspend fun purge(rpc: CodexAuthRpcAdapter?, stopSession: suspend () -> Unit): CodexLogoutResult {
        val errors = mutableListOf<String>()
        val pending = activeLoginId()
        flow.value = CodexLoginFlowState.Idle
        if (pending != null && rpc != null) {
            runCatching { withTimeout(10_000) { rpc.cancelAccountLogin(pending).getOrThrow() } }
                .onFailure { errors.add("Unable to cancel Codex login") }
        }
        localBearerProxy.stop()
        suspend fun stop() {
            runCatching { withTimeout(10_000) { stopSession() } }.onFailure { errors.add("Unable to stop Codex session") }
        }
        // Engine-backed adapters share the session's transport, so logout must precede its teardown.
        val needsLiveSession = rpc?.logoutRequiresLiveSession == true
        if (!needsLiveSession) stop()
        val rpcSucceeded = rpc != null && runCatching { withTimeout(10_000) { rpc.logoutAccount().getOrThrow() } }.isSuccess
        if (needsLiveSession) stop()
        val remaining = runCatching { files.purgeCredentials(errors) }.getOrElse {
            errors.add("Unable to inspect Codex credentials")
            emptyList()
        }
        val configClean = runCatching {
            syncConfigToml()
            !files.hasProxyConfig()
        }.getOrElse { errors.add("Unable to reset Codex config"); false }
        runCatching { files.removeTerminalEnv() }
            .onFailure { errors.add("Unable to remove Codex terminal environment") }
        val secretsCleared = runCatching {
            secretStore.clearLocalCodexSecretsSynchronously() && storedKeys().isEmpty() &&
                secretStore.codexThirdPartyApiConfig == null &&
                secretStore.codexAuthModeName == CodexAuthMode.UNAUTHENTICATED.name
        }.getOrElse { false }
        if (!secretsCleared) errors.add("Unable to clear Codex secrets")
        synchronized(this) { account = null }
        return CodexLogoutResult(
            authFileDeleted = Files.notExists(paths.codexAuthFile.toPath(), NOFOLLOW_LINKS),
            remainingCredentialFiles = remaining,
            secretsCleared = secretsCleared,
            proxyStopped = localBearerProxy.currentEndpoint() == null,
            configCleaned = configClean,
            rpcLogoutAttempted = rpc != null,
            rpcLogoutSucceeded = rpcSucceeded,
            rpcLogoutSkipped = rpc == null,
            rpcLogoutMessage = if (rpc != null && !rpcSucceeded) "Codex RPC logout failed" else null,
            cleanupErrors = errors,
        )
    }

    companion object {
        const val DEFAULT_WIRE_API = "responses"
        const val OPENAI_BASE_URL = "https://api.openai.com/v1"
    }
}
