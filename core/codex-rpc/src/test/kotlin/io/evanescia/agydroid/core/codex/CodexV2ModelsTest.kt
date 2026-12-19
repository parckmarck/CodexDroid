package io.evanescia.agydroid.core.codex

import io.evanescia.agydroid.core.codex.protocol.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexV2ModelsTest {
    private fun json(wire: String) = CodexJson.parseToJsonElement(wire)

    private inline fun <reified T> assertWire(value: T, expected: String) {
        assertEquals(json(expected), CodexJson.encodeToJsonElement(value))
        assertEquals(value, CodexJson.decodeFromString<T>(expected))
    }

    @Test
    fun initializeAlwaysIncludesExperimentalCapabilitiesButNoJsonrpc() {
        val info = ClientInfo("codexdroid", version = "1")
        val params = InitializeParams(info)
        assertWire(
            params,
            """{"clientInfo":{"name":"codexdroid","version":"1"},"capabilities":{"experimentalApi":true}}""",
        )
        assertWire(InitializeCapabilities(false), """{"experimentalApi":false}""")
        val request = CodexRpcRequest(JsonPrimitive(1), CodexMethods.INITIALIZE, CodexJson.encodeToJsonElement(params))
        assertEquals(setOf("id", "method", "params"), CodexJson.encodeToJsonElement(request).jsonObject.keys)
        assertWire(CodexRpcNotification(CodexMethods.INITIALIZED), """{"method":"initialized"}""")
        val response = CodexJson.decodeFromString<InitializeResponse>(
            """{"userAgent":"codex-cli/0.174.0","codexHome":"/home/server","platformOs":"linux","future":true}""",
        )
        assertEquals("linux", response.platformOs)
        assertEquals("/home/server", response.codexHome)
        assertWire(
            CodexRpcResponse(JsonPrimitive("x"), error = CodexRpcError(-1, "denied", JsonPrimitive(false))),
            """{"id":"x","error":{"code":-1,"message":"denied","data":false}}""",
        )
    }

    @Test
    fun dynamicFunctionsKeepDiscriminatorsArgumentsAndEmptyOutput() {
        val tool = DynamicToolSpec(name = "tap", description = "Tap", inputSchema = json("""{"type":"object"}"""))
        assertWire(
            ThreadStartParams(dynamicTools = listOf(tool), ephemeral = false),
            """{"dynamicTools":[{"type":"function","name":"tap","description":"Tap","inputSchema":{"type":"object"}}],"ephemeral":false}""",
        )
        assertWire(
            DynamicToolCallParams("t", "u", "c", "tap", namespace = "device"),
            """{"threadId":"t","turnId":"u","callId":"c","tool":"tap","arguments":{},"namespace":"device"}""",
        )
        assertWire(DynamicToolCallResponse(false), """{"success":false,"contentItems":[]}""")
        assertWire(
            DynamicToolCallResponse(
                true,
                listOf(
                    DynamicToolCallOutputContentItem.inputText("done"),
                    DynamicToolCallOutputContentItem.inputImage("data:image/png;base64,YQ=="),
                ),
            ),
            """{"success":true,"contentItems":[{"type":"inputText","text":"done"},{"type":"inputImage","imageUrl":"data:image/png;base64,YQ=="}]}""",
        )
    }

    @Test
    fun threadAndTurnInputsUseTheCorrectImageFieldsAndTurnGuards() {
        val input = listOf(
            CodexUserInput.text("look"),
            CodexUserInput.image("data:image/png;base64,YQ=="),
            CodexUserInput.localImage("/tmp/s.png"),
        )
        val wire = """[{"type":"text","text":"look"},{"type":"image","url":"data:image/png;base64,YQ=="},{"type":"localImage","path":"/tmp/s.png"}]"""
        assertWire(TurnStartParams("t", input, effort = "high"), """{"threadId":"t","input":$wire,"effort":"high"}""")
        assertWire(TurnSteerParams("t", "u", input), """{"threadId":"t","expectedTurnId":"u","input":$wire}""")
        assertWire(TurnInterruptParams("t", "u"), """{"threadId":"t","turnId":"u"}""")
        assertWire(ThreadRevertParams("t", "u"), """{"threadId":"t","beforeTurnId":"u"}""")
        assertWire(ThreadCompactStartParams("t"), """{"threadId":"t"}""")
        assertWire(ThreadResumeParams("t", cwd = "/ws"), """{"threadId":"t","cwd":"/ws"}""")
        assertWire(ThreadForkParams("t", sandbox = "read-only"), """{"threadId":"t","sandbox":"read-only"}""")
        assertWire(ThreadListParams(limit = 10, archived = false), """{"limit":10,"archived":false}""")
    }

    @Test
    fun threadSessionDecodesNestedTurnsActiveFlagsAndUnrecognizedItems() {
        assertWire(ThreadStatus(), """{"type":"idle"}""")
        val response = CodexJson.decodeFromString<ThreadSessionResponse>(
            """{"model":"m","thread":{"id":"t","status":{"type":"active","activeFlags":["waitingOnApproval","waitingOnUserInput"]},
               "turns":[{"id":"u","items":[{"type":"future","nested":{"k":2}}],"status":"failed","durationMs":42,
               "error":{"message":"no","codexErrorInfo":{"kind":"quota"}}}]}}""",
        )
        assertEquals(listOf("waitingOnApproval", "waitingOnUserInput"), response.thread.status?.activeFlags)
        val turn = response.thread.turns.single()
        assertEquals(JsonPrimitive("future"), turn.items.single()["type"])
        assertEquals(42L, turn.durationMs)
        assertEquals(json("""{"kind":"quota"}"""), turn.error?.codexErrorInfo)
        val list = ThreadListResponse(listOf(response.thread), "next")
        assertEquals(list, CodexJson.decodeFromString<ThreadListResponse>(CodexJson.encodeToString(list)))
    }

    @Test
    fun reviewAndPatchFieldNamesMatchCodexV2() {
        assertWire(CodexReviewTarget.uncommittedChanges(), """{"type":"uncommittedChanges"}""")
        assertWire(CodexReviewTarget.baseBranch("main"), """{"type":"baseBranch","branch":"main"}""")
        assertWire(CodexReviewTarget.commit("abc", "title"), """{"type":"commit","sha":"abc","title":"title"}""")
        assertWire(
            ReviewStartParams("t", CodexReviewTarget.custom("check"), "inline"),
            """{"threadId":"t","target":{"type":"custom","instructions":"check"},"delivery":"inline"}""",
        )
        assertWire(
            FileChangePatchUpdatedNotification(
                "t", "u", "i", listOf(FileUpdateChange("a", PatchChangeKind("update", "b"), "+line")),
            ),
            """{"threadId":"t","turnId":"u","itemId":"i","changes":[{"path":"a","kind":{"type":"update","move_path":"b"},"diff":"+line"}]}""",
        )
    }

    @Test
    fun modelAccountAndLoginResponsesIgnoreExtensionsAndHandleAllLoginTypes() {
        assertWire(ModelListParams(includeHidden = false), """{"includeHidden":false}""")
        val model = CodexJson.decodeFromString<ModelListResponse>(
            """{"data":[{"id":"x","model":"m","isDefault":true,"inputModalities":["text","image"],
              "supportedReasoningEfforts":[{"reasoningEffort":"high"}],"future":1}],"nextCursor":null}""",
        ).data.single()
        assertTrue(model.isDefault)
        assertFalse(model.hidden)
        assertEquals("high", model.supportedReasoningEfforts.single().reasoningEffort)
        assertWire(LoginAccountParams.apiKey("example"), """{"type":"apiKey","apiKey":"example"}""")
        assertWire(LoginAccountParams.chatgpt(), """{"type":"chatgpt"}""")
        assertWire(LoginAccountParams.chatgptDeviceCode(), """{"type":"chatgptDeviceCode"}""")
        assertWire(LoginAccountResponse("apiKey"), """{"type":"apiKey"}""")
        assertWire(
            LoginAccountResponse("chatgpt", "l", authUrl = "https://example.com/auth"),
            """{"type":"chatgpt","loginId":"l","authUrl":"https://example.com/auth"}""",
        )
        assertWire(
            LoginAccountResponse("chatgptDeviceCode", "l", userCode = "AB", verificationUrl = "https://example.com"),
            """{"type":"chatgptDeviceCode","loginId":"l","userCode":"AB","verificationUrl":"https://example.com"}""",
        )
        assertWire(GetAccountResponse(), """{"requiresOpenaiAuth":false}""")
        assertWire(AccountLoginCompletedNotification(success = false, error = "failed"), """{"success":false,"error":"failed"}""")
    }

    @Test
    fun rateLimitsPreserveBothWindowsAndLongResetTimes() {
        val wire = """{"rateLimits":{"limitId":"codex","planType":"pro","primary":{"usedPercent":11,"resetsAt":5000000000,"windowDurationMins":300},"secondary":{"usedPercent":20.5}}}"""
        val snapshot = CodexJson.decodeFromString<GetAccountRateLimitsResponse>(wire).rateLimits
        assertEquals(RateLimitWindow(11.0, 5_000_000_000L, 300), snapshot.primary)
        assertEquals(RateLimitWindow(20.5), snapshot.secondary)
        assertEquals(snapshot, CodexJson.decodeFromString<AccountRateLimitsUpdatedNotification>(wire).rateLimits)
    }

    @Test
    fun approvalAndQuestionDefaultsRetainWireMeaning() {
        val params = CodexJson.decodeFromString<CommandExecutionRequestApprovalParams>(
            """{"threadId":"t","turnId":"u","itemId":"i","startedAtMs":12,"commandActions":null,"availableDecisions":null}""",
        )
        assertTrue(params.commandActions.isEmpty())
        assertTrue(params.availableDecisions.isEmpty())
        assertWire(ApprovalDecisionResponse("acceptForSession"), """{"decision":"acceptForSession"}""")
        assertWire(
            ToolRequestUserInputParams("t", "u", "i"),
            """{"threadId":"t","turnId":"u","itemId":"i","isBlocking":true,"questions":[]}""",
        )
        assertWire(
            ToolRequestUserInputQuestion("q", "title", "ask", isSecret = true),
            """{"id":"q","header":"title","question":"ask","isSecret":true,"isOther":false}""",
        )
        assertWire(
            ToolRequestUserInputResponse(mapOf("q" to ToolRequestUserInputAnswer(listOf("a", "b")))),
            """{"answers":{"q":{"answers":["a","b"]}}}""",
        )
    }

    @Test
    fun requestIdsPreserveStringsAndFullInt64RangeAndRejectNonIntegers() {
        for (value in listOf(Long.MIN_VALUE, -1L, 0L, 1L, Long.MAX_VALUE)) {
            val integer = RpcIdKey.fromJsonElement(json(value.toString()))!!
            val string = RpcIdKey.fromJsonElement(JsonPrimitive(value.toString()))!!
            assertEquals("i:$value", integer.wireKey)
            assertEquals("s:$value", string.wireKey)
            assertEquals(JsonPrimitive(value), integer.toJsonPrimitive())
            assertEquals(JsonPrimitive(value.toString()), string.toJsonPrimitive())
        }
        assertEquals("s:001", RpcIdKey.fromJsonElement(JsonPrimitive("001"))?.wireKey)
        val invalid = listOf<JsonElement?>(null, JsonNull, json("{}"), json("[]"), json("false"), json("1.0"),
            json("1e3"), json("9223372036854775808"), json("-9223372036854775809"))
        invalid.forEach { assertNull("Expected invalid ID: $it", RpcIdKey.fromJsonElement(it)) }
    }
}
