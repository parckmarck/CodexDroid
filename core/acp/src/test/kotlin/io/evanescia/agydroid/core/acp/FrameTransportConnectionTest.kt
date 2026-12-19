package io.evanescia.agydroid.core.acp

import io.evanescia.agydroid.core.acp.transport.AcpProcessTransport
import io.evanescia.agydroid.core.acp.transport.JsonRpcConnection
import io.evanescia.agydroid.core.acp.transport.TransportClosedException
import io.evanescia.agydroid.core.agent.transport.FrameTooLargeException
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class FrameTransportConnectionTest {
    @Test
    fun legacyAndSuspendingCallsShareBufferLimitsAndCloseHook() = runBlocking {
        val output = ByteArrayOutputStream()
        var closed = 0
        val session = AcpProcessTransport(maxFrameBytes = 2).attachStreams(
            "{}\n[]\n".byteInputStream(), output, onCloseHook = { closed++ },
        )
        assertEquals("{}", session.readNextFrameLine())
        assertEquals("[]", session.frameTransport.readNextFrame())
        session.writeFrameLine("{}")
        session.frameTransport.writeFrame("[]")
        assertEquals("{}\n[]\n", output.toString("UTF-8"))
        assertTrue(runCatching { session.writeFrameLine("123") }.exceptionOrNull() is FrameTooLargeException)
        session.frameTransport.close()
        session.close()
        assertTrue(session.isClosed())
        assertEquals(1, closed)
        assertTrue(runCatching { session.writeFrameLine("{}") }.exceptionOrNull() is TransportClosedException)
    }

    @Test
    fun nonStdioTransportCarriesRequestsAgentRepliesAndEof() = runBlocking {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val outgoing = Channel<String>(Channel.UNLIMITED)
        val disconnected = CompletableDeferred<String>()
        val transport = object : JsonRpcFrameTransport {
            @Volatile override var isClosed = false
            override suspend fun readNextFrame() = incoming.receiveCatching().getOrNull()
            override suspend fun writeFrame(jsonPayload: String) = outgoing.send(jsonPayload)
            override fun recentDiagnosticTail() = "diagnostic"
            override fun close() {
                isClosed = true
                incoming.close()
            }
        }
        JsonRpcConnection().use { rpc ->
            rpc.disconnectListener = JsonRpcConnection.DisconnectListener { unexpected, _, tail ->
                if (unexpected) disconnected.complete(tail)
            }
            rpc.attach(transport = transport)
            withTimeout(3_000) {
                val request = async { rpc.sendRequest("ping") }
                assertTrue(outgoing.receive().contains("\"method\":\"ping\""))
                incoming.send("""{"jsonrpc":"2.0","id":1,"result":"pong"}""")
                assertEquals(JsonPrimitive("pong"), request.await())
                incoming.send("""{"jsonrpc":"2.0","id":2,"method":"unknown"}""")
                assertTrue(outgoing.receive().contains("-32601"))
                incoming.close()
                assertEquals("diagnostic", disconnected.await())
                assertFalse(rpc.isAttachedAndOpen)
            }
        }
    }
}
