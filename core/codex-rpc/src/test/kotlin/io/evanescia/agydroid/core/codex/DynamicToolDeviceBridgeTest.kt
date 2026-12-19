package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.codex.bridge.DynamicToolDeviceBridge
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallParams
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallResponse
import io.evanescia.agydroid.core.codex.transport.CodexRpcConnection
import io.evanescia.agydroid.core.device.DeviceControlRouter
import io.evanescia.agydroid.core.device.DeviceController
import io.evanescia.agydroid.core.device.DeviceController.ForegroundWindowSnapshot as Window
import io.evanescia.agydroid.core.device.DisplayScaler
import io.evanescia.agydroid.core.device.driver.AccessibilityBridge
import io.evanescia.agydroid.core.device.driver.AccessibilityDriver
import io.evanescia.agydroid.core.device.driver.ShellCommandDriver
import io.evanescia.agydroid.core.device.driver.ShizukuDriver
import io.evanescia.agydroid.core.mcp.DeviceToolRegistry
import io.evanescia.agydroid.core.mcp.HostSecurityGuard
import io.evanescia.agydroid.core.mcp.HostSecurityGuard.AuthorizationMode
import io.evanescia.agydroid.core.mcp.LocalMcpServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class DynamicToolDeviceBridgeTest {
    internal class FakeDevice : AccessibilityBridge {
        @Volatile var window = Window(
            "com.example.reader", windowDescriptor = "window:1", logicalWidth = 1080, logicalHeight = 2400,
            hasWindowInventory = true, focusedWindowBounds = DeviceController.WindowBounds(0, 0, 1080, 2400),
        )
        var field = ""
        var probes = 0
        @Volatile var captures = 0
        var edits = 0
        val taps = mutableListOf<Pair<Int, Int>>()
        val bytes = byteArrayOf(0, 1, 2, -1, 4)

        override fun inspect() = window.also { probes++ }
        override suspend fun tree(window: Window) =
            """<hierarchy><node package="com.example.reader">$field</node></hierarchy>"""

        override suspend fun screenshot() = AccessibilityBridge.Screenshot { window, scaler, edge ->
            captures++
            DisplayScaler.TranscodedWebpFrame(
                bytes, scaler.computeViewport(1080, 2400, overrideMaxLongEdgePx = edge), window.focusedWindowBounds,
            )
        }

        override fun newGesture() = AccessibilityBridge.Gesture { segment, check ->
            check()
            taps += segment.x.toInt() to segment.y.toInt()
        }

        override fun edit(window: Window, text: String, beforeDispatch: () -> Unit) {
            beforeDispatch()
            edits++
        }

        override fun key(window: Window, code: Int, beforeDispatch: () -> Unit) = error("unexpected key")
        override fun resolveLaunchComponent(pkg: String) = error("unexpected resolve")
        override fun launch(component: String) = error("unexpected launch")
    }

    private val device = FakeDevice()
    private val driver = AccessibilityDriver(30, bridge = device)
    private val router = DeviceControlRouter(
        driver.displayScaler, accessibilityDriverOverride = driver,
        shizukuReadyProbe = { false }, rootReadyProbe = { false }, accessibilityEnabledProbe = { true },
        sdkIntProvider = { 30 }, accessibilityConnectedProbe = { true },
    )
    private val guard = HostSecurityGuard().apply {
        setAuthorizationMode(AuthorizationMode.FULL_CONTROL)
        beginPromptTurn()
    }
    private val server = LocalMcpServer(guard, router)
    private val bridge = DynamicToolDeviceBridge(server)
    private val shot = DynamicToolCallParams("thread", "turn", "capture", "device_screenshot")
    private val tap = DynamicToolCallParams(
        "thread", "turn", "tap", "device_tap", buildJsonObject { put("x", 288); put("y", 640) },
    )

    private fun DynamicToolCallResponse.assertDenied(code: String) {
        assertFalse(toString(), success)
        val item = contentItems.single()
        assertEquals("inputText", item.type)
        assertTrue(item.text, item.text.orEmpty().startsWith("[$code]"))
        assertNull(item.imageUrl)
    }

    @Test
    fun toolExportsTrackAuthorizationAndPreserveFunctionSchemas() {
        assertSame(guard, bridge.securityGuard)
        assertSame(router, bridge.deviceRouter)
        guard.setAuthorizationMode(AuthorizationMode.DISABLED)
        assertTrue(bridge.exportDynamicTools().isEmpty())
        guard.setAuthorizationMode(AuthorizationMode.OBSERVE_ONLY)
        val readOnly = bridge.exportDynamicTools()
        assertEquals(setOf("device_screenshot", "device_ui_tree"), readOnly.map { it.name }.toSet())
        assertEquals(2, readOnly.size)
        guard.setAuthorizationMode(AuthorizationMode.FULL_CONTROL)
        val all = bridge.exportDynamicTools()
        assertEquals(7, all.size)
        assertEquals(DeviceToolRegistry.toolDescriptors.map { it.name }, all.map { it.name })
        for (tool in readOnly + all) {
            val desc = DeviceToolRegistry.toolDescriptors.single { it.name == tool.name }
            val json = CodexJson.encodeToJsonElement(tool).jsonObject
            assertEquals(JsonPrimitive("function"), json["type"])
            assertEquals(JsonPrimitive(desc.description), json["description"])
            assertEquals(desc.inputSchema, json["inputSchema"])
        }
    }

    @Test
    fun lazySessionRetainsTheObservationViewportOnlyForItsTurn() = runBlocking {
        bridge.handleToolCall(tap).assertDenied("OBSERVATION_REQUIRED")
        val result = bridge.handleToolCall(shot)
        assertTrue(result.toString(), result.success)
        assertEquals(2, result.contentItems.size)
        val image = result.contentItems.single { it.type == "inputImage" }.imageUrl!!
        assertTrue(image.startsWith("data:image/webp;base64,"))
        assertArrayEquals(device.bytes, Base64.getDecoder().decode(image.substringAfter(',')))
        val text = result.contentItems.single { it.type == "inputText" }.text!!
        val meta = CodexJson.parseToJsonElement(text).jsonObject
        assertEquals(576, meta.getValue("scaledWidth").jsonPrimitive.int)
        assertEquals(1280, meta.getValue("scaledHeight").jsonPrimitive.int)
        assertTrue(bridge.handleToolCall(tap).success)
        assertEquals(listOf(540 to 1200), device.taps)
        guard.endPromptTurn()
        bridge.onTurnBoundary()
        bridge.handleToolCall(shot).assertDenied("NO_ACTIVE_TURN")
        guard.beginPromptTurn()
        bridge.handleToolCall(tap).assertDenied("OBSERVATION_REQUIRED")
        assertEquals(1, device.taps.size)
        assertNull(server.currentEndpoint())
    }

    @Test
    fun protectedForegroundWindowsAndPasswordFieldsNeverReachActuators() = runBlocking {
        val reader = device.window
        device.window = reader.copy(focusedWindowPackage = HostSecurityGuard.SELF_PACKAGE)
        bridge.handleToolCall(shot).assertDenied("BLOCKED_PACKAGE")
        device.window = reader.copy(windowDescriptor = "BiometricPrompt")
        bridge.handleToolCall(shot).assertDenied("BLOCKED_SYSTEM_WINDOW")
        device.window = reader.copy(isFlagSecure = true)
        bridge.handleToolCall(shot).assertDenied("FLAG_SECURE_PROTECTED")
        assertEquals(0, device.captures)
        device.window = reader
        device.field = """<node password="true" focused="true" bounds="[100,100][200,200]" text="private"/>"""
        val tree = bridge.handleToolCall(shot.copy(tool = "device_ui_tree"))
        assertTrue(tree.success)
        assertFalse(tree.toString().contains("private"))
        bridge.handleToolCall(
            shot.copy(tool = "device_input_text", arguments = buildJsonObject { put("text", "denied") }),
        ).assertDenied("PASSWORD_FIELD_BLOCKED")
        assertEquals(0, device.edits)
    }

    @Test
    fun authorizationIsEnforcedEvenForAlreadyExportedTools() = runBlocking {
        guard.setAuthorizationMode(AuthorizationMode.DISABLED)
        bridge.handleToolCall(shot).assertDenied("UNAUTHORIZED")
        guard.setAuthorizationMode(AuthorizationMode.OBSERVE_ONLY)
        guard.beginPromptTurn()
        bridge.handleToolCall(shot.copy(arguments = JsonArray(emptyList()))).assertDenied("INVALID_ARGUMENTS")
        assertEquals(0, device.probes)
        assertTrue(bridge.handleToolCall(shot).success)
        val probes = device.probes
        bridge.handleToolCall(tap).assertDenied("READ_ONLY_MODE")
        assertEquals(probes, device.probes)
        assertTrue(device.taps.isEmpty())
    }

    @Test
    fun explicitResetClosesTheOldSessionAndInvalidationNeverSelfHeals() = runBlocking {
        val id = bridge.openSession()
        assertTrue(bridge.handleToolCall(shot).success)
        val newId = bridge.resetSession()
        assertNotEquals(id, newId)
        assertTrue(server.executeDirectToolCall(id, "old", shot.tool, JsonObject(emptyMap())).isError)
        bridge.handleToolCall(tap).assertDenied("OBSERVATION_REQUIRED")
        assertTrue(bridge.handleToolCall(shot).success)
        server.invalidateAllSessions()
        val probes = device.probes
        repeat(2) { bridge.handleToolCall(shot).assertDenied("SESSION_TERMINATED") }
        bridge.closeSession()
        bridge.handleToolCall(shot).assertDenied("SESSION_TERMINATED")
        assertEquals(probes, device.probes)
        assertNotEquals(newId, bridge.openSession())
        assertTrue(bridge.handleToolCall(shot).success)
        bridge.closeSession()
    }

    internal class BlockedCapture(val guard: HostSecurityGuard) {
        val entered = CompletableDeferred<Unit>()
        val killed = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val transport = object : ShellCommandDriver.CommandTransport {
            override suspend fun execute(
                script: String, stdinBytes: ByteArray?, timeoutMs: Long, maxStdoutBytes: Int,
            ): ShellCommandDriver.RawCommandResult {
                calls.incrementAndGet()
                val output = when {
                    script.startsWith("dumpsys window") -> """
                        init=1080x2400 480dpi cur=1080x2400 app=1080x2400
                        mCurrentRotation=ROTATION_0
                        mCurrentFocus=Window{aa11 u0 com.example.reader/.MainActivity}
                        mFocusedApp=ActivityRecord{cc22 u0 com.example.reader/.MainActivity t10}
                        Window #0 Window{aa11 u0 com.example.reader/.MainActivity}:
                          ty=BASE_APPLICATION package=com.example.reader isOnScreen=true isVisible=true
                          Frames: frame=[0,0][1080,2400]
                    """.trimIndent()
                    "uiautomator dump" in script ->
                        """<hierarchy><node package="com.example.reader" password="false" bounds="[0,0][1080,2400]"/></hierarchy>"""
                    "screencap -p" in script -> {
                        entered.complete(Unit)
                        // Model a subprocess that does not respond to coroutine cancellation.
                        withContext(NonCancellable) { withTimeout(3_000) { killed.await() } }
                        return ShellCommandDriver.RawCommandResult(-1, byteArrayOf(), "aborted", cancelled = true)
                    }
                    else -> error("unexpected command: $script")
                }
                return ShellCommandDriver.RawCommandResult(0, output.toByteArray(), "")
            }

            override suspend fun pasteUnicodeText(text: String, timeoutMs: Long) = error("unexpected paste")
            override fun killActiveCommands(): Int {
                check(guard.isHalted && !guard.isPromptTurnActive)
                killed.complete(Unit)
                return 1
            }
        }
        val shell = ShizukuDriver(transportOverride = transport)
        val shellRouter = DeviceControlRouter(
            shell.displayScaler, shizukuDriverOverride = shell, shizukuReadyProbe = { true },
            rootReadyProbe = { false }, accessibilityEnabledProbe = { false }, sdkIntProvider = { 30 },
        )
        val remote = DynamicToolDeviceBridge(LocalMcpServer(guard, shellRouter))
    }

    @Test
    fun emergencyHaltRevokesBeforeAbortingAnUnresponsiveCapture() = runBlocking {
        val blocked = BlockedCapture(guard)
        val remote = blocked.remote
        val pending = async(Dispatchers.Default) { remote.handleToolCall(shot) }
        withTimeout(3_000) { blocked.entered.await() }
        val stop = remote.emergencyHaltLocal(abortDrivers = true)
        val atHalt = blocked.calls.get()
        remote.handleToolCall(shot).assertDenied("HALTED")
        assertEquals(atHalt, blocked.calls.get())
        assertTrue(stop.toString(), stop.guardHaltElapsedMs <= 50)
        assertTrue(stop.toString(), stop.driverAbortElapsedMs <= 500)
        assertTrue(stop.abortedDrivers)
        assertTrue(blocked.killed.isCompleted)
        val response = withTimeout(1_000) { pending.await() }
        assertFalse(response.success)
        assertEquals("inputText", response.contentItems.single().type)
        assertNull(response.contentItems.single().imageUrl)
        assertThrows(IllegalStateException::class.java) { remote.openSession() }
        remote.closeSession()
    }

    @Test
    fun rpcFramesCarryExactSuccessAndHaltedToolResults() = runBlocking {
        val frames = CodexRpcConnectionTest.Frames()
        CodexRpcConnection().use { rpc ->
            rpc.dynamicToolCallHandler = { _, params -> bridge.handleToolCall(params) }
            rpc.attach(frames, this)
            suspend fun request(id: String, params: DynamicToolCallParams): JsonObject {
                frames.request(id, "item/tool/call", CodexJson.encodeToString(params))
                return CodexJson.parseToJsonElement(withTimeout(3_000) { frames.outgoing.receive() }).jsonObject
            }
            val capture = request("1", shot)
            assertEquals(JsonPrimitive(true), capture.getValue("result").jsonObject["success"])
            val text = JsonPrimitive(
                """{"status":"ok","action":"tap","inputX":288,"inputY":640,"coordinateSpace":"scaled","mappedPhysicalX":540,"mappedPhysicalY":1200,"targetPackage":"com.example.reader"}""",
            )
            assertEquals(
                CodexJson.parseToJsonElement(
                    """{"id":"2","result":{"success":true,"contentItems":[{"type":"inputText","text":$text}]}}""",
                ),
                request("\"2\"", tap),
            )
            val stop = bridge.emergencyHaltLocal(abortDrivers = false)
            assertFalse(stop.abortedDrivers)
            assertEquals(0L, stop.driverAbortElapsedMs)
            assertEquals(
                CodexJson.parseToJsonElement(
                    """{"id":3,"result":{"success":false,"contentItems":[{"type":"inputText","text":"[HALTED] Emergency stop circuit breaker is active"}]}}""",
                ),
                request("3", shot),
            )
            assertEquals(1, device.captures)
        }
    }
}
