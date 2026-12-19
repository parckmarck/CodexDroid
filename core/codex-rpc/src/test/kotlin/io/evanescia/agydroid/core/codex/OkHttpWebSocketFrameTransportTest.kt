package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.agent.transport.FrameTooLargeException
import io.evanescia.agydroid.core.agent.transport.TransportClosedException
import io.evanescia.agydroid.core.codex.transport.InsecurePlaintextWebSocketException
import io.evanescia.agydroid.core.codex.transport.OkHttpWebSocketFrameTransport
import io.evanescia.agydroid.core.codex.transport.ReconnectBackoffPolicy
import io.evanescia.agydroid.core.codex.transport.RemoteWsSecurityPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.encodeUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class OkHttpWebSocketFrameTransportTest {
    @Test fun platformRestrictionsBlockPrivateCleartextBeforeNetworking() {
        for (host in listOf("10.0.0.2", "100.64.0.1", "192.168.0.9")) {
            val endpoint = RemoteWsSecurityPolicy.validateEndpointUrl("ws://$host:8080")
            val failure = assertThrows(InsecurePlaintextWebSocketException::class.java) {
                RemoteWsSecurityPolicy.checkPlatformCleartext(endpoint) { assertEquals(host, it); false }
            }
            assertTrue(failure.message!!.contains("Android 系统安全策略"))
            RemoteWsSecurityPolicy.checkPlatformCleartext(endpoint) { true }
        }
        for (url in listOf("ws://localhost", "ws://127.0.0.1", "ws://[::1]", "wss://example.com")) {
            RemoteWsSecurityPolicy.checkPlatformCleartext(RemoteWsSecurityPolicy.validateEndpointUrl(url)) {
                error("TLS and loopback are exempt")
            }
        }
    }

    @Test
    fun allowsOnlyLocalPrivateAndVpnAddressRangesOverPlaintext() {
        val allowed = listOf(
            "localhost", "LOCALHOST", "127.0.0.0", "127.0.0.1", "127.255.255.255",
            "10.0.0.0", "10.255.255.255", "172.16.0.0", "172.31.255.255", "192.168.0.0", "192.168.255.255",
            "100.64.0.0", "100.127.255.255", "[::1]", "[0:0:0:0:0:0:0:1]",
            "[fc00::]", "[FD7A:115C:A1E0::1]", "[fdff:ffff:ffff:ffff:ffff:ffff:ffff:ffff]",
            "[::ffff:127.0.0.1]", "[::ffff:10.2.3.4]", "[::ffff:100.70.1.20]",
            "[::ffff:172.24.1.2]", "[0:0:0:0:0:ffff:c0a8:1]",
        )
        for (host in allowed) {
            val endpoint = RemoteWsSecurityPolicy.validateEndpointUrl("WS://$host:8080/rpc?q=1")
            assertFalse(host, endpoint.isTls)
            assertEquals(8080, endpoint.port)
            assertTrue(endpoint.normalizedUrl.endsWith(":8080/rpc?q=1"))
        }
        assertEquals(80, RemoteWsSecurityPolicy.validateEndpointUrl("ws://localhost").port)
    }

    @Test
    fun publicNamesAndAddressesRequireTlsIncludingSubnetEdgesAndIpv4MappedIpv6() {
        for (host in blockedHosts) {
            val failure = assertThrows(host, InsecurePlaintextWebSocketException::class.java) {
                RemoteWsSecurityPolicy.validateEndpointUrl("ws://$host")
            }
            for (advice in listOf("wss://", "SSH", "Tailscale", "WireGuard")) {
                assertTrue(failure.message.orEmpty().contains(advice))
            }
            val secure = RemoteWsSecurityPolicy.validateEndpointUrl("wss://$host")
            assertTrue(secure.isTls)
            assertEquals(443, secure.port)
        }
    }

    @Test
    fun invalidOrAmbiguousUrlsFailWithoutEchoingCredentials() {
        val invalid = listOf(
            "http://localhost", "https://example.com", "file:///tmp/test", "ftp://127.0.0.1", "localhost:123",
            "ws://", "ws://:1234", "ws:///path", "wss:example.org", "ws://localhost:", "ws://localhost:0",
            "ws://localhost:-1", "wss://localhost:65536", "ws://localhost:abc", "ws://[::1]:99999",
            "ws://user:$TOKEN@localhost", "wss://$TOKEN@example.com", "ws://@localhost",
            "ws://localhost%40example.com", "ws://localhost\\@example.com", "ws://localhost/#$TOKEN",
            "ws://[:::1]", "ws://[fe80::1%25eth0]", "ws://127.0.0.999", "ws://0127.0.0.1",
            "ws://127.1", "ws://2130706433", "ws://0x7f000001", "ws://[::ffff:256.0.0.1]",
        )
        for (url in invalid) {
            val failure = runCatching { RemoteWsSecurityPolicy.validateEndpointUrl(url) }.exceptionOrNull()
            assertTrue(url, failure is IllegalArgumentException || failure is InsecurePlaintextWebSocketException)
            assertFalse(failure.toString().contains(TOKEN))
        }
    }

    @Test
    fun reconnectBackoffCapsAndTerminatesDeterministically() {
        val policy = ReconnectBackoffPolicy()
        val expected = listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 30000L, null)
        assertEquals(expected, (0..8).map(policy::delayForAttempt))
        assertEquals(expected, (0..8).map(policy::delayForAttempt))
        assertNull(policy.copy(maxAttempts = 0).delayForAttempt(0))
        assertEquals(30_000L, policy.copy(maxAttempts = 2000).delayForAttempt(1500))
        assertThrows(IllegalArgumentException::class.java) { policy.copy(factor = Double.NaN) }
    }

    @Test
    fun blockedUrlsNeverResolveOrReachMockServer() = withServer { server, _ ->
        val queries = AtomicInteger()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                queries.incrementAndGet()
                return listOf(LOOPBACK)
            }
        }).build()
        server.enqueue(MockResponse().setResponseCode(403))
        for (host in blockedHosts) {
            val failure = runCatching {
                OkHttpWebSocketFrameTransport.connect("ws://$host:${server.port}/rpc", TOKEN, client)
            }.exceptionOrNull()
            assertTrue(host, failure is InsecurePlaintextWebSocketException)
            assertFalse(failure.toString().contains(TOKEN))
        }
        assertEquals(0, queries.get())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun upgradesWithBearerBypassesLoopbackProxyAndRedactsCloseReason() = withServer { server, url ->
        val payload = """{"id":1,"method":"initialize"}"""
        server.enqueue(MockResponse().withWebSocketUpgrade(object : Peer() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                webSocket.send(text)
                webSocket.close(1000, "echo $TOKEN; api_key=other-secret")
            }
        }))
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(LOOPBACK, 1))
        val client = OkHttpClient.Builder().proxy(proxy).build()
        OkHttpWebSocketFrameTransport.connect(url, TOKEN, client).use { transport ->
            val handshake = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("Bearer $TOKEN", handshake.getHeader("Authorization"))
            assertEquals("websocket", handshake.getHeader("Upgrade"))
            assertEquals("/rpc", handshake.path)
            transport.writeFrame(payload)
            assertEquals(payload, transport.readNextFrame())
            assertNull(transport.readNextFrame())
            assertTrue(transport.isClosed)
            val tail = transport.recentDiagnosticTail()
            assertTrue(tail.contains("[REDACTED]"))
            assertFalse(tail.contains(TOKEN))
            assertFalse(tail.contains("other-secret"))
            assertFalse(tail.contains(payload))
            assertTrue(runCatching { transport.writeFrame("late") }.exceptionOrNull() is TransportClosedException)
        }
        assertEquals(proxy, client.proxy)
    }

    @Test
    fun failedUpgradeDoesNotFollowRedirectOrLeakPeerSuppliedToken() = withServer { server, url ->
        server.enqueue(
            MockResponse().setStatus("HTTP/1.1 302 rejected $TOKEN")
                .addHeader("Location", "http://127.0.0.1:${server.port}/redirected"),
        )
        server.enqueue(MockResponse().setResponseCode(403))
        val failure = runCatching { OkHttpWebSocketFrameTransport.connect(url, TOKEN) }.exceptionOrNull()
        assertTrue(failure is TransportClosedException)
        assertTrue(failure.toString().contains("302"))
        assertFalse(generateSequence(failure) { it.cause }.any { it.toString().contains(TOKEN) })
        assertEquals(1, server.requestCount)
    }

    @Test
    fun inboundLimitCountsUtf8BytesAndClosesPeer() = withServer { server, url ->
        val peer = object : Peer() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("\u20ac")
                webSocket.send("\u20ac!")
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        OkHttpWebSocketFrameTransport.connect(url, maxFrameBytes = 3).use { transport ->
            assertEquals("\u20ac", transport.readNextFrame())
            val failure = runCatching { transport.readNextFrame() }.exceptionOrNull()
            assertEquals(3, (failure as FrameTooLargeException).maxBytes)
            assertTrue(transport.isClosed)
            assertEquals(1009, peer.closing.await())
        }
    }

    @Test
    fun oversizedBinaryMessagesCannotBypassTheLimit() = withServer { server, url ->
        val peer = object : Peer() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("1234".encodeUtf8())
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        OkHttpWebSocketFrameTransport.connect(url, maxFrameBytes = 3).use { transport ->
            assertTrue(runCatching { transport.readNextFrame() }.exceptionOrNull() is FrameTooLargeException)
            assertTrue(transport.isClosed)
            assertEquals(1009, peer.closing.await())
        }
    }

    @Test
    fun outboundLimitClosesTheSocketAndRejectsFurtherWrites() = withServer { server, url ->
        val received = CompletableDeferred<String>()
        val peer = object : Peer() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                received.complete(text)
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        OkHttpWebSocketFrameTransport.connect(url, maxFrameBytes = 3).use { transport ->
            transport.writeFrame("\u20ac")
            assertEquals("\u20ac", received.await())
            val failure = runCatching { transport.writeFrame("\u20ac!") }.exceptionOrNull()
            assertEquals(3, (failure as FrameTooLargeException).maxBytes)
            assertTrue(transport.isClosed)
            assertTrue(runCatching { transport.writeFrame("x") }.exceptionOrNull() is TransportClosedException)
            assertEquals(1009, peer.closing.await())
        }
    }

    @Test
    fun forceAbortFailsWaitingReadersAndClosesWithoutAHandshake() = withServer { server, url ->
        val peerFailure = CompletableDeferred<Unit>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                peerFailure.complete(Unit)
            }
        }))
        OkHttpWebSocketFrameTransport.connect(url).use { transport ->
            coroutineScope {
                val reader = async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { transport.readNextFrame() }.exceptionOrNull()
                }
                transport.forceAbort()
                transport.forceAbort()
                assertTrue(transport.isClosed)
                assertTrue(reader.await() is TransportClosedException)
                assertTrue(runCatching { transport.writeFrame("late") }.exceptionOrNull() is TransportClosedException)
                peerFailure.await()
            }
        }
    }

    @Test
    fun fullQueueFailsClosedInsteadOfSilentlyLosingMessages() = withServer { server, url ->
        val peer = object : Peer() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("one")
                webSocket.send("two")
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(peer))
        OkHttpWebSocketFrameTransport.connect(url, inboundCapacity = 1).use { transport ->
            assertEquals(1008, peer.closing.await())
            assertEquals("one", transport.readNextFrame())
            assertTrue(runCatching { transport.readNextFrame() }.exceptionOrNull() is TransportClosedException)
            assertTrue(transport.isClosed)
        }
    }

    private open class Peer : WebSocketListener() {
        val closing = CompletableDeferred<Int>()

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closing.complete(code)
            webSocket.close(1000, null)
        }
    }

    private fun withServer(test: suspend (MockWebServer, String) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start(LOOPBACK, 0)
            withTimeout(6_000L) { test(server, "ws://127.0.0.1:${server.port}/rpc") }
        }
    }

    private companion object {
        const val TOKEN = "capability-2g6f=example"
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val blockedHosts = listOf(
            "example.com", "localhost.example.com", "localhost.", "local", "host.local", "dev.ts.net", "127.0.0.1.example",
            "0.0.0.0", "8.8.8.8", "126.255.255.255", "128.0.0.0", "100.63.255.255", "100.128.0.0",
            "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.0", "169.254.169.254", "224.0.0.1",
            "[::]", "[::2]", "[::127.0.0.1]", "[::ffff:8.8.8.8]", "[::ffff:c000:201]", "[::ffff:0:7f00:1]",
            "[2001:db8::1]", "[2606:4700:4700::1111]", "[fbff::1]", "[fc::1]", "[fe00::1]", "[fe80::1]", "[ff02::1]",
        )
    }
}
