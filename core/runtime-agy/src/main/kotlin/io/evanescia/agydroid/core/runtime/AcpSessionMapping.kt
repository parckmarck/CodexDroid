package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.client.SessionRepository
import io.evanescia.agydroid.core.acp.client.SessionRepository.TimelineEntry
import io.evanescia.agydroid.core.acp.protocol.SessionConfigOption
import io.evanescia.agydroid.core.acp.protocol.SessionConfigParser
import io.evanescia.agydroid.core.acp.protocol.SessionConfigSelectItem
import io.evanescia.agydroid.core.acp.protocol.ToolCallLocation
import io.evanescia.agydroid.core.agent.model.ApprovalKind
import io.evanescia.agydroid.core.agent.model.ApprovalOptionItem
import io.evanescia.agydroid.core.agent.model.ConfigOptionChoice
import io.evanescia.agydroid.core.agent.model.ConfigOptionItem
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineCapabilitySet
import io.evanescia.agydroid.core.agent.model.PendingApprovalPrompt
import io.evanescia.agydroid.core.agent.model.PlanStepItem
import io.evanescia.agydroid.core.agent.model.SessionSummaryItem
import io.evanescia.agydroid.core.agent.model.ToolCallLocationRef
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.agent.model.UnifiedChatSessionState
import io.evanescia.agydroid.core.agent.model.UnifiedTimelineEntry

internal fun SessionRepository.ChatSessionState.toUnifiedState() = UnifiedChatSessionState(
    connectionState = ConnectionState.valueOf(connectionState.name),
    connectionMessage = connectionMessage,
    agentVersion = agentVersion,
    capabilities = EngineCapabilitySet(
        supportsImageInput = supportsImageInput,
        supportsHistoryLoad = supportsHistoryLoad,
    ),
    activeSessionId = activeSessionId,
    activeSessionTitle = activeSessionTitle,
    workspacePath = workspacePath,
    availableSessions = availableSessions.map { SessionSummaryItem(it.sessionId, it.cwd, it.title, it.updatedAt) },
    sessionConfigOptions = sessionConfigOptions.map { it.toUnifiedOption() },
    turnPhase = TurnPhase.valueOf(turnPhase.name),
    timeline = timeline.map { it.toUnifiedEntry() },
    pendingApproval = pendingPermission?.toApproval(),
    lastStopReason = lastStopReason,
    canRollbackBinary = canRollbackBinary,
    unknownUpdatesCount = unknownUpdatesCount,
)

private fun SessionConfigOption.toUnifiedOption() = ConfigOptionItem(
    id = id,
    name = name,
    description = description,
    category = if (category == null && id == SessionConfigParser.LEGACY_MODEL_CONFIG_ID) "model" else category,
    type = type,
    currentValue = currentValue,
    options = options.map { ConfigOptionChoice(it.value, it.name, it.description, it.groupName) },
)

internal fun ConfigOptionItem.toAcpOption() = SessionConfigOption(
    id = id,
    name = name,
    description = description,
    category = category,
    type = type,
    currentValue = currentValue,
    options = options.map { SessionConfigSelectItem(it.value, it.name, it.description, it.groupName) },
)

private fun ToolCallLocation.toRef() = ToolCallLocationRef(path, line)

private fun SessionRepository.PendingPermissionPrompt.toApproval() = PendingApprovalPrompt(
    requestKey = requestKey,
    sessionId = sessionId,
    toolCallId = toolCallId,
    title = title,
    kind = when (kind.lowercase()) {
        "execute", "command" -> ApprovalKind.COMMAND
        "edit", "write", "delete", "move" -> ApprovalKind.FILE_PATCH
        "", "other" -> ApprovalKind.OTHER
        else -> ApprovalKind.TOOL
    },
    options = options.map { ApprovalOptionItem(it.optionId, it.name, it.kind) },
    createdAtEpochMs = createdAtEpochMs,
    expiresAtEpochMs = expiresAtEpochMs,
    toolName = toolName,
    toolKind = kind,
    locations = locations.map { it.toRef() },
    detailPreview = detailPreview,
)

private fun TimelineEntry.toUnifiedEntry(): UnifiedTimelineEntry = when (this) {
    is TimelineEntry.UserMessage -> UnifiedTimelineEntry.UserMessage(entryId, text, imageSummaries)
    is TimelineEntry.AgentMessage -> UnifiedTimelineEntry.AgentMessage(entryId, messageId, text, thoughtText, isStreaming)
    is TimelineEntry.ToolCallCard -> UnifiedTimelineEntry.ToolCallCard(
        entryId, toolCallId, title, toolName, kind, status, locations.map { it.toRef() }, detailText,
    )
    is TimelineEntry.PlanCard -> UnifiedTimelineEntry.PlanCard(
        entryId, entries.map { PlanStepItem(it.content, it.priority, it.status) },
    )
    is TimelineEntry.SystemBanner -> UnifiedTimelineEntry.SystemBanner(entryId, severity, text)
}
