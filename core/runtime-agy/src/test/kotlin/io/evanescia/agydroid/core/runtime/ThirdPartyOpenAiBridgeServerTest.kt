package io.evanescia.agydroid.core.runtime

import kotlinx.serialization.json.*
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ThirdPartyOpenAiBridgeServerTest {
    private val key = "opaque+third-party/secret"
    private val bridge = ThirdPartyOpenAiBridgeServer()

    private fun request(body: String, code: Int = 200, stream: Boolean = false, sse: Boolean = true): String {
        val response = Response.Builder().request(Request.Builder().url("https://example.test").build())
            .protocol(Protocol.HTTP_1_1).code(code).message("Upstream").body(body.toResponseBody()).build()
        val output = ByteArrayOutputStream()
        response.use { bridge.writeOpenAiResponse(it, output, stream, sse, key) }
        val reply = output.toString("UTF-8")
        assertTrue(reply.startsWith("HTTP/1.1 $code "))
        assertFalse(key in reply)
        return reply.substringAfter("\r\n\r\n")
    }

    private fun parts(chunk: JsonElement) = chunk.jsonObject.getValue("candidates").jsonArray.single()
        .jsonObject.getValue("content").jsonObject.getValue("parts").jsonArray.map { it.jsonObject }

    private fun checkParts(parts: List<JsonObject>) {
        fun text(thought: Boolean) = parts.filter { (it["thought"] == JsonPrimitive(true)) == thought }
            .joinToString("") { it["text"]?.jsonPrimitive?.content.orEmpty() }
        assertEquals("回答 [REDACTED] opaque+", text(false))
        assertEquals("思考 [REDACTED]", text(true))
        val tool = parts.single { "functionCall" in it }.getValue("functionCall").jsonObject
        assertEquals("call_[REDACTED]", tool.getValue("name").jsonPrimitive.content)
        assertEquals("[REDACTED]", tool.getValue("args").jsonObject.getValue("value").jsonPrimitive.content)
    }

    @Test fun redactsExactNonstandardKeyInSuccessAndErrorBodies() {
        val reply = request("""{"choices":[{"message":{"content":"回答 $key opaque+","reasoning":"思考 $key",
            "tool_calls":[{"function":{"name":"call_$key","arguments":"{\"value\":\"\\u006f${key.drop(1)}\"}"}}]}}]}""")
        checkParts(parts(Json.parseToJsonElement(reply)))
        val error = request("""{"error":{"message":"denied: $key"}}""", 403)
        assertTrue("denied: [REDACTED]" in error)
    }

    @Test fun splitDeltasNeverReassembleInGeminiTextThoughtsOrToolCalls() {
        val first = key.take(7)
        val rest = key.drop(7)
        val body = listOf(
            """{"content":"回答 $first","reasoning_content":"思考 $first"}""",
            """{"tool_calls":[{"index":0,"function":{"name":"call_$first","arguments":"{\"value\":\"$first"}}]}""",
            """{"content":"$rest opaque+","reasoning":"$rest"}""",
            """{"tool_calls":[{"index":0,"function":{"name":"$rest","arguments":"$rest\"}"}}]}""",
        ).joinToString("") { "data: {\"choices\":[{\"delta\":$it}]}\n\n" }
        val finish = """data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""" + "\n\ndata: [DONE]\n\n"
        val sse = request(body + finish, stream = true)
        val chunks = sse.lines().filter { it.startsWith("data: ") }.map { Json.parseToJsonElement(it.drop(6)) }
        checkParts(chunks.flatMap(::parts))
        assertTrue("finishReason" in chunks.last().toString())
        val array = request(body, stream = true, sse = false)
        checkParts(Json.parseToJsonElement(array).jsonArray.flatMap(::parts))
    }
}
