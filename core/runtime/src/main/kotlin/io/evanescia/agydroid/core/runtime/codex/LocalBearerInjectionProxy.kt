package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.ApiKeyValidationException
import io.evanescia.agydroid.core.runtime.LoopbackListener
import io.evanescia.agydroid.core.runtime.OkHttpProxyFactory
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import io.evanescia.agydroid.core.runtime.StreamingSecretRedactor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSink
import okio.BufferedSource
import okio.ByteString.Companion.encodeUtf8
import okio.buffer
import okio.sink
import okio.source
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

/** One request per connection. Only the authenticated upstream request contains the real key. */
class LocalBearerInjectionProxy(
    private val geminiCompatible: Boolean = false,
    private val clientFactory: (String?) -> OkHttpClient = {
        OkHttpProxyFactory.buildExternalClient(it, connectTimeoutSeconds = 15, readTimeoutSeconds = 180)
    },
) {
    data class ProxyEndpoint(val port: Int, val baseUrl: String, val bridgeToken: String) {
        override fun toString() = "ProxyEndpoint(port=$port, baseUrl=$baseUrl, bridgeToken=[REDACTED])"
    }

    private class Providers(val base: () -> String?, val key: () -> String?, val proxy: () -> String?)
    internal class Rejected(val status: Int) : Exception()
    internal enum class Credential { BEARER, GOOGLE_HEADER, QUERY }
    internal data class VerifiedRequest(val target: String, val builder: Request.Builder, val credential: Credential) {
        fun upstream(url: HttpUrl, key: String): Request = when (credential) {
            Credential.BEARER -> builder.url(url).header("Authorization", "Bearer $key")
            Credential.GOOGLE_HEADER -> builder.url(url).header("x-goog-api-key", key)
            Credential.QUERY -> builder.url(url.newBuilder().addQueryParameter("key", key).build())
        }.build()
    }
    private var providers: Providers? = null
    private var listener: LoopbackListener? = null
    private var endpoint: ProxyEndpoint? = null
    private val calls = mutableSetOf<Call>()

    @Synchronized fun currentEndpoint(): ProxyEndpoint? = endpoint?.takeUnless { listener?.isClosed != false }

    @Synchronized fun ensureStarted(
        upstreamBaseUrlProvider: () -> String?,
        apiKeyProvider: () -> String?,
        httpProxyProvider: () -> String? = { null },
    ): ProxyEndpoint {
        upstreamBaseUrlProvider()?.let { if (geminiCompatible) normalizeGeminiBaseUrl(it) else normalizeBaseUrl(it) }
        providers = Providers(upstreamBaseUrlProvider, apiKeyProvider, httpProxyProvider)
        currentEndpoint()?.let { return it }
        val token = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val active = ProxyEndpoint(server.localPort, "http://127.0.0.1:${server.localPort}", "codexdroid-bridge-$token")
        endpoint = active
        listener = LoopbackListener(server).also { it.start("codex-bearer") { socket -> handle(socket, active) } }
        return active
    }

    @Synchronized fun stop() {
        endpoint = null
        providers = null
        listener?.close()
        listener = null
        calls.forEach { it.cancel() }
        calls.clear()
    }

    private fun client(url: HttpUrl, proxy: String?): OkHttpClient {
        val local = OkHttpProxyFactory.isLoopbackHost(url.host)
        return clientFactory(if (local) null else proxy).newBuilder()
            .followRedirects(false).followSslRedirects(false)
            .apply { if (local) proxy(Proxy.NO_PROXY) }
            .build()
    }

    suspend fun verifyUpstreamConnectivity(baseUrl: String, apiKey: String, httpProxyUrl: String? = null) =
        withContext(Dispatchers.IO) {
            val status = try {
                val url = resolveTarget(baseUrl, "/models")
                val request = Request.Builder().url(url).header("Authorization", "Bearer ${validatedKey(apiKey)}").build()
                client(url, httpProxyUrl).newCall(request).execute().use { it.code }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never retain the raw exception as a cause: a transport can echo its request.
                val message = redact(e.message.orEmpty(), apiKey.trim()).take(200)
                throw ApiKeyValidationException("Codex upstream probe failed: $message")
            }
            if (status !in 200..299) {
                throw ApiKeyValidationException("Codex upstream rejected probe (HTTP $status)")
            }
        }

    private fun handle(socket: Socket, active: ProxyEndpoint) {
        socket.soTimeout = 15_000
        val input = socket.getInputStream().source().buffer()
        val out = socket.getOutputStream().sink().buffer()
        var committed = false
        var failure = 400
        try {
            val request = readRequest(input, active)
            failure = 502
            val source = synchronized(this) { providers?.takeIf { endpoint === active } } ?: return
            val url = resolveTarget(source.base().orEmpty(), request.target, geminiCompatible)
            require(!geminiCompatible || url.isHttps)
            val key = validatedKey(source.key().orEmpty())
            val call = client(url, source.proxy()).newCall(request.upstream(url, key))
            synchronized(this) {
                if (endpoint !== active) return
                calls.add(call)
            }
            try {
                call.execute().use { response ->
                    committed = true
                    stream(response, out, key)
                }
            } finally {
                synchronized(this) { calls.remove(call) }
            }
        } catch (e: Exception) {
            if (committed) return
            val status = (e as? Rejected)?.status ?: failure
            out.writeUtf8("HTTP/1.1 $status Rejected\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").flush()
        }
    }

    internal fun readRequest(input: BufferedSource, active: ProxyEndpoint): VerifiedRequest {
        val parts = input.readUtf8LineStrict(8192).split(' ')
        require(parts.size == 3 && parts[2] in listOf("HTTP/1.1", "HTTP/1.0"))
        val (method, target) = parts
        val headers = readHeaders(input)
        if (!HOST.matches(headers["host"].orEmpty())) throw Rejected(403)
        validateTarget(target)
        val local = requireNotNull((active.baseUrl + target).toHttpUrlOrNull())
        val auth = headers["authorization"]
        val google = headers["x-goog-api-key"]
        val queryKeys = (0 until local.querySize).filter { local.queryParameterName(it) == "key" }
        val token = active.bridgeToken
        fun matches(value: String?) = MessageDigest.isEqual(token.toByteArray(), value.orEmpty().toByteArray())
        // Reject ambiguity instead of letting an unverified second credential reach the relay.
        val credential = when {
            auth != null && google == null && queryKeys.isEmpty() &&
                auth.startsWith("Bearer ", true) && matches(auth.substring(7)) -> Credential.BEARER
            geminiCompatible && auth == null && google != null && queryKeys.isEmpty() &&
                matches(google) -> Credential.GOOGLE_HEADER
            geminiCompatible && auth == null && google == null && queryKeys.size == 1 &&
                matches(local.queryParameterValue(queryKeys.single())) -> Credential.QUERY
            else -> throw Rejected(401)
        }
        val cleanTarget = if (credential == Credential.QUERY) {
            val rest = local.encodedQuery.orEmpty().split('&').filterIndexed { i, _ -> i != queryKeys.single() }
            local.encodedPath + if (rest.isEmpty()) "" else "?" + rest.joinToString("&")
        } else target
        if (token in cleanTarget) throw Rejected(401)
        if (method !in METHODS) throw Rejected(405)
        val bytes = readBody(input, headers)
        require(method != "GET" || bytes.isEmpty())
        val body = if (method == "GET" || (method == "DELETE" && bytes.isEmpty())) null else bytes.toRequestBody()
        val request = Request.Builder().method(method, body).header("Accept-Encoding", "identity")
        val excluded = headers["connection"].orEmpty().lowercase().split(',').map { it.trim() }
        headers.forEach { (name, value) ->
            if ((name in REQUEST_HEADERS || geminiCompatible && name in GEMINI_HEADERS) && name !in excluded) {
                if (token in value) throw Rejected(401)
                request.header(name, value)
            }
        }
        return VerifiedRequest(cleanTarget, request, credential)
    }

    private fun readHeaders(input: BufferedSource): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var total = 0
        while (true) {
            val line = input.readUtf8LineStrict(8192)
            if (line.isEmpty()) return result
            total += line.length + 2
            require(total <= 32768 && ':' in line)
            val name = line.substringBefore(':').lowercase()
            require(HEADER_NAME.matches(name))
            if (name == "origin" || (name == "host" && name in result)) throw Rejected(403)
            if ((name == "authorization" || name == "x-goog-api-key") && name in result) throw Rejected(401)
            require(name !in result)
            result[name] = line.substringAfter(':').trim()
        }
    }

    private fun readBody(input: BufferedSource, headers: Map<String, String>): ByteArray {
        val encoding = headers["transfer-encoding"]
        if (encoding == null) {
            val length = headers["content-length"] ?: return ByteArray(0)
            require(length.isNotEmpty() && length.all { it in '0'..'9' })
            val size = length.toLongOrNull() ?: throw Rejected(413)
            if (size > MAX_BODY) throw Rejected(413)
            return input.readByteArray(size)
        }
        require(encoding.equals("chunked", true) && "content-length" !in headers)
        val body = Buffer()
        while (true) {
            val length = input.readUtf8LineStrict(1024).substringBefore(';')
            require(CHUNK_SIZE.matches(length))
            val size = length.toLongOrNull(16) ?: throw Rejected(413)
            if (size > MAX_BODY - body.size) throw Rejected(413)
            if (size == 0L) {
                readHeaders(input) // Consume trailers without forwarding them.
                return body.readByteArray()
            }
            input.readFully(body, size)
            require(input.readUtf8LineStrict(2).isEmpty())
        }
    }

    internal fun stream(response: Response, out: BufferedSink, key: String) {
        out.writeUtf8("HTTP/1.1 ${response.code} Upstream\r\nConnection: close\r\n")
        val excluded = response.header("Connection").orEmpty().lowercase().split(',').map { it.trim() }
        for ((name, value) in response.headers) {
            if (name.lowercase() !in excluded && (name.lowercase() in RESPONSE_HEADERS || name.startsWith("OpenAI-", true))) {
                out.writeUtf8("$name: ${redact(value, key)}\r\n")
            }
        }
        if (response.code in setOf(204, 304)) {
            out.writeUtf8("\r\n").flush()
            return
        }
        out.writeUtf8("Transfer-Encoding: chunked\r\n\r\n").flush()
        val input = response.body?.source()
        if (input != null) {
            val sse = response.header("Content-Type")?.startsWith("text/event-stream", true) == true || looksLikeSse(input)
            if (key.isNotEmpty() && sse) {
                SseSecretRedactor(key).stream(input) { out.chunk(it.toByteArray()) }
            } else {
                streamBytes(input, out, key)
            }
        }
        out.writeUtf8("0\r\n\r\n").flush()
    }

    private fun looksLikeSse(input: BufferedSource): Boolean {
        val peek = input.peek()
        if (peek.rangeEquals(0, UTF8_BOM)) peek.skip(UTF8_BOM.size.toLong())
        while (peek.request(1) && peek.buffer[0].toInt().toChar() in "\r\n") peek.skip(1)
        return SSE_PREFIXES.any { peek.rangeEquals(0, it) }
    }

    private fun streamBytes(input: BufferedSource, out: BufferedSink, key: String) {
        // One character per byte keeps arbitrary UTF-8 splits and binary payloads lossless.
        val bytes = Charsets.ISO_8859_1
        val filter = StreamingSecretRedactor(key.toByteArray().toString(bytes))
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            out.chunk(filter.feed(String(buffer, 0, n, bytes)).toByteArray(bytes))
        }
        out.chunk(filter.finish().toByteArray(bytes))
    }

    private fun BufferedSink.chunk(bytes: ByteArray) {
        if (bytes.isNotEmpty()) writeHexadecimalUnsignedLong(bytes.size.toLong()).writeUtf8("\r\n")
            .write(bytes).writeUtf8("\r\n").flush()
    }

    companion object {
        private const val MAX_BODY = 16L * 1024 * 1024
        private val UTF8_BOM = "\uFEFF".encodeUtf8()
        private val SSE_PREFIXES = listOf("data:", "event:", "id:", "retry:", ":").map { it.encodeUtf8() }
        private val HOST = Regex("""(?:127\.0\.0\.1|localhost|\[::1])(?::[0-9]{1,5})?""", RegexOption.IGNORE_CASE)
        private val HEADER_NAME = Regex("[a-z0-9!#$%&'*+.^_`|~-]+")
        private val CHUNK_SIZE = Regex("[0-9a-fA-F]+")
        private val UNSAFE_PATH = Regex("""(?i)\.\.|\\|%(?:25)*(?:2e|2f|5c)""")
        private val METHODS = setOf("GET", "POST", "PUT", "DELETE", "PATCH")
        private val REQUEST_HEADERS = setOf("content-type", "accept", "openai-beta", "openai-organization", "openai-project", "user-agent")
        private val GEMINI_HEADERS = setOf("x-goog-api-client", "x-goog-request-params", "x-goog-user-project")
        private val RESPONSE_HEADERS = setOf("content-type", "cache-control", "x-request-id")

        private fun redact(value: String, key: String) =
            SensitiveLogSanitizer.redact(if (key.isEmpty()) value else value.replace(key, "[REDACTED]"))

        internal fun validatedKey(key: String) = validatedCodexApiKey(key)

        fun normalizeGeminiBaseUrl(baseUrl: String) = normalizeBaseUrl(baseUrl).also {
            require(it.startsWith("https://")) { "Gemini 中转地址必须使用 HTTPS" }
        }

        internal fun normalizeBaseUrl(baseUrl: String): String {
            val raw = baseUrl.trim()
            val uri = runCatching { URI(raw) }.getOrNull()
            require(uri != null && !uri.host.isNullOrBlank() && uri.rawUserInfo == null &&
                uri.rawQuery == null && uri.rawFragment == null && !UNSAFE_PATH.containsMatchIn(uri.rawPath.orEmpty()) &&
                (uri.scheme.equals("https", true) ||
                    (uri.scheme.equals("http", true) && OkHttpProxyFactory.isLoopbackHost(uri.host)))
            ) { "Expected an HTTPS upstream or loopback HTTP URL without credentials, query or fragment" }
            return requireNotNull(raw.toHttpUrlOrNull()) { "Invalid upstream URL" }.toString().trimEnd('/')
        }

        private fun validateTarget(target: String) {
            require(target.startsWith('/') && !target.startsWith("//") && '#' !in target &&
                !UNSAFE_PATH.containsMatchIn(target.substringBefore('?')))
        }

        internal fun resolveTarget(baseUrl: String, target: String, geminiCompatible: Boolean = false): HttpUrl {
            validateTarget(target)
            val base = normalizeBaseUrl(baseUrl)
            val version = target.substringBefore('?').substringAfter('/').substringBefore('/')
            val pinnedGeminiVersion = geminiCompatible && (base.endsWith("/v1") || base.endsWith("/v1beta"))
            val suffix = if (version in setOf("v1", "v1beta") && (pinnedGeminiVersion || base.endsWith("/$version"))) {
                target.removePrefix("/$version")
            } else target
            return requireNotNull((base + suffix).toHttpUrlOrNull()) { "Invalid request URL" }
        }
    }
}
