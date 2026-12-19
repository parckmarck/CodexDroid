package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.agent.transport.TransportClosedException
import io.evanescia.agydroid.core.codex.protocol.CodexJson
import io.evanescia.agydroid.core.codex.protocol.CodexMethods
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallOutputContentItem
import io.evanescia.agydroid.core.codex.protocol.DynamicToolCallResponse
import io.evanescia.agydroid.core.codex.protocol.RpcIdKey
import io.evanescia.agydroid.core.codex.transport.CodexRpcConnection
import io.evanescia.agydroid.core.codex.transport.CodexRpcRemoteException
import io.evanescia.agydroid.core.codex.transport.CodexRpcTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CodexRpcConnectionTest {
    internal class Frames : JsonRpcFrameTransport {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val outgoing = Channel<String>(Channel.UNLIMITED)
        override var isClosed = false

        override suspend fun readNextFrame(): String? {
            val frame = incoming.receiveCatching()
            frame.exceptionOrNull()?.let { throw it }
            return frame.getOrNull()
        }

        override suspend fun writeFrame(jsonPayload: String) {
            if (isClosed) throw TransportClosedException("Closed")
            outgoing.send(jsonPayload)
        }

        override fun recentDiagnosticTail() = "test tail"

        override fun close() {
            isClosed = true
            incoming.close()
        }

        fun next(): JsonObject = CodexJson.parseToJsonElement(outgoing.tryReceive().getOrThrow()).jsonObject
        fun assertNoReply() = assertTrue(outgoing.tryReceive().isFailure)

        suspend fun request(id: String, method: String, params: String = PROMPT) {
            incoming.send("""{"method":"$method","id":$id,"params":$params}""")
        }
    }

    private val frames = Frames()

    @Test
    fun clientCallsMatchExactIdsOutOfOrderAndIgnoreInvalidEnvelopes() = runTest {
        CodexRpcConnection().use { rpc ->
            rpc.attach(frames, backgroundScope)
            rpc.sendNotification(CodexMethods.INITIALIZED)
            assertEquals(json("""{"method":"initialized"}"""), frames.next())
            val first = async { rpc.sendRequest("one") }
            val second = async { rpc.sendRequest("two", id = RpcIdKey(true, "1")) }
            val third = async { rpc.sendRequest("three", id = RpcIdKey(false, Long.MAX_VALUE.toString())) }
            runCurrent()
            assertEquals(json("""{"method":"one","id":1}"""), frames.next())
            assertEquals(json("""{"method":"two","id":"1"}"""), frames.next())
            assertEquals(json("""{"method":"three","id":9223372036854775807}"""), frames.next())
            for (id in listOf("null", "true", "[]", "{}", "1.0", "1e0", "9223372036854775808")) {
                frames.incoming.send("""{"id":$id,"result":"bad"}""")
            }
            frames.incoming.send("""{"id":1,"method":{},"result":"bad"}""")
            frames.incoming.send("""{"jsonrpc":"2.0","id":"1","result":"string"}""")
            runCurrent()
            assertEquals(JsonPrimitive("string"), second.await())
            assertFalse(first.isCompleted)
            assertFalse(third.isCompleted)
            frames.incoming.send("""{"id":9223372036854775807,"result":123}""")
            frames.incoming.send("""{"id":1,"result":"int"}""")
            assertEquals(JsonPrimitive(123), third.await())
            assertEquals(JsonPrimitive("int"), first.await())
        }
    }

    @Test
    fun remoteErrorsKeepStructuredDataAndUnknownNotificationsDoNotStopTheReader() = runTest {
        CodexRpcConnection().use { rpc ->
            val notifications = mutableListOf<String>()
            rpc.notificationListener = CodexRpcConnection.NotificationListener { method, _ ->
                notifications += method
                error("faulty listener")
            }
            rpc.attach(frames, backgroundScope)
            val failure = async { runCatching { rpc.sendRequest("ping") }.exceptionOrNull() }
            runCurrent()
            assertEquals(JsonPrimitive("ping"), frames.next()["method"])
            frames.incoming.send("banner")
            frames.incoming.send("""{"method":"future","params":{}}""")
            frames.incoming.send("""{"id":null,"method":"turn/started","params":{}}""")
            frames.incoming.send("""{"id":true,"method":"turn/completed","params":{}}""")
            frames.incoming.send("""{"id":1,"error":{"code":-32000,"message":"busy","data":{"retry":true}}}""")
            val error = failure.await() as CodexRpcRemoteException
            assertEquals(-32000, error.code)
            assertEquals("busy", error.message)
            assertEquals(json("""{"retry":true}"""), error.errorData)
            assertEquals(listOf("future", "turn/started"), notifications)
            frames.assertNoReply()
        }
    }

    @Test
    fun timeoutReleasesIdAndOuterCancellationIsNotRewrittenAsRpcTimeout() = runTest {
        CodexRpcConnection(defaultRequestTimeoutMs = 50).use { rpc ->
            rpc.attach(frames, backgroundScope)
            val id = RpcIdKey(true, "reusable")
            val timeout = runCatching { rpc.sendRequest("slow", id = id) }.exceptionOrNull() as CodexRpcTimeoutException
            assertEquals("slow", timeout.method)
            assertEquals(50L, timeout.timeoutMs)
            assertNull(withTimeoutOrNull(5) { rpc.sendRequest("caller timeout", id = id) })
            val request = async { rpc.sendRequest("retry", id = id) }
            runCurrent()
            assertTrue(runCatching { rpc.sendRequest("duplicate", id = id) }.exceptionOrNull() is IllegalArgumentException)
            frames.incoming.send("""{"id":"reusable","result":true}""")
            assertEquals(JsonPrimitive(true), request.await())
        }
    }

    @Test
    fun unofferedGrantDoesNotConsumePendingApproval() = runTest {
        CodexRpcConnection().use { rpc ->
            rpc.attach(frames, backgroundScope)
            frames.request("7", CodexMethods.ITEM_COMMAND_EXECUTION_REQUEST_APPROVAL,
                """{"threadId":"t","turnId":"u","itemId":"i","availableDecisions":["decline"]}""")
            runCurrent()
            assertFalse(rpc.completeApprovalDecision("i:7", "acceptForSession"))
            frames.assertNoReply()
            assertTrue(rpc.completeApprovalDecision("i:7", "decline"))
        }
    }

    @Test
    fun watchdogRestartsOnEveryFramePausesForOverlappingPromptsAndFiresOnce() = runTest {
        CodexRpcConnection(approvalTimeoutMs = 10_000).use { rpc ->
            rpc.attach(frames, backgroundScope)
            var fired = 0
            rpc.startTurnIdleWatchdog(100) { fired++ }
            advanceTimeBy(90)
            frames.incoming.send("""{"method":"item/plan/delta","params":{"delta":"x"}}""")
            advanceTimeBy(90)
            frames.incoming.send("non-JSON frame")
            advanceTimeBy(90)
            frames.request("9", CodexMethods.ITEM_COMMAND_EXECUTION_REQUEST_APPROVAL)
            advanceTimeBy(500)
            assertEquals(0, fired)
            assertEquals(1, rpc.waitingForUserInputCount)
            frames.request(""""9"""", CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT)
            runCurrent()
            assertEquals(2, rpc.waitingForUserInputCount)
            assertTrue(rpc.completeApprovalDecision("i:9", "acceptForSession"))
            assertFalse(rpc.completeApprovalDecision("s:9", "decline"))
            advanceTimeBy(500)
            assertEquals(0, fired)
            assertTrue(rpc.completeUserInput("s:9", mapOf("q" to listOf("one", "two"))))
            assertFalse(rpc.cancelUserInput("s:9"))
            advanceTimeBy(99)
            assertEquals(0, fired)
            assertEquals(json("""{"id":9,"result":{"decision":"acceptForSession"}}"""), frames.next())
            assertEquals(json("""{"id":"9","result":{"answers":{"q":{"answers":["one","two"]}}}}"""), frames.next())
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, fired)
            advanceTimeBy(200)
            assertEquals(1, fired)
            rpc.startTurnIdleWatchdog(20) { fired++ }
            runCurrent()
            rpc.stopTurnIdleWatchdog()
            advanceTimeBy(50)
            assertEquals(1, fired)
        }
    }

    @Test
    fun approvalAndInputTimeoutReplyExactlyOnceEvenAtInt64Boundaries() = runTest {
        CodexRpcConnection(approvalTimeoutMs = 300).use { rpc ->
            val seen = mutableListOf<String>()
            rpc.commandApprovalListener = { key, params -> seen += "${key.wireKey}:${params.itemId}" }
            rpc.userInputListener = { key, params -> seen += "${key.wireKey}:${params.isBlocking}" }
            rpc.attach(frames, backgroundScope)
            frames.request(Long.MIN_VALUE.toString(), CodexMethods.ITEM_COMMAND_EXECUTION_REQUEST_APPROVAL)
            frames.request(""""001"""", CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT)
            advanceTimeBy(299)
            assertEquals(listOf("i:${Long.MIN_VALUE}:i", "s:001:true"), seen)
            frames.assertNoReply()
            advanceTimeBy(1)
            runCurrent()
            assertEquals(json("""{"id":-9223372036854775808,"result":{"decision":"cancel"}}"""), frames.next())
            assertEquals(json("""{"id":"001","result":{"answers":{}}}"""), frames.next())
            assertEquals(0, rpc.waitingForUserInputCount)
            assertFalse(rpc.completeApprovalDecision("i:${Long.MIN_VALUE}", "accept"))
            assertFalse(rpc.completeUserInput("s:001", emptyMap()))
            frames.assertNoReply()
        }
    }

    @Test
    fun explicitPromptCancellationIsScopedAndDoesNotLeaveTimers() = runTest {
        CodexRpcConnection(approvalTimeoutMs = 100).use { rpc ->
            rpc.attach(frames, backgroundScope)
            frames.request("1", CodexMethods.ITEM_FILE_CHANGE_REQUEST_APPROVAL)
            frames.request("2", CodexMethods.ITEM_COMMAND_EXECUTION_REQUEST_APPROVAL)
            frames.request("3", CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT)
            runCurrent()
            rpc.cancelAllPendingApprovals()
            runCurrent()
            assertEquals(json("""{"id":1,"result":{"decision":"cancel"}}"""), frames.next())
            assertEquals(json("""{"id":2,"result":{"decision":"cancel"}}"""), frames.next())
            assertEquals(1, rpc.waitingForUserInputCount)
            assertTrue(rpc.cancelUserInput("i:3"))
            advanceTimeBy(200)
            assertEquals(json("""{"id":3,"result":{"answers":{}}}"""), frames.next())
            frames.assertNoReply()
        }
    }

    @Test
    fun backToBackResolutionDismissesOnlyTheMatchingIdAndNeverReplies() = runTest {
        CodexRpcConnection(approvalTimeoutMs = 100).use { rpc ->
            val observed = mutableListOf<String>()
            rpc.fileApprovalListener = { key, _ -> observed += key.wireKey }
            rpc.notificationListener = CodexRpcConnection.NotificationListener { method, _ -> observed += method }
            rpc.attach(frames, backgroundScope)
            frames.request(""""4"""", CodexMethods.ITEM_FILE_CHANGE_REQUEST_APPROVAL)
            frames.request("4", CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT)
            frames.incoming.send("""{"method":"serverRequest/resolved","params":{"threadId":"t","requestId":"4"}}""")
            runCurrent()
            assertEquals(listOf("s:4", "serverRequest/resolved"), observed)
            assertFalse(rpc.completeApprovalDecision("s:4", "accept"))
            assertEquals(1, rpc.waitingForUserInputCount)
            assertTrue(rpc.dismissServerRequest(JsonPrimitive(4)))
            assertEquals(0, rpc.waitingForUserInputCount)
            advanceTimeBy(200)
            frames.assertNoReply()
        }
    }

    @Test
    fun toolCallsRunConcurrentlyWithoutStallingClientResponses() = runTest {
        CodexRpcConnection().use { rpc ->
            val release = CompletableDeferred<Unit>()
            val calls = mutableListOf<String>()
            rpc.dynamicToolCallHandler = { id, params ->
                calls += "${id.wireKey}:${params.tool}"
                if (id.isString) release.await()
                DynamicToolCallResponse(true, listOf(DynamicToolCallOutputContentItem.inputText(params.callId)))
            }
            rpc.attach(frames, backgroundScope)
            val ping = async { rpc.sendRequest("ping") }
            runCurrent()
            frames.next()
            frames.request(""""1"""", CodexMethods.ITEM_TOOL_CALL, TOOL)
            frames.request("1", CodexMethods.ITEM_TOOL_CALL, TOOL)
            frames.incoming.send("""{"id":1,"result":"pong"}""")
            runCurrent()
            assertEquals(listOf("s:1:tap", "i:1:tap"), calls)
            assertEquals(JsonPrimitive("pong"), ping.await())
            val output = """{"success":true,"contentItems":[{"type":"inputText","text":"c"}]}"""
            assertEquals(json("""{"id":1,"result":$output}"""), frames.next())
            frames.assertNoReply()
            release.complete(Unit)
            runCurrent()
            assertEquals(json("""{"id":"1","result":$output}"""), frames.next())
        }
    }

    @Test
    fun unsupportedInvalidAndFailingServerRequestsReturnProtocolErrors() = runTest {
        CodexRpcConnection().use { rpc ->
            rpc.attach(frames, backgroundScope)
            frames.request("1", "unknown")
            frames.request("2", CodexMethods.ITEM_TOOL_CALL, TOOL)
            runCurrent()
            rpc.dynamicToolCallHandler = { _, _ -> error("sensitive failure") }
            frames.request("3", CodexMethods.ITEM_TOOL_CALL, """{"tool":1,"arguments":{}}""")
            frames.request("4", CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT, "null")
            frames.request("5", CodexMethods.ITEM_FILE_CHANGE_REQUEST_APPROVAL, "{}")
            frames.request("6", CodexMethods.ITEM_TOOL_CALL, """{"threadId":"t","turnId":"u","callId":"c","tool":"tap"}""")
            frames.request("7", CodexMethods.ITEM_TOOL_CALL, TOOL)
            runCurrent()
            for ((index, code) in listOf(-32601, -32601, -32602, -32602, -32602, -32602, -32603).withIndex()) {
                val reply = frames.next()
                assertEquals(JsonPrimitive(index + 1), reply["id"])
                assertEquals(JsonPrimitive(code), reply.getValue("error").jsonObject["code"])
                assertFalse(reply.toString().contains("sensitive failure"))
                assertFalse("jsonrpc" in reply)
            }
        }
    }

    @Test
    fun disconnectIsReportedBeforeImmediateWaiterResumeAndToolCancellation() = runTest {
        val order = mutableListOf<String>()
        val rpc = CodexRpcConnection()
        rpc.disconnectListener = CodexRpcConnection.DisconnectListener { unexpected, cause, tail ->
            order += "$unexpected:${cause?.message}:$tail"
        }
        rpc.dynamicToolCallHandler = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                order += "tool stopped"
            }
        }
        rpc.attach(frames, backgroundScope)
        val pending = async(UnconfinedTestDispatcher(testScheduler)) {
            val failure = runCatching { rpc.sendRequest("ping") }.exceptionOrNull()
            order += "waiter"
            failure
        }
        frames.next()
        frames.request("2", CodexMethods.ITEM_COMMAND_EXECUTION_REQUEST_APPROVAL)
        frames.request("3", CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT)
        frames.request("4", CodexMethods.ITEM_TOOL_CALL, TOOL)
        runCurrent()
        assertEquals(2, rpc.waitingForUserInputCount)
        val broken = IOException("broken")
        frames.incoming.close(broken)
        runCurrent()
        assertTrue(generateSequence(pending.await()) { it.cause }.any { it === broken })
        assertEquals("true:broken:test tail", order.first())
        assertTrue("waiter" in order && "tool stopped" in order)
        assertTrue(rpc.hasDisconnectedUnexpectedly)
        assertTrue(frames.isClosed)
        assertFalse(rpc.isAttachedAndOpen)
        assertEquals(0, rpc.waitingForUserInputCount)
        rpc.close()
        assertEquals(3, order.size)
        frames.assertNoReply()
    }

    @Test
    fun parentCancellationReleasesBlockedReadsBeforeReportingDisconnect() = runTest {
        val parent = Job()
        val owner = CoroutineScope(coroutineContext + parent)
        val events = mutableListOf<String>()
        val transport = object : JsonRpcFrameTransport by frames {
            override suspend fun readNextFrame(): String? = withContext(NonCancellable) {
                frames.readNextFrame()
            }

            override fun close() {
                events += "close"
                frames.close()
            }
        }
        CodexRpcConnection().use { rpc ->
            rpc.disconnectListener = CodexRpcConnection.DisconnectListener { unexpected, _, _ ->
                events += "disconnect:$unexpected"
            }
            rpc.dynamicToolCallHandler = { _, _ ->
                try {
                    awaitCancellation()
                } finally {
                    events += "cancel tool"
                }
            }
            rpc.attach(transport, owner)
            frames.request("1", CodexMethods.ITEM_TOOL_CALL, TOOL)
            frames.request("2", CodexMethods.ITEM_TOOL_REQUEST_USER_INPUT)
            runCurrent()
            assertEquals(1, rpc.waitingForUserInputCount)
            parent.cancel()
            runCurrent()
            assertEquals(listOf("close", "disconnect:false"), events.take(2))
            assertTrue("close" in events && "cancel tool" in events)
            assertTrue(frames.isClosed)
            frames.assertNoReply()
        }
    }

    @Test
    fun eofAndExplicitCloseEachNotifyOnceAndAllowReattachment() = runTest {
        val rpc = CodexRpcConnection()
        val events = mutableListOf<Boolean>()
        rpc.disconnectListener = CodexRpcConnection.DisconnectListener { unexpected, _, _ -> events += unexpected }
        rpc.attach(frames, backgroundScope)
        frames.incoming.close()
        runCurrent()
        assertEquals(listOf(true), events)
        val next = Frames()
        rpc.attach(next, backgroundScope)
        val pending = async { runCatching { rpc.sendRequest("pending") }.exceptionOrNull() }
        runCurrent()
        rpc.close()
        rpc.close()
        assertTrue(pending.await() is TransportClosedException)
        assertTrue(next.isClosed)
        assertEquals(listOf(true, false), events)
        assertFalse(rpc.hasDisconnectedUnexpectedly)
    }

    private companion object {
        const val PROMPT = """{"threadId":"t","turnId":"u","itemId":"i","questions":[],"isBlocking":true}"""
        const val TOOL = """{"threadId":"t","turnId":"u","callId":"c","tool":"tap","arguments":{}}"""
        fun json(value: String) = CodexJson.parseToJsonElement(value)
    }
}
