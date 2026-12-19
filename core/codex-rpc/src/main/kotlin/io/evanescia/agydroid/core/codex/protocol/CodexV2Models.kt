@file:OptIn(ExperimentalSerializationApi::class)

package io.evanescia.agydroid.core.codex.protocol

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonTransformingSerializer
import kotlinx.serialization.json.longOrNull

val CodexJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    explicitNulls = false
    isLenient = true
}

/** RequestId is a union. A numeric-looking string is never a numeric ID. */
data class RpcIdKey(val isString: Boolean, val raw: String) {
    val wireKey: String get() = if (isString) "s:$raw" else "i:$raw"

    fun toJsonPrimitive(): JsonPrimitive = if (isString) JsonPrimitive(raw) else JsonPrimitive(raw.toLong())

    companion object {
        fun fromJsonElement(element: JsonElement?): RpcIdKey? {
            val primitive = element as? JsonPrimitive ?: return null
            if (primitive.isString) return RpcIdKey(true, primitive.content)
            // longOrNull can also accept exponent notation; only accept integer literals.
            val number = primitive.content.toLongOrNull() ?: return null
            if (primitive.longOrNull != number) return null
            return RpcIdKey(false, number.toString())
        }
    }
}

@Serializable
data class CodexRpcRequest(val id: JsonPrimitive, val method: String, val params: JsonElement? = null)

@Serializable
data class CodexRpcNotification(val method: String, val params: JsonElement? = null)

@Serializable
data class CodexRpcResponse(
    val id: JsonPrimitive,
    val result: JsonElement? = null,
    val error: CodexRpcError? = null,
)

@Serializable
data class CodexRpcError(val code: Int, val message: String, val data: JsonElement? = null)

@Serializable
data class ClientInfo(val name: String, val title: String? = null, val version: String)

@Serializable
data class InitializeCapabilities(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val experimentalApi: Boolean = true,
)

@Serializable
data class InitializeParams(
    val clientInfo: ClientInfo,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val capabilities: InitializeCapabilities = InitializeCapabilities(),
)

@Serializable
data class InitializeResponse(
    val userAgent: String,
    val codexHome: String = "",
    val platformFamily: String = "",
    val platformOs: String = "",
)

// Dynamic tools
@Serializable
data class DynamicToolSpec(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String = "function",
    val name: String,
    val description: String,
    val inputSchema: JsonElement,
    val deferLoading: Boolean? = null,
)

@Serializable
data class DynamicToolCallParams(
    val threadId: String,
    val turnId: String,
    val callId: String,
    val tool: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val arguments: JsonElement = JsonObject(emptyMap()),
    val namespace: String? = null,
)

@Serializable
data class DynamicToolCallOutputContentItem(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String,
    val text: String? = null,
    val imageUrl: String? = null,
) {
    companion object {
        fun inputText(text: String) = DynamicToolCallOutputContentItem("inputText", text = text)
        fun inputImage(imageUrl: String) = DynamicToolCallOutputContentItem("inputImage", imageUrl = imageUrl)
    }
}

@Serializable
data class DynamicToolCallResponse(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val success: Boolean,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val contentItems: List<DynamicToolCallOutputContentItem> = emptyList(),
)

// Threads and turns
@Serializable
data class ThreadStartParams(
    val model: String? = null,
    val modelProvider: String? = null,
    val cwd: String? = null,
    val approvalPolicy: String? = null,
    val sandbox: String? = null,
    val config: JsonObject? = null,
    val dynamicTools: List<DynamicToolSpec>? = null,
    val ephemeral: Boolean? = null,
)

@Serializable
data class ThreadResumeParams(
    val threadId: String,
    val cwd: String? = null,
    val model: String? = null,
    val approvalPolicy: String? = null,
    val sandbox: String? = null,
    val config: JsonObject? = null,
)

@Serializable
data class ThreadForkParams(
    val threadId: String,
    val cwd: String? = null,
    val model: String? = null,
    val approvalPolicy: String? = null,
    val sandbox: String? = null,
    val config: JsonObject? = null,
)

@Serializable
data class ThreadListParams(
    val cursor: String? = null,
    val limit: Int? = null,
    val cwd: String? = null,
    val archived: Boolean? = null,
)

@Serializable
data class ThreadCompactStartParams(val threadId: String)

@Serializable
data class ThreadRevertParams(val threadId: String, val beforeTurnId: String)

@Serializable
data class ThreadStatus(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String = "idle",
    val activeFlags: List<String> = emptyList(),
)

@Serializable
data class CodexThread(
    val id: String,
    val preview: String = "",
    val name: String? = null,
    val cwd: String = "",
    val cliVersion: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val status: ThreadStatus? = null,
    val turns: List<CodexTurn> = emptyList(),
)

@Serializable
data class ThreadSessionResponse(
    val thread: CodexThread,
    val model: String? = null,
    val modelProvider: String? = null,
    val reasoningEffort: String? = null,
    val cwd: String? = null,
)

@Serializable
data class ThreadListResponse(val data: List<CodexThread> = emptyList(), val nextCursor: String? = null)

@Serializable
data class CodexUserInput(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String,
    val text: String? = null,
    val url: String? = null,
    val path: String? = null,
) {
    companion object {
        fun text(text: String) = CodexUserInput("text", text = text)
        fun image(url: String) = CodexUserInput("image", url = url)
        fun localImage(path: String) = CodexUserInput("localImage", path = path)
    }
}

@Serializable
data class TurnStartParams(
    val threadId: String,
    val input: List<CodexUserInput>,
    val cwd: String? = null,
    val model: String? = null,
    val effort: String? = null,
    val approvalPolicy: String? = null,
    val sandboxPolicy: JsonElement? = null,
)

@Serializable
data class TurnSteerParams(val threadId: String, val expectedTurnId: String, val input: List<CodexUserInput>)

@Serializable
data class TurnInterruptParams(val threadId: String, val turnId: String)

@Serializable
data class CodexTurnError(
    val message: String,
    val additionalDetails: String? = null,
    val codexErrorInfo: JsonElement? = null,
)

@Serializable
data class CodexTurn(
    val id: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val status: String = "inProgress",
    val items: List<JsonObject> = emptyList(),
    val error: CodexTurnError? = null,
    val startedAt: Long? = null,
    val completedAt: Long? = null,
    val durationMs: Long? = null,
)

@Serializable
data class TurnStartResponse(val turn: CodexTurn)

@Serializable
data class TurnSteerResponse(val turnId: String)

@Serializable
data class CodexReviewTarget(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String,
    val branch: String? = null,
    val sha: String? = null,
    val title: String? = null,
    val instructions: String? = null,
) {
    companion object {
        fun uncommittedChanges() = CodexReviewTarget("uncommittedChanges")
        fun baseBranch(branch: String) = CodexReviewTarget("baseBranch", branch = branch)
        fun commit(sha: String, title: String? = null) = CodexReviewTarget("commit", sha = sha, title = title)
        fun custom(instructions: String) = CodexReviewTarget("custom", instructions = instructions)
    }
}

@Serializable
data class ReviewStartParams(val threadId: String, val target: CodexReviewTarget, val delivery: String? = null)

@Serializable
data class ReviewStartResponse(val reviewThreadId: String, val turn: CodexTurn)

// Models
@Serializable
data class ModelListParams(
    val cursor: String? = null,
    val limit: Int? = null,
    val includeHidden: Boolean? = null,
    val modelProvider: String? = null,
)

@Serializable
data class ReasoningEffortOption(val reasoningEffort: String, val description: String = "")

@Serializable
data class CodexModelInfo(
    val id: String,
    val model: String,
    val displayName: String = "",
    val description: String = "",
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val hidden: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val isDefault: Boolean = false,
    val defaultReasoningEffort: String = "",
    val supportedReasoningEfforts: List<ReasoningEffortOption> = emptyList(),
    val inputModalities: List<String> = emptyList(),
)

@Serializable
data class ModelListResponse(val data: List<CodexModelInfo> = emptyList(), val nextCursor: String? = null)

// Account and rate limits
@Serializable
data class GetAccountParams(val refreshToken: Boolean? = null)

@Serializable
data class CodexAccount(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String,
    val email: String? = null,
    val planType: String? = null,
    val workspaceName: String? = null,
)

@Serializable
data class GetAccountResponse(
    val account: CodexAccount? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val requiresOpenaiAuth: Boolean = false,
    val userId: String? = null,
)

@Serializable
data class LoginAccountParams(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String,
    val apiKey: String? = null,
) {
    companion object {
        fun chatgptDeviceCode() = LoginAccountParams("chatgptDeviceCode")
        fun chatgpt() = LoginAccountParams("chatgpt")
        fun apiKey(apiKey: String) = LoginAccountParams("apiKey", apiKey)
    }
}

@Serializable
data class LoginAccountResponse(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String,
    val loginId: String? = null,
    val authUrl: String? = null,
    val userCode: String? = null,
    val verificationUrl: String? = null,
)

@Serializable
data class CancelLoginAccountParams(val loginId: String)

@Serializable
data class RateLimitWindow(
    val usedPercent: Double,
    val resetsAt: Long? = null,
    val windowDurationMins: Int? = null,
)

@Serializable
data class RateLimitSnapshot(
    val limitId: String? = null,
    val limitName: String? = null,
    val planType: String? = null,
    val primary: RateLimitWindow? = null,
    val secondary: RateLimitWindow? = null,
)

@Serializable
data class GetAccountRateLimitsResponse(val rateLimits: RateLimitSnapshot)

@Serializable
data class AccountRateLimitsUpdatedNotification(val rateLimits: RateLimitSnapshot)

@Serializable
data class AccountLoginCompletedNotification(
    val loginId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val success: Boolean,
    val error: String? = null,
)

// Server requests. The server may explicitly send null for either optional command list.
private object ApprovalListSerializer : JsonTransformingSerializer<List<JsonElement>>(
    ListSerializer(JsonElement.serializer()),
) {
    override fun transformDeserialize(element: JsonElement) =
        if (element is JsonNull) JsonArray(emptyList()) else element
}

@Serializable
data class CommandExecutionRequestApprovalParams(
    val threadId: String,
    val turnId: String,
    val itemId: String,
    val startedAtMs: Long = 0L,
    val approvalId: String? = null,
    val command: String? = null,
    val cwd: String? = null,
    val reason: String? = null,
    @Serializable(with = ApprovalListSerializer::class) val commandActions: List<JsonElement> = emptyList(),
    @Serializable(with = ApprovalListSerializer::class) val availableDecisions: List<JsonElement> = emptyList(),
)

@Serializable
data class FileChangeRequestApprovalParams(
    val threadId: String,
    val turnId: String,
    val itemId: String,
    val startedAtMs: Long = 0L,
    val grantRoot: String? = null,
    val reason: String? = null,
    @Serializable(with = ApprovalListSerializer::class) val availableDecisions: List<JsonElement> = emptyList(),
)

// Only an absent/empty list permits defaults. Unsupported structured decisions cannot grant access.
internal fun List<JsonElement>.allowedDecisionIds(): List<String>? =
    takeIf { it.isNotEmpty() }?.mapNotNull { (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content }?.distinct()

@Serializable
data class ApprovalDecisionResponse(val decision: String)

@Serializable
data class ToolRequestUserInputOption(val label: String, val description: String = "")

@Serializable
data class ToolRequestUserInputQuestion(
    val id: String,
    val header: String,
    val question: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val isOther: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val isSecret: Boolean = false,
    val options: List<ToolRequestUserInputOption>? = null,
    @JsonNames("allowMultiple", "isMultiSelect", "multiple") val multiSelect: Boolean = false,
)

@Serializable
data class ToolRequestUserInputParams(
    val threadId: String,
    val turnId: String,
    val itemId: String,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val isBlocking: Boolean = true,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val questions: List<ToolRequestUserInputQuestion> = emptyList(),
    val autoResolutionMs: Long? = null,
)

@Serializable
data class ToolRequestUserInputAnswer(val answers: List<String>)

@Serializable
data class ToolRequestUserInputResponse(val answers: Map<String, ToolRequestUserInputAnswer>)

// Server notifications
@Serializable
data class PatchChangeKind(
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val type: String,
    @SerialName("move_path") val movePath: String? = null,
)

@Serializable
data class FileUpdateChange(val path: String, val kind: PatchChangeKind, val diff: String? = null)

@Serializable
data class TurnStartedNotification(val threadId: String, val turn: CodexTurn)

@Serializable
data class TurnCompletedNotification(val threadId: String, val turn: CodexTurn)

@Serializable
data class TurnPlanStep(val step: String, val status: String)

@Serializable
data class TurnPlanUpdatedNotification(
    val threadId: String,
    val turnId: String,
    val explanation: String? = null,
    val plan: List<TurnPlanStep> = emptyList(),
)

@Serializable
data class TurnDiffUpdatedNotification(val threadId: String, val turnId: String, val diff: String)

@Serializable
data class ItemStartedNotification(
    val threadId: String,
    val turnId: String,
    val item: JsonObject,
    val startedAtMs: Long = 0L,
)

@Serializable
data class ItemCompletedNotification(
    val threadId: String,
    val turnId: String,
    val item: JsonObject,
    val completedAtMs: Long = 0L,
)

@Serializable
data class ItemDeltaNotification(
    val threadId: String,
    val turnId: String,
    val itemId: String,
    val delta: String,
    val summaryIndex: Int? = null,
    val contentIndex: Int? = null,
)

@Serializable
data class FileChangePatchUpdatedNotification(
    val threadId: String,
    val turnId: String,
    val itemId: String,
    val changes: List<FileUpdateChange> = emptyList(),
)

@Serializable
data class ServerRequestResolvedNotification(val threadId: String, val requestId: JsonPrimitive)

@Serializable
data class ThreadRevertedNotification(val threadId: String)

@Serializable
data class ThreadCompactedNotification(val threadId: String, val turnId: String)

@Serializable
data class CodexErrorNotification(
    val threadId: String,
    val turnId: String,
    val error: CodexTurnError,
    @EncodeDefault(EncodeDefault.Mode.ALWAYS) val willRetry: Boolean = false,
)
