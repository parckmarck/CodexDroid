package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.protocol.GetAccountResponse
import io.evanescia.agydroid.core.codex.protocol.LoginAccountParams
import io.evanescia.agydroid.core.codex.protocol.LoginAccountResponse

const val CODEX_LOGIN_WINDOW_MS = 15L * 60_000L

fun validatedCodexApiKey(key: String): String = key.trim().also {
    require(it.isNotEmpty() && it.all { c -> c.code in 33..126 }) { "Invalid API key" }
}

interface CodexAuthRpcAdapter {
    val logoutRequiresLiveSession: Boolean get() = false
    suspend fun readAccount(refreshToken: Boolean = false): Result<GetAccountResponse>
    suspend fun startAccountLogin(params: LoginAccountParams): Result<LoginAccountResponse>
    suspend fun cancelAccountLogin(loginId: String): Result<Unit>
    suspend fun logoutAccount(): Result<Unit>

    companion object {
        fun fromEngine(engine: CodexAppServerEngine): CodexAuthRpcAdapter = object : CodexAuthRpcAdapter {
            override val logoutRequiresLiveSession = true
            override suspend fun readAccount(refreshToken: Boolean) = engine.readAccount(refreshToken)
            override suspend fun startAccountLogin(params: LoginAccountParams) = engine.startAccountLogin(params)
            override suspend fun cancelAccountLogin(loginId: String) = engine.cancelAccountLogin(loginId)
            override suspend fun logoutAccount() = engine.logoutAccount()
        }
    }
}

enum class CodexAuthMode { UNAUTHENTICATED, CHATGPT_DEVICE_CODE, CHATGPT_OAUTH, OPENAI_API_KEY, THIRD_PARTY_PROXY }
