package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.codex.protocol.AccountLoginCompletedNotification
import io.evanescia.agydroid.core.codex.protocol.CodexAccount
import io.evanescia.agydroid.core.codex.protocol.GetAccountResponse
import io.evanescia.agydroid.core.codex.protocol.LoginAccountParams
import io.evanescia.agydroid.core.codex.protocol.LoginAccountResponse
import io.evanescia.agydroid.core.runtime.AgyAuthMode
import io.evanescia.agydroid.core.runtime.ApiKeyValidationException
import io.evanescia.agydroid.core.runtime.HostSecretStore
import io.evanescia.agydroid.core.runtime.InMemoryRuntimeSecretStore
import io.evanescia.agydroid.core.runtime.OAuthBridgeServer
import io.evanescia.agydroid.core.runtime.OkHttpProxyFactory
import io.evanescia.agydroid.core.runtime.ProotCommandBuilder
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit

class CodexAuthManagerTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val store = InMemoryRuntimeSecretStore(
        geminiApiKey = "agy-gemini",
        thirdPartyApiKey = "agy-third-party",
        thirdPartyApiConfig = ThirdPartyApiConfig(modelId = "agy-model"),
        preferredAuthMode = AgyAuthMode.THIRD_PARTY_API,
    )
    private val manager by lazy { CodexAuthManager(paths, store) }
    private val rpc = FakeRpc()
    private val key = "sk-private-codex-fixture"

    private class FakeRpc : CodexAuthRpcAdapter {
        var started: LoginAccountParams? = null
        var authUrl = "https://auth.example/authorize?state=expected"
        var account: CodexAccount? = null
        var loginFailure = false
        var logoutFailure = false
        var refreshed = false
        val events = mutableListOf<String>()

        override suspend fun readAccount(refreshToken: Boolean): Result<GetAccountResponse> {
            refreshed = refreshToken
            return Result.success(GetAccountResponse(account))
        }

        override suspend fun startAccountLogin(params: LoginAccountParams): Result<LoginAccountResponse> {
            started = params
            if (loginFailure) return Result.failure(IOException("upstream echoed ${params.apiKey}"))
            return Result.success(when (params.type) {
                "chatgptDeviceCode" -> LoginAccountResponse(
                    params.type, "device", userCode = "ABCD-1234", verificationUrl = "https://auth.example/device",
                )
                "chatgpt" -> LoginAccountResponse(params.type, "browser", authUrl = authUrl)
                "apiKey" -> LoginAccountResponse(params.type)
                else -> error("unexpected login")
            })
        }

        override suspend fun cancelAccountLogin(loginId: String): Result<Unit> {
            events.add("cancel:$loginId")
            return Result.success(Unit)
        }

        override suspend fun logoutAccount(): Result<Unit> {
            events.add("logout")
            return if (logoutFailure) Result.failure(IOException("Bearer secret")) else Result.success(Unit)
        }
    }

    @After fun stop() = manager.localBearerProxy.stop()

    private fun assertAgyUnchanged() {
        assertEquals("agy-gemini", store.geminiApiKey)
        assertEquals("agy-third-party", store.thirdPartyApiKey)
        assertEquals("agy-model", store.thirdPartyApiConfig?.modelId)
        assertEquals("THIRD_PARTY_API", store.preferredAuthModeName)
    }

    private fun assertNoKeyInRuntime(env: EffectiveCodexSessionEnv) {
        val invocation = ProotCommandBuilder(paths).buildCodexAppServerCommand(proxyBridgeToken = env.proxyBridgeToken)
        assertEquals(env.proxyBridgeToken, invocation.environment["CODEXDROID_PROXY_TOKEN"])
        val terminal = ProotCommandBuilder(paths).buildShellSessionCommand(codexEnv = env)
        assertEquals(env.proxyBridgeToken, terminal.environment["CODEXDROID_PROXY_TOKEN"])
        assertEquals(env.proxyBaseUrl, terminal.environment["CODEXDROID_PROXY_URL"])
        assertTrue(terminal.command.none { env.proxyBridgeToken != null && it.contains(env.proxyBridgeToken) })
        assertFalse(paths.codexDynamicCliEnvFile.exists())
        val outputs = listOf(env.toString(), paths.codexConfigFile.readText(),
            if (paths.codexAuthFile.exists()) paths.codexAuthFile.readText() else "") +
            invocation.command + invocation.environment.values + terminal.command + terminal.environment.values
        assertTrue(outputs.none { key in it || "sk-" in it })
        assertFalse(paths.codexConfigFile.readText().contains(env.proxyBridgeToken ?: "not-a-token"))
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(paths.codexConfigFile.toPath())))
    }

    @Test fun deviceLoginIgnoresStaleNotificationsRefreshesAccountAndCancels() = runBlocking {
        val pending = manager.startChatGptDeviceCodeLogin(rpc) as CodexLoginFlowState.AwaitingDeviceCode
        assertEquals(LoginAccountParams.chatgptDeviceCode(), rpc.started)
        assertEquals("device", pending.loginId)
        assertEquals("ABCD-1234", pending.userCode)
        assertEquals("https://auth.example/device", pending.verificationUrl)
        assertFalse(pending.toString().contains(pending.userCode))
        assertNull(manager.localBearerProxy.currentEndpoint())
        for (id in listOf(null, "old")) {
            assertFalse(manager.onAccountLoginCompleted(AccountLoginCompletedNotification(id, true)))
            assertEquals(pending, manager.loginFlowState.value)
        }
        assertTrue(manager.onAccountLoginCompleted(AccountLoginCompletedNotification("device", true)))
        assertEquals("CHATGPT_DEVICE_CODE", store.codexAuthModeName)
        assertTrue(manager.loginFlowState.value is CodexLoginFlowState.Completed)
        rpc.account = CodexAccount("chatgpt", "a@example.com", "plus")
        val status = manager.refreshAccountStatus(rpc, refreshToken = true)
        assertTrue(rpc.refreshed)
        assertTrue(status.isAuthenticated)
        assertEquals(CodexAuthMode.CHATGPT_DEVICE_CODE, status.mode)
        assertEquals("a@example.com", status.accountEmail)
        assertEquals("plus", status.planType)
        manager.startChatGptDeviceCodeLogin(rpc)
        assertTrue(manager.cancelActiveLogin(rpc))
        assertEquals(listOf("cancel:device"), rpc.events)
        assertTrue((manager.loginFlowState.value as CodexLoginFlowState.CancelledOrFailed).cancelledByUser)
        assertFalse(manager.onAccountLoginCompleted(AccountLoginCompletedNotification("device", true)))
        assertAgyUnchanged()
    }

    @Test fun failedLoginAndMissingRedirectNeverPermitUnboundCallbackReplay() {
        val browser = runBlocking { manager.startChatGptBrowserOAuthLogin(rpc) } as CodexLoginFlowState.AwaitingBrowserOAuth
        assertNull(browser.expectedCallbackPort)
        assertFalse(browser.toString().contains("state=expected"))
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { manager.replayManualOAuthCallback("http://127.0.0.1:8123/?code=x&state=expected") }
        }
        assertFalse(runBlocking {
            manager.onAccountLoginCompleted(AccountLoginCompletedNotification("browser", false, "Bearer $key"))
        })
        val failed = manager.loginFlowState.value as CodexLoginFlowState.CancelledOrFailed
        assertFalse(failed.cancelledByUser)
        assertFalse(failed.message.contains(key))
        assertFalse(manager.currentAuthStatus().isAuthenticated)
    }

    @Test fun browserOAuthReplaysOnlyMatchingStateAndLoopbackPort() {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setBody("done"))
            rpc.authUrl += "&redirect_uri=http%3A%2F%2Flocalhost%3A${server.port}%2Fauth%2Fcallback"
            val pending = runBlocking { manager.startChatGptBrowserOAuthLogin(rpc) } as CodexLoginFlowState.AwaitingBrowserOAuth
            assertEquals(LoginAccountParams.chatgpt(), rpc.started)
            assertEquals(server.port, pending.expectedCallbackPort)
            val callback = "http://localhost:${server.port}/auth/callback?code=ok&state=expected"
            for (bad in listOf(callback.replace("expected", "bad"), callback.replace(":${server.port}", ":1"))) {
                assertThrows(IllegalArgumentException::class.java) { runBlocking { manager.replayManualOAuthCallback(bad) } }
            }
            assertEquals(0, server.requestCount)
            assertTrue(runBlocking { manager.replayManualOAuthCallback(callback) }.success)
            assertEquals("/auth/callback?code=ok&state=expected", server.takeRequest(2, TimeUnit.SECONDS)!!.path)
            assertTrue(runBlocking { manager.onAccountLoginCompleted(AccountLoginCompletedNotification("browser", true)) })
            assertEquals(CodexAuthMode.CHATGPT_OAUTH, manager.currentAuthStatus().mode)
            assertAgyUnchanged()
        }
    }

    @Test fun callbackUsesDirectLoopbackAndCannotBeReplayedAfterCancellation() {
        val requests = mutableListOf<String>()
        val client = OkHttpProxyFactory.buildLoopbackDirectClient().newBuilder().addInterceptor { chain ->
            requests.add(chain.request().url.toString())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("done".toResponseBody()).build()
        }.build()
        val auth = CodexAuthManager(paths, store, oauthBridgeServer = OAuthBridgeServer(client))
        rpc.authUrl += "&redirect_uri=http%3A%2F%2Flocalhost%3A1455%2Fauth%2Fcallback"
        val url = "http://localhost:1455/auth/callback?code=private&state=expected"
        runBlocking { auth.startChatGptBrowserOAuthLogin(rpc) }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { auth.replayManualOAuthCallback(url.replace("expected", "wrong")) }
        }
        val result = runBlocking { auth.replayManualOAuthCallback(url) }
        assertTrue(result.success)
        assertFalse(result.message.contains("private"))
        assertTrue(runBlocking { auth.cancelActiveLogin(rpc) })
        assertThrows(IllegalStateException::class.java) { runBlocking { auth.replayManualOAuthCallback(url) } }
        assertEquals(listOf(url.replace("localhost", "127.0.0.1")), requests)
    }

    @Test fun officialRemoteLoginUsesRpcAndDoesNotStartLocalProxyOrWriteAuthJson() {
        rpc.loginFailure = true
        val error = assertThrows(ApiKeyValidationException::class.java) {
            runBlocking { manager.configureOfficialOpenAiApiKey(key, useLocalProxy = false, rpcAdapter = rpc) }
        }
        assertFalse(error.toString().contains(key))
        assertNull(store.codexOpenAiApiKey)
        rpc.loginFailure = false
        val status = runBlocking { manager.configureOfficialOpenAiApiKey(key, useLocalProxy = false, rpcAdapter = rpc) }
        assertEquals(CodexAuthMode.OPENAI_API_KEY, status.mode)
        assertEquals(LoginAccountParams.apiKey(key), rpc.started)
        assertEquals(key, store.codexOpenAiApiKey)
        assertNull(manager.localBearerProxy.currentEndpoint())
        assertFalse(paths.codexAuthFile.exists())
        val env = manager.resolveEffectiveSessionEnv()
        assertNull(env.proxyBridgeToken)
        assertNoKeyInRuntime(env)
        assertAgyUnchanged()
    }

    @Test fun officialLocalKeyNeverReachesRpcAndSwitchingToChatGptRevokesTheProxy() = runBlocking {
        manager.configureOfficialOpenAiApiKey(key, rpcAdapter = rpc)
        assertNull(rpc.started)
        assertEquals(key, store.codexOpenAiApiKey)
        val env = manager.resolveEffectiveSessionEnv()
        assertNotEquals(null, env.proxyBridgeToken)
        assertEquals(manager.localBearerProxy.currentEndpoint()!!.baseUrl, env.proxyBaseUrl)
        assertNoKeyInRuntime(env)
        assertTrue(paths.codexConfigFile.readText().contains("wire_api = \"responses\""))
        manager.startChatGptDeviceCodeLogin(rpc)
        manager.onAccountLoginCompleted(AccountLoginCompletedNotification("device", true))
        assertNull(manager.localBearerProxy.currentEndpoint())
        assertNull(store.codexOpenAiApiKey)
        assertFalse(paths.codexConfigFile.readText().contains("codexdroid_proxy"))
        assertAgyUnchanged()
    }

    @Test fun thirdPartyVerificationWritesResponsesConfigAndOnlyPassesAnEphemeralTokenToProot() {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val config = ThirdPartyApiConfig(baseUrl = "http://127.0.0.1:${server.port}/v1", modelId = "example-model")
            server.enqueue(MockResponse().setResponseCode(401))
            assertThrows(ApiKeyValidationException::class.java) {
                runBlocking { manager.configureThirdPartyProvider(config, key) }
            }
            assertNull(store.codexThirdPartyApiKey)
            assertNull(manager.localBearerProxy.currentEndpoint())
            server.enqueue(MockResponse().setResponseCode(404))
            assertThrows(ApiKeyValidationException::class.java) {
                runBlocking { manager.configureThirdPartyProvider(config, key) }
            }
            server.enqueue(MockResponse().setResponseCode(200))
            val status = runBlocking { manager.configureThirdPartyProvider(config, key, verifyConnection = true) }
            assertEquals(CodexAuthMode.THIRD_PARTY_PROXY, status.mode)
            assertEquals(config, store.codexThirdPartyApiConfig)
            assertEquals(key, store.codexThirdPartyApiKey)
            assertNull(store.codexOpenAiApiKey)
            val env = manager.resolveEffectiveSessionEnv()
            assertEquals(config.modelId, env.modelId)
            assertEquals(manager.localBearerProxy.currentEndpoint()!!.bridgeToken, env.proxyBridgeToken)
            assertFalse(env.toString().contains(env.proxyBridgeToken!!))
            assertNoKeyInRuntime(env)
            val toml = paths.codexConfigFile.readText()
            assertTrue(toml.contains("base_url = \"${env.proxyBaseUrl}\""))
            assertTrue(toml.contains("model = \"example-model\""))
            assertTrue(toml.contains("env_key = \"CODEXDROID_PROXY_TOKEN\""))
            assertTrue(toml.contains("wire_api = \"responses\""))
            val legacy = toml.replace("wire_api = \"responses\"", "wire_api = \"chat\"")
            paths.codexConfigFile.writeText(legacy)
            manager.syncConfigToml()
            assertEquals(toml, paths.codexConfigFile.readText())
            val restored = CodexAuthManager(paths, store)
            try {
                paths.codexConfigFile.writeText(legacy)
                assertNoKeyInRuntime(restored.resolveEffectiveSessionEnv())
                assertTrue(paths.codexConfigFile.readText().contains("wire_api = \"responses\""))
            } finally {
                restored.localBearerProxy.stop()
            }
            assertFalse(toml.contains(config.baseUrl))
            assertAgyUnchanged()
            val result = runBlocking { manager.logout(rpc) { assertNull(manager.localBearerProxy.currentEndpoint()) } }
            assertTrue(result.fullySucceeded)
            assertNull(manager.localBearerProxy.currentEndpoint())
            assertAgyUnchanged()
        }
    }

    @Test fun legacyProxyMigratesOnSyncWithoutLosingProjectTrust() {
        paths.codexHomeDir.mkdirs()
        paths.codexConfigFile.writeText("""
            [model_providers.codexdroid_proxy]
            wire_api = "chat"
            [projects."/work"]
            trust_level = "trusted"
        """.trimIndent())
        manager.syncConfigToml("http://127.0.0.1:8222", "demo")
        val text = paths.codexConfigFile.readText()
        assertFalse("wire_api = \"chat\"" in text)
        assertTrue("wire_api = \"responses\"" in text)
        assertTrue("trust_level = \"trusted\"" in text)
    }

    @Test fun failedProviderSwitchKeepsPreviousConfigAndCredentials() = runBlocking {
        val config = ThirdPartyApiConfig(modelId = "first")
        store.persistCodexAuthState("THIRD_PARTY_PROXY", null, key, config)
        manager.syncConfigToml("http://127.0.0.1:8222", config.modelId)
        val toml = paths.codexConfigFile.readText()
        val failing = object : HostSecretStore by store {
            override fun persistCodexAuthState(
                modeName: String, openAiApiKey: String?, thirdPartyApiKey: String?, thirdPartyApiConfig: ThirdPartyApiConfig?,
            ) = false
        }
        val auth = CodexAuthManager(paths, failing, manager.localBearerProxy)
        val failure = runCatching {
            auth.configureThirdPartyProvider(config.copy(baseUrl = "https://second.test", modelId = "second"), "other-key", false)
        }.exceptionOrNull()
        assertTrue(failure is IOException)
        assertNull(manager.localBearerProxy.currentEndpoint())
        assertEquals(toml, paths.codexConfigFile.readText())
        assertEquals(config, store.codexThirdPartyApiConfig)
        assertEquals(key, store.codexThirdPartyApiKey)
    }

    @Test fun tomlEscapesModelAndRejectsControlsCredentialsAndUnsafeProviders() {
        val url = "http://127.0.0.1:8222"
        store.codexOpenAiApiKey = key
        manager.syncConfigToml(url, "demo\"\\name")
        val expected = """
            sandbox_mode = "danger-full-access"
            approval_policy = "on-request"
            model_provider = "codexdroid_proxy"
            model = "demo\"\\name"

            [model_providers.codexdroid_proxy]
            name = "CodexDroid"
            base_url = "http://127.0.0.1:8222"
            env_key = "CODEXDROID_PROXY_TOKEN"
            wire_api = "responses"
        """.trimIndent() + "\n"
        assertEquals(expected, paths.codexConfigFile.readText())
        for (model in listOf("a\nbad=true", "a\r", "a\u0000b", "a\tb", key, "codexdroid-bridge-" + "0".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { manager.syncConfigToml(url, model) }
            assertEquals(expected, paths.codexConfigFile.readText())
        }
        assertThrows(IllegalArgumentException::class.java) { manager.syncConfigToml(url, "example", wireApi = "chat") }
        assertEquals(expected, paths.codexConfigFile.readText())
        for (config in listOf(ThirdPartyApiConfig(protocol = ThirdPartyProtocol.GEMINI_COMPATIBLE),
            ThirdPartyApiConfig(modelId = ""), ThirdPartyApiConfig(baseUrl = "http://example.com"),
            ThirdPartyApiConfig(modelId = "x\nfoo = true"))) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { manager.configureThirdPartyProvider(config, key, verifyConnection = false) }
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { manager.configureThirdPartyProvider(ThirdPartyApiConfig(), " ", verifyConnection = false) }
        }
        assertNull(manager.localBearerProxy.currentEndpoint())
    }

    @Test fun logoutCancelsPendingLoginPurgesCredentialsAndPreservesWorkspaceSessionsAndAgy() = runBlocking {
        store.codexRemoteBearerToken = "remote"
        store.codexOpenAiApiKey = key
        store.codexThirdPartyApiKey = "provider-secret"
        store.codexThirdPartyApiConfig = ThirdPartyApiConfig()
        store.codexAuthModeName = "THIRD_PARTY_PROXY"
        manager.syncConfigToml("http://127.0.0.1:8888", "model")
        paths.codexConfigFile.appendText("\n[model_providers.codexdroid_proxy.http_headers]\nAuthorization = \"private\"\n")
        paths.codexConfigFile.appendText("\n[projects.\"/work\"]\ntrust_level = \"trusted\"\n")
        paths.codexConfigFile.appendText("old_api_key = \"$key\"\n")
        val credentials = listOf(paths.codexAuthFile, paths.codexHomeDir.resolve("auth-old.json.bak"),
            paths.codexHomeDir.resolve("private/credentials.json"), paths.codexHomeDir.resolve("oauth_tokens.json"),
            paths.codexDynamicCliEnvFile)
        val preserved = listOf(paths.codexHomeDir.resolve("sessions/auth-session.jsonl"),
            paths.codexHomeDir.resolve("workspace/auth.json"), paths.defaultWorkspaceDir.resolve("credentials.json"))
        (credentials + preserved).forEach { it.parentFile!!.mkdirs(); it.writeText("contents") }
        Files.createSymbolicLink(paths.codexHomeDir.resolve("auth-link.json").toPath(), preserved.last().toPath())
        manager.startChatGptDeviceCodeLogin(rpc)
        val result = manager.logout(rpc) { rpc.events.add("stop") }
        assertEquals(listOf("cancel:device", "stop", "logout"), rpc.events)
        assertTrue(result.toString(), result.localPurgeVerified && result.fullySucceeded)
        assertTrue(result.rpcLogoutAttempted && result.rpcLogoutSucceeded && result.configCleaned)
        assertTrue(credentials.none { it.exists() })
        assertTrue(preserved.all { it.readText() == "contents" })
        val config = paths.codexConfigFile.readText()
        assertFalse(config.contains("model_provider"))
        assertFalse(config.contains("codexdroid_proxy"))
        assertFalse(config.contains("Authorization"))
        assertFalse(config.contains(key))
        assertTrue(config.contains("trust_level = \"trusted\""))
        assertEquals("remote", store.codexRemoteBearerToken)
        assertNull(store.codexOpenAiApiKey)
        assertNull(store.codexThirdPartyApiConfig)
        assertNull(store.codexThirdPartyApiKey)
        assertEquals("UNAUTHENTICATED", store.codexAuthModeName)
        assertTrue(manager.logout().localPurgeVerified)
        assertAgyUnchanged()
    }

    @Test fun logoutDoesNotFollowSymlinkedRunDirectoryOrClaimVerifiedCleanup() = runBlocking {
        val outside = temp.newFolder("outside")
        val unrelated = outside.resolve(paths.codexDynamicCliEnvFile.name).also { it.writeText("preserve") }
        paths.filesDir.mkdirs()
        Files.createSymbolicLink(paths.runDir.toPath(), outside.toPath())
        store.codexOpenAiApiKey = key
        val result = manager.logout()
        assertFalse(result.localPurgeVerified)
        assertTrue(result.secretsCleared)
        assertEquals("preserve", unrelated.readText())
    }

    @Test fun rpcFailureDoesNotPreventPurgeAndStorageCommitFailureCannotReportSuccess() = runBlocking {
        rpc.logoutFailure = true
        store.codexRemoteBearerToken = "remote"
        val result = manager.logout(rpc)
        assertTrue(result.localPurgeVerified)
        assertFalse(result.fullySucceeded)
        assertFalse(result.rpcLogoutMessage.orEmpty().contains("secret"))
        assertEquals("remote", store.codexRemoteBearerToken)
        val failingStore = object : HostSecretStore by store {
            override fun clearLocalCodexSecretsSynchronously() = false
        }
        val failed = CodexAuthManager(paths, failingStore).logout()
        assertFalse(failed.secretsCleared)
        assertFalse(failed.localPurgeVerified)
        assertAgyUnchanged()
    }

    @Test fun clearingAgyStoreCannotEraseCodexCredentials() = runBlocking {
        store.codexOpenAiApiKey = key
        store.codexRemoteBearerToken = "remote"
        store.codexAuthModeName = "OPENAI_API_KEY"
        assertTrue(store.clearAgySecretsSynchronously())
        assertNull(store.geminiApiKey)
        assertEquals(key, store.codexOpenAiApiKey)
        assertEquals("remote", store.codexRemoteBearerToken)
        assertEquals("OPENAI_API_KEY", store.codexAuthModeName)
    }
}
