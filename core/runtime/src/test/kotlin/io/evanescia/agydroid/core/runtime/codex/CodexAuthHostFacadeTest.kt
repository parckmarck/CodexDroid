package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.engine.CodexTransportConnector
import io.evanescia.agydroid.core.codex.engine.ConnectedCodexTransport
import io.evanescia.agydroid.core.codex.protocol.AccountLoginCompletedNotification
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.runtime.InMemoryRuntimeSecretStore
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodexAuthHostFacadeTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val store = InMemoryRuntimeSecretStore(geminiApiKey = "agy-only")
    private val peer = AccountPeer()

    private class AccountPeer : JsonRpcFrameTransport {
        private val input = Channel<String>(Channel.UNLIMITED)
        val methods = mutableListOf<String>()
        var verificationUrl = "https://auth.example/device"
        var apiKey: String? = null
        @Volatile override var isClosed = false

        override suspend fun readNextFrame() = input.receiveCatching().getOrNull()
        override fun recentDiagnosticTail() = ""
        override fun close() {
            isClosed = true
            input.close()
        }

        suspend fun complete(id: String) {
            input.send("""{"method":"account/login/completed","params":{"loginId":"$id","success":true}}""")
        }

        override suspend fun writeFrame(jsonPayload: String) {
            val frame = CodexJson.parseToJsonElement(jsonPayload).jsonObject
            val method = frame.getValue("method").jsonPrimitive.content
            methods += method
            val result = when (method) {
                "initialize" -> """{"userAgent":"test"}"""
                "initialized" -> return
                "model/list" -> """{"data":[{"id":"live-model","model":"live-model"}]}"""
                "account/rateLimits/read" -> """{"rateLimits":{}}"""
                "account/login/start" -> {
                    val params = frame.getValue("params").jsonObject
                    when (params.getValue("type").jsonPrimitive.content) {
                        "chatgptDeviceCode" -> """{"type":"chatgptDeviceCode","loginId":"device","userCode":"ABCD-1234","verificationUrl":"$verificationUrl"}"""
                        "chatgpt" -> """{"type":"chatgpt","loginId":"browser","authUrl":"https://auth.example/login?redirect_uri=http%3A%2F%2Flocalhost%3A1455%2Fcallback"}"""
                        "apiKey" -> {
                            apiKey = params.getValue("apiKey").jsonPrimitive.content
                            """{"type":"apiKey"}"""
                        }
                        else -> error("Unexpected login type")
                    }
                }
                "account/read" -> """{"account":{"type":"chatgpt","email":"example@example.org"}}"""
                "account/login/cancel", "account/logout" -> "{}"
                else -> error("Unexpected RPC: $method")
            }
            input.send("""{"id":${frame["id"]},"result":$result}""")
        }
    }

    private fun localEngine(manager: CodexAuthManager) = CodexAppServerEngine(
        EngineKind.CODEX_LOCAL,
        CodexTransportConnector { path, endpoint ->
            assertEquals("/local", path)
            assertNull(endpoint)
            ConnectedCodexTransport(peer)
        },
        store,
        onAccountLoginCompleted = { manager.onAccountLoginCompleted(it) },
    )

    @Test fun localLoginSupportsBrowserAndDeviceCodeBeforeChatAndLogsOutBeforeDisconnect() = runBlocking {
        val manager = CodexAuthManager(paths, store)
        val engine = localEngine(manager)
        val auth = CodexLocalAuthHostFacade(manager, engine, store) { "/local" }
        try {
            auth.startOAuthLogin(AuthMode.CHATGPT_OAUTH)
            val browser = auth.loginFlowState.value as OAuthLoginFlowState.AwaitingBrowserCallback
            assertEquals(1455, browser.expectedCallbackPort)
            auth.cancelActiveOAuthLogin()
            assertTrue((auth.loginFlowState.value as OAuthLoginFlowState.CancelledOrFailed).cancelledByUser)
            auth.startOAuthLogin(AuthMode.CHATGPT_DEVICE_CODE)
            val device = auth.loginFlowState.value as OAuthLoginFlowState.AwaitingDeviceCode
            val raw = manager.loginFlowState.value as CodexLoginFlowState.AwaitingDeviceCode
            assertEquals(raw.startedAtEpochMs + 15L * 60_000L, device.deadlineAtEpochMs)
            assertEquals("ABCD-1234", device.userCode)
            peer.complete("device")
            withTimeout(5_000) { auth.loginFlowState.first { it is OAuthLoginFlowState.Completed } }
            assertEquals(AuthMode.CHATGPT_DEVICE_CODE, auth.refreshAccountStatus().mode)
            assertEquals(listOf("live-model"), CodexModelHostFacade(engine, store).queryAvailableModels())
            assertEquals(1, peer.methods.count { it == "initialize" })
            assertTrue(auth.logoutDetailed().fullySucceeded)
            assertEquals("account/logout", peer.methods.last())
            assertTrue(peer.isClosed)
            assertFalse("thread/start" in peer.methods)
            assertFalse(auth.currentAuthStatus().isAuthenticated)
            assertEquals("agy-only", store.geminiApiKey)
        } finally {
            engine.disconnect("done")
        }
    }

    @Test fun localKeysUseTheTransparentProxyAndOnlyReuseTheCodexProviderKey() = runBlocking {
        val manager = CodexAuthManager(paths, store)
        val engine = localEngine(manager)
        val auth = CodexLocalAuthHostFacade(manager, engine, store) { "/local" }
        store.thirdPartyApiKey = "agy-third-party"
        try {
            assertFalse(auth.supportsOnlineApiKeyVerification)
            assertTrue(auth.thirdPartyPresets.isNotEmpty())
            assertTrue(auth.thirdPartyPresets.all { it.protocol == ThirdPartyProtocol.OPENAI_COMPATIBLE })
            engine.ensureRpcInitialized("/local").getOrThrow()
            assertEquals(AuthMode.OPENAI_API_KEY, auth.configureApiKey("sk-local-official").mode)
            assertTrue(peer.isClosed)
            assertNull(peer.apiKey)
            assertNotNull(manager.localBearerProxy.currentEndpoint())
            assertEquals("sk-local-official", store.codexOpenAiApiKey)
            assertFalse(paths.codexConfigFile.readText().contains("sk-local-official"))
            val config = ThirdPartyApiConfig(baseUrl = "https://example.org/v1", modelId = "model-a")
            assertTrue(runCatching { auth.configureThirdPartyApi(config, null, false) }.isFailure)
            assertEquals(AuthMode.THIRD_PARTY_API, auth.configureThirdPartyApi(config, "sk-provider", false).mode)
            auth.configureThirdPartyApi(config.copy(modelId = "model-b"), null, false)
            assertEquals("model-b", auth.thirdPartyApiConfig?.modelId)
            assertEquals("sk-provider", store.codexThirdPartyApiKey)
            assertNull(store.codexOpenAiApiKey)
            assertTrue(auth.hasSavedThirdPartyApiKey)
            assertEquals("agy-third-party", store.thirdPartyApiKey)
            assertEquals("agy-only", store.geminiApiKey)
            assertFalse(paths.codexConfigFile.readText().contains("sk-provider"))
        } finally {
            manager.localBearerProxy.stop()
            engine.disconnect("done")
        }
    }

    @Test fun remoteDeviceApiKeyAndLogoutLeaveLocalSecretsAndFilesUntouched() = runBlocking {
        store.codexAuthModeName = "THIRD_PARTY_PROXY"
        store.codexThirdPartyApiConfig = ThirdPartyApiConfig(modelId = "private")
        store.codexThirdPartyApiKey = "sk-local-provider"
        store.codexOpenAiApiKey = "sk-local"
        paths.codexHomeDir.mkdirs()
        paths.codexAuthFile.writeText("local credentials")
        paths.codexConfigFile.writeText("local settings")
        lateinit var auth: CodexRemoteAuthHostFacade
        val engine = CodexAppServerEngine(
            EngineKind.CODEX_REMOTE,
            CodexTransportConnector { path, endpoint ->
                assertEquals("/remote", path)
                assertEquals("capability", endpoint?.bearerToken)
                ConnectedCodexTransport(peer)
            },
            store,
            onAccountLoginCompleted = { auth.onAccountLoginCompleted(it) },
        )
        auth = CodexRemoteAuthHostFacade(engine)
        try {
            engine.configureEndpoint("wss://example.org", "capability", "/remote").getOrThrow()
            assertEquals(setOf(AuthMode.CHATGPT_DEVICE_CODE, AuthMode.OPENAI_API_KEY), auth.supportedModes)
            assertTrue(auth.thirdPartyPresets.isEmpty())
            assertFalse(auth.currentAuthStatus().isAuthenticated)
            assertFalse(auth.hasSavedThirdPartyApiKey)
            assertNull(auth.thirdPartyApiConfig)
            peer.verificationUrl = "http://insecure.example/"
            auth.startOAuthLogin(AuthMode.CHATGPT_DEVICE_CODE)
            assertTrue(auth.loginFlowState.value is OAuthLoginFlowState.CancelledOrFailed)
            peer.verificationUrl = "https://auth.example/device"
            auth.startOAuthLogin(AuthMode.CHATGPT_DEVICE_CODE)
            val device = auth.loginFlowState.value as OAuthLoginFlowState.AwaitingDeviceCode
            assertEquals(peer.verificationUrl, device.verificationUrl)
            assertEquals("ABCD-1234", device.userCode)
            auth.cancelActiveOAuthLogin()
            assertTrue("account/login/cancel" in peer.methods)
            assertTrue((auth.loginFlowState.value as OAuthLoginFlowState.CancelledOrFailed).cancelledByUser)
            auth.startOAuthLogin(AuthMode.CHATGPT_DEVICE_CODE)
            peer.complete("device")
            withTimeout(5_000) { auth.loginFlowState.first { it is OAuthLoginFlowState.Completed } }
            assertEquals(AuthMode.CHATGPT_DEVICE_CODE, auth.currentAuthStatus().mode)
            assertTrue(auth.refreshAccountStatus().summary.contains("example@example.org"))
            assertTrue(runCatching { auth.configureApiKey("invalid\nkey") }.isFailure)
            assertEquals(AuthMode.OPENAI_API_KEY, auth.configureApiKey(" sk-remote ").mode)
            assertEquals("sk-remote", peer.apiKey)
            assertEquals("sk-local", store.codexOpenAiApiKey)
            assertTrue(auth.logoutDetailed().fullySucceeded)
            assertFalse(auth.currentAuthStatus().isAuthenticated)
            assertEquals(1, peer.methods.count { it == "account/logout" })
            assertFalse("thread/start" in peer.methods)
            assertEquals("capability", store.codexRemoteBearerToken)
            auth.configureApiKey("sk-remote")
            auth.startOAuthLogin(AuthMode.CHATGPT_DEVICE_CODE)
            engine.configureEndpoint("wss://example.org", "replacement", "/remote").getOrThrow()
            auth.onAccountLoginCompleted(AccountLoginCompletedNotification("device", true))
            assertEquals(OAuthLoginFlowState.Idle, auth.loginFlowState.value)
            assertFalse(auth.currentAuthStatus().isAuthenticated)
            assertEquals("sk-local", store.codexOpenAiApiKey)
            assertEquals("THIRD_PARTY_PROXY", store.codexAuthModeName)
            assertEquals("private", store.codexThirdPartyApiConfig?.modelId)
            assertEquals("sk-local-provider", store.codexThirdPartyApiKey)
            assertEquals("local credentials", paths.codexAuthFile.readText())
            assertEquals("local settings", paths.codexConfigFile.readText())
        } finally {
            engine.disconnect("done")
        }
    }
}
