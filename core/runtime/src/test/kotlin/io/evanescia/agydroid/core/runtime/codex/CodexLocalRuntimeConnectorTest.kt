package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.StopOutcome
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry.AgentMessage
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.engine.CodexTransportConnector
import io.evanescia.agydroid.core.codex.engine.RemoteEndpointConfig
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.mcp.DirectToolContentItem
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.InMemoryRuntimeSecretStore
import io.evanescia.agydroid.core.runtime.OkHttpProxyFactory
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CodexLocalRuntimeConnectorTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val workspace get() = paths.defaultWorkspaceDir
    private val marker get() = paths.activeAgentStreamingMarker
    private val store = InMemoryRuntimeSecretStore(selectedModelId = "agy-only", selectedEffortLevel = "low")
    private val auth by lazy { CodexAuthManager(paths, store) }
    private val mcp = LocalMcpServer()
    private val guard get() = mcp.securityGuard
    private lateinit var engine: CodexAppServerEngine
    private lateinit var connector: CodexLocalRuntimeConnector
    private var preparations = 0
    private val verified = mutableListOf<File>()
    private var beforeVerification: suspend () -> Unit = {}

    @Before fun setup() {
        paths.codexBinary.parentFile!!.mkdirs()
        paths.codexBinary.writeBytes(elf(10))
        paths.codexCodeModeHostBinary.writeBytes(elf(11))
        assertTrue(paths.codexBinary.setExecutable(true, true))
        assertTrue(paths.codexCodeModeHostBinary.setExecutable(true, true))
        val appServer = temp.newFile("codex").apply { writeText(CODEX_SERVER) }
        val installer = CodexRuntimeInstaller(
            paths, store, kernelPageSizeProvider = { 4096L },
            smokeTester = CodexSmokeTester { cli, _ ->
                beforeVerification()
                verified.add(cli)
                val host = cli.resolveSibling("codex-code-mode-host")
                CodexSmokeOutcome(cli.readBytes().contentEquals(elf(1)) && host.readBytes().contentEquals(elf(2)))
            },
        )
        connector = CodexLocalRuntimeConnector(
            paths, store, codexRuntimeInstaller = installer, codexAuthManager = auth, localMcpServer = mcp,
            prepareHostEnvHook = {
                preparations++
                workspace.mkdirs()
                paths.runDir.mkdirs()
            },
            invocationBuilder = { invocation ->
                val command = invocation.command
                val codex = command.indexOf("${RuntimePaths.TERMUX_PREFIX}/bin/codex")
                check(codex > 0 && "-0" !in command)
                check(preparations > 0 && paths.codexConfigFile.isFile)
                invocation.copy(command = listOf("/bin/sh", appServer.path) + command.drop(codex + 1))
            },
        )
        engine = connector.createLocalEngine()
    }

    @After fun cleanup() = runBlocking {
        try {
            if (::engine.isInitialized) engine.disconnect("test cleanup", forgetSession = true)
        } finally {
            auth.localBearerProxy.stop()
            mcp.stop()
        }
    }

    private fun frames() = workspace.resolve("requests").readLines().map { CodexJson.parseToJsonElement(it).jsonObject }

    private fun params(method: String): JsonObject = frames().last { it["method"] == JsonPrimitive(method) }
        .getValue("params").jsonObject

    private fun pid(name: String = "parent") = workspace.resolve(name).readText().trim().toInt()

    private fun running(pid: Int): Boolean {
        // A dead child may be visible as a zombie until the system reaper collects it.
        val stat = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return false
        return stat.substringAfterLast(") ").first() !in "ZX"
    }

    private suspend fun assertExited(vararg pids: Int) {
        withTimeout(2_000) { while (pids.any(::running)) delay(10) }
        for (pid in pids) assertFalse("PID $pid survived Codex teardown", running(pid))
    }

    // Direct and HTTP sessions share the server registry. This session isn't owned by the engine's bridge.
    private suspend fun assertMcpSessionRevoked(session: String) {
        val result = mcp.executeDirectToolCall(session, "probe", "device_screenshot", JsonObject(emptyMap()))
        assertTrue(result.isError)
        assertTrue("SESSION_TERMINATED" in (result.content.single() as DirectToolContentItem.Text).text)
    }

    private suspend fun connect() {
        assertEquals(EngineKind.CODEX_LOCAL, engine.kind)
        assertEquals("thread-1", engine.ensureConnected(workspace.path).getOrThrow())
        assertEquals(ConnectionState.READY, engine.state.value.connectionState)
        assertTrue(running(pid()))
    }

    private suspend fun stream() {
        assertTrue(engine.submitPrompt("hello", workspacePath = workspace.path))
        assertTrue(marker.isFile)
        val state = engine.state.first { state ->
            state.timeline.any { it is AgentMessage && it.isStreaming && it.text == "partial" }
        }
        assertEquals(TurnPhase.STREAMING, state.turnPhase)
        assertEquals("thread-1", params("turn/start").getValue("threadId").jsonPrimitive.content)
        assertTrue(marker.isFile)
    }

    private suspend fun approveAndFinish() {
        engine.steerActiveTurn("continue").getOrThrow()
        val approval = engine.state.first { it.turnPhase == TurnPhase.WAITING_APPROVAL }
        assertTrue(marker.isFile)
        engine.submitApprovalDecision(approval.pendingApproval!!.requestKey, "accept")
        val done = engine.state.first { it.turnPhase == TurnPhase.IDLE }
        assertEquals("completed", done.lastStopReason)
        assertFalse(marker.exists())
        assertFalse(guard.isPromptTurnActive)
    }

    @Test fun eofAfterInitializationCannotRestartLocalMcp() = runBlocking {
        guard.setDeviceControlAuthorized(true)
        var providerRan = false
        var cleanups = 0
        val eofConnector = object : CodexTransportConnector by connector {
            override suspend fun cleanup() {
                connector.cleanup()
                cleanups++
            }

            override suspend fun connect(workspacePath: String, remoteEndpoint: RemoteEndpointConfig?) =
                connector.connect(workspacePath, remoteEndpoint).let { connection ->
                    connection.copy(localMcpConfigProvider = { isOpen ->
                        val transport = connection.frameTransport
                        transport.writeFrame("""{"method":"exit-test"}""")
                        while (!transport.isClosed) delay(5)
                        transport.close()
                        assertFalse(isOpen())
                        assertNull(connection.localMcpConfigProvider!!.invoke { true })
                        providerRan = true
                        connection.localMcpConfigProvider!!.invoke(isOpen)
                    })
                }
        }
        engine = CodexAppServerEngine(EngineKind.CODEX_LOCAL, eofConnector)
        withTimeout(5_000) { assertTrue(engine.ensureConnected(workspace.path).isFailure) }
        assertTrue(providerRan)
        assertEquals(1, cleanups)
        assertNull(mcp.currentEndpoint())
        engine.disconnect("after EOF")
        assertEquals(2, cleanups)
        assertNull(mcp.currentEndpoint())
    }

    @Test fun disconnectInvalidatesLocalHttpMcpSession() = runBlocking {
        guard.setDeviceControlAuthorized(true)
        withTimeout(10_000) {
            connect()
            stream()
            approveAndFinish()
        }
        val endpoint = checkNotNull(mcp.currentEndpoint())
        val client = OkHttpProxyFactory.buildLoopbackDirectClient(3)
        fun post(body: String, session: String? = null) = client.newCall(
            Request.Builder().url(endpoint.url)
                .header("Authorization", endpoint.authorizationHeader)
                .header("Accept", "application/json")
                .apply { if (session != null) header(LocalMcpServer.HEADER_MCP_SESSION_ID, session) }
                .post(body.toRequestBody("application/json".toMediaType())).build(),
        ).execute()
        val session = post("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}""")
            .use { response ->
                assertEquals(200, response.code)
                checkNotNull(response.header(LocalMcpServer.HEADER_MCP_SESSION_ID))
            }
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"device_screenshot","arguments":{}}}"""
        post(call, session).use { response ->
            assertEquals(200, response.code)
            assertTrue(response.body!!.string().contains("NO_ACTIVE_TURN"))
        }
        engine.disconnect("switch engine")
        assertNull(mcp.currentEndpoint())
        assertTrue(runCatching { post(call, session).use { it.code } }.isFailure)
        assertNotEquals(endpoint.authorizationHeader, mcp.ensureStarted().authorizationHeader)
    }

    @Test fun localHandshakeStreamingApprovalAndCompletionWithoutDeviceControl() = runBlocking {
        withTimeout(10_000) {
            connect()
            assertEquals(listOf("initialize", "initialized", "model/list", "account/rateLimits/read", "thread/start"),
                frames().map { it.getValue("method").jsonPrimitive.content })
            assertEquals(JsonPrimitive(true), params("initialize").getValue("capabilities").jsonObject["experimentalApi"])
            assertEquals(JsonPrimitive(workspace.path), params("thread/start")["cwd"])
            assertFalse("config" in params("thread/start"))
            assertFalse("model" in params("thread/start"))
            assertNull(mcp.currentEndpoint())
            val env = workspace.resolve("environment").readLines()
            assertTrue("CODEX_HOME=${paths.codexHomeDir.path}" in env)
            assertTrue("NO_PROXY=127.0.0.1,localhost,::1" in env)
            assertTrue(env.none { it.startsWith("CODEXDROID_PROXY_TOKEN=") })
            assertEquals(listOf("-c", "sandbox_mode=\"danger-full-access\"", "-c", "approval_policy=\"on-request\"",
                "app-server", "--stdio"), workspace.resolve("arguments").readLines())
            stream()
            assertFalse(guard.isPromptTurnActive)
            approveAndFinish()
            engine.selectModel("codex-only").getOrThrow()
            engine.selectEffort("high").getOrThrow()
            assertEquals("agy-only", store.selectedModelId)
            assertEquals("low", store.selectedEffortLevel)
        }
    }

    @Test fun authorizedHttpMcpAndThirdPartyProxyOnlyExposeEphemeralCredentials() = runBlocking {
        withTimeout(15_000) {
            val key = "sk-private-codex-connector"
            auth.configureThirdPartyProvider(ThirdPartyApiConfig(modelId = "fixture"), key, verifyConnection = false)
            guard.setDeviceControlAuthorized(true)
            connect()
            val proxy = auth.localBearerProxy.currentEndpoint()!!
            val env = workspace.resolve("environment").readLines()
            assertTrue("CODEXDROID_PROXY_TOKEN=${proxy.bridgeToken}" in env)
            assertTrue(env.none { "sk-" in it || "_API_KEY=" in it })
            val endpoint = mcp.currentEndpoint()!!
            val start = params("thread/start")
            assertFalse("dynamicTools" in start)
            val device = start.getValue("config").jsonObject.getValue("mcp_servers").jsonObject
                .getValue("agydroid_device").jsonObject
            assertEquals(JsonPrimitive(endpoint.url), device["url"])
            assertEquals(JsonPrimitive(endpoint.authorizationHeader), device.getValue("http_headers").jsonObject["Authorization"])
            val config = paths.codexConfigFile.readText()
            assertTrue(config.contains(proxy.baseUrl))
            for (secret in listOf("sk-", "mcp_servers", endpoint.url, endpoint.authorizationHeader, proxy.bridgeToken)) {
                assertFalse(config.contains(secret))
            }
            assertFalse(guard.isPromptTurnActive)
            stream()
            assertTrue(guard.isPromptTurnActive)
            approveAndFinish()
            guard.triggerEmergencyHalt()
            engine.startNewSession(workspace.path).getOrThrow()
            assertFalse("config" in params("thread/start"))
        }
    }

    @Test fun failedInitializationReleasesClaimAndReapsTheWholeGroup() = runBlocking {
        withTimeout(10_000) {
            workspace.mkdirs()
            workspace.resolve("spawn-child").createNewFile()
            workspace.resolve("fail-initialize").createNewFile()
            val failure = CompletableDeferred<Throwable>()
            assertTrue(engine.submitPrompt("hello", workspacePath = workspace.path) { failure.complete(it) })
            failure.await()
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
            assertFalse(marker.exists())
            assertExited(pid(), pid("child"))
        }
    }

    @Test fun disconnectReapsBothProcessesAndClearsStreamingLock() = runBlocking {
        withTimeout(10_000) {
            workspace.mkdirs()
            workspace.resolve("spawn-child").createNewFile()
            connect()
            guard.setDeviceControlAuthorized(true)
            val session = mcp.openDirectSession()
            stream()
            assertTrue(guard.isPromptTurnActive)
            val parent = pid()
            val child = pid("child")
            assertTrue(running(child))
            engine.disconnect("switch engine")
            assertFalse(guard.isPromptTurnActive)
            assertFalse(marker.exists())
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertMcpSessionRevoked(session)
            assertExited(parent, child)
        }
    }

    @Test fun coldLaunchRefusesLockAndInterruptedUpdateUntilVerifiedRecovery() = runBlocking {
        withTimeout(10_000) {
            val lock = paths.runDir.resolve("codex-mutation.lock")
            lock.mkdirs()
            val owner = lock.resolve(File("/proc/self").canonicalFile.name)
            owner.createNewFile()
            assertTrue(engine.ensureConnected(workspace.path).isFailure)
            assertFalse(workspace.resolve("parent").exists())
            assertTrue(owner.delete())
            lock.resolve("2147483647").createNewFile()
            val failed = paths.runDir.resolve("codex-update-failed.tx")
            failed.createNewFile()
            paths.codexBackupDir.mkdirs()
            paths.codexBackupBinary.writeBytes(elf(1))
            assertTrue(engine.ensureConnected(workspace.path).isFailure)
            assertTrue(failed.exists())
            assertFalse(workspace.resolve("parent").exists())
            paths.codexBackupCodeModeHostBinary.writeBytes(elf(2))
            connect()
            assertFalse(failed.exists())
            assertEquals(2, verified.size)
            assertEquals(paths.codexBinary, verified.last())
            assertArrayEquals(elf(1), paths.codexBinary.readBytes())
            assertArrayEquals(elf(2), paths.codexCodeModeHostBinary.readBytes())
        }
    }

    @Test fun invalidBackupLeavesOriginalPairAndDoesNotReconnect() = runBlocking {
        withTimeout(10_000) {
            paths.codexBackupDir.mkdirs()
            paths.codexBackupBinary.writeBytes(elf(1))
            paths.codexBackupCodeModeHostBinary.writeText("bad host")
            connect()
            val original = pid()
            assertTrue(engine.binaryRollbackCapability!!.rollbackBinaryAndReconnect(workspace.path).isFailure)
            assertExited(original)
            assertEquals(1, preparations)
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertArrayEquals(elf(10), paths.codexBinary.readBytes())
            assertArrayEquals(elf(11), paths.codexCodeModeHostBinary.readBytes())
            assertTrue(verified.isEmpty())
        }
    }

    @Test fun emergencyStopKillsUnresponsiveParentAndCodeModeHost() = runBlocking {
        withTimeout(10_000) {
            workspace.mkdirs()
            workspace.resolve("spawn-child").createNewFile()
            connect()
            guard.setDeviceControlAuthorized(true)
            val session = mcp.openDirectSession()
            stream()
            val parent = pid()
            val child = pid("child")
            assertTrue(running(child))
            assertEquals(StopOutcome.HARD_KILLED_TIMEOUT, engine.emergencyStop(timeoutMs = 200))
            assertTrue(frames().any { it["method"] == JsonPrimitive("turn/interrupt") })
            assertTrue(guard.isHalted)
            assertFalse(marker.exists())
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
            assertExited(parent, child)
            guard.resetEmergencyHalt()
            assertMcpSessionRevoked(session)
        }
    }

    @Test fun rollbackStopsOldProcessRestoresBothBinariesAndResumesThread() = runBlocking {
        withTimeout(10_000) {
            paths.codexBackupDir.mkdirs()
            paths.codexBackupBinary.writeBytes(elf(1))
            paths.codexBackupCodeModeHostBinary.writeBytes(elf(2))
            connect()
            val original = pid()
            stream()
            val capability = engine.binaryRollbackCapability!!
            assertEquals("thread-1", capability.rollbackBinaryAndReconnect(workspace.path).getOrThrow())
            assertExited(original)
            assertNotEquals(original, pid())
            assertTrue(running(pid()))
            assertEquals(2, preparations)
            assertEquals(2, verified.size)
            assertEquals(paths.codexBinary, verified.last())
            assertArrayEquals(elf(1), paths.codexBinary.readBytes())
            assertArrayEquals(elf(2), paths.codexCodeModeHostBinary.readBytes())
            assertEquals(2, frames().count { it["method"] == JsonPrimitive("initialize") })
            assertEquals(JsonPrimitive("thread-1"), params("thread/resume")["threadId"])
            assertFalse(marker.exists())
            assertEquals(ConnectionState.READY, engine.state.value.connectionState)
        }
    }

    @Test fun switchingEnginesDuringRollbackPreventsAStaleReconnect() = runBlocking {
        withTimeout(10_000) {
            paths.codexBackupDir.mkdirs()
            paths.codexBackupBinary.writeBytes(elf(1))
            paths.codexBackupCodeModeHostBinary.writeBytes(elf(2))
            connect()
            val original = pid()
            val verifying = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            beforeVerification = {
                verifying.complete(Unit)
                withTimeout(5_000) { resume.await() }
            }
            val rollback = async { engine.binaryRollbackCapability!!.rollbackBinaryAndReconnect(workspace.path) }
            verifying.await()
            val switch = async { engine.disconnect("switch during rollback") }
            try {
                engine.state.first { it.connectionMessage == "switch during rollback" }
            } finally {
                resume.complete(Unit)
            }
            switch.await()
            assertTrue(rollback.await().isFailure)
            assertExited(original)
            assertEquals(1, preparations)
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertArrayEquals(elf(1), paths.codexBinary.readBytes())
            assertArrayEquals(elf(2), paths.codexCodeModeHostBinary.readBytes())
        }
    }

    @Test fun deviceCodeCompletionIsForwardedAndLogoutPurgesLocalState() = runBlocking {
        withTimeout(10_000) {
            connect()
            val rpc = CodexAuthRpcAdapter.fromEngine(engine)
            val pending = auth.startChatGptDeviceCodeLogin(rpc) as CodexLoginFlowState.AwaitingDeviceCode
            assertEquals("ABCD", pending.userCode)
            assertEquals(JsonPrimitive("chatgptDeviceCode"), params("account/login/start")["type"])
            val done = auth.loginFlowState.first { it is CodexLoginFlowState.Completed } as CodexLoginFlowState.Completed
            assertEquals(CodexAuthMode.CHATGPT_DEVICE_CODE, done.mode)
            assertEquals(done.mode.name, store.codexAuthModeName)
            assertTrue(paths.codexAuthFile.isFile)
            val logout = auth.logout(rpc)
            assertTrue(logout.localPurgeVerified && logout.rpcLogoutSucceeded)
            assertTrue(frames().any { it["method"] == JsonPrimitive("account/logout") })
            assertFalse(paths.codexAuthFile.exists())
            assertEquals(CodexAuthMode.UNAUTHENTICATED.name, store.codexAuthModeName)
        }
    }
}
