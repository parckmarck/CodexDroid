package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_LOCAL
import io.evanescia.agydroid.core.agent.model.EngineKind.CODEX_REMOTE
import io.evanescia.agydroid.core.agent.model.StopOutcome
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.codex.engine.CodexTransportConnector
import io.evanescia.agydroid.core.codex.engine.ConnectedCodexTransport
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallParams
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.driver.ShellCommandDriver
import io.evanescia.agydroid.core.device.driver.ShizukuDriver
import io.evanescia.agydroid.core.mcp.HostSecurityGuard.AuthorizationMode
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import io.evanescia.agydroid.core.runtime.EmergencyStopTelemetry
import io.evanescia.agydroid.core.runtime.InMemoryHostSecretStore
import io.evanescia.agydroid.core.runtime.StopTriggerSource
import io.evanescia.agydroid.core.runtime.codex.CodexModelHostFacade
import io.evanescia.agydroid.core.runtime.executeStopPipeline
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch

class CodexLifecycleRegressionTest {
    private val store = InMemoryHostSecretStore(
        codexRemoteEndpointUrl = "wss://dev.example/rpc",
        codexRemoteBearerToken = "capability",
        codexRemoteWorkspacePath = "/repo",
    )

    private class Peer(val frames: CodexRpcConnectionTest.Frames = CodexRpcConnectionTest.Frames()) :
        JsonRpcFrameTransport by frames {
        val methods = mutableListOf<String>()
        val starts = mutableListOf<JsonObject>()
        var init = """{"userAgent":"fixture"}"""
        var model = "initial"
        var beforeClose: () -> Unit = {}
        val turnStarted = CompletableDeferred<Unit>()
        var interrupt: () -> Unit = {}

        override fun close() {
            beforeClose()
            frames.close()
        }

        override suspend fun writeFrame(jsonPayload: String) {
            val frame = CodexJson.parseToJsonElement(jsonPayload).jsonObject
            val method = frame.getValue("method").jsonPrimitive.content
            methods += method
            val params = frame["params"] as? JsonObject
            val cursor = params?.get("cursor")?.jsonPrimitive?.content
            val result = when (method) {
                "initialize" -> init
                "initialized" -> return
                "account/rateLimits/read" -> """{"rateLimits":{}}"""
                "model/list" -> {
                    val id = if (cursor == null) model else "$model-$cursor"
                    // The repeated cursor must terminate pagination without duplicating a page.
                    """{"data":[{"id":"$id","model":"$id"}],"nextCursor":"next"}"""
                }
                "thread/start" -> {
                    starts += requireNotNull(params)
                    """{"thread":{"id":"thread-${starts.size}"}}"""
                }
                "thread/list" -> {
                    assertEquals("/repo", params!!.getValue("cwd").jsonPrimitive.content)
                    val n = cursor?.toInt() ?: 0
                    """{"data":[{"id":"item-$n"}],"nextCursor":"${n + 1}"}"""
                }
                "turn/start" -> {
                    turnStarted.complete(Unit)
                    """{"turn":{"id":"t1","status":"inProgress"}}"""
                }
                "turn/interrupt" -> return interrupt()
                else -> error("Unexpected method $method")
            }
            frames.incoming.send("""{"id":${frame["id"]},"result":$result}""")
        }
    }

    @Test fun probeRequiresProtocolHandshakeButNeverCreatesAThreadOrLosesOfflineCredentials() = runTest {
        var peer = Peer().apply { init = "{}" }
        val engine = CodexAppServerEngine(CODEX_REMOTE, CodexTransportConnector { path, endpoint ->
            assertEquals("/repo", path)
            assertEquals("capability", endpoint?.bearerToken)
            ConnectedCodexTransport(peer)
        }, store, scope = backgroundScope)
        assertTrue(engine.probeLatencyMs().isFailure)
        assertEquals(listOf("initialize"), peer.methods)
        assertTrue(peer.isClosed)
        assertNull(engine.endpoint.value!!.latencyMs)
        assertEquals("capability", store.codexRemoteBearerToken)
        peer = Peer()
        assertEquals(engine.probeLatencyMs().getOrThrow(), engine.endpoint.value!!.latencyMs)
        assertEquals(listOf("initialize", "initialized"), peer.methods)
        assertTrue(peer.isClosed)
        assertNull(engine.state.value.activeSessionId)
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
    }

    @Test fun rejectedInitializationReportsPromptFailureOnlyAfterThePeerHasClosed() = runTest {
        val peer = Peer().apply { init = "{}" }
        val engine = CodexAppServerEngine(CODEX_LOCAL, CodexTransportConnector { _, _ ->
            ConnectedCodexTransport(peer)
        }, scope = backgroundScope)
        val failure = CompletableDeferred<Throwable>()
        assertTrue(engine.submitPrompt("test", workspacePath = "/repo") {
            assertTrue(peer.isClosed)
            failure.complete(it)
        })
        testScheduler.runCurrent()
        assertTrue(failure.isCompleted)
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
        assertEquals(TurnPhase.IDLE, engine.state.value.turnPhase)
    }

    @Test fun offlineRefreshOnlyInitializesRpcAndFullCredentialClearRevokesTheLink() = runTest {
        val peer = Peer()
        val engine = CodexAppServerEngine(CODEX_REMOTE, CodexTransportConnector { _, _ ->
            ConnectedCodexTransport(peer)
        }, store, scope = backgroundScope)
        assertEquals(listOf("initial", "initial-next"), engine.refreshModels(force = true))
        assertEquals(2, peer.methods.count { it == "model/list" })
        assertTrue(peer.starts.isEmpty())
        assertTrue(store.clearAuthSecretsSynchronously())
        assertNull(engine.endpoint.value)
        assertNull(store.codexRemoteBearerToken)
        assertTrue(peer.isClosed)
        assertTrue(engine.ensureRpcInitialized().isFailure)
    }

    @Test fun modelRefreshReplacesCachedPagesAndUnboundedHistoryStopsAtTwentyPages() = runTest {
        val peer = Peer()
        val engine = CodexAppServerEngine(CODEX_REMOTE, CodexTransportConnector { _, _ ->
            ConnectedCodexTransport(peer)
        }, store, scope = backgroundScope)
        try {
            engine.ensureConnected("/repo").getOrThrow()
            assertEquals(listOf("initial", "initial-next"), engine.listAvailableModelIds())
            assertEquals(2, peer.methods.count { it == "model/list" })
            peer.model = "fresh"
            assertEquals(listOf("fresh", "fresh-next"), CodexModelHostFacade(engine, store).queryAvailableModels())
            assertEquals(4, peer.methods.count { it == "model/list" })
            engine.listSessions("/repo").getOrThrow()
            assertEquals(20, peer.methods.count { it == "thread/list" })
            assertEquals((0..19).map { "item-$it" }, engine.state.value.availableSessions.map { it.sessionId })
        } finally {
            engine.disconnect("done")
        }
    }

    @Test fun switchingWaitsForVerifiedCloseAndDoesNotPersistFailedSwitches() = runTest {
        val peer = Peer()
        val engine = CodexAppServerEngine(CODEX_LOCAL, CodexTransportConnector { _, _ ->
            ConnectedCodexTransport(peer)
        }, scope = backgroundScope)
        val remote = CodexAppServerEngine(CODEX_REMOTE, secretStore = store, scope = backgroundScope)
        val router = EngineOrchestrator(listOf(engine, remote), CODEX_LOCAL) { store.lastActiveEngineKind = it.name }
        engine.ensureConnected("/repo").getOrThrow()
        var attempts = 0
        peer.beforeClose = {
            assertEquals(ConnectionState.READY, engine.state.value.connectionState)
            assertEquals(engine, router.activeEngine.value)
            if (++attempts == 1) throw IOException("not reaped")
        }
        assertTrue(router.switchTo(CODEX_REMOTE).exceptionOrNull() is IOException)
        assertEquals(engine, router.activeEngine.value)
        assertNull(store.lastActiveEngineKind)
        assertEquals(remote, router.switchTo(CODEX_REMOTE).getOrThrow())
        assertEquals(2, attempts)
        assertTrue(peer.isClosed)
        assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
        assertEquals(CODEX_REMOTE.name, store.lastActiveEngineKind)
    }

    @Test fun changingDeviceGrantsRebuildsDynamicToolsAtIdleAndAfterLiveTurn() = runTest {
        val server = LocalMcpServer()
        val guard = server.securityGuard
        guard.setAuthorizationMode(AuthorizationMode.DISABLED)
        var peer = Peer()
        val engine = CodexAppServerEngine(CODEX_REMOTE, CodexTransportConnector { _, _ ->
            ConnectedCodexTransport(peer)
        }, store, dynamicToolBridge = DynamicToolDeviceBridge(server), scope = backgroundScope)
        try {
            engine.ensureConnected("/repo").getOrThrow()
            assertFalse("dynamicTools" in peer.starts.single())
            guard.setAuthorizationMode(AuthorizationMode.OBSERVE_ONLY)
            engine.invalidateDynamicTools()
            assertTrue(peer.isClosed)
            assertNull(engine.state.value.activeSessionId)
            peer = Peer()
            engine.ensureConnected("/repo").getOrThrow()
            assertEquals(2, peer.starts.single().getValue("dynamicTools").jsonArray.size)
            assertTrue(engine.submitPrompt("test", workspacePath = "/repo"))
            testScheduler.runCurrent()
            assertTrue(guard.isPromptTurnActive)
            guard.setAuthorizationMode(AuthorizationMode.DISABLED)
            engine.invalidateDynamicTools()
            assertFalse(guard.isPromptTurnActive)
            peer.frames.incoming.send(
                """{"method":"turn/completed","params":{"threadId":"thread-1","turn":{"id":"t1","status":"completed"}}}""",
            )
            engine.state.first { it.turnPhase == TurnPhase.IDLE && it.activeSessionId == null }
            assertEquals("thread-2", engine.ensureConnected("/repo").getOrThrow())
            assertFalse("dynamicTools" in peer.starts.last())
            assertFalse("thread/resume" in peer.methods)
        } finally {
            engine.disconnect("done")
        }
    }

    @Test fun stalledDriverAndInterruptWriteCannotDelayPhysicalAbort() = verifyPhysicalAbort(cancelFirst = false)

    @Test fun stalledEarlierTurnCancellationCannotBlockEmergencyStop() = verifyPhysicalAbort(cancelFirst = true)

    private fun verifyPhysicalAbort(cancelFirst: Boolean) = runBlocking {
        val release = CountDownLatch(1)
        val commandEntered = CompletableDeferred<Unit>()
        val driverEntered = CompletableDeferred<Unit>()
        val interruptEntered = CompletableDeferred<Unit>()
        val aborted = CompletableDeferred<Long>()
        val driver = object : ShellCommandDriver.CommandTransport {
            override fun killActiveCommands(): Int {
                driverEntered.complete(Unit)
                release.await()
                return 0
            }
            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long) = error("unexpected paste")
            override suspend fun execute(
                script: String, stdinBytes: ByteArray?, timeoutMs: Long, maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult {
                commandEntered.complete(Unit)
                release.await()
                return ShellCommandDriver.RawCommandResult(-1, byteArrayOf(), "aborted", cancelled = true)
            }
        }
        val server = LocalMcpServer(deviceRouter = DeviceControlRouter(
            shizukuDriverOverride = ShizukuDriver(transportOverride = driver),
            shizukuReadyProbe = { true },
        ))
        server.securityGuard.setDeviceControlAuthorized(true)
        val bridge = DynamicToolDeviceBridge(server)
        val telemetry = EmergencyStopTelemetry()
        val peer = Peer().apply { interrupt = { interruptEntered.complete(Unit); release.await() } }
        val engine = CodexAppServerEngine(CODEX_LOCAL, CodexTransportConnector { _, _ ->
            ConnectedCodexTransport(peer) { aborted.complete(System.nanoTime()) }
        }, dynamicToolBridge = bridge, emergencyStopTelemetry = telemetry,
            driverCancelTimeoutMs = if (cancelFirst) 75 else 600)
        try {
            withTimeout(3_000) {
                engine.ensureConnected("/repo").getOrThrow()
                assertTrue(engine.submitPrompt("test", workspacePath = "/repo"))
                peer.turnStarted.await()
            }
            if (cancelFirst) {
                launch(Dispatchers.IO) {
                    bridge.handleToolCall(DynamicToolCallParams("thread-1", "t1", "tree", "device_ui_tree"))
                }
                withTimeout(3_000) {
                    commandEntered.await()
                    engine.cancelActiveTurn()
                    driverEntered.await()
                    assertFalse(server.securityGuard.isPromptTurnActive)
                }
            }
            val timeout = if (cancelFirst) 200L else 100L
            val start = System.nanoTime()
            val stop = async(Dispatchers.IO) { engine.emergencyStop(timeoutMs = timeout, stopBackend = true) }
            withTimeout(1_000) {
                driverEntered.await()
                interruptEntered.await()
                val elapsed = (aborted.await() - start) / 1_000_000
                assertTrue("Physical abort took ${elapsed}ms", elapsed in (timeout - 20)..(timeout + 300))
                if (!cancelFirst) assertFalse(stop.isCompleted)
                assertEquals(StopOutcome.HARD_KILLED_TIMEOUT, stop.await())
                val metrics = telemetry.stats.value.lastEvent!!
                assertFalse(metrics.driverCancelSucceeded)
                assertTrue(metrics.driverCancelError!!.contains("timeout"))
                assertEquals(ConnectionState.DISCONNECTED, engine.state.value.connectionState)
            }
        } finally {
            release.countDown()
            engine.disconnect("done")
        }
    }

    @Test fun hostPipelineAndStandaloneStopEachTripTheGuardExactlyOnce() = runTest {
        val server = LocalMcpServer()
        val guard = server.securityGuard
        val telemetry = EmergencyStopTelemetry()
        val engine = CodexAppServerEngine(CODEX_REMOTE, dynamicToolBridge = DynamicToolDeviceBridge(server),
            emergencyStopTelemetry = telemetry, scope = backgroundScope)
        val router = EngineOrchestrator(listOf(engine), CODEX_REMOTE)
        val before = guard.haltEpoch
        router.executeStopPipeline(System.nanoTime(), StopTriggerSource.API, server, telemetry, 100, false) {}
        assertTrue(guard.isHalted)
        assertEquals(before + 1, guard.haltEpoch)
        assertEquals(1L, telemetry.stats.value.totalTriggers)
        guard.resetEmergencyHalt()
        engine.emergencyStop()
        assertTrue(guard.isHalted)
        assertEquals(before + 2, guard.haltEpoch)
        assertEquals(2L, telemetry.stats.value.totalTriggers)
    }
}
