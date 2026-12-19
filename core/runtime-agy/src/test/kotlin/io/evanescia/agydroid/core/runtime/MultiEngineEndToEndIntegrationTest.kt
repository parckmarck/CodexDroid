package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.agent.facade.LocalRuntimeHostFacade
import io.evanescia.agydroid.core.agent.facade.LocalWorkspaceSettings
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind.*
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry.AgentMessage
import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.transport.ReconnectBackoffPolicy
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.codex.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

class MultiEngineEndToEndIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val workspace get() = paths.defaultWorkspaceDir
    private val store = InMemoryRuntimeSecretStore()
    private val loopback = InetAddress.getByName("127.0.0.1")

    private class RemotePeer : WebSocketListener() {
        val closed = CompletableDeferred<Unit>()
        val loggedOut = CompletableDeferred<Unit>()

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            closed.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = CodexJson.parseToJsonElement(text).jsonObject
            val id = frame["id"] ?: return
            val method = frame.getValue("method").jsonPrimitive.content
            val result = when (method) {
                "initialize" -> """{"userAgent":"remote-peer"}"""
                "model/list" -> """{"data":[]}"""
                "account/rateLimits/read" -> """{"rateLimits":{}}"""
                "thread/start" -> """{"thread":{"id":"remote"}}"""
                "turn/start" -> """{"turn":{"id":"remote-turn","status":"inProgress"}}"""
                "turn/interrupt" -> "{}"
                "account/logout" -> {
                    loggedOut.complete(Unit)
                    "{}"
                }
                else -> {
                    webSocket.send("""{"id":$id,"error":{"code":-32601,"message":"Unexpected method"}}""")
                    return
                }
            }
            webSocket.send("""{"id":$id,"result":$result}""")
            when (method) {
                "turn/start" -> webSocket.send(
                    """{"method":"item/agentMessage/delta","params":{"threadId":"remote","turnId":"remote-turn","itemId":"m","delta":"partial"}}""",
                )
                "turn/interrupt" -> webSocket.send(
                    """{"method":"turn/completed","params":{"threadId":"remote","turn":{"id":"remote-turn","status":"interrupted"}}}""",
                )
            }
        }
    }

    private inline fun <reified T> platformStub(crossinline read: (String) -> Any): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ ->
            read(method.name)
        } as T

    private inner class Studio {
        val peer = RemotePeer()
        val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
        val mcp = LocalMcpServer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val auth = CodexAuthManager(paths, store, LocalBearerInjectionProxy { client })
        private val binaryManager = AgyBinaryManager(paths, store, smokeTester = scriptSmokeTester(paths))
        private val script = temp.newFile("codex-peer").apply { writeText(CODEX_SERVER) }
        var acpGroup: ProcessGroupLauncher.ManagedProcessGroup? = null
        val agy = AgyAcpEngine(
            paths, ProotCommandBuilder(paths), store, binaryManager, scope = scope,
            onSessionStoppedHook = { mcp.stop() },
            primaryAbiProvider = { "arm64-v8a" },
            processGroupStarter = {
                val main = Phase6AcpPeer::class.java
                val classpath = File(requireNotNull(main.protectionDomain).codeSource.location.toURI()).path
                ProcessGroupLauncher.startInNewProcessGroup(
                    listOf(File(System.getProperty("java.home"), "bin/java").path, "-cp", classpath,
                        main.name, "cooperate", temp.root.resolve("acp-prompt").path),
                    mapOf("LANG" to "C.UTF-8", "LC_ALL" to "C.UTF-8"), workspace,
                ).also { acpGroup = it }
            },
        )
        val local = CodexLocalRuntimeConnector(
            paths, store, codexAuthManager = auth, localMcpServer = mcp,
            invocationBuilder = { it.copy(command = listOf("/bin/sh", script.path), workingDirectory = workspace) },
        ).createLocalEngine()
        val remote = CodexAppServerEngine(
            CODEX_REMOTE, secretStore = store, dynamicToolBridge = DynamicToolDeviceBridge(mcp),
            okHttpClient = client, scope = scope, requestTimeoutMs = 5_000,
            reconnectBackoff = ReconnectBackoffPolicy(maxAttempts = 0),
        )
        private val agyAuth = AgyAuthManager(paths, store, persistentSessionController = agy)
        val host = MultiEngineHostWorkspaceFacade(
            ProductProfile.STUDIO_DUAL_ENGINE, store,
            listOf(
                HostEngineBinding(agy, AgyAuthHostFacade(agyAuth, store), AgyModelHostFacade(agyAuth, store) { emptyList() }),
                HostEngineBinding(local, CodexLocalAuthHostFacade(auth, local, store) { workspace.path },
                    CodexModelHostFacade(local, store)),
                HostEngineBinding(remote, CodexRemoteAuthHostFacade(remote), CodexModelHostFacade(remote, store)),
            ),
            deviceControl = platformStub { error("Unexpected Android service: $it") },
            localRuntime = platformStub<LocalRuntimeHostFacade> {
                when (it) {
                    "isBootstrapInstalled" -> false
                    "workspaceSettings" -> LocalWorkspaceSettings(false, false, false, workspace.path, "/sdcard")
                    else -> error("Unexpected runtime call: $it")
                }
            },
        )
        val router = host.engineOrchestrator
        val localPid get() = workspace.resolve("parent").readText().trim().toLong()

        suspend fun stream(engine: CodexAppServerEngine) {
            assertTrue(engine.submitPrompt("begin", workspacePath = host.workspacePathFor(engine.kind)))
            val streaming = engine.state.first { state ->
                state.timeline.any { it is AgentMessage && it.text == "partial" && it.isStreaming }
            }
            assertEquals(TurnPhase.STREAMING, streaming.turnPhase)
        }

        suspend fun close() {
            try {
                val results = listOf(agy, local, remote).map { engine ->
                    runCatching { engine.disconnect("test teardown", forgetSession = true) }
                }
                results.forEach { it.getOrThrow() }
            } finally {
                acpGroup?.terminateProcessGroup()
                auth.localBearerProxy.stop()
                client.dispatcher.cancelAll()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
                client.dispatcher.executorService.awaitTermination(3, TimeUnit.SECONDS)
                scope.coroutineContext.job.cancelAndJoin()
                mcp.stop()
            }
        }
    }

    private fun withStudio(test: suspend Studio.() -> Unit) = runBlocking {
        workspace.mkdirs()
        paths.runDir.mkdirs()
        paths.binDir.mkdirs()
        paths.agyBinary.writeText("ACP fixture")
        assertTrue(paths.agyBinary.setExecutable(true))
        paths.codexBinary.parentFile!!.mkdirs()
        listOf(paths.codexBinary, paths.codexCodeModeHostBinary).forEachIndexed { i, file ->
            file.writeBytes(elf(i + 1))
            assertTrue(file.setExecutable(true))
        }
        MockWebServer().use { server ->
            val studio = Studio()
            try {
                server.enqueue(MockResponse().withWebSocketUpgrade(studio.peer))
                server.start(loopback, 0)
                withTimeout(20_000) {
                    studio.remote.configureEndpoint("ws://127.0.0.1:${server.port}/rpc", "studio-token", "/remote/repo")
                        .getOrThrow()
                    studio.test()
                }
            } finally {
                studio.close()
            }
        }
    }

    @Test fun switchingReapsBothStdioPeersAndRefusesToAbandonAStreamingTurn() = withStudio {
        assertEquals(listOf(AGY_LOCAL, CODEX_LOCAL, CODEX_REMOTE), router.availableKinds)
        assertSame(agy, router.activeEngine.value)
        assertEquals("phase6", agy.ensureConnected(host.workspacePathFor(AGY_LOCAL)).getOrThrow())
        val group = requireNotNull(acpGroup)
        val acpPid = requireNotNull(group.pid).toLong()
        assertTrue(isPidAlive(acpPid))
        val firstBearer = mcp.ensureStarted().authorizationHeader
        assertSame(local, router.switchTo(CODEX_LOCAL).getOrThrow())
        assertNull(mcp.currentEndpoint())
        assertNotEquals(firstBearer, mcp.ensureStarted().authorizationHeader)
        assertPidReaped(acpPid)
        assertFalse(group.isAlive())
        assertEquals("thread-1", local.ensureConnected(host.workspacePathFor(CODEX_LOCAL)).getOrThrow())
        val codexPid = localPid
        assertTrue(isPidAlive(codexPid))
        stream(local)
        assertTrue(router.switchTo(CODEX_REMOTE).isFailure)
        assertSame(local, router.activeEngine.value)
        assertTrue(isPidAlive(codexPid))
        local.steerActiveTurn("continue").getOrThrow()
        val prompt = requireNotNull(local.state.first { it.pendingApproval != null }.pendingApproval)
        local.submitApprovalDecision(prompt.requestKey, "accept")
        assertEquals("completed", local.state.first { it.turnPhase == TurnPhase.IDLE }.lastStopReason)
        assertSame(remote, router.switchTo(CODEX_REMOTE).getOrThrow())
        assertNull(mcp.currentEndpoint())
        assertPidReaped(codexPid)
        assertEquals("remote", remote.ensureConnected(host.workspacePathFor(CODEX_REMOTE)).getOrThrow())
        assertSame(agy, router.switchTo(AGY_LOCAL).getOrThrow())
        peer.closed.await()
        assertEquals(ConnectionState.DISCONNECTED, remote.state.value.connectionState)
        assertPidReaped(acpPid)
        assertPidReaped(codexPid)
    }

    @Test fun offlineConsentAndCorruptHostRollbackRestoreBothOriginalDigests() = runBlocking {
        var mutations = 0
        val installer = CodexRuntimeInstaller(
            paths, store, availableBytesProvider = { Long.MAX_VALUE }, kernelPageSizeProvider = { 16_384L },
            // The test JVM cannot execute AArch64 binaries. The real ELF and pair checks still run.
            smokeTester = CodexSmokeTester { cli, _ ->
                CodexSmokeOutcome(cli.canExecute() && cli.resolveSibling("codex-code-mode-host").canExecute())
            },
        )
        val binary = CodexLocalBinaryHostFacade(installer, paths, store) { mutations++ }
        fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
        suspend fun stage(version: Int) = binary.prepareCustomImportCandidate({
            gzip(tar("bin/codex" to elf(version), "bin/codex-code-mode-host" to elf(version + 1))).inputStream()
        }, "codex-$version.tar.gz")
        fun assertPair(version: Int, cli: File = paths.codexBinary, host: File = paths.codexCodeModeHostBinary) {
            assertEquals(sha(elf(version)), sha(cli.readBytes()))
            assertEquals(sha(elf(version + 1)), sha(host.readBytes()))
        }

        val denied = stage(1)
        assertTrue(denied.isArm64 && denied.is16KbPageAligned)
        val error = runCatching {
            binary.installCustomCandidate(denied, userExplicitlyAcceptedRisk = false)
        }.exceptionOrNull() ?: error("Installed a pair without risk consent")
        assertTrue(generateSequence<Throwable>(error) { it.cause }.any { it is RiskConsentRequiredException })
        assertFalse(binary.isInstalled())
        assertEquals(0, mutations)
        assertTrue(paths.tmpStagingDir.listFiles()!!.isEmpty())

        assertFalse(binary.installCustomCandidate(stage(1), userExplicitlyAcceptedRisk = true).backedUpPreviousBinary)
        assertPair(1)
        assertTrue(binary.installCustomCandidate(stage(3), userExplicitlyAcceptedRisk = true).backedUpPreviousBinary)
        assertPair(3)
        assertPair(1, paths.codexBackupBinary, paths.codexBackupCodeModeHostBinary)
        paths.codexCodeModeHostBinary.writeText("corrupt")
        binary.verifyInstalledBinaryOrRollback()
        assertTrue(binary.isInstalled())
        assertPair(1)
        assertEquals(3, mutations)
        assertTrue(paths.tmpStagingDir.listFiles()!!.isEmpty())
    }

    @Test fun upstreamBearerIsInjectedOnlyAtTheProxyAndRemoteLogoutPreservesLocalCredentials() = withStudio {
        val key = "sk-e2e-never-on-disk-secret-1234"
        store.geminiApiKey = "agy-gemini"
        store.thirdPartyApiKey = "agy-provider"
        val savedAuth = """{"tokens":{"access_token":"local-only-fixture"}}"""
        paths.codexHomeDir.mkdirs()
        paths.codexAuthFile.writeText(savedAuth)
        MockWebServer().use { upstream ->
            upstream.enqueue(MockResponse().setBody("accepted"))
            upstream.start(loopback, 0)
            val config = ThirdPartyApiConfig(protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
                baseUrl = upstream.url("/v1").toString(), modelId = "gpt-5.4")
            val authFacade = host.authFor(CODEX_LOCAL)
            assertTrue(authFacade.configureThirdPartyApi(config, key, verifyConnectivity = false).isAuthenticated)
            val env = auth.resolveEffectiveSessionEnv()
            val token = requireNotNull(env.proxyBridgeToken)
            assertNotEquals(key, token)
            val request = Request.Builder().url(requireNotNull(env.proxyBaseUrl) + "/responses")
                .header("Authorization", "Bearer $token").post("{}".toRequestBody()).build()
            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                assertEquals("accepted", response.body!!.string())
            }
            val forwarded = requireNotNull(upstream.takeRequest(2, TimeUnit.SECONDS))
            assertEquals("/v1/responses", forwarded.path)
            assertEquals(listOf("Bearer $key"), forwarded.headers.values("Authorization"))
            val savedConfig = paths.codexConfigFile.readText()
            assertEquals(savedAuth, paths.codexAuthFile.readText())
            assertFalse(key in savedConfig || key in paths.codexAuthFile.readText())
            assertFalse(token in savedConfig)
            assertEquals("agy-gemini", store.geminiApiKey)
            assertEquals("agy-provider", store.thirdPartyApiKey)

            router.switchTo(CODEX_REMOTE).getOrThrow()
            assertTrue(host.authFor(CODEX_REMOTE).logoutDetailed().fullySucceeded)
            assertTrue(peer.loggedOut.isCompleted)
            assertEquals(key, store.codexThirdPartyApiKey)
            assertEquals("agy-gemini", store.geminiApiKey)
            assertEquals("agy-provider", store.thirdPartyApiKey)
            assertTrue(authFacade.currentAuthStatus().isAuthenticated)
            assertEquals(token, auth.localBearerProxy.currentEndpoint()?.bridgeToken)
            assertEquals(savedConfig, paths.codexConfigFile.readText())
            assertEquals(savedAuth, paths.codexAuthFile.readText())
        }
    }

    @Test fun activeEngineStopPipelineRecordsOneEventForEachStreamingBackend() = withStudio {
        val telemetry = EmergencyStopTelemetry()
        val guard = mcp.securityGuard
        for (engine in listOf(local, remote)) {
            guard.resetEmergencyHalt()
            router.switchTo(engine.kind).getOrThrow()
            engine.ensureConnected(host.workspacePathFor(engine.kind)).getOrThrow()
            guard.setDeviceControlAuthorized(true)
            stream(engine)
            assertTrue(guard.isPromptTurnActive)
            val before = telemetry.stats.value.totalTriggers
            var haltedBeforeBackendStop = false
            val metrics = router.executeStopPipeline(
                System.nanoTime(), StopTriggerSource.NOTIFICATION, mcp, telemetry,
                timeoutMs = if (engine === local) 400L else 3_000L, stopBackend = true,
            ) { haltedBeforeBackendStop = guard.isHalted && !guard.isPromptTurnActive }
            assertTrue(haltedBeforeBackendStop)
            assertTrue(guard.isHalted)
            assertTrue(metrics.toString(), metrics.guardHaltLatencyMs <= 50L)
            assertEquals(before + 1, telemetry.stats.value.totalTriggers)
            assertEquals(metrics, telemetry.stats.value.lastEvent)
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            if (engine === local) {
                assertEquals(BackendStopOutcome.HARD_KILLED_TIMEOUT, metrics.acpOutcome)
                assertPidReaped(localPid)
            } else {
                assertEquals(BackendStopOutcome.COOPERATIVE_CANCELLED, metrics.acpOutcome)
                peer.closed.await()
            }
        }
        assertEquals(2L, telemetry.stats.value.totalTriggers)
    }
}
