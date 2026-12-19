package io.evanescia.agydroid.feature.chat

import io.evanescia.agydroid.core.agent.engine.RemoteEndpointStatus
import io.evanescia.agydroid.core.agent.model.ApprovalOptionItem
import io.evanescia.agydroid.core.agent.model.ConnectionState
import io.evanescia.agydroid.core.agent.model.EngineCapabilitySet
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.RateLimitSummary
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.designsystem.remoteHostLabel
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlin.math.roundToInt

sealed interface TopBarEngineMode {
    data class Switcher(val items: List<EngineChipSpec>) : TopBarEngineMode
    data class RemoteStatusOnly(
        val hostLabel: String,
        val latencyMs: Long?,
        val isConfigured: Boolean,
    ) : TopBarEngineMode
}

data class EngineChipSpec(val kind: EngineKind, val shortLabel: String, val selected: Boolean)

enum class ComposerActionMode { SEND, STEER_AND_STOP, STOP_ONLY }

object ChatAdaptivePolicy {
    private val webSocketUrl = Regex("""(?i)\bwss?://\S+""")

    fun redactStatus(message: String): String =
        SensitiveLogSanitizer.redact(webSocketUrl.replace(message) { remoteHostLabel(it.value) })

    fun resolveTopBarMode(
        profile: ProductProfile,
        availableKinds: List<EngineKind>,
        activeKind: EngineKind,
        remoteEndpoint: RemoteEndpointStatus?,
    ): TopBarEngineMode {
        if (profile == ProductProfile.CODEX_REMOTE_ONLY) {
            return remoteStatus(remoteEndpoint)
        }
        val studio = profile == ProductProfile.STUDIO_DUAL_ENGINE
        return TopBarEngineMode.Switcher(availableKinds.mapNotNull { kind ->
            val label = when (kind) {
                EngineKind.AGY_LOCAL -> if (studio) "Agy 本地" else return@mapNotNull null
                EngineKind.CODEX_LOCAL -> if (studio) "Codex 本地" else "本地 proot"
                EngineKind.CODEX_REMOTE -> if (studio) "Codex 远程" else "远程开发机"
            }
            EngineChipSpec(kind, label, kind == activeKind)
        })
    }

    fun remoteStatus(endpoint: RemoteEndpointStatus?) = TopBarEngineMode.RemoteStatusOnly(
        remoteHostLabel(endpoint?.url), endpoint?.latencyMs, !endpoint?.url.isNullOrBlank(),
    )

    fun resolveComposerMode(
        turnPhase: TurnPhase,
        capabilities: EngineCapabilitySet,
        hasSteerCapability: Boolean,
        hasActiveTurnId: Boolean = false,
    ): ComposerActionMode = when {
        turnPhase == TurnPhase.IDLE -> ComposerActionMode.SEND
        turnPhase == TurnPhase.STREAMING && hasActiveTurnId && capabilities.supportsInTurnSteer && hasSteerCapability ->
            ComposerActionMode.STEER_AND_STOP
        else -> ComposerActionMode.STOP_ONLY
    }

    fun shouldShowQuickActions(
        capabilities: EngineCapabilitySet,
        hasReviewAndHistoryCapability: Boolean,
    ): Boolean = hasReviewAndHistoryCapability &&
        (capabilities.supportsInlineCodeReview || capabilities.supportsThreadForkAndRevert)

    fun shouldAutoConnect(
        connectionState: ConnectionState,
        isLocalEngine: Boolean,
        isLocalBinaryInstalled: Boolean,
        isAuthenticated: Boolean,
        hasRemoteEndpoint: Boolean,
    ): Boolean = connectionState == ConnectionState.DISCONNECTED &&
        (if (isLocalEngine) isLocalBinaryInstalled && isAuthenticated else hasRemoteEndpoint)

    fun formatRateLimitBadge(
        rateLimit: RateLimitSummary,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String = buildList {
        val percent = rateLimit.remainingPercent.coerceIn(0.0, 100.0)
        add("配额 ${if (percent.isNaN()) 0 else percent.roundToInt()}%")
        rateLimit.windowMinutes?.let { add(durationLabel(it.toLong())) }
        rateLimit.resetsAtEpochMs?.takeIf { it > nowEpochMs }?.let {
            val minutes = (it - nowEpochMs - 1) / 60_000 + 1
            add("${durationLabel(minutes)} 后重置")
        }
        rateLimit.planName?.trim()?.takeIf { it.length in 1..16 }?.let(::add)
    }.joinToString(" · ")

    private fun durationLabel(minutes: Long): String = when {
        minutes < 60 -> "${minutes}m"
        minutes % 60 == 0L -> "${minutes / 60}h"
        else -> "${minutes / 60}h${minutes % 60}m"
    }

    fun resolveApprovalOptionLabel(option: ApprovalOptionItem): String =
        option.name.trim().takeIf { it.isNotEmpty() } ?: when (option.kind) {
            "allow_once" -> "允许一次"
            "allow_always" -> "本会话允许"
            "reject_once" -> "拒绝但继续"
            "reject_always" -> "拒绝并中断本轮"
            else -> "确认"
        }

    fun defaultHeaderTitle(profile: ProductProfile, activeKind: EngineKind): String = when {
        profile != ProductProfile.STUDIO_DUAL_ENGINE -> "CodexDroid"
        activeKind == EngineKind.AGY_LOCAL -> "AgyDroid"
        else -> activeKind.displayName
    }
}
