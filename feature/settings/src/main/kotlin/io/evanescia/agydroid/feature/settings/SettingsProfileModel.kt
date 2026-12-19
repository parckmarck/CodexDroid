package io.evanescia.agydroid.feature.settings

import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.agent.model.RateLimitSummary
import io.evanescia.agydroid.core.designsystem.remoteHostLabel
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

data class SettingsVisibility(
    val headerTitle: String,
    val headerSubtitle: String,
    val headerBadge: String,
    val showEngineSelectorCard: Boolean,
    val showRemoteEndpointCard: Boolean,
    val showRateLimitCard: Boolean,
    val showModelAndEffortCard: Boolean,
    val showThirdPartyApiCard: Boolean,
    val showGoogleOAuthSwitchBack: Boolean,
    val showAccountCard: Boolean,
    val showLocalWorkspaceCard: Boolean,
    val showDeviceControlCard: Boolean,
    val showBinaryRollbackCard: Boolean,
    val showBootstrapResetCard: Boolean,
    val showKeepAliveCard: Boolean,
    val showPhantomProcessGuideCard: Boolean,
    val appTitle: String,
)

object SettingsProfileModel {
    fun protocolLabel(kind: EngineKind, protocol: ThirdPartyProtocol): String = when {
        protocol == ThirdPartyProtocol.GEMINI_COMPATIBLE -> "Gemini 原生兼容 (/v1beta)"
        kind == EngineKind.CODEX_LOCAL -> "OpenAI Responses 兼容 (/responses)"
        else -> "OpenAI 兼容 (/chat/completions)"
    }

    fun resolve(
        profile: ProductProfile,
        availableKinds: List<EngineKind>,
        activeKind: EngineKind,
        hasLocalRuntime: Boolean,
        hasBinaryManager: Boolean,
        hasRemoteCapability: Boolean,
        supportsRateLimitTelemetry: Boolean,
        hasRateLimit: Boolean,
        authSupportedModes: Set<AuthMode>,
        hasSavedOAuthCredentials: Boolean,
    ): SettingsVisibility {
        val app = if (profile == ProductProfile.STUDIO_DUAL_ENGINE) "AgyDroid" else "CodexDroid"
        return SettingsVisibility(
            headerTitle = "$app 设置",
            headerSubtitle = when (profile) {
                ProductProfile.CODEX_REMOTE_ONLY -> "远程开发机、模型与账号、手机操控和后台保活"
                ProductProfile.CODEX_STANDALONE_FULL -> "本地与远程 Codex、模型与账号、工作区和设备安全"
                ProductProfile.STUDIO_DUAL_ENGINE -> "管理引擎、模型与账号、本地工作区和设备安全"
            },
            headerBadge = "$app  |  ${if (activeKind.isLocal) "本地会话" else "远程会话"}",
            showEngineSelectorCard = availableKinds.size > 1,
            showRemoteEndpointCard = hasRemoteCapability,
            showRateLimitCard = supportsRateLimitTelemetry && hasRateLimit,
            showModelAndEffortCard = true,
            showThirdPartyApiCard = AuthMode.THIRD_PARTY_API in authSupportedModes,
            showGoogleOAuthSwitchBack = AuthMode.GOOGLE_OAUTH in authSupportedModes && hasSavedOAuthCredentials,
            showAccountCard = true,
            showLocalWorkspaceCard = hasLocalRuntime && activeKind.isLocal,
            showDeviceControlCard = true,
            showBinaryRollbackCard = hasLocalRuntime && hasBinaryManager,
            showBootstrapResetCard = hasLocalRuntime,
            showKeepAliveCard = true,
            showPhantomProcessGuideCard = hasLocalRuntime,
            appTitle = app,
        )
    }

    fun formatRateLimitSummary(rateLimit: RateLimitSummary, nowEpochMs: Long = System.currentTimeMillis()): String =
        buildList {
            val percent = rateLimit.remainingPercent.coerceIn(0.0, 100.0)
            add("剩余配额 ${if (percent.isNaN()) 0 else percent.roundToInt()}%")
            rateLimit.planName?.trim()?.takeIf { it.isNotEmpty() }?.let { add("套餐：$it") }
            rateLimit.windowMinutes?.let { add("统计窗口：${duration(it.toLong())}") }
            rateLimit.resetsAtEpochMs?.let { reset ->
                val time = Instant.ofEpochMilli(reset).atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                val remaining = if (reset > nowEpochMs) {
                    "${duration((reset - nowEpochMs - 1) / 60_000 + 1)} 后"
                } else "已到重置时间"
                add("重置时间：$time（$remaining）")
            }
        }.joinToString(" · ")

    private fun duration(minutes: Long) = when {
        minutes < 60 -> "${minutes}m"
        minutes % 60 == 0L -> "${minutes / 60}h"
        else -> "${minutes / 60}h${minutes % 60}m"
    }

    fun sanitizeRemoteHost(url: String?): String = remoteHostLabel(url)
}
