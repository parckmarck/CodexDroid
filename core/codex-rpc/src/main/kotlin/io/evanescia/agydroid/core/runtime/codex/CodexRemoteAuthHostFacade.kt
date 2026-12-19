package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.facade.AuthHostFacade
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.AuthStatus
import io.evanescia.agydroid.core.agent.facade.CallbackReplayResult
import io.evanescia.agydroid.core.agent.facade.LogoutResult
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.protocol.AccountLoginCompletedNotification
import io.evanescia.agydroid.core.codex.protocol.LoginAccountParams
import io.evanescia.agydroid.core.runtime.MappedStateFlow
import io.evanescia.agydroid.core.runtime.OutboundAuthUrl
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProviderPreset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Only the remote app-server owns these credentials. The capability bearer is a separate transport credential. */
class CodexRemoteAuthHostFacade(private val remoteEngine: CodexAppServerEngine) : AuthHostFacade {
    private class Account(
        val status: AuthStatus,
        val login: OAuthLoginFlowState = OAuthLoginFlowState.Idle,
        val pendingId: String? = null,
    )

    private val rpc = CodexAuthRpcAdapter.fromEngine(remoteEngine)
    private val mutex = Mutex()
    private val signedOut = AuthStatus(AuthMode.UNAUTHENTICATED, false, "远程 Codex 未登录")
    private val account = MutableStateFlow(Account(signedOut))

    init {
        require(remoteEngine.kind == EngineKind.CODEX_REMOTE)
        // Endpoint changes cannot wait on the auth mutex: a login may itself be waiting for the link.
        // Replacing this snapshot also prevents a late RPC reply from committing to the new account.
        remoteEngine.onRemoteEndpointChanged = { account.value = Account(signedOut) }
    }

    override val loginFlowState: StateFlow<OAuthLoginFlowState> = MappedStateFlow(account) { it.login }
    override val supportedModes = setOf(AuthMode.CHATGPT_DEVICE_CODE, AuthMode.OPENAI_API_KEY)
    override val apiKeyLabel = "远程 Codex OpenAI API Key"
    override val supportsOnlineApiKeyVerification = false
    override val thirdPartyPresets = emptyList<ThirdPartyProviderPreset>()
    override val thirdPartyApiConfig: ThirdPartyApiConfig? = null
    override val hasSavedThirdPartyApiKey = false

    override fun currentAuthStatus() = account.value.status
    override fun hasSavedOAuthCredentials() = false
    override suspend fun switchToSavedOAuth() = refreshAccountStatus()
    override fun markBrowserLaunched() = Unit
    override suspend fun onHostActivityResumed() = Unit
    override suspend fun replayManualCallbackUrl(rawPastedUrl: String) =
        CallbackReplayResult(false, "远程设备码登录无需回调地址。")

    private suspend fun initialize(expected: Account) {
        remoteEngine.ensureRpcInitialized().getOrThrow()
        check(account.value === expected) { "远程连接已变更" }
    }

    override suspend fun startOAuthLogin(mode: AuthMode): Unit = mutex.withLock {
        require(mode == AuthMode.CHATGPT_DEVICE_CODE)
        val previous = account.value
        check(previous.pendingId == null) { "请先取消当前登录" }
        val starting = Account(previous.status, OAuthLoginFlowState.StartingProcess("正在获取 ChatGPT 设备码"))
        check(account.compareAndSet(previous, starting))
        try {
            initialize(starting)
            val reply = rpc.startAccountLogin(LoginAccountParams.chatgptDeviceCode()).getOrThrow()
            check(reply.type == "chatgptDeviceCode")
            val id = requireNotNull(reply.loginId?.takeIf { it.isNotBlank() })
            val code = requireNotNull(reply.userCode?.takeIf { it.isNotBlank() })
            val verified = OutboundAuthUrl(requireNotNull(reply.verificationUrl))
            val waiting = OAuthLoginFlowState.AwaitingDeviceCode(
                verified.url, code, System.currentTimeMillis() + CODEX_LOGIN_WINDOW_MS,
            )
            account.compareAndSet(starting, Account(previous.status, waiting, id))
        } catch (e: CancellationException) {
            account.compareAndSet(starting, Account(previous.status))
            throw e
        } catch (_: Exception) {
            val failed = OAuthLoginFlowState.CancelledOrFailed(false, false, "无法获取远程 ChatGPT 设备码")
            account.compareAndSet(starting, Account(previous.status, failed))
        }
        Unit
    }

    suspend fun onAccountLoginCompleted(notification: AccountLoginCompletedNotification) = mutex.withLock {
        val previous = account.value
        if (previous.pendingId == null || notification.loginId != previous.pendingId) return@withLock
        if (notification.success) {
            complete(previous, AuthMode.CHATGPT_DEVICE_CODE, "远程 ChatGPT 已登录")
        } else {
            val failed = OAuthLoginFlowState.CancelledOrFailed(false, false, "远程 ChatGPT 登录失败")
            account.compareAndSet(previous, Account(previous.status, failed))
        }
        Unit
    }

    private fun complete(previous: Account, mode: AuthMode, summary: String): AuthStatus {
        val status = AuthStatus(mode, true, summary)
        check(account.compareAndSet(previous, Account(status, OAuthLoginFlowState.Completed(mode, summary))))
        return status
    }

    override suspend fun cancelActiveOAuthLogin() = mutex.withLock {
        val previous = account.value
        val id = previous.pendingId ?: return@withLock
        val cancelled = OAuthLoginFlowState.CancelledOrFailed(false, true, "已取消远程登录")
        if (account.compareAndSet(previous, Account(previous.status, cancelled))) rpc.cancelAccountLogin(id)
        Unit
    }

    override suspend fun configureApiKey(rawApiKey: String, verifyConnectivity: Boolean): AuthStatus = mutex.withLock {
        val previous = account.value
        check(previous.pendingId == null) { "请先取消当前登录" }
        val key = validatedCodexApiKey(rawApiKey)
        initialize(previous)
        val result = rpc.startAccountLogin(LoginAccountParams.apiKey(key)).getOrThrow()
        check(result.type == "apiKey") { "远程 Codex 未确认 API Key 登录" }
        complete(previous, AuthMode.OPENAI_API_KEY, "远程 OpenAI API Key 已配置")
    }

    override suspend fun configureThirdPartyApi(
        config: ThirdPartyApiConfig,
        rawApiKey: String?,
        verifyConnectivity: Boolean,
    ): AuthStatus = throw UnsupportedOperationException("请在远程主机配置第三方提供商")

    override suspend fun refreshAccountStatus(): AuthStatus = mutex.withLock {
        val previous = account.value
        initialize(previous)
        val current = rpc.readAccount().getOrThrow().account
        val status = when (current?.type) {
            "chatgpt" -> AuthStatus(AuthMode.CHATGPT_DEVICE_CODE, true,
                listOfNotNull("远程 ChatGPT", current.email, current.planType).joinToString(" · "))
            "apiKey" -> AuthStatus(AuthMode.OPENAI_API_KEY, true, "远程 OpenAI API Key")
            else -> signedOut
        }
        account.compareAndSet(previous, Account(status, previous.login, previous.pendingId))
        currentAuthStatus()
    }

    override suspend fun logoutDetailed(): LogoutResult = mutex.withLock {
        val previous = account.value
        val id = previous.pendingId
        val connected = remoteEngine.ensureRpcInitialized().isSuccess && account.value === previous
        if (connected && id != null) rpc.cancelAccountLogin(id)
        val success = connected && account.value === previous && rpc.logoutAccount().isSuccess
        account.compareAndSet(previous, Account(if (success) signedOut else previous.status))
        LogoutResult(success, success, if (success) "已退出远程 Codex 账号。" else "未能确认远程 Codex 登出。")
    }
}
