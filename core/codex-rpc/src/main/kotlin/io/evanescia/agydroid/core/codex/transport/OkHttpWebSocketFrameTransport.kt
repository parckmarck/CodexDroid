package io.evanescia.agydroid.core.codex.transport

import android.security.NetworkSecurityPolicy
import io.evanescia.agydroid.core.agent.transport.FrameTooLargeException
import io.evanescia.agydroid.core.agent.transport.JsonRpcFrameTransport
import io.evanescia.agydroid.core.agent.transport.TransportClosedException
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.utf8Size
import java.net.Proxy
import java.net.URI
import java.net.URISyntaxException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.pow

class InsecurePlaintextWebSocketException(message: String) : SecurityException(message)

data class ValidatedRemoteWsEndpoint(
    val normalizedUrl: String,
    val host: String,
    val port: Int,
    val isTls: Boolean,
)

object RemoteWsSecurityPolicy {
    fun validateEndpointUrl(rawUrl: String): ValidatedRemoteWsEndpoint {
        val uri = try {
            URI(rawUrl)
        } catch (_: URISyntaxException) {
            // URISyntaxException includes the original URL, which may contain credentials.
            throw IllegalArgumentException("Invalid WebSocket URL")
        }
        val scheme = uri.scheme?.lowercase()
        require(scheme == "ws" || scheme == "wss") { "Expected ws:// or wss://" }
        val authority = requireNotNull(uri.rawAuthority) { "Missing WebSocket host" }
        require('@' !in authority && uri.rawUserInfo == null) { "WebSocket userinfo is forbidden" }
        require(uri.rawFragment == null && '%' !in authority) { "Invalid WebSocket URL" }
        require(!authority.endsWith(':') && (uri.port == -1 || uri.port in 1..65535)) { "Invalid WebSocket port" }
        require(!uri.host.isNullOrEmpty()) { "Invalid WebSocket host or port" }

        // OkHttp parses IPv6 literals without DNS and canonicalizes ::ffff: addresses to IPv4.
        // Use that same canonical host for the allowlist and the actual upgrade request.
        val tls = scheme == "wss"
        val httpScheme = if (tls) "https" else "http"
        val http = requireNotNull((httpScheme + rawUrl.substringAfterScheme()).toHttpUrlOrNull()) {
            "Invalid WebSocket URL"
        }
        val host = http.host
        if (!tls && !isLoopback(host) && !isPrivateAddress(host)) {
            throw InsecurePlaintextWebSocketException(
                "Public plaintext ws:// is blocked. Use wss:// (including over Tailscale/WireGuard) " +
                    "or SSH loopback forwarding.",
            )
        }
        return ValidatedRemoteWsEndpoint(scheme + http.toString().substringAfterScheme(), host, http.port, tls)
    }

    private fun String.substringAfterScheme() = substring(indexOf(':'))

    internal fun checkPlatformCleartext(
        endpoint: ValidatedRemoteWsEndpoint,
        permitted: (String) -> Boolean = { host ->
            // Plain JVM unit tests use stubbed android.jar without an Android policy instance.
            runCatching { NetworkSecurityPolicy.getInstance() }.getOrNull()?.isCleartextTrafficPermitted(host) ?: true
        },
    ) {
        if (!endpoint.isTls && !isLoopback(endpoint.host) && !permitted(endpoint.host)) {
            throw InsecurePlaintextWebSocketException(
                "Android 系统安全策略禁止非回环明文 ws://，请改用 wss://（如 Tailscale HTTPS）或通过 SSH 端口转发连接 ws://127.0.0.1",
            )
        }
    }

    internal fun isLoopback(host: String): Boolean =
        host == "localhost" || host == "::1" || ipv4Octets(host)?.first() == 127

    private fun isPrivateAddress(host: String): Boolean {
        if (':' in host) return host.substringBefore(':').toIntOrNull(16) in 0xfc00..0xfdff
        val (first, second) = ipv4Octets(host) ?: return false
        return first == 10 ||
            (first == 100 && second in 64..127) ||
            (first == 172 && second in 16..31) ||
            (first == 192 && second == 168)
    }

    private fun ipv4Octets(host: String): List<Int>? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        return parts.map { part ->
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255 || octet.toString() != part) return null
            octet
        }
    }
}

data class ReconnectBackoffPolicy(
    val initialDelayMs: Long = 1_000L,
    val maxDelayMs: Long = 30_000L,
    val factor: Double = 2.0,
    val maxAttempts: Int = 8,
) {
    init {
        require(initialDelayMs > 0 && maxDelayMs >= initialDelayMs && factor.isFinite() && factor >= 1 && maxAttempts >= 0)
    }

    /** Attempts are zero-based. Null means the retry budget has been exhausted. */
    fun delayForAttempt(attempt: Int): Long? {
        require(attempt >= 0)
        if (attempt >= maxAttempts) return null
        return (initialDelayMs * factor.pow(attempt)).toLong().coerceAtMost(maxDelayMs)
    }
}

class OkHttpWebSocketFrameTransport private constructor(
    private val bearerToken: String?,
    private val maxFrameBytes: Int,
    inboundCapacity: Int,
) : JsonRpcFrameTransport {
    private val inbound = Channel<String>(inboundCapacity)
    private val opened = CompletableDeferred<Unit>()
    private val closed = AtomicBoolean()
    private val writeLock = Mutex()
    private val diagnostics = ArrayDeque<String>()
    @Volatile private var socket: WebSocket? = null

    override val isClosed: Boolean get() = closed.get()

    private fun record(raw: String): String {
        val masked = if (bearerToken == null) raw else raw.replace(bearerToken, "[REDACTED]")
        val line = SensitiveLogSanitizer.redact(masked).replace('\r', ' ').replace('\n', ' ').take(512)
        synchronized(diagnostics) {
            if (diagnostics.size == 32) diagnostics.removeFirst()
            diagnostics.addLast(line)
        }
        return line
    }

    override fun recentDiagnosticTail(): String = synchronized(diagnostics) { diagnostics.joinToString("\n") }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
            record("WebSocket connected (HTTP ${response.code})")
            opened.complete(Unit)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (isClosed) return
            if (text.utf8Size() > maxFrameBytes) {
                terminate(1009, FrameTooLargeException(maxFrameBytes))
            } else if (inbound.trySend(text).isFailure) {
                // Dropping a frame would orphan an RPC or corrupt an in-progress turn.
                terminate(1008, TransportClosedException("WebSocket inbound queue full"))
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (bytes.size > maxFrameBytes) {
                terminate(1009, FrameTooLargeException(maxFrameBytes))
            } else {
                onMessage(webSocket, bytes.utf8())
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            record("Peer closing ($code): $reason")
            terminate(1000)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            terminate(null)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val status = response?.let { " (HTTP ${it.code})" }.orEmpty()
            val detail = record("WebSocket failed$status: ${t.message ?: t.javaClass.simpleName}")
            // Do not attach OkHttp's raw exception: it can include server-supplied text.
            terminate(null, TransportClosedException(detail))
        }
    }

    override suspend fun readNextFrame(): String? {
        val received = inbound.receiveCatching()
        received.exceptionOrNull()?.let { throw it }
        return received.getOrNull()
    }

    override suspend fun writeFrame(jsonPayload: String) = writeLock.withLock {
        if (isClosed) throw TransportClosedException("WebSocket is closed")
        if (jsonPayload.utf8Size() > maxFrameBytes) {
            val error = FrameTooLargeException(maxFrameBytes)
            terminate(1009, error)
            throw error
        }
        if (socket?.send(jsonPayload) != true) {
            val error = TransportClosedException("WebSocket refused frame")
            terminate(1000, error)
            throw error
        }
    }

    private fun terminate(closeCode: Int?, failure: Throwable? = null) {
        if (!closed.compareAndSet(false, true)) return
        if (failure != null) record(failure.message ?: "WebSocket failed")
        opened.completeExceptionally(failure ?: TransportClosedException("WebSocket closed before upgrade"))
        inbound.close(failure)
        if (closeCode != null) socket?.close(closeCode, null)
    }

    override fun close() = terminate(1000)

    /** Cancel the physical socket even if a graceful close is already waiting for the peer. */
    fun forceAbort() {
        terminate(null, TransportClosedException("WebSocket aborted"))
        socket?.cancel()
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES = 16 * 1024 * 1024
        const val DEFAULT_INBOUND_CAPACITY = 256
        private val defaultBaseClient: OkHttpClient by lazy { OkHttpClient() }

        suspend fun connect(
            url: String,
            bearerToken: String? = null,
            baseClient: OkHttpClient = defaultBaseClient,
            pingIntervalMs: Long = 20_000L,
            connectTimeoutMs: Long = 15_000L,
            maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
            inboundCapacity: Int = DEFAULT_INBOUND_CAPACITY,
        ): OkHttpWebSocketFrameTransport {
            val endpoint = RemoteWsSecurityPolicy.validateEndpointUrl(url)
            RemoteWsSecurityPolicy.checkPlatformCleartext(endpoint)
            require(maxFrameBytes in 1..DEFAULT_MAX_FRAME_BYTES)
            require(inboundCapacity in 1 until Channel.UNLIMITED)
            require(connectTimeoutMs > 0)
            require(bearerToken == null || (bearerToken.isNotEmpty() && bearerToken.all { it in '!'..'~' })) {
                "Invalid WebSocket bearer token"
            }
            val client = baseClient.newBuilder()
                .pingInterval(pingIntervalMs, TimeUnit.MILLISECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .apply { if (RemoteWsSecurityPolicy.isLoopback(endpoint.host)) proxy(Proxy.NO_PROXY) }
                .build()
            val request = Request.Builder().url(endpoint.normalizedUrl)
                .apply { if (bearerToken != null) header("Authorization", "Bearer $bearerToken") }
                .build()
            val transport = OkHttpWebSocketFrameTransport(bearerToken, maxFrameBytes, inboundCapacity)
            transport.socket = client.newWebSocket(request, transport.listener)
            try {
                // A TCP connection alone does not guarantee an HTTP upgrade response.
                withTimeoutOrNull(connectTimeoutMs) { transport.opened.await() }
                    ?: throw TransportClosedException("WebSocket handshake timed out")
                return transport
            } catch (e: Exception) {
                transport.forceAbort()
                throw e
            }
        }
    }
}
