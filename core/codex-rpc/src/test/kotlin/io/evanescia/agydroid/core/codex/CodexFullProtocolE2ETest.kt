package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.agent.engine.ReviewTargetSpec
import io.evanescia.agydroid.core.agent.model.*
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry.*
import io.evanescia.agydroid.core.codex.CodexAppServerEngineTest.Peer
import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.client.CodexSessionStateReducer
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.transport.InsecurePlaintextWebSocketException
import io.evanescia.agydroid.core.codex.transport.ReconnectBackoffPolicy
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.driver.AccessibilityDriver
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CodexFullProtocolE2ETest {
    private val workspace = "/remote/repo"
    private val token = "capability-token-61ce4381"
    private val server = MockWebServer()
    private val url get() = "ws://127.0.0.1:${server.port}/rpc"
    private val upgrades = Channel<Peer>(Channel.UNLIMITED)
    private val networkAttempts = AtomicInteger()
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        networkAttempts.incrementAndGet()
        val request = chain.request()
        if (request.url.host != "127.0.0.1") throw IOException("Non-loopback request in test")
        chain.proceed(request)
    }.build()
    private val device = DynamicToolDeviceBridgeTest.FakeDevice()
    private val driver = AccessibilityDriver(30, bridge = device)
    private val guard = HostSecurityGuard().apply {
        setAuthorizationMode(HostSecurityGuard.AuthorizationMode.OBSERVE_ONLY)
    }
    private val mcp = LocalMcpServer(guard, DeviceControlRouter(
        driver.displayScaler, accessibilityDriverOverride = driver, shizukuReadyProbe = { false },
        rootReadyProbe = { false }, accessibilityEnabledProbe = { true }, sdkIntProvider = { 30 },
        accessibilityConnectedProbe = { true },
    ))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reducer = CodexSessionStateReducer(scope = scope)
    private val engine = CodexAppServerEngine(
        EngineKind.CODEX_REMOTE, dynamicToolBridge = DynamicToolDeviceBridge(mcp), reducer = reducer,
        okHttpClient = client, scope = scope, requestTimeoutMs = 5_000,
        reconnectBackoff = ReconnectBackoffPolicy(maxAttempts = 0),
    )

    private fun withServer(test: suspend CoroutineScope.() -> Unit) = runBlocking {
        server.use {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/rpc") return MockResponse().setResponseCode(404)
                    if (request.getHeader("Authorization") != "Bearer $token") {
                        return MockResponse().setResponseCode(401).setBody("Rejected ${request.getHeader("Authorization")}")
                    }
                    val peer = Peer(hold = setOf("turn/interrupt"))
                    upgrades.trySend(peer).getOrThrow()
                    return MockResponse().withWebSocketUpgrade(peer)
                }
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            try {
                withTimeout(15_000, test)
            } finally {
                try {
                    try {
                        engine.disconnect("done", forgetSession = true)
                    } finally {
                        scope.coroutineContext.job.cancelAndJoin()
                        mcp.stop()
                    }
                } finally {
                    client.dispatcher.cancelAll()
                    client.connectionPool.evictAll()
                    client.dispatcher.executorService.shutdown()
                    assertTrue(client.dispatcher.executorService.awaitTermination(3, TimeUnit.SECONDS))
                }
            }
        }
    }

    private suspend fun connect(): Peer {
        engine.configureEndpoint(url, token, workspace).getOrThrow()
        assertTrue(engine.probeLatencyMs().getOrThrow() >= 0L)
        upgrades.receive().closing.await()
        assertEquals("th", engine.ensureConnected(workspace).getOrThrow())
        assertEquals(ConnectionState.READY, engine.state.value.connectionState)
        return upgrades.receive()
    }

    @Test fun rejectsPublicPlaintextBeforeConnectingAndRedactsUnauthorizedUpgrade() = withServer {
        val invalid = engine.configureEndpoint("ws://8.8.8.8:8765/rpc", token, workspace).exceptionOrNull()!!
        assertTrue(generateSequence<Throwable>(invalid) { it.cause }.any { it is InsecurePlaintextWebSocketException })
        assertNull(engine.endpoint.value)
        assertEquals(0, networkAttempts.get())
        assertEquals(0, server.requestCount)

        val wrong = "wrong-capability-token"
        engine.configureEndpoint(url, wrong, workspace).getOrThrow()
        val error = checkNotNull(engine.ensureConnected(workspace).exceptionOrNull()) { "Accepted invalid token" }
        val request = requireNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        assertEquals(1, networkAttempts.get())
        assertEquals("/rpc", request.path)
        assertEquals("Bearer $wrong", request.getHeader("Authorization"))
        assertFalse(upgrades.tryReceive().isSuccess)
        assertFalse(error.stackTraceToString().contains(wrong))
        assertFalse(engine.state.value.connectionMessage.contains(wrong))
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
    }

    private suspend fun startTurn(peer: Peer) {
        val image = ImageAttachmentPayload("sample.png", "image/png", 1, 1, 3, "AQID")
        assertTrue(engine.submitPrompt("Inspect and patch", listOf(image), workspace))
        peer.await("turn/start")
        while (reducer.activeTurnId != "t1") delay(2)
        assertEquals(TurnPhase.STREAMING, engine.state.value.turnPhase)
        assertTrue(guard.isPromptTurnActive)
        val input = peer.params("turn/start").getValue("input").jsonArray
        assertEquals(2, input.size)
        assertEquals(JsonPrimitive("text"), input[0].jsonObject["type"])
        assertEquals(JsonPrimitive("Inspect and patch"), input[0].jsonObject["text"])
        assertEquals(JsonPrimitive("image"), input[1].jsonObject["type"])
        assertEquals(JsonPrimitive("data:${image.mimeType};base64,AQID"), input[1].jsonObject["url"])
    }

    private suspend fun checkPatchAndQuestion(peer: Peer) {
        fun event(method: String, fields: String, id: String? = null) {
            val request = if (id == null) "" else """"id":"$id","""
            peer.send("""{${request}"method":"$method","params":{"threadId":"th","turnId":"t1",$fields}}""")
        }
        event("item/reasoning/summaryTextDelta", """"itemId":"r","summaryIndex":0,"delta":"Inspecting"""")
        event("item/agentMessage/delta", """"itemId":"a","delta":"Found boundary"""")
        event("turn/plan/updated", """"plan":[{"step":"Patch","status":"inProgress"}]""")
        event("item/started", """"item":{"id":"p","type":"fileChange","status":"inProgress","changes":[]}""")
        event("item/fileChange/patchUpdated",
            """"itemId":"p","changes":[{"path":"a.kt","kind":{"type":"update"},"diff":"@@ -1 +1 @@\n-old\n+new"}]""")
        event("item/fileChange/requestApproval", """"itemId":"p"""", "patch")
        val waiting = engine.state.first { it.pendingApproval != null }
        val approval = requireNotNull(waiting.pendingApproval)
        assertEquals(TurnPhase.WAITING_APPROVAL, waiting.turnPhase)
        assertEquals(ApprovalKind.FILE_PATCH, approval.kind)
        assertEquals("--- a/a.kt\n+++ b/a.kt\n@@ -1 +1 @@\n-old\n+new", approval.unifiedDiff)
        assertEquals(4, approval.options.size)
        assertEquals(setOf("accept", "acceptForSession", "decline", "cancel"), approval.options.map { it.optionId }.toSet())
        assertEquals(approval.unifiedDiff, waiting.timeline.filterIsInstance<ToolCallCard>().single().unifiedDiff)
        assertTrue(waiting.timeline.any { it is AgentMessage && it.thoughtText == "Inspecting" })
        assertTrue(waiting.timeline.any { it is AgentMessage && it.text == "Found boundary" })
        assertEquals("Patch", waiting.timeline.filterIsInstance<PlanCard>().single().entries.single().content)
        engine.submitApprovalDecision(approval.requestKey, "acceptForSession")
        assertEquals(CodexJson.parseToJsonElement("""{"decision":"acceptForSession"}"""), peer.reply("patch"))

        event("item/tool/requestUserInput",
            """"itemId":"q","questions":[{"id":"scope","header":"Tests","question":"Which tests?"}]""", "ask")
        val question = requireNotNull(engine.state.first { it.pendingUserInput != null }.pendingUserInput)
        assertEquals("scope", question.questions.single().id)
        assertEquals("Which tests?", question.questions.single().question)
        engine.submitUserInputAnswers(question.requestKey, mapOf("scope" to listOf("boundary")))
        assertEquals(CodexJson.parseToJsonElement("""{"answers":{"scope":{"answers":["boundary"]}}}"""), peer.reply("ask"))
        engine.state.first { it.turnPhase == TurnPhase.STREAMING && it.pendingUserInput == null }
    }

    @Test fun streamedPatchApprovalDeviceSecurityAndReviewHistoryShareOneConnection() = withServer {
        val peer = connect()
        assertEquals(listOf("initialize", "initialized", "model/list", "account/rateLimits/read", "thread/start"),
            peer.frames.map { it.getValue("method").jsonPrimitive.content })
        assertEquals(JsonPrimitive(true), peer.params("initialize").getValue("capabilities").jsonObject["experimentalApi"])
        val thread = peer.params("thread/start")
        assertEquals(JsonPrimitive(workspace), thread["cwd"])
        assertEquals(setOf("device_screenshot", "device_ui_tree"),
            thread.getValue("dynamicTools").jsonArray.map { it.jsonObject.getValue("name").jsonPrimitive.content }.toSet())
        startTurn(peer)
        checkPatchAndQuestion(peer)
        engine.steerActiveTurn("Add boundary test").getOrThrow()
        val steer = peer.params("turn/steer")
        assertEquals(JsonPrimitive("t1"), steer["expectedTurnId"])
        assertEquals(JsonPrimitive("Add boundary test"), steer.getValue("input").jsonArray.single().jsonObject["text"])

        peer.tool("allowed")
        val allowed = peer.reply("allowed")
        assertEquals(JsonPrimitive(true), allowed["success"])
        val content = allowed.getValue("contentItems").jsonArray.map { it.jsonObject }
        assertTrue(content.any { it["type"] == JsonPrimitive("inputImage") && "imageUrl" in it })
        val metadata = content.single { it["type"] == JsonPrimitive("inputText") }.getValue("text").jsonPrimitive.content
        assertEquals(JsonPrimitive(576), CodexJson.parseToJsonElement(metadata).jsonObject["scaledWidth"])
        assertEquals(1, device.captures)
        device.window = device.window.copy(focusedWindowPackage = HostSecurityGuard.SELF_PACKAGE)
        peer.tool("protected")
        val denied = peer.reply("protected")
        assertEquals(JsonPrimitive(false), denied["success"])
        assertTrue("[BLOCKED_PACKAGE]" in denied.toString())
        assertEquals(1, device.captures)

        peer.finish("t1")
        assertEquals("completed", engine.state.first { it.turnPhase == TurnPhase.IDLE }.lastStopReason)
        assertFalse(guard.isPromptTurnActive)
        engine.startCodeReview(ReviewTargetSpec.UncommittedChanges).getOrThrow()
        assertEquals(JsonPrimitive("uncommittedChanges"), peer.params("review/start").getValue("target").jsonObject["type"])
        peer.finish("review")
        engine.state.first { it.turnPhase == TurnPhase.IDLE }
        assertEquals("fork", engine.forkCurrentSession().getOrThrow())
        assertEquals(JsonPrimitive("th"), peer.params("thread/fork")["threadId"])
        engine.compactCurrentSession().getOrThrow()
        assertEquals(JsonPrimitive("fork"), peer.params("thread/compact/start")["threadId"])
        engine.revertLastTurn().getOrThrow()
        assertEquals(JsonPrimitive("fork"), peer.params("thread/revert")["threadId"])
        assertEquals(JsonPrimitive("past"), peer.params("thread/revert")["beforeTurnId"])
        assertEquals(2, server.requestCount)
    }

    @Test fun stalledInterruptBlocksToolsBeforePhysicallyAbortingTheSocket() = withServer {
        val peer = connect()
        startTurn(peer)
        withTimeout(2_000) {
            val stop = async { engine.emergencyStop(timeoutMs = 400L, stopBackend = false) }
            peer.await("turn/interrupt")
            assertTrue(guard.isHalted)
            assertFalse(guard.isPromptTurnActive)
            peer.tool("after-halt")
            val denied = peer.reply("after-halt")
            assertEquals(JsonPrimitive(false), denied["success"])
            assertTrue("[HALTED]" in denied.toString())
            assertEquals(0, device.captures)
            assertEquals(StopOutcome.HARD_KILLED_TIMEOUT, stop.await())
            peer.failure.await()
        }
        assertFalse(peer.closing.isCompleted)
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
        assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
        assertTrue(guard.isHalted)
    }
}
