package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.agent.engine.ReviewTargetSpec
import io.evanescia.agydroid.core.agent.model.*
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry.*
import io.evanescia.agydroid.core.agent.transport.BoundedStdioFrameTransport
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.client.CodexSessionStateReducer
import io.evanescia.agydroid.core.codex.engine.*
import io.evanescia.agydroid.core.codex.protocol.*
import io.evanescia.agydroid.core.codex.transport.InsecurePlaintextWebSocketException
import io.evanescia.agydroid.core.codex.transport.ReconnectBackoffPolicy
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.driver.AccessibilityDriver
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.EmergencyStopTelemetry
import io.evanescia.agydroid.core.runtime.InMemoryHostSecretStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CodexAppServerEngineTest {
    internal class Peer(val hold: Set<String> = emptySet()) : WebSocketListener() {
        val frames = CopyOnWriteArrayList<JsonObject>()
        val failure = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        @Volatile lateinit var socket: WebSocket
        private var turn = 0
        private var thread = "th"

        fun requests(method: String) = frames.filter { it["method"] == JsonPrimitive(method) }
        fun params(method: String) = requests(method).last().getValue("params").jsonObject
        suspend fun await(method: String, count: Int = 1): JsonObject {
            while (requests(method).size < count) delay(2)
            return requests(method)[count - 1]
        }

        suspend fun reply(id: String): JsonObject {
            while (true) {
                val response = frames.firstOrNull { it["id"] == JsonPrimitive(id) && "method" !in it }
                if (response != null) return response.getValue("result").jsonObject
                delay(2)
            }
        }

        fun send(frame: String) = check(socket.send(frame))
        fun respond(frame: JsonObject, result: String) = send("""{"id":${frame["id"]},"result":$result}""")
        fun finish(id: String, status: String = "completed") =
            send("""{"method":"turn/completed","params":{"threadId":"$thread","turn":{"id":"$id","status":"$status"}}}""")

        fun tool(id: String, turnId: String = "t1") = send(
            """{"method":"item/tool/call","id":"$id","params":{"threadId":"$thread","turnId":"$turnId","callId":"$id","tool":"device_screenshot","arguments":{}}}""",
        )

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closing.complete(Unit)
            webSocket.close(1000, null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            failure.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = CodexJson.parseToJsonElement(text).jsonObject
            frames.add(frame)
            val method = frame["method"]?.jsonPrimitive?.content ?: return
            if ("id" !in frame || method in hold) return
            val result = when (method) {
                "initialize" -> """{"userAgent":"codex/0.174.0"}"""
                "model/list" -> """{"data":[{"id":"m","model":"m","isDefault":true,"supportedReasoningEfforts":[{"reasoningEffort":"high"}]}]}"""
                "account/rateLimits/read" -> """{"rateLimits":{"planType":"plus","primary":{"usedPercent":12}}}"""
                "account/read" -> """{"account":{"type":"chatgpt","email":"test@example.com"}}"""
                "account/login/start" -> """{"type":"chatgptDeviceCode","loginId":"login","userCode":"code"}"""
                "thread/start" -> """{"thread":{"id":"$thread"},"model":"m"}"""
                "thread/list" -> """{"data":[{"id":"history","name":"Past","cwd":"/work"}]}"""
                "thread/resume", "thread/fork" -> {
                    thread = if (method == "thread/fork") "fork" else params(method).getValue("threadId").jsonPrimitive.content
                    """{"thread":{"id":"$thread","turns":[{"id":"past","status":"completed","items":[{"id":"message","type":"agentMessage","text":"history"}]}]}}"""
                }
                "turn/start" -> """{"turn":{"id":"t${++turn}","status":"inProgress"}}"""
                "turn/steer" -> """{"turnId":${params(method)["expectedTurnId"]}}"""
                "review/start" -> """{"reviewThreadId":"$thread","turn":{"id":"review"}}"""
                "turn/interrupt" -> {
                    finish(params(method).getValue("turnId").jsonPrimitive.content, "interrupted")
                    "{}"
                }
                else -> "{}"
            }
            respond(frame, result)
        }
    }

    private val store = InMemoryHostSecretStore()
    private val reducer = CodexSessionStateReducer()
    private val guard = HostSecurityGuard().apply { setDeviceControlAuthorized(true) }
    private val telemetry = EmergencyStopTelemetry()
    private val device = DynamicToolDeviceBridgeTest.FakeDevice()
    private val driver = AccessibilityDriver(30, bridge = device)
    private val bridge = DynamicToolDeviceBridge(LocalMcpServer(guard, DeviceControlRouter(
        driver.displayScaler, accessibilityDriverOverride = driver, shizukuReadyProbe = { false },
        rootReadyProbe = { false }, accessibilityEnabledProbe = { true }, sdkIntProvider = { 30 },
        accessibilityConnectedProbe = { true },
    )))
    private val image = ImageAttachmentPayload("screen.png", "image/png", 1, 1, 3, "AQID")
    private val token = "capability-93158"

    private fun withServer(
        peer: Peer = Peer(), second: Peer? = null, tools: DynamicToolDeviceBridge = bridge,
        backoff: ReconnectBackoffPolicy = ReconnectBackoffPolicy(25, 100, maxAttempts = 2),
        approvalTimeoutMs: Long = 3_000L, idleTimeoutMs: Long = 10_000L,
        test: suspend CoroutineScope.(CodexAppServerEngine, Peer, MockWebServer) -> Unit,
    ) = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)
            for (p in listOfNotNull(peer, second)) server.enqueue(MockResponse().withWebSocketUpgrade(p))
            val engine = CodexAppServerEngine(
                EngineKind.CODEX_REMOTE, secretStore = store, dynamicToolBridge = tools, reducer = reducer,
                emergencyStopTelemetry = telemetry, requestTimeoutMs = 3_000L,
                reconnectBackoff = backoff, approvalTimeoutMs = approvalTimeoutMs, turnIdleTimeoutMs = idleTimeoutMs,
            )
            try {
                withTimeout(8_000) {
                    engine.configureEndpoint("ws://127.0.0.1:${server.port}/rpc", token, "/work").getOrThrow()
                    assertEquals("th", engine.ensureConnected("/work").getOrThrow())
                    test(engine, peer, server)
                }
            } finally {
                engine.disconnect("test", forgetSession = true)
            }
        }
    }

    private suspend fun CodexAppServerEngine.submit(id: String = "t1", attachments: List<ImageAttachmentPayload> = emptyList()) {
        assertTrue(submitPrompt("hello", attachments, "/work"))
        while (reducer.activeTurnId != id) delay(2)
        assertEquals(TurnPhase.STREAMING, state.value.turnPhase)
    }

    @Test
    fun loginAndModelDiscoveryBeforeFirstThreadReuseOneInitializedLink() = runTest {
        val frames = CodexRpcConnectionTest.Frames()
        var connections = 0
        val engine = CodexAppServerEngine(
            EngineKind.CODEX_REMOTE, CodexTransportConnector { path, _ ->
                assertEquals("/work", path)
                connections++
                ConnectedCodexTransport(frames)
            }, store, scope = backgroundScope,
        )
        suspend fun expect(method: String, response: String? = null): JsonObject {
            val frame = CodexJson.parseToJsonElement(frames.outgoing.receive()).jsonObject
            assertEquals(JsonPrimitive(method), frame["method"])
            if (response != null) frames.incoming.send("""{"id":${frame["id"]},"result":$response}""")
            return frame
        }
        try {
            engine.configureEndpoint("wss://example.com/rpc", token, "/work").getOrThrow()
            assertTrue(engine.readAccount().isFailure)
            assertTrue(engine.listAvailableModelIds().isEmpty())
            val init = async { engine.ensureRpcInitialized().getOrThrow() }
            val concurrent = async { engine.ensureRpcInitialized().getOrThrow() }
            expect("initialize", """{"userAgent":"test"}""")
            expect("initialized")
            expect("model/list", "{}")
            expect("account/rateLimits/read", """{"rateLimits":{}}""")
            init.await()
            concurrent.await()
            assertNull(engine.state.value.activeSessionId)
            val login = async { engine.startAccountLogin(LoginAccountParams.chatgptDeviceCode()).getOrThrow() }
            val frame = expect("account/login/start",
                """{"type":"chatgptDeviceCode","loginId":"login","verificationUrl":"https://example.org","userCode":"code"}""")
            assertEquals(JsonPrimitive("chatgptDeviceCode"), frame.getValue("params").jsonObject["type"])
            assertEquals("code", login.await().userCode)
            val models = async { engine.listAvailableModelIds() }
            expect("model/list", """{"data":[{"id":"live","model":"live"}]}""")
            assertEquals(listOf("live"), models.await())
            assertEquals(listOf("live"), engine.listAvailableModelIds())
            assertNull(engine.state.value.activeSessionId)
            val chat = async { engine.ensureConnected("/work").getOrThrow() }
            expect("thread/start", """{"thread":{"id":"first"}}""")
            assertEquals("first", chat.await())
            engine.ensureRpcInitialized().getOrThrow()
            assertEquals(ConnectionState.READY, engine.state.value.connectionState)
            assertEquals(1, connections)
            frames.assertNoReply()
        } finally {
            engine.disconnect("done")
        }
        assertTrue(frames.isClosed)
        assertTrue(engine.logoutAccount().isFailure)
    }

    @Test
    fun remoteEndpointRevalidatesStoredUrlAndRestoresWorkspaceAcrossRestarts() = runTest {
        fun remote() = CodexAppServerEngine(EngineKind.CODEX_REMOTE, secretStore = store, scope = backgroundScope)
        val first = remote()
        first.configureEndpoint("WSS://Example.com:443/rpc", token, "/work").getOrThrow()
        assertEquals("wss://example.com/rpc", store.codexRemoteEndpointUrl)
        assertEquals("/work", store.codexRemoteWorkspacePath)
        assertEquals(first.endpoint.value, remote().endpoint.value)
        first.selectWorkspace("/next").getOrThrow()
        val restored = remote()
        assertEquals("/next", restored.endpoint.value?.workspacePath)
        assertTrue(restored.endpoint.value!!.hasSavedToken)
        assertNull(CodexAppServerEngine(EngineKind.CODEX_LOCAL, secretStore = store, scope = backgroundScope).endpoint.value)
        store.codexRemoteBearerToken = null
        assertNull(remote().endpoint.value)
        restored.clearEndpoint()
        assertNull(store.codexRemoteEndpointUrl)
        assertNull(store.codexRemoteWorkspacePath)
        assertNull(remote().endpoint.value)
        store.codexRemoteEndpointUrl = "ws://public.example/rpc"
        assertNull(remote().endpoint.value)
    }

    @Test
    fun endpointPolicyRunsBeforeStorageAndConnectionAndErrorsNeverEchoCredentials() = runBlocking {
        val calls = AtomicInteger()
        val engine = CodexAppServerEngine(EngineKind.CODEX_REMOTE, CodexTransportConnector { _, endpoint ->
            calls.incrementAndGet()
            assertEquals(token, endpoint?.bearerToken)
            assertFalse(endpoint.toString().contains(token))
            error("Authorization: Bearer $token")
        }, store)
        val invalid = engine.configureEndpoint("ws://8.8.8.8:9000", token, "/work")
        assertTrue(invalid.exceptionOrNull() is InsecurePlaintextWebSocketException)
        assertNull(store.codexRemoteBearerToken)
        assertNull(engine.endpoint.value)
        assertEquals(0, calls.get())
        engine.configureEndpoint("wss://example.com/rpc", token, "/work").getOrThrow()
        assertEquals(token, store.codexRemoteBearerToken)
        for (invalidToken in listOf("", " ", "\t", "line\nbreak")) {
            assertTrue(engine.configureEndpoint("wss://other.example", invalidToken, "/other").isFailure)
            assertEquals("wss://example.com/rpc", engine.endpoint.value?.url)
            assertEquals(token, store.codexRemoteBearerToken)
        }
        assertTrue(engine.endpoint.value!!.hasSavedToken)
        assertFalse(engine.endpoint.value.toString().contains(token))
        assertTrue(engine.configureEndpoint("ws://public.example", "other", "/other").isFailure)
        assertEquals(token, store.codexRemoteBearerToken)
        engine.selectWorkspace("/next").getOrThrow()
        assertEquals("/next", engine.endpoint.value!!.workspacePath)
        val error = engine.probeLatencyMs().exceptionOrNull()!!
        assertFalse(error.stackTraceToString().contains(token))
        assertEquals(1, calls.get())
        engine.clearEndpoint()
        assertNull(store.codexRemoteBearerToken)
        assertNull(engine.endpoint.value)
    }

    @Test
    fun shortBearerMayOverlapWorkspaceButCannotAppearInEndpointUrl() = runTest {
        val engine = CodexAppServerEngine(EngineKind.CODEX_REMOTE, secretStore = store, scope = backgroundScope)
        engine.configureEndpoint("wss://example.com/rpc", "work", "/work").getOrThrow()
        engine.selectWorkspace("/work/next").getOrThrow()
        assertEquals("/work/next", engine.endpoint.value!!.workspacePath)
        assertTrue(engine.configureEndpoint("wss://example.com/rpc?token=work", "work", "/other").isFailure)
        assertEquals("wss://example.com/rpc", engine.endpoint.value!!.url)
        assertEquals("work", store.codexRemoteBearerToken)
    }

    @Test
    fun malformedLoginCompletionDoesNotInterruptAnActiveTurn() = runTest {
        val frames = CodexRpcConnectionTest.Frames()
        val logins = mutableListOf<AccountLoginCompletedNotification>()
        val engine = CodexAppServerEngine(
            EngineKind.CODEX_LOCAL, CodexTransportConnector { _, _ -> ConnectedCodexTransport(frames) },
            reducer = reducer, scope = backgroundScope, dynamicToolBridge = bridge,
            onAccountLoginCompleted = { logins.add(it) },
        )
        suspend fun expect(method: String, result: String? = null) {
            val request = CodexJson.parseToJsonElement(frames.outgoing.receive()).jsonObject
            assertEquals(JsonPrimitive(method), request["method"])
            if (result != null) frames.incoming.send("""{"id":${request["id"]},"result":$result}""")
        }
        try {
            withTimeout(5_000) {
                assertTrue(engine.submitPrompt("hello", workspacePath = "/work"))
                expect("initialize", """{"userAgent":"test"}""")
                expect("initialized")
                expect("model/list", "{}")
                expect("account/rateLimits/read", """{"rateLimits":{}}""")
                expect("thread/start", """{"thread":{"id":"th"}}""")
                expect("turn/start", """{"turn":{"id":"t1","status":"inProgress"}}""")
                testScheduler.runCurrent()
                assertEquals("t1", reducer.activeTurnId)

                frames.incoming.send("""{"method":"account/login/completed","params":{"success":{}}}""")
                frames.incoming.send("""{"method":"account/login/completed","params":[]}""")
                frames.incoming.send("""{"method":"account/login/completed","params":{"loginId":"ok","success":true}}""")
                testScheduler.runCurrent()
                assertEquals(listOf(AccountLoginCompletedNotification("ok", true)), logins)
                assertEquals(0, engine.state.value.unknownUpdatesCount)
                assertEquals(TurnPhase.STREAMING, engine.state.value.turnPhase)
                assertTrue(guard.isPromptTurnActive)

                frames.incoming.send("""{"method":"turn/completed","params":{"threadId":"th","turn":{"id":"t1","status":"completed"}}}""")
                assertEquals("completed", engine.state.first { it.turnPhase == TurnPhase.IDLE }.lastStopReason)
                assertFalse(guard.isPromptTurnActive)
                assertEquals(ConnectionState.READY, engine.state.value.connectionState)
            }
        } finally {
            engine.disconnect("done")
        }
    }

    @Test
    fun unexpectedDisconnectRedactsRawTransportDiagnosticsDuringHandshakeAndAfterReady() = runTest {
        for (duringHandshake in listOf(true, false)) {
            val frames = CodexRpcConnectionTest.Frames()
            val transport = object : JsonRpcFrameTransport by frames {
                override fun recentDiagnosticTail() =
                    "driver reset for $token\nAuthorization: Bearer other-secret\npassword=private-value"

                override suspend fun writeFrame(jsonPayload: String) {
                    if (duringHandshake) {
                        frames.incoming.close()
                        return
                    }
                    val frame = CodexJson.parseToJsonElement(jsonPayload).jsonObject
                    val result = when (frame.getValue("method").jsonPrimitive.content) {
                        "initialize" -> """{"userAgent":"test"}"""
                        "initialized" -> return
                        "model/list" -> "{}"
                        "account/rateLimits/read" -> """{"rateLimits":{}}"""
                        "thread/start" -> """{"thread":{"id":"th"}}"""
                        else -> error("Unexpected request")
                    }
                    frames.incoming.send("""{"id":${frame["id"]},"result":$result}""")
                }
            }
            val engine = CodexAppServerEngine(
                EngineKind.CODEX_REMOTE, CodexTransportConnector { _, _ -> ConnectedCodexTransport(transport) },
                secretStore = store, reconnectBackoff = ReconnectBackoffPolicy(maxAttempts = 0), scope = backgroundScope,
            )
            engine.configureEndpoint("wss://example.com/rpc", token, "/work").getOrThrow()
            val connection = engine.ensureConnected("/work")
            if (duringHandshake) {
                assertTrue(connection.isFailure)
            } else {
                assertEquals("th", connection.getOrThrow())
                frames.incoming.close()
            }
            val message = engine.state.first { it.connectionState == ConnectionState.DISCONNECTED }.connectionMessage
            assertTrue(message.contains("driver reset"))
            assertTrue(message.contains("[REDACTED]"))
            assertFalse(message.contains(token))
            assertFalse(message.contains("other-secret"))
            assertFalse(message.contains("private-value"))
            engine.disconnect("done")
        }
    }

    @Test
    fun websocketHandshakeImagesSingleFlightDeltasAndGuardedRemoteTools() = withServer { engine, peer, server ->
        assertEquals("Bearer $token", server.takeRequest(1, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        assertEquals(listOf("initialize", "initialized", "model/list", "account/rateLimits/read", "thread/start"),
            peer.frames.map { it.getValue("method").jsonPrimitive.content })
        val init = peer.params("initialize")
        assertEquals(JsonPrimitive(true), init.getValue("capabilities").jsonObject["experimentalApi"])
        assertEquals(JsonPrimitive("codexdroid"), init.getValue("clientInfo").jsonObject["name"])
        val start = peer.params("thread/start")
        assertEquals(7, start.getValue("dynamicTools").jsonArray.size)
        assertFalse("sandbox" in start)
        assertTrue(engine.state.value.capabilities.usesRemoteWorkspace)
        assertEquals(88.0, engine.state.value.rateLimit!!.remainingPercent, 0.0)
        assertSame(engine, engine.remoteEndpointCapability)
        assertSame(engine, engine.userInputCapability)
        assertSame(engine, engine.steerCapability)
        assertSame(engine, engine.reviewAndHistoryCapability)
        assertFalse(engine.submitPrompt(" ", workspacePath = "/work"))
        engine.submit(attachments = listOf(image))
        assertFalse(engine.submitPrompt("again", workspacePath = "/work"))
        val inputs = peer.params("turn/start").getValue("input").jsonArray
        assertEquals(JsonPrimitive("data:${image.mimeType};base64,AQID"), inputs[1].jsonObject["url"])
        assertTrue(guard.isPromptTurnActive)
        peer.send("""{"method":"turn/started","params":{"threadId":"th","turn":{"id":"t1"}}}""")
        peer.send("""{"method":"item/agentMessage/delta","params":{"threadId":"th","turnId":"t1","itemId":"a","delta":"hello"}}""")
        engine.state.first { it.timeline.lastOrNull() is AgentMessage }
        peer.tool("shot")
        val result = peer.reply("shot")
        assertEquals(JsonPrimitive(true), result["success"])
        val url = result.getValue("contentItems").jsonArray.first().jsonObject.getValue("imageUrl").jsonPrimitive.content
        assertEquals("data:" + "image/webp;base64,AAEC/wQ=", url)
        peer.tool("wrong", "older")
        assertTrue(peer.reply("wrong").toString().contains("[NO_ACTIVE_TURN]"))
        val reader = device.window
        device.window = reader.copy(focusedWindowPackage = HostSecurityGuard.SELF_PACKAGE)
        peer.tool("blocked")
        assertTrue(peer.reply("blocked").toString().contains("[BLOCKED_PACKAGE]"))
        device.window = reader.copy(windowDescriptor = "BiometricPrompt")
        peer.tool("protected")
        assertTrue(peer.reply("protected").toString().contains("[BLOCKED_SYSTEM_WINDOW]"))
        assertEquals(1, device.captures)
        peer.finish("t1")
        val done = engine.state.first { it.turnPhase == TurnPhase.IDLE }
        assertEquals("completed", done.lastStopReason)
        assertFalse((done.timeline.last() as AgentMessage).isStreaming)
        assertEquals(1, peer.requests("turn/start").size)
        assertFalse(guard.isPromptTurnActive)
    }

    @Test
    fun steerPinsExpectedIdAndApprovalsAndInputAreResolvedInOrder() = withServer { engine, peer, _ ->
        assertTrue(engine.steerActiveTurn("idle").isFailure)
        engine.submit()
        engine.steerActiveTurn("focus").getOrThrow()
        assertEquals(JsonPrimitive("t1"), peer.params("turn/steer")["expectedTurnId"])
        peer.send("""{"method":"item/commandExecution/requestApproval","id":"a","params":{"threadId":"th","turnId":"t1","itemId":"cmd","command":"ls"}}""")
        peer.send("""{"method":"item/tool/requestUserInput","id":"q","params":{"threadId":"th","turnId":"t1","itemId":"question","questions":[]}}""")
        engine.state.first { it.pendingApproval?.requestKey == "s:a" }
        assertTrue(engine.steerActiveTurn("waiting").isFailure)
        engine.submitApprovalDecision("s:a", "acceptForSession")
        assertEquals(JsonPrimitive("acceptForSession"), peer.reply("a")["decision"])
        engine.state.first { it.pendingUserInput != null }
        engine.submitUserInputAnswers("s:q", mapOf("color" to listOf("blue")))
        assertEquals(CodexJson.parseToJsonElement("""{"answers":{"color":{"answers":["blue"]}}}"""), peer.reply("q"))
        assertEquals(TurnPhase.STREAMING, engine.state.value.turnPhase)
        assertEquals(1, peer.requests("turn/steer").size)
        engine.cancelActiveTurn()
        engine.state.first { it.lastStopReason == "interrupted" }
        assertFalse(guard.isHalted)
    }

    @Test
    fun lateSteerReplyAndServerRejectionNeverTargetAnotherTurn() =
        withServer(Peer(setOf("turn/steer"))) { engine, peer, _ ->
            engine.submit()
            val late = async { engine.steerActiveTurn("old") }
            val first = peer.await("turn/steer")
            peer.finish("t1")
            engine.state.first { it.turnPhase == TurnPhase.IDLE }
            engine.submit("t2")
            peer.respond(first, """{"turnId":"t1"}""")
            assertTrue(late.await().isFailure)
            val rejected = async { engine.steerActiveTurn("next") }
            val second = peer.await("turn/steer", 2)
            peer.send("""{"id":${second["id"]},"error":{"code":-32602,"message":"stale expectedTurnId"}}""")
            assertTrue(rejected.await().isFailure)
            assertEquals(listOf("t1", "t2"), peer.requests("turn/steer").map {
                it.getValue("params").jsonObject.getValue("expectedTurnId").jsonPrimitive.content
            })
            assertEquals("t2", reducer.activeTurnId)
        }

    @Test
    fun completionBeforeStartReplyDoesNotReclaimTheTurn() =
        withServer(Peer(setOf("turn/start"))) { engine, peer, _ ->
            assertTrue(engine.submitPrompt("first", workspacePath = "/work"))
            val first = peer.await("turn/start")
            peer.finish("first")
            engine.state.first { it.turnPhase == TurnPhase.IDLE }
            assertTrue(engine.submitPrompt("second", workspacePath = "/work"))
            val second = peer.await("turn/start", 2)
            peer.respond(second, """{"turn":{"id":"second"}}""")
            peer.respond(first, """{"turn":{"id":"first"}}""")
            while (reducer.activeTurnId != "second") delay(1)
            engine.steerActiveTurn("focus").getOrThrow()
            assertEquals(JsonPrimitive("second"), peer.params("turn/steer")["expectedTurnId"])
            assertTrue(guard.isPromptTurnActive)
        }

    @Test
    fun historyReviewSelectionAndAccountRequestsUseTypedParameters() = withServer { engine, peer, _ ->
        assertTrue(engine.revertLastTurn().isFailure)
        assertEquals("m", engine.state.value.modelConfigOption!!.currentValue)
        assertEquals("high", engine.state.value.thoughtLevelConfigOption!!.options.single().value)
        engine.selectModel("next").getOrThrow()
        engine.selectEffort("high").getOrThrow()
        assertEquals("next", engine.state.value.modelConfigOption!!.currentValue)
        assertEquals("high", engine.state.value.thoughtLevelConfigOption!!.currentValue)
        assertEquals("high", store.codexRemoteSelectedEffortLevel)
        assertNull(store.codexSelectedEffortLevel)
        engine.submit()
        assertEquals(JsonPrimitive("next"), peer.params("turn/start")["model"])
        assertEquals(JsonPrimitive("high"), peer.params("turn/start")["effort"])
        assertTrue(engine.startCodeReview(ReviewTargetSpec.UncommittedChanges).isFailure)
        assertTrue(engine.forkCurrentSession().isFailure)
        assertTrue(engine.revertLastTurn().isFailure)
        peer.finish("t1")
        engine.state.first { it.turnPhase == TurnPhase.IDLE }
        engine.revertLastTurn().getOrThrow()
        assertEquals(JsonPrimitive("t1"), peer.params("thread/revert")["beforeTurnId"])
        assertTrue(engine.state.value.timeline.none { it is UserMessage })
        engine.startCodeReview(ReviewTargetSpec.Commit("123", "example")).getOrThrow()
        assertEquals("review", reducer.activeTurnId)
        assertTrue(guard.isPromptTurnActive)
        assertEquals(CodexJson.parseToJsonElement(
            """{"threadId":"th","target":{"type":"commit","sha":"123","title":"example"},"delivery":"inline"}""",
        ), peer.params("review/start"))
        peer.finish("review")
        engine.state.first { it.turnPhase == TurnPhase.IDLE }
        assertEquals("fork", engine.forkCurrentSession().getOrThrow())
        assertEquals("fork", engine.state.value.activeSessionId)
        assertEquals("past", reducer.lastCompletedTurnId())
        engine.compactCurrentSession().getOrThrow()
        assertEquals(JsonPrimitive("fork"), peer.params("thread/compact/start")["threadId"])
        engine.listSessions("/work").getOrThrow()
        assertEquals("history", engine.state.value.availableSessions.single().sessionId)
        engine.loadSession("history", "/work").getOrThrow()
        assertEquals(JsonPrimitive("history"), peer.params("thread/resume")["threadId"])
        assertEquals("history", (engine.state.value.timeline.single() as AgentMessage).text)
        assertEquals("test@example.com", engine.readAccount(true).getOrThrow().account?.email)
        assertEquals(JsonPrimitive(true), peer.params("account/read")["refreshToken"])
        assertEquals("code", engine.startAccountLogin(LoginAccountParams.chatgptDeviceCode()).getOrThrow().userCode)
        assertEquals(JsonPrimitive("chatgptDeviceCode"), peer.params("account/login/start")["type"])
        engine.cancelAccountLogin("login").getOrThrow()
        assertEquals(JsonPrimitive("login"), peer.params("account/login/cancel")["loginId"])
        engine.logoutAccount().getOrThrow()
        assertEquals(1, peer.requests("account/logout").size)
        assertEquals("plus", engine.readRateLimits().getOrThrow().planType)
        assertEquals(engine.probeLatencyMs().getOrThrow(), engine.endpoint.value!!.latencyMs)
        engine.startNewSession("/work").getOrThrow()
        assertEquals(2, peer.requests("thread/start").size)
        assertTrue(engine.state.value.timeline.isEmpty())
    }

    @Test
    fun idleDropReinitializesAndResumesTheExistingThread() {
        val next = Peer()
        withServer(second = next) { engine, first, server ->
            first.socket.close(1001, "restart")
            next.await("thread/resume")
            engine.state.first { it.connectionState == ConnectionState.READY }
            assertEquals(2, server.requestCount)
            assertEquals(JsonPrimitive("th"), next.params("thread/resume")["threadId"])
            assertEquals(listOf("initialize", "initialized", "model/list", "account/rateLimits/read", "thread/resume"),
                next.frames.map { it.getValue("method").jsonPrimitive.content })
            assertTrue(next.requests("turn/start").isEmpty())
            assertEquals("history", (engine.state.value.timeline.single() as AgentMessage).text)
            engine.disconnect("done", forgetSession = true)
            assertNull(engine.state.value.activeSessionId)
        }
    }

    @Test
    fun aDropDuringReconnectHandshakeUsesTheNextAttemptAndSuccessResetsTheBudget() {
        val failed = Peer(setOf("initialize"))
        val recovered = Peer()
        withServer(second = failed) { engine, first, server ->
            val again = Peer()
            server.enqueue(MockResponse().withWebSocketUpgrade(recovered))
            server.enqueue(MockResponse().withWebSocketUpgrade(again))
            first.socket.close(1001, "restart")
            failed.await("initialize")
            failed.socket.close(1001, "still restarting")
            recovered.await("thread/resume")
            engine.state.first { it.connectionState == ConnectionState.READY }
            recovered.socket.close(1001, "restart again")
            again.await("thread/resume")
            engine.state.first { it.connectionState == ConnectionState.READY }
            assertEquals(4, server.requestCount)
            assertEquals("th", engine.state.value.activeSessionId)
            assertEquals(1, engine.state.value.timeline.size)
        }
    }

    @Test
    fun disconnectCancelsBackoffAndExhaustionDoesNotStartANewLoop() {
        val policy = ReconnectBackoffPolicy(150, 150, maxAttempts = 1)
        withServer(second = Peer(), backoff = policy) { engine, first, server ->
            first.socket.close(1001, "restart")
            engine.state.first { it.connectionState == ConnectionState.DISCONNECTED }
            engine.disconnect("stop", forgetSession = true)
            delay(220)
            assertEquals(1, server.requestCount)
            assertNull(engine.state.value.activeSessionId)
        }
        val failed = Peer(setOf("initialize"))
        withServer(second = failed, backoff = policy) { engine, first, server ->
            first.socket.close(1001, "restart")
            failed.await("initialize")
            failed.socket.close(1001, "restart")
            engine.state.first { it.connectionState == ConnectionState.DISCONNECTED }
            delay(220)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun promptTimeoutRestoresStreamingThenIdleWatchdogReleasesLeaseAndCutsTransport() =
        withServer(approvalTimeoutMs = 350L, idleTimeoutMs = 200L) { engine, peer, server ->
            engine.submit()
            peer.send("""{"method":"item/tool/requestUserInput","id":"ask","params":{"threadId":"th","turnId":"t1","itemId":"i","questions":[]}}""")
            engine.state.first { it.pendingUserInput != null }
            assertEquals(CodexJson.parseToJsonElement("""{"answers":{}}"""), peer.reply("ask"))
            assertNull(engine.state.value.pendingUserInput)
            assertEquals(TurnPhase.STREAMING, engine.state.value.turnPhase)
            peer.failure.await()
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertFalse(guard.isPromptTurnActive)
            assertEquals("disconnected", engine.state.value.lastStopReason)
            assertEquals(1, server.requestCount)
        }

    @Test
    fun errorWithoutTurnIdDoesNotWedgeTheActiveTurnOrItsLease() = withServer { engine, peer, _ ->
        engine.submit()
        peer.send("""{"method":"error","params":{"threadId":"th","error":{"message":"missing turn"},"willRetry":false}}""")
        val streaming = engine.state.first { it.unknownUpdatesCount == 1 }
        assertEquals(TurnPhase.STREAMING, streaming.turnPhase)
        assertTrue(guard.isPromptTurnActive)
        peer.finish("t1")
        engine.state.first { it.turnPhase == TurnPhase.IDLE }
        assertFalse(guard.isPromptTurnActive)
        engine.submit("t2")
        peer.finish("t2")
        engine.state.first { it.turnPhase == TurnPhase.IDLE }
        assertFalse(guard.isPromptTurnActive)
    }

    @Test
    fun approvalDropAndNonRetryableFailureBothEndTheHostLease() {
        withServer(second = Peer()) { engine, peer, server ->
            engine.submit()
            peer.send("""{"method":"item/fileChange/requestApproval","id":"file","params":{"threadId":"th","turnId":"t1","itemId":"p"}}""")
            engine.state.first { it.pendingApproval != null }
            peer.socket.close(1001, "restart")
            engine.state.first { it.connectionState == ConnectionState.DISCONNECTED }
            delay(150)
            assertEquals(1, server.requestCount)
            assertFalse(guard.isPromptTurnActive)
            assertNull(engine.state.value.pendingApproval)
            assertEquals(CodexSessionStateReducer.INTERRUPTED_CONFIRMATION_MARKER,
                (engine.state.value.timeline.last() as SystemBanner).text)
        }
        withServer { engine, peer, _ ->
            engine.submit()
            peer.send("""{"method":"error","params":{"threadId":"th","turnId":"t1","error":{"message":"failed"},"willRetry":false}}""")
            engine.state.first { it.lastStopReason == "failed" }
            assertFalse(guard.isPromptTurnActive)
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
            assertEquals("failed", (engine.state.value.timeline.last() as SystemBanner).text)
        }
    }

    @Test
    fun streamingDropDoesNotReplayAndManualReconnectOnlyResumesHistory() {
        val next = Peer()
        withServer(second = next) { engine, first, server ->
            engine.submit()
            first.socket.close(1001, "restart")
            val interrupted = engine.state.first { it.connectionState == ConnectionState.DISCONNECTED }
            assertEquals(TurnPhase.IDLE, interrupted.turnPhase)
            assertEquals("disconnected", interrupted.lastStopReason)
            assertEquals(CodexSessionStateReducer.INTERRUPTED_CONFIRMATION_MARKER,
                (interrupted.timeline.last() as SystemBanner).text)
            delay(160)
            assertFalse(guard.isPromptTurnActive)
            assertEquals(1, server.requestCount)
            assertEquals("th", engine.manualReconnect("/work").getOrThrow())
            assertEquals(1, next.requests("thread/resume").size)
            assertTrue(next.requests("turn/start").isEmpty())
        }
    }

    @Test
    fun rejectedInterruptForcesAbortWithoutWaitingForTheDeadline() =
        withServer(Peer(setOf("turn/interrupt"))) { engine, peer, _ ->
            engine.submit()
            val stopping = async { engine.emergencyStop(timeoutMs = 30_000) }
            val interrupt = peer.await("turn/interrupt")
            peer.send("""{"id":${interrupt["id"]},"error":{"code":-32603,"message":"cannot stop"}}""")
            assertEquals(StopOutcome.HARD_KILLED_UNCONFIRMED, stopping.await())
            peer.failure.await()
            assertTrue(guard.isHalted)
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
        }

    @Test
    fun startFailureDoesNotRetainTheTurnOrExposeAServerEchoedBearer() =
        withServer(Peer(setOf("turn/start"))) { engine, peer, _ ->
            val failed = CompletableDeferred<Throwable>()
            assertTrue(engine.submitPrompt("test", workspacePath = "/work") { failed.complete(it) })
            val request = peer.await("turn/start")
            assertTrue(guard.isPromptTurnActive)
            peer.send("""{"id":${request["id"]},"error":{"code":-32602,"message":"$token","data":{"detail":"$token"}}}""")
            assertFalse(failed.await().stackTraceToString().contains(token))
            assertFalse(engine.state.value.toString().contains(token))
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
            assertFalse(guard.isPromptTurnActive)
        }

    @Test
    fun cooperativeEmergencyStopCancelsPromptsAndRecordsLocalLatencies() = withServer { engine, peer, _ ->
        engine.submit()
        peer.send("""{"method":"item/fileChange/requestApproval","id":"file","params":{"threadId":"th","turnId":"t1","itemId":"patch"}}""")
        engine.state.first { it.pendingApproval != null }
        assertEquals(StopOutcome.COOPERATIVE_CANCELLED, engine.emergencyStop())
        assertEquals(JsonPrimitive("cancel"), peer.reply("file")["decision"])
        assertEquals(CodexJson.parseToJsonElement("""{"threadId":"th","turnId":"t1"}"""), peer.params("turn/interrupt"))
        assertTrue(guard.isHalted)
        assertFalse(guard.isPromptTurnActive)
        assertNull(engine.state.value.pendingApproval)
        assertEquals("interrupted", engine.state.value.lastStopReason)
        assertEquals(ConnectionState.READY, engine.state.value.connectionState)
        val metrics = telemetry.stats.value.lastEvent!!
        assertEquals(StopOutcome.COOPERATIVE_CANCELLED, metrics.acpOutcome)
        assertTrue(metrics.guardHaltLatencyMs <= 50)
        assertTrue(metrics.driverKillLatencyMs <= 500)
        assertTrue(metrics.driverCancelSucceeded)
        assertEquals(StopOutcome.NO_ACTIVE_TURN, engine.emergencyStop(stopBackend = true))
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
        peer.closing.await()
    }

    @Test
    fun hungInterruptStopsBlockedDriverRejectsMoreCallsAndPhysicallyAbortsWebSocket() {
        val capture = DynamicToolDeviceBridgeTest.BlockedCapture(guard)
        withServer(Peer(setOf("turn/interrupt")), tools = capture.remote) { engine, peer, server ->
            engine.submit()
            peer.tool("capture")
            capture.entered.await()
            val outcome = async { engine.emergencyStop(timeoutMs = 500L) }
            peer.await("turn/interrupt")
            assertTrue(guard.isHalted)
            withTimeout(500) { capture.killed.await() }
            val commands = capture.calls.get()
            peer.tool("late")
            assertTrue(peer.reply("late").toString().contains("[HALTED]"))
            assertEquals(commands, capture.calls.get())
            val aborted = peer.reply("capture")
            assertEquals(JsonPrimitive(false), aborted["success"])
            assertFalse(aborted.toString().contains("inputImage"))
            assertEquals(StopOutcome.HARD_KILLED_TIMEOUT, outcome.await())
            peer.failure.await()
            assertFalse(peer.closing.isCompleted)
            assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
            assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            assertEquals(1, server.requestCount)
            val metrics = telemetry.stats.value.lastEvent!!
            assertTrue(metrics.guardHaltLatencyMs <= 50)
            assertTrue(metrics.driverKillLatencyMs <= 500)
            assertEquals(StopOutcome.HARD_KILLED_TIMEOUT, metrics.acpOutcome)
        }
    }

    @Test
    fun localStdioMergesMcpConfigAndUsesInjectedProcessAbort() = runBlocking {
        val fromProcess = PipedInputStream(8192)
        val writer = PipedOutputStream(fromProcess).bufferedWriter()
        val toProcess = PipedInputStream(8192)
        val transport = BoundedStdioFrameTransport(fromProcess, PipedOutputStream(toProcess))
        val killed = CompletableDeferred<Unit>()
        val frames = CopyOnWriteArrayList<JsonObject>()
        val config = CodexJson.parseToJsonElement("""{"mcp_servers":{"device":{"url":"http://127.0.0.1:123/mcp"}}}""").jsonObject
        val engine = CodexAppServerEngine(EngineKind.CODEX_LOCAL, transportConnector = CodexTransportConnector { path, remote ->
            assertEquals("/work", path)
            assertNull(remote)
            ConnectedCodexTransport(transport, localMcpConfigProvider = { config }) { killed.complete(Unit); writer.close() }
        }, reducer = reducer)
        val process = launch(Dispatchers.IO) {
            toProcess.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val frame = CodexJson.parseToJsonElement(line).jsonObject
                    frames.add(frame)
                    val result = when (frame["method"]?.jsonPrimitive?.content) {
                        "initialize" -> """{"userAgent":"local"}"""
                        "model/list", "account/rateLimits/read" -> null
                        "thread/start" -> """{"thread":{"id":"local"}}"""
                        "turn/start" -> """{"turn":{"id":"t1"}}"""
                        else -> continue
                    }
                    val payload = if (result != null) """"result":$result""" else """"error":{"code":-32601,"message":"offline"}"""
                    writer.write("""{"id":${frame["id"]},$payload}""")
                    writer.newLine()
                    writer.flush()
                }
            }
        }
        try {
            withTimeout(5_000) {
                assertNull(engine.remoteEndpointCapability)
                engine.submit()
                val start = frames.single { it["method"] == JsonPrimitive("thread/start") }.getValue("params").jsonObject
                assertEquals(config, start["config"])
                assertEquals(JsonPrimitive("danger-full-access"), start["sandbox"])
                assertFalse("dynamicTools" in start)
                assertEquals(StopOutcome.HARD_KILLED_TIMEOUT, engine.emergencyStop(100))
                assertTrue(killed.isCompleted)
                assertTrue(transport.isClosed)
            }
        } finally {
            writer.close()
            engine.disconnect("done")
            process.cancelAndJoin()
        }
    }

    @Test
    fun disconnectInvalidatesAPendingConnectorBeforeItCanPublishOrOpenATurn() = runTest {
        val entered = CompletableDeferred<Unit>()
        val engine = CodexAppServerEngine(EngineKind.CODEX_LOCAL, CodexTransportConnector { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }, scope = backgroundScope)
        val connecting = async { engine.ensureConnected("/work") }
        entered.await()
        engine.disconnect("stop", forgetSession = true)
        assertTrue(connecting.await().isFailure)
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
        assertNull(engine.state.value.activeSessionId)
    }

    @Test
    fun clearingEndpointCancelsPendingLatencyProbeAndRemovesCredentials() = runTest {
        val entered = CompletableDeferred<Unit>()
        val engine = CodexAppServerEngine(EngineKind.CODEX_REMOTE, CodexTransportConnector { _, _ ->
            entered.complete(Unit)
            awaitCancellation()
        }, store, scope = backgroundScope)
        engine.configureEndpoint("wss://example.com", token, "/work").getOrThrow()
        val probe = async { engine.probeLatencyMs() }
        entered.await()
        engine.clearEndpoint()
        assertTrue(probe.await().isFailure)
        assertNull(store.codexRemoteBearerToken)
        assertNull(engine.endpoint.value)
    }
}
