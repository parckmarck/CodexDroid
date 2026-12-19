package io.evanescia.agydroid.core.agent.model

import io.evanescia.agydroid.core.runtime.BackendStopOutcome

enum class ProductProfile {
    STUDIO_DUAL_ENGINE,
    CODEX_STANDALONE_FULL,
    CODEX_REMOTE_ONLY,
}

enum class EngineKind(val id: String, val displayName: String, val isLocal: Boolean) {
    AGY_LOCAL("agy-local", "Antigravity (本地)", true),
    CODEX_LOCAL("codex-local", "Codex (本地 proot)", true),
    CODEX_REMOTE("codex-remote", "Codex (远程开发机)", false),
}

data class EngineCapabilitySet(
    val supportsImageInput: Boolean = false,
    val supportsHistoryLoad: Boolean = false,
    val supportsInTurnSteer: Boolean = false,
    val supportsInlineCodeReview: Boolean = false,
    val supportsThreadForkAndRevert: Boolean = false,
    val supportsStructuredPatchApproval: Boolean = false,
    val supportsRateLimitTelemetry: Boolean = false,
    val usesRemoteWorkspace: Boolean = false,
)

enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    READY,
    CRASH_CIRCUIT_OPEN,
    INCOMPATIBLE_PROTOCOL,
}

enum class TurnPhase { IDLE, STREAMING, WAITING_APPROVAL }

/** The engine and the host's emergency-stop telemetry record the same outcome. */
typealias StopOutcome = BackendStopOutcome

data class ImageAttachmentPayload(
    val fileName: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val compressedBytes: Int,
    val base64Data: String,
)

data class ToolCallLocationRef(val path: String, val line: Int? = null)

data class PlanStepItem(
    val content: String,
    val priority: String = "medium",
    val status: String = "pending",
)

data class ApprovalOptionItem(
    val optionId: String,
    val name: String,
    val kind: String = "other",
)

enum class ApprovalKind { COMMAND, FILE_PATCH, TOOL, OTHER }

data class PendingApprovalPrompt(
    val requestKey: String,
    val sessionId: String,
    val toolCallId: String,
    val title: String,
    val kind: ApprovalKind,
    val options: List<ApprovalOptionItem>,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val toolName: String? = null,
    val toolKind: String? = null,
    val locations: List<ToolCallLocationRef> = emptyList(),
    val detailPreview: String? = null,
    val unifiedDiff: String? = null,
    val turnUnifiedDiff: String? = null,
)

data class UserInputOptionItem(val label: String, val description: String = "")

data class UserInputQuestionItem(
    val id: String,
    val header: String,
    val question: String,
    val isOther: Boolean = false,
    val isSecret: Boolean = false,
    val options: List<UserInputOptionItem> = emptyList(),
    val multiSelect: Boolean = false,
)

data class PendingUserInputPrompt(
    val requestKey: String,
    val sessionId: String,
    val turnId: String,
    val itemId: String,
    val isBlocking: Boolean,
    val questions: List<UserInputQuestionItem>,
    val createdAtEpochMs: Long,
    val expiresAtEpochMs: Long,
)

data class SessionSummaryItem(
    val sessionId: String,
    val cwd: String = "",
    val title: String? = null,
    val updatedAt: String? = null,
)

data class ConfigOptionChoice(
    val value: String,
    val name: String,
    val description: String? = null,
    val groupName: String? = null,
)

data class ConfigOptionItem(
    val id: String,
    val name: String,
    val description: String? = null,
    val category: String? = null,
    val type: String = "select",
    val currentValue: String = "",
    val options: List<ConfigOptionChoice> = emptyList(),
)

data class RateLimitSummary(
    val remainingPercent: Double,
    val resetsAtEpochMs: Long? = null,
    val windowMinutes: Int? = null,
    val planName: String? = null,
)

sealed interface UnifiedTimelineEntry {
    val entryId: String

    data class UserMessage(
        override val entryId: String,
        val text: String,
        val imageSummaries: List<String> = emptyList(),
    ) : UnifiedTimelineEntry

    data class AgentMessage(
        override val entryId: String,
        val messageId: String? = null,
        val text: String,
        val thoughtText: String = "",
        val isStreaming: Boolean = false,
    ) : UnifiedTimelineEntry

    data class ToolCallCard(
        override val entryId: String,
        val toolCallId: String,
        val title: String,
        val toolName: String? = null,
        val kind: String,
        val status: String,
        val locations: List<ToolCallLocationRef> = emptyList(),
        val detailText: String? = null,
        val unifiedDiff: String? = null,
    ) : UnifiedTimelineEntry

    data class PlanCard(
        override val entryId: String,
        val entries: List<PlanStepItem>,
    ) : UnifiedTimelineEntry

    data class SystemBanner(
        override val entryId: String,
        val severity: String,
        val text: String,
    ) : UnifiedTimelineEntry
}

data class UnifiedChatSessionState(
    val connectionState: ConnectionState = ConnectionState.DISCONNECTED,
    val connectionMessage: String = "",
    val agentVersion: String = "",
    val capabilities: EngineCapabilitySet = EngineCapabilitySet(),
    val activeSessionId: String? = null,
    val activeSessionTitle: String? = null,
    val workspacePath: String = "",
    val availableSessions: List<SessionSummaryItem> = emptyList(),
    val sessionConfigOptions: List<ConfigOptionItem> = emptyList(),
    val turnPhase: TurnPhase = TurnPhase.IDLE,
    val timeline: List<UnifiedTimelineEntry> = emptyList(),
    val pendingApproval: PendingApprovalPrompt? = null,
    val lastStopReason: String? = null,
    val canRollbackBinary: Boolean = false,
    val unknownUpdatesCount: Int = 0,
    val rateLimit: RateLimitSummary? = null,
    val pendingUserInput: PendingUserInputPrompt? = null,
    val activeTurnId: String? = null,
) {
    val supportsImageInput get() = capabilities.supportsImageInput
    val supportsHistoryLoad get() = capabilities.supportsHistoryLoad

    val modelConfigOption: ConfigOptionItem?
        get() = sessionConfigOptions.firstOrNull { it.category == "model" || it.id.equals("model", true) }

    val thoughtLevelConfigOption: ConfigOptionItem?
        get() = sessionConfigOptions.firstOrNull {
            it.category == "thought_level" ||
                it.id.lowercase() in setOf("thought_level", "effort", "reasoning_effort", "thinking_level")
        }
}
