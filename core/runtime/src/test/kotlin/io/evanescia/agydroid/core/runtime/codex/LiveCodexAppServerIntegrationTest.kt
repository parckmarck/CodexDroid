package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry.AgentMessage
import io.evanescia.agydroid.core.agent.transport.BoundedStdioFrameTransport
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.engine.CodexTransportConnector
import io.evanescia.agydroid.core.codex.engine.ConnectedCodexTransport
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.transport.ReconnectBackoffPolicy
import io.evanescia.agydroid.core.runtime.InMemoryRuntimeSecretStore
import io.evanescia.agydroid.core.runtime.ProcessGroupLauncher
import io.evanescia.agydroid.core.runtime.ProcessGroupLauncher.ManagedProcessGroup
import io.evanescia.agydroid.core.runtime.RuntimePaths
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import io.evanescia.agydroid.core.runtime.assertPidReaped
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.source
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class LiveCodexAppServerIntegrationTest {
    @get:Rule val temp = TemporaryFolder()
    private val paths by lazy { RuntimePaths(temp.root, "/native") }
    private val workspace get() = paths.defaultWorkspaceDir.path
    private val loopback = InetAddress.getByName("127.0.0.1")
    private val path = System.getenv("PATH").orEmpty()
    private val codexBinary = (listOf("/usr/local/bin", "/usr/bin") + path.split(File.pathSeparator))
        .filter { it.isNotBlank() }.map { File(it, "codex") }.firstOrNull { it.isFile && it.canExecute() }
    private val secret = "opaque-live-codex-secret-9876543210"
    private val marker = "CODEXDROID_LIVE_OK"
    private val client = OkHttpClient()
    private val auth by lazy { CodexAuthManager(paths, InMemoryRuntimeSecretStore(), LocalBearerInjectionProxy { client }) }

    @Before fun requireCli() {
        Assume.assumeTrue("codex CLI not installed on host PATH", codexBinary != null)
        paths.defaultWorkspaceDir.mkdirs()
        auth.syncConfigToml()
        assertTrue(paths.codexConfigFile.isFile)
    }

    private fun start(listen: String, options: List<String> = emptyList(), bridgeToken: String? = null): ManagedProcessGroup {
        // Do not inherit developer credentials, proxy settings or a parent Codex session.
        val environment = buildMap {
            put("PATH", path)
            put("HOME", paths.homeDir.path)
            put("CODEX_HOME", paths.codexHomeDir.path)
            put("LANG", "C.UTF-8")
            put("NO_PROXY", "127.0.0.1,localhost")
            if (bridgeToken != null) put("CODEXDROID_PROXY_TOKEN", bridgeToken)
        }
        assertFalse(environment.values.any { secret in it })
        return ProcessGroupLauncher.startInNewProcessGroup(
            listOf(requireNotNull(codexBinary).absolutePath, "app-server", "--listen", listen) + options + "--strict-config",
            environment, paths.defaultWorkspaceDir,
        )
    }

    private suspend fun assertReaped(group: ManagedProcessGroup) {
        val pid = requireNotNull(group.pid).toLong()
        assertTrue("codex PID $pid did not exit within 3s", group.waitFor(3_000))
        assertPidReaped(pid, timeoutMs = 1_000)
    }

    private fun shutdownClient() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        assertTrue(client.dispatcher.executorService.awaitTermination(3, TimeUnit.SECONDS))
    }

    private suspend fun withStdio(bridgeToken: String? = null, test: suspend (CodexAppServerEngine) -> Unit) {
        val group = start("stdio://", bridgeToken = bridgeToken)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val process = group.process
            val transport = BoundedStdioFrameTransport(
                process.inputStream, process.outputStream, process.errorStream,
                onCloseHook = { group.terminateProcessGroup() },
            )
            val sent = CopyOnWriteArrayList<JsonObject>()
            val recording = object : JsonRpcFrameTransport by transport {
                override suspend fun writeFrame(jsonPayload: String) {
                    sent += CodexJson.parseToJsonElement(jsonPayload).jsonObject
                    transport.writeFrame(jsonPayload)
                }
            }
            val engine = CodexAppServerEngine(
                EngineKind.CODEX_LOCAL, scope = scope, requestTimeoutMs = 10_000,
                transportConnector = CodexTransportConnector { _, _ ->
                    ConnectedCodexTransport(recording) { group.terminateProcessGroup(0L) }
                },
            )
            try {
                withTimeout(45_000) {
                    val thread = engine.ensureConnected(workspace).getOrThrow()
                    assertTrue(thread.isNotBlank())
                    assertEquals(ConnectionState.READY, engine.state.value.connectionState)
                    assertEquals(listOf("initialize", "initialized", "model/list", "account/rateLimits/read", "thread/start"),
                        sent.take(5).map { it.getValue("method").jsonPrimitive.content })
                    val init = sent.first().getValue("params").jsonObject
                    assertEquals(JsonPrimitive(true), init.getValue("capabilities").jsonObject["experimentalApi"])
                    test(engine)
                }
            } finally {
                engine.disconnect("done")
            }
            // Check the disconnect hook before the emergency fallback in finally.
            assertReaped(group)
        } finally {
            group.terminateProcessGroup()
            scope.coroutineContext.job.cancelAndJoin()
        }
    }

    private suspend fun checkNewSession(engine: CodexAppServerEngine) {
        val original = requireNotNull(engine.state.value.activeSessionId)
        engine.readAccount().getOrThrow()
        engine.listSessions(workspace).getOrThrow()
        val second = engine.startNewSession(workspace).getOrThrow()
        assertTrue(second.isNotBlank())
        assertNotEquals(original, second)
        assertEquals(second, engine.state.value.activeSessionId)
    }

    private suspend fun checkHistory(engine: CodexAppServerEngine) {
        val original = requireNotNull(engine.state.value.activeSessionId)
        engine.listSessions(workspace).getOrThrow()
        val fork = engine.forkCurrentSession().getOrThrow()
        assertTrue(fork.isNotBlank())
        assertNotEquals(original, fork)
        assertEquals(fork, engine.state.value.activeSessionId)
        engine.loadSession(original, workspace).getOrThrow()
        assertEquals(original, engine.state.value.activeSessionId)
    }

    private suspend fun streamAndCheckHistory(engine: CodexAppServerEngine) {
        assertTrue(engine.submitPrompt("Reply with $marker", workspacePath = workspace))
        val finished = withTimeout(20_000) { engine.state.first { it.turnPhase == TurnPhase.IDLE } }
        assertEquals("completed", finished.lastStopReason)
        fun assertCopyAndExportText() {
            val messages = engine.state.value.timeline.filterIsInstance<AgentMessage>()
            assertTrue(messages.any { "$marker [REDACTED]" in it.text })
            assertTrue(messages.none { secret in it.text || secret in it.thoughtText })
        }
        assertCopyAndExportText()
        // The CLI creates the rollout needed for thread/fork only after the first turn.
        checkHistory(engine)
        assertCopyAndExportText()
    }

    @Test fun strictStdioHandshakeAccountHistoryAndDisconnectReapTheCli() = runBlocking {
        try {
            withStdio(test = ::checkNewSession)
        } finally {
            auth.localBearerProxy.stop()
            shutdownClient()
        }
    }

    private suspend fun awaitListening(group: ManagedProcessGroup, port: Int) = withTimeout(10_000) {
        while (true) {
            check(group.isAlive()) { "codex exited before listening (exit ${group.process.exitValue()})" }
            try {
                Socket().use { it.connect(InetSocketAddress(loopback, port), 150) }
                return@withTimeout
            } catch (_: IOException) {
                delay(25)
            }
        }
    }

    private suspend fun withWebSocket(bridgeToken: String, test: suspend (CodexAppServerEngine) -> Unit) {
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val mode = PosixFilePermissions.fromString("rw-------")
        val file = Files.createTempFile(temp.root.toPath(), "capability-", ".token", PosixFilePermissions.asFileAttribute(mode))
        Files.write(file, token.toByteArray(Charsets.UTF_8))
        assertEquals(mode, Files.getPosixFilePermissions(file))
        val port = ServerSocket(0, 1, loopback).use { it.localPort }
        val url = "ws://127.0.0.1:$port"
        val group = start(url, listOf("--ws-auth", "capability-token", "--ws-token-file", file.toAbsolutePath().toString()),
            bridgeToken = bridgeToken)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            for (pipe in listOf(group.process.inputStream, group.process.errorStream)) {
                scope.launch {
                    try {
                        pipe.use {
                            val buffer = ByteArray(4096)
                            while (it.read(buffer) >= 0) {
                                // Drain without retaining server output.
                            }
                        }
                    } catch (_: IOException) {
                        // Terminating the process closes both pipes.
                    }
                }
            }
            awaitListening(group, port)
            val engine = CodexAppServerEngine(
                EngineKind.CODEX_REMOTE, okHttpClient = client, scope = scope, requestTimeoutMs = 10_000,
                reconnectBackoff = ReconnectBackoffPolicy(maxAttempts = 0),
            )
            try {
                withTimeout(45_000) {
                    engine.configureEndpoint(url, "incorrect-token", workspace).getOrThrow()
                    assertTrue(engine.ensureConnected(workspace).isFailure)
                    assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
                    engine.configureEndpoint(url, token, workspace).getOrThrow()
                    assertTrue(engine.probeLatencyMs().getOrThrow() >= 0L)
                    assertTrue(engine.ensureConnected(workspace).getOrThrow().isNotBlank())
                    test(engine)
                }
            } finally {
                engine.disconnect("done")
            }
        } finally {
            group.terminateProcessGroup()
            scope.coroutineContext.job.cancelAndJoin()
            assertReaped(group)
        }
    }

    @Test fun strictWebSocketServerRequiresCapabilityThenSupportsProbeAndHistory() = runBlocking {
        withResponsesUpstream { bridgeToken ->
            withWebSocket(bridgeToken) { engine ->
                checkNewSession(engine)
                streamAndCheckHistory(engine)
            }
        }
    }

    private fun responseStream(): String = buildString {
        var sequence = 0
        val echo = "$marker $secret"
        fun event(type: String, fields: JsonObjectBuilder.() -> Unit) {
            val payload = buildJsonObject {
                put("type", type)
                put("sequence_number", sequence++)
                fields()
            }
            append("event: $type\ndata: $payload\n\n")
        }
        fun part(text: String) = buildJsonObject {
            put("type", "output_text")
            put("text", text)
            putJsonArray("annotations") {}
        }
        fun message(done: Boolean) = buildJsonObject {
            put("type", "message")
            put("id", "msg_1")
            put("role", "assistant")
            put("status", if (done) "completed" else "in_progress")
            putJsonArray("content") { if (done) add(part(echo)) }
        }
        fun response(done: Boolean) = buildJsonObject {
            put("id", "resp_1")
            put("object", "response")
            put("created_at", 1_700_000_000)
            put("model", "gpt-5.4")
            put("status", if (done) "completed" else "in_progress")
            putJsonArray("output") { if (done) add(message(true)) }
            if (done) putJsonObject("usage") {
                put("input_tokens", 10)
                putJsonObject("input_tokens_details") { put("cached_tokens", 0) }
                put("output_tokens", 5)
                putJsonObject("output_tokens_details") { put("reasoning_tokens", 0) }
                put("total_tokens", 15)
            }
        }
        fun JsonObjectBuilder.position() {
            put("item_id", "msg_1")
            put("output_index", 0)
            put("content_index", 0)
        }
        event("response.created") { put("response", response(false)) }
        event("response.in_progress") { put("response", response(false)) }
        event("response.output_item.added") { put("output_index", 0); put("item", message(false)) }
        event("response.content_part.added") { position(); put("part", part("")) }
        for (chunk in echo.chunked(7)) {
            event("response.output_text.delta") { position(); put("delta", chunk) }
        }
        event("response.output_text.done") { position(); put("text", echo) }
        event("response.content_part.done") { position(); put("part", part(echo)) }
        event("response.output_item.done") { put("output_index", 0); put("item", message(true)) }
        event("response.completed") { put("response", response(true)) }
    }

    private fun assertNoUpstreamSecretOnDisk() {
        assertFalse(secret in paths.codexConfigFile.readText())
        assertTrue(paths.codexHomeDir.resolve("sessions").walkTopDown().any {
            it.extension == "jsonl" && "$marker [REDACTED]" in it.readText()
        })
        val needle = secret.encodeUtf8()
        Files.walk(paths.codexHomeDir.toPath()).use { files ->
            files.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }.forEach { file ->
                file.toFile().source().buffer().use { input ->
                    assertEquals("Upstream credential persisted in $file", -1L, input.indexOf(needle))
                }
            }
        }
    }

    private suspend fun withResponsesUpstream(test: suspend (String) -> Unit) {
        MockWebServer().use { upstream ->
            val requests = CopyOnWriteArrayList<RecordedRequest>()
            upstream.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "POST" || request.requestUrl?.encodedPath?.endsWith("/responses") != true) {
                        return MockResponse().setResponseCode(404)
                    }
                    requests += request
                    if (request.headers.values("Authorization") != listOf("Bearer $secret")) {
                        return MockResponse().setResponseCode(401)
                    }
                    return MockResponse().setResponseCode(200).setHeader("Content-Type", "text/event-stream")
                        .setChunkedBody(responseStream(), 113)
                }
            }
            upstream.start(loopback, 0)
            try {
                val config = ThirdPartyApiConfig(
                    protocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
                    baseUrl = upstream.url("/v1").toString(), modelId = "gpt-5.4",
                )
                auth.configureThirdPartyProvider(config, apiKey = secret, verifyConnection = false)
                val env = auth.resolveEffectiveSessionEnv()
                assertTrue(paths.codexConfigFile.readText().contains("wire_api = \"responses\""))
                val bridgeToken = requireNotNull(env.proxyBridgeToken)
                assertNotEquals(secret, bridgeToken)
                assertFalse(secret in paths.codexConfigFile.readText())
                test(bridgeToken)
                assertTrue("No Responses API request reached the upstream", requests.isNotEmpty())
                requests.forEach { request ->
                    assertEquals(listOf("Bearer $secret"), request.headers.values("Authorization"))
                    assertNotEquals("Bearer $bridgeToken", request.getHeader("Authorization"))
                }
                assertNoUpstreamSecretOnDisk()
            } finally {
                auth.localBearerProxy.stop()
                shutdownClient()
            }
        }
    }

    @Test fun strictCliStreamsResponsesThroughTheBearerProxyWithoutPersistingTheKey() = runBlocking {
        withResponsesUpstream { bridgeToken ->
            withStdio(bridgeToken, ::streamAndCheckHistory)
        }
    }
}
