package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.runtime.ApiKeyValidationException
import io.evanescia.agydroid.core.runtime.OkHttpProxyFactory
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import okio.sink
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class LocalBearerInjectionProxyTest {
    private val proxy = LocalBearerInjectionProxy()
    private val key = "sk-test-secret-split-secret"
    private val client = OkHttpProxyFactory.buildLoopbackDirectClient(4)
    private val local = InetAddress.getByName("127.0.0.1")

    @After fun stop() = proxy.stop()

    private fun relay(body: String, type: String, code: Int = 200, gemini: Boolean = false, secret: String = key): String {
        val input = Buffer().writeUtf8(body)
        val source = object : Source {
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long) = input.read(sink, minOf(1L, byteCount))
        }
        val response = Response.Builder().request(Request.Builder().url("https://relay.example").build())
            .protocol(Protocol.HTTP_1_1).code(code).message("OK").header("Content-Type", type)
            .body(source.buffer().asResponseBody()).build()
        val wire = Buffer()
        response.use { LocalBearerInjectionProxy(gemini).stream(it, wire, secret) }
        while (wire.readUtf8LineStrict().isNotEmpty()) Unit
        val payload = Buffer()
        while (true) {
            val length = wire.readUtf8LineStrict().toLong(16)
            if (length == 0L) return payload.readUtf8()
            payload.write(wire, length)
            assertEquals("", wire.readUtf8LineStrict())
        }
    }

    @Test fun singleByteChunksPreserveUtf8AndRedactSuccessAndFailureInBothModes() {
        val secret = "opaque+key/with=punctuation"
        val json = "\r\n" + """{"message":"你好 $secret$secret 𐐀 opaque+X opaque+"}"""
        for (gemini in listOf(false, true)) for (code in listOf(200, 403)) {
            assertEquals(json.replace(secret, "[REDACTED]"), relay(json, "application/json", code, gemini, secret))
        }
        assertEquals(json, relay(json, "application/json", secret = ""))
    }

    private fun events(body: String) = body.lineSequence().filter { it.startsWith("data: {") }
        .map { Json.parseToJsonElement(it.substringAfter("data: ")).jsonObject }.toList()

    @Test fun responsesRedactsAcrossDeltasPreservingOrderingAndFlushingUnmatchedPrefixes() {
        val parts = listOf("首 ${key.take(4)}", key.substring(4, 9), key.drop(9) + " sk-", "x sk-")
        val body = buildString {
            parts.forEachIndexed { i, value ->
                append("event: response.output_text.delta\r\n")
                append("""data: {"sequence_number":$i,"type":"response.output_text.delta","delta":"$value"}""")
                append("\r\n\r\n")
            }
            append("event: response.completed\n")
            append("""data: {"type":"response.completed","response":{"text":"$key"}}""")
            append("\n\ndata: [DONE]\n\n")
        }
        for (type in listOf("text/event-stream; charset=utf-8", "application/octet-stream")) {
            val output = relay(body, type)
            val parsed = events(output)
            assertEquals(parts.indices.toList(), parsed.dropLast(1).map { it.getValue("sequence_number").jsonPrimitive.int })
            assertEquals("首 [REDACTED] sk-x sk-", parsed.dropLast(1).joinToString("") { it.getValue("delta").jsonPrimitive.content })
            assertEquals("[REDACTED]", parsed.last().getValue("response").jsonObject.getValue("text").jsonPrimitive.content)
            assertTrue(output.endsWith("data: [DONE]\n\n"))
            assertFalse(key in output)
        }
    }

    @Test fun interveningMetadataAndKeepalivesDoNotExposeSplitCredentials() {
        fun delta(text: String) = """{"type":"response.output_text.delta","delta":"$text"}"""
        val body = listOf(
            delta("first ${key.take(8)}"), """{"type":"response.in_progress"}""", "ping",
            """{"usage":{}}""", delta("${key.drop(8)} last"), """{"type":"response.output_text.done"}""",
        ).joinToString("") { "data: $it\n\n" }
        val output = relay(body, "text/event-stream")
        val parsed = events(output)
        assertEquals("first [REDACTED] last", parsed.joinToString("") { it["delta"]?.jsonPrimitive?.content.orEmpty() })
        assertEquals("response.in_progress", parsed[1]["type"]?.jsonPrimitive?.content)
        assertTrue("usage" in parsed[2])
        assertTrue("data: ping\n\n" in output)
    }

    @Test fun finishingAnotherOutputDoesNotFlushAnUnrelatedCredentialPrefix() {
        val body = listOf(
            """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"${key.take(5)}"}""",
            """{"type":"response.output_text.delta","output_index":1,"content_index":0,"delta":"sk-"}""",
            """{"type":"response.output_text.done","output_index":1,"content_index":0}""",
            """{"type":"response.content_part.done","output_index":0,"content_index":1}""",
            """{"type":"response.output_item.done","output_index":1}""",
            """{"type":"response.output_text.delta","output_index":0,"content_index":0,"delta":"${key.drop(5)}"}""",
        ).joinToString("") { "data: $it\n\n" }
        val parsed = events(relay(body, "text/event-stream"))
        assertEquals("sk-", parsed[1].getValue("delta").jsonPrimitive.content)
        assertEquals("[REDACTED]", (parsed.first().getValue("delta").jsonPrimitive.content +
            parsed.last().getValue("delta").jsonPrimitive.content))
    }

    @Test fun finishingAnotherCandidateOrChoiceDoesNotFlushAnUnrelatedCredentialPrefix() {
        val gemini = listOf(
            """{"candidates":[{"index":0,"content":{"parts":[{"text":"${key.take(6)}"}]}}]}""",
            """{"candidates":[{"index":1,"content":{"parts":[{"text":"sk-"}]},"finishReason":"STOP"}]}""",
            """{"candidates":[{"index":0,"content":{"parts":[{"text":"${key.drop(6)}"}]},"finishReason":"STOP"}]}""",
        ).joinToString("") { "data: $it\n\n" }
        val geminiOutput = relay(gemini, "text/event-stream", gemini = true)
        val geminiEvents = events(geminiOutput)
        val candidate0Text = geminiEvents.flatMap { it.getValue("candidates").jsonArray }
            .map { it.jsonObject }.filter { it.getValue("index").jsonPrimitive.int == 0 }
            .joinToString("") { it.getValue("content").jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content }
        val candidate1Text = geminiEvents.flatMap { it.getValue("candidates").jsonArray }
            .map { it.jsonObject }.filter { it.getValue("index").jsonPrimitive.int == 1 }
            .joinToString("") { it.getValue("content").jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content }
        assertEquals("[REDACTED]", candidate0Text)
        assertEquals("sk-", candidate1Text)
        assertFalse(key in geminiOutput)

        val chat = listOf(
            """{"choices":[{"index":0,"delta":{"content":"${key.take(7)}"}}]}""",
            """{"choices":[{"index":1,"delta":{"content":"sk-"},"finish_reason":"stop"}]}""",
            """{"choices":[{"index":0,"delta":{"content":"${key.drop(7)}"},"finish_reason":"stop"}]}""",
        ).joinToString("") { "data: $it\n\n" }
        val chatOutput = relay(chat, "text/event-stream")
        val chatEvents = events(chatOutput)
        val choice0Text = chatEvents.flatMap { it.getValue("choices").jsonArray }
            .map { it.jsonObject }.filter { it.getValue("index").jsonPrimitive.int == 0 }
            .joinToString("") { it.getValue("delta").jsonObject.getValue("content").jsonPrimitive.content }
        val choice1Text = chatEvents.flatMap { it.getValue("choices").jsonArray }
            .map { it.jsonObject }.filter { it.getValue("index").jsonPrimitive.int == 1 }
            .joinToString("") { it.getValue("delta").jsonObject.getValue("content").jsonPrimitive.content }
        assertEquals("[REDACTED]", choice0Text)
        assertEquals("sk-", choice1Text)
        assertFalse(key in chatOutput)
    }

    @Test fun chatAndGeminiUseIndependentTextAndReasoningChannelsAndFlushAtEof() {
        val chat = listOf(
            """{"content":"A ${key.take(8)}","reasoning_content":"B ${key.take(3)}"}""",
            """{"reasoning":"${key.drop(3)}"}""",
            """{"content":"${key.drop(8)} sk-"}""",
        ).joinToString("") { "data: {\"choices\":[{\"index\":0,\"delta\":$it}]}\n\n" }
        val deltas = events(relay(chat, "application/json")).map {
            it.getValue("choices").jsonArray.single().jsonObject.getValue("delta").jsonObject
        }
        assertEquals("A [REDACTED] sk-", deltas.joinToString("") { it["content"]?.jsonPrimitive?.content.orEmpty() })
        assertEquals("B [REDACTED]", deltas.joinToString("") {
            (it["reasoning"] ?: it["reasoning_content"])?.jsonPrimitive?.content.orEmpty()
        })
        val gemini = key.chunked(2).joinToString("") {
            """data: {"candidates":[{"content":{"parts":[{"thought":true,"text":"$it"},{"text":"$it"}]}}]}""" + "\n\n"
        }
        val parts = events(relay(gemini, "text/event-stream", gemini = true)).map {
            it.getValue("candidates").jsonArray.single().jsonObject.getValue("content").jsonObject.getValue("parts").jsonArray
        }
        for (index in 0..1) {
            assertEquals("[REDACTED]", parts.joinToString("") { it[index].jsonObject.getValue("text").jsonPrimitive.content })
        }
    }

    @Test fun adjacentDataLinesAndMultilineJsonAreRedactedBeforeTerminalEvents() {
        val stream = "data: {\"delta\":\"${key.take(3)}\"}\ndata: {\"delta\":\"${key.drop(3)}\"}\n\n" +
            "id: 42\ndata: {\"text\":\ndata: \"tail sk-\"}\n\ndata: [DONE]\n\n"
        val output = relay(stream, "text/event-stream", 400)
        val text = events(output).joinToString("") { (it["delta"] ?: it.getValue("text")).jsonPrimitive.content }
        assertEquals("[REDACTED]tail sk-", text)
        assertTrue("id: 42\n" in output)
        assertTrue(output.endsWith("data: [DONE]\n\n"))
    }

    @Test fun inMemoryFramesEnforceAuthAndLeaveNoDownstreamSecretsInTheUpstreamBuilder() {
        val ep = LocalBearerInjectionProxy.ProxyEndpoint(8123, "http://127.0.0.1:8123", "short-lived")
        fun read(headers: String, body: String = "") = proxy.readRequest(
            Buffer().writeUtf8("PATCH /v1/responses HTTP/1.1\r\nHost: localhost:8123\r\n$headers\r\n$body"), ep,
        )
        val auth = "Authorization: Bearer ${ep.bridgeToken}\r\n"
        for ((headers, status) in listOf("" to 401, "Authorization: Bearer other\r\n" to 401,
            "${auth}Origin:\r\n" to 403, "${auth}Host: attacker\r\n" to 403, "$auth$auth" to 401,
            "${auth}Content-Length: 16777217\r\n" to 413)) {
            assertEquals(status, assertThrows(LocalBearerInjectionProxy.Rejected::class.java) { read(headers) }.status)
        }
        val (target, builder) = read(
            "${auth}Transfer-Encoding: chunked\r\nCookie: secret\r\nOpenAI-Project: test\r\n",
            "2\r\n [\r\n3\r\n1] \r\n0\r\n\r\n",
        )
        val request = builder.url("https://example.invalid$target").build()
        assertNull(request.header("Authorization"))
        assertNull(request.header("Cookie"))
        assertEquals("test", request.header("OpenAI-Project"))
        assertEquals(" [1] ", Buffer().also { request.body!!.writeTo(it) }.readUtf8())
    }

    @Test fun geminiFramesReplaceOnlyTheAuthenticatedTransportAndRedactEchoedSecrets() {
        val gemini = LocalBearerInjectionProxy(geminiCompatible = true)
        val ep = LocalBearerInjectionProxy.ProxyEndpoint(8123, "http://127.0.0.1:8123", "one-time")
        val secret = "provider+key/with=reserved&characters"
        fun read(header: String, query: String = "") = gemini.readRequest(
            Buffer().writeUtf8("GET /v1beta/models?alt=sse$query&x=a%2Bb HTTP/1.1\r\nHost: localhost:8123\r\n$header\r\n"), ep,
        )
        val google = "x-goog-api-key: ${ep.bridgeToken}\r\n"
        val bearer = "Authorization: Bearer ${ep.bridgeToken}\r\n"
        val query = "&key=${ep.bridgeToken}"
        for ((header, param) in listOf(
            "" to "", "x-goog-api-key: wrong\r\n" to "", "Authorization: Bearer wrong\r\n" to "",
            "" to "&key=wrong", google to query, bearer to query, google + bearer to "", "" to "$query&%6bey=wrong",
        )) {
            assertEquals(401, assertThrows(LocalBearerInjectionProxy.Rejected::class.java) { read(header, param) }.status)
        }
        for ((header, param) in listOf(google to "", bearer to "", "" to query)) {
            val frame = read(header, param)
            val url = LocalBearerInjectionProxy.resolveTarget("https://relay.example/prefix/v1", frame.target, true)
            val request = frame.upstream(url, secret)
            assertEquals("/prefix/v1/models", request.url.encodedPath)
            assertEquals("a+b", request.url.queryParameter("x"))
            assertEquals("sse", request.url.queryParameter("alt"))
            assertEquals(secret.takeIf { header == google }, request.header("x-goog-api-key"))
            assertEquals("Bearer $secret".takeIf { header == bearer }, request.header("Authorization"))
            assertEquals(secret.takeIf { param == query }, request.url.queryParameter("key"))
            assertFalse(ep.bridgeToken in "${request.url}${request.headers}")
        }
        val response = Response.Builder().request(Request.Builder().url("https://relay.example").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(("x".repeat(8190) + secret + " done").toResponseBody()).build()
        val output = Buffer()
        gemini.stream(response, output, secret)
        assertTrue("[REDACTED] done" in output.readUtf8())
    }

    @Test fun upstreamErrorRedactionSpansReadBoundariesAndProbeDropsRawCause() {
        val prefix = "x".repeat(8192 - 15)
        val response = Response.Builder().request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1).code(401).message(key)
            .header("OpenAI-Error", key).body("$prefix$key denied".toResponseBody()).build()
        val output = Buffer()
        proxy.stream(response, output, key)
        val text = output.readUtf8()
        assertFalse(text.contains("sk-test"))
        assertTrue(text.contains("[REDACTED] denied"))
        val customKey = "not-an-openai-style-key"
        val failing = LocalBearerInjectionProxy { throw IOException("Transport failed with $customKey") }
        val error = assertThrows(ApiKeyValidationException::class.java) {
            runBlocking { failing.verifyUpstreamConnectivity("https://example.invalid", " $customKey ") }
        }
        // Coroutine stack trace recovery can wrap the sanitized exception in another copy.
        assertTrue(generateSequence<Throwable>(error) { it.cause }.none { it is IOException || customKey in it.toString() })
    }

    @Test fun modelsProbeSendsBearerAndRequiresHttpSuccess() {
        for (code in listOf(200, 204, 400, 404, 405, 302, 401, 403, 500)) {
            val probing = LocalBearerInjectionProxy {
                client.newBuilder().addInterceptor { chain ->
                    val request = chain.request()
                    assertEquals("GET", request.method)
                    assertEquals("https://example.invalid/v1/models", request.url.toString())
                    assertEquals("Bearer $key", request.header("Authorization"))
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                        .code(code).message(key).body(key.toResponseBody()).build()
                }.build()
            }
            val result = runCatching { runBlocking { probing.verifyUpstreamConnectivity("https://example.invalid/v1/", key) } }
            if (code !in 200..299) {
                assertTrue(result.exceptionOrNull() is ApiKeyValidationException)
                assertFalse(result.exceptionOrNull().toString().contains(key))
            } else result.getOrThrow()
        }
    }

    @Test fun everySseChunkIsFlushedBeforeReadingTheNextEvent() {
        val clientBytes = Buffer()
        val events = listOf("data: first\n\n", "data: second\n\n")
        val source = object : Source {
            var index = 0
            override fun timeout() = Timeout.NONE
            override fun close() = Unit
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (index > 0) assertTrue(clientBytes.clone().readUtf8().endsWith(events[index - 1] + "\r\n"))
                if (index == events.size) return -1
                val event = events[index++]
                sink.writeUtf8(event)
                return event.length.toLong()
            }
        }
        val response = Response.Builder().request(Request.Builder().url("https://example.invalid").build())
            .protocol(Protocol.HTTP_1_1).code(200).message("OK").header("Content-Type", "text/event-stream")
            .body(source.buffer().asResponseBody()).build()
        response.use { proxy.stream(it, clientBytes.outputStream().sink().buffer(), key) }
        assertTrue(clientBytes.readUtf8().endsWith("0\r\n\r\n"))
    }

    private fun start(base: String) = proxy.ensureStarted({ base }, { key }, { "http://127.0.0.1:1" })

    private fun raw(
        endpoint: LocalBearerInjectionProxy.ProxyEndpoint,
        target: String = "/responses",
        host: String = "127.0.0.1:${endpoint.port}",
        auth: String? = endpoint.bridgeToken,
        extra: String = "",
        body: String = "",
    ): String = Socket(local, endpoint.port).use { socket ->
        socket.soTimeout = 4000
        val request = buildString {
            append("POST $target HTTP/1.1\r\nHost: $host\r\n")
            if (auth != null) append("Authorization: Bearer $auth\r\n")
            append(extra).append("\r\n").append(body)
        }
        socket.getOutputStream().write(request.toByteArray())
        socket.getInputStream().bufferedReader().readText()
    }

    @Test fun authenticationHostOriginAndFramingAreCheckedBeforeAccessingTheKey() {
        var keyReads = 0
        val endpoint = proxy.ensureStarted({ "http://127.0.0.1:1" }, { keyReads++; key })
        assertFalse(endpoint.toString().contains(endpoint.bridgeToken))
        assertTrue(endpoint.toString().contains("bridgeToken=[REDACTED]"))
        assertTrue(endpoint.baseUrl.startsWith("http://127.0.0.1:"))
        for (token in listOf(null, "wrong", "x" + endpoint.bridgeToken.drop(1), endpoint.bridgeToken + "x")) {
            assertTrue(raw(endpoint, auth = token).startsWith("HTTP/1.1 401"))
        }
        for (host in listOf("evil.invalid", "127.0.0.1.evil", "localhost@evil", "localhost\r\nHost: evil")) {
            assertTrue(raw(endpoint, host = host).startsWith("HTTP/1.1 403"))
        }
        for (origin in listOf("", "null", "http://localhost")) {
            assertTrue(raw(endpoint, extra = "oRiGiN: $origin\r\n").startsWith("HTTP/1.1 403"))
        }
        for (target in listOf("/../secret", "/%2E%2e/secret", "/%252e%252e/x", "//evil", "https://evil")) {
            assertTrue(raw(endpoint, target).startsWith("HTTP/1.1 400"))
        }
        assertTrue(raw(endpoint, extra = "Content-Length: 16777217\r\n").startsWith("HTTP/1.1 413"))
        assertTrue(raw(endpoint, extra = "Transfer-Encoding: chunked\r\n", body = "1000001\r\n").startsWith("HTTP/1.1 413"))
        assertTrue(raw(endpoint, extra = "Transfer-Encoding: chunked\r\nContent-Length: 0\r\n").startsWith("HTTP/1.1 400"))
        assertEquals(0, keyReads)
        proxy.stop()
        assertNull(proxy.currentEndpoint())
        assertNotEquals(endpoint.bridgeToken, start("http://localhost:1234").bridgeToken)
    }

    @Test fun urlRulesPinOriginAndDeduplicateOnlyAnOverlappingVersionSegment() {
        for (bad in listOf("http://example.com", "http://127.0.0.1.example.com", "ftp://localhost",
            "https://user:pass@host.example", "https://host.example/v1?key=private", "http://localhost/../v1")) {
            assertThrows(IllegalArgumentException::class.java) { start(bad) }
        }
        for (base in listOf("http://127.0.0.1:11434", "http://localhost:11434", "http://[::1]:11434")) {
            assertEquals(base, LocalBearerInjectionProxy.normalizeBaseUrl("$base/"))
        }
        for (path in listOf("/v1/responses", "/responses")) {
            assertEquals("https://api.deepseek.com/v1/responses",
                LocalBearerInjectionProxy.resolveTarget("https://api.deepseek.com/v1/", path).toString())
        }
        assertEquals("https://example.com/api/v1/v10?x=1%202",
            LocalBearerInjectionProxy.resolveTarget("https://example.com/api/v1", "/v10?x=1%202").toString())
    }

    @Test fun transparentRequestsPreserveBytesMethodAndQueryButReplaceCredentials() {
        MockWebServer().use { upstream ->
            upstream.start(local, 0)
            val endpoint = start("http://127.0.0.1:${upstream.port}/v1/")
            val bytes = " { \"model\": \"unchanged\", \"x\": [1,  2], \"text\":\"例\" }\n".toByteArray()
            for ((method, path) in listOf("POST" to "/responses", "POST" to "/v1/chat/completions",
                "GET" to "/models", "PATCH" to "/v1/jobs", "PUT" to "/jobs", "DELETE" to "/jobs/1")) {
                upstream.enqueue(MockResponse().setResponseCode(201).setBody("exact\n  bytes")
                    .addHeader("OpenAI-Processing-Ms", "9").addHeader("X-Request-Id", "upstream")
                    .addHeader("Set-Cookie", "no").addHeader("Cache-Control", "no-store"))
                val request = Request.Builder().url(endpoint.baseUrl + path + "?a=1%202&b=%2B")
                    .method(method, if (method == "GET") null else bytes.toRequestBody())
                    .header("Authorization", "Bearer ${endpoint.bridgeToken}")
                    .header("Content-Type", "application/json").header("Accept", "application/json")
                    .header("User-Agent", "codex-unit").header("OpenAI-Beta", "feature")
                    .header("OpenAI-Organization", "org").header("OpenAI-Project", "project")
                    .header("Cookie", "private").header("Referer", "http://private/")
                    .header("Proxy-Authorization", "never-forward").build()
                client.newCall(request).execute().use {
                    assertEquals(201, it.code)
                    assertEquals("chunked", it.header("Transfer-Encoding"))
                    assertEquals("9", it.header("OpenAI-Processing-Ms"))
                    assertEquals("upstream", it.header("X-Request-Id"))
                    assertEquals("no-store", it.header("Cache-Control"))
                    assertNull(it.header("Set-Cookie"))
                    assertEquals("exact\n  bytes", it.body!!.string())
                }
                val received = upstream.takeRequest(2, TimeUnit.SECONDS)!!
                assertEquals("/v1${path.removePrefix("/v1")}?a=1%202&b=%2B", received.path)
                assertEquals(method, received.method)
                assertArrayEquals(if (method == "GET") byteArrayOf() else bytes, received.body.readByteArray())
                assertEquals("Bearer $key", received.getHeader("Authorization"))
                for (header in listOf("Content-Type", "Accept", "User-Agent", "OpenAI-Beta", "OpenAI-Organization", "OpenAI-Project")) {
                    assertEquals(request.header(header), received.getHeader(header))
                }
                for (header in listOf("Cookie", "Referer", "Proxy-Authorization")) assertNull(received.getHeader(header))
            }
        }
    }

    @Test fun chunkedRequestIsDeframedWithoutInterpretingPayloadOrTrailers() {
        MockWebServer().use { upstream ->
            upstream.start(local, 0)
            upstream.enqueue(MockResponse().setBody("ok"))
            val endpoint = start("http://127.0.0.1:${upstream.port}")
            val response = raw(endpoint, extra = "Transfer-Encoding: chunked\r\n",
                body = "3;test=1\r\nabc\r\n4\r\n xyz\r\n0\r\nOpenAI-Beta: ignored\r\n\r\n")
            assertTrue(response, response.startsWith("HTTP/1.1 200"))
            val received = upstream.takeRequest(2, TimeUnit.SECONDS)!!
            assertEquals("abc xyz", received.body.readUtf8())
            assertNull(received.getHeader("OpenAI-Beta"))
            assertEquals("Bearer $key", received.getHeader("Authorization"))
        }
    }

    @Test fun sseFirstEventArrivesBeforeUpstreamCanSendTheSecond() {
        val release = CountDownLatch(1)
        ServerSocket(0, 1, local).use { server ->
            val worker = thread(isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    val out = socket.getOutputStream()
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n" +
                        "data: first\n\n").toByteArray())
                    out.flush()
                    if (release.await(6, TimeUnit.SECONDS)) out.write("data: second\n\n".toByteArray())
                }
            }
            val endpoint = start("http://127.0.0.1:${server.localPort}")
            val request = Request.Builder().url("${endpoint.baseUrl}/responses")
                .header("Authorization", "Bearer ${endpoint.bridgeToken}").build()
            try {
                client.newCall(request).execute().use {
                    assertEquals("text/event-stream", it.header("Content-Type"))
                    val source = it.body!!.source()
                    assertEquals("data: first", source.readUtf8LineStrict())
                    assertEquals("", source.readUtf8LineStrict())
                    release.countDown()
                    assertEquals("data: second\n\n", source.readUtf8())
                }
            } finally {
                release.countDown()
                worker.join(2000)
            }
        }
    }

    @Test fun upstreamErrorsNeverRevealTheRealKey() {
        MockWebServer().use { upstream ->
            upstream.start(local, 0)
            val base = "http://127.0.0.1:${upstream.port}/v1"
            val endpoint = start(base)
            upstream.enqueue(MockResponse().setResponseCode(403).setHeader("X-Request-Id", key)
                .setChunkedBody("access denied: $key", 3))
            val reply = raw(endpoint)
            assertTrue(reply.startsWith("HTTP/1.1 403"))
            assertFalse(reply.contains(key))
            assertFalse(reply.contains(endpoint.bridgeToken))
            assertEquals("Bearer $key", upstream.takeRequest(2, TimeUnit.SECONDS)!!.getHeader("Authorization"))
        }
    }
}
