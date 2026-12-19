package io.evanescia.agydroid.feature.onboarding

import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.ProductProfile
import io.evanescia.agydroid.core.designsystem.remoteHostLabel

enum class OnboardingLayoutMode { REMOTE_ONLY_TWO_STEP, CODEX_STANDALONE_CHOICE, STUDIO_DUAL_ENGINE }

data class OnboardingVisibility(
    val layoutMode: OnboardingLayoutMode,
    val bannerTitle: String,
    val bannerSubtitle: String,
    val bannerBadge: String,
    val showDualPathChoice: Boolean,
    val showStudioEngineSelector: Boolean,
    val showRemoteEndpointStep: Boolean,
    val showOptionalV2Step: Boolean,
    val showBootstrapCard: Boolean,
    val showProxyFourChannelCard: Boolean,
    val showLocalBinaryCard: Boolean,
    val showAuthCard: Boolean,
    val authCardOptional: Boolean,
)

object OnboardingProfileModel {
    fun resolve(
        profile: ProductProfile,
        availableKinds: List<EngineKind>,
        selectedKind: EngineKind,
        hasLocalRuntime: Boolean,
    ): OnboardingVisibility {
        val remoteOnly = profile == ProductProfile.CODEX_REMOTE_ONLY
        val studio = profile == ProductProfile.STUDIO_DUAL_ENGINE
        val local = !remoteOnly && hasLocalRuntime && selectedKind.isLocal
        return OnboardingVisibility(
            layoutMode = when (profile) {
                ProductProfile.CODEX_REMOTE_ONLY -> OnboardingLayoutMode.REMOTE_ONLY_TWO_STEP
                ProductProfile.CODEX_STANDALONE_FULL -> OnboardingLayoutMode.CODEX_STANDALONE_CHOICE
                ProductProfile.STUDIO_DUAL_ENGINE -> OnboardingLayoutMode.STUDIO_DUAL_ENGINE
            },
            bannerTitle = if (studio) "欢迎使用 AgyDroid" else "欢迎使用 CodexDroid",
            bannerSubtitle = when (profile) {
                ProductProfile.CODEX_REMOTE_ONLY -> "连接开发机即可开始。手机操控和远程账号登录均可跳过。"
                ProductProfile.CODEX_STANDALONE_FULL -> "选择运行位置。远程连接无需安装本地环境。"
                ProductProfile.STUDIO_DUAL_ENGINE -> "任选一个引擎完成配置即可开始，其他引擎可稍后在设置中添加。"
            },
            bannerBadge = when {
                remoteOnly -> "CodexDroid  |  远程连接 · 两步设置"
                studio -> "AgyDroid  |  ${availableKinds.size} 个引擎"
                else -> "CodexDroid  |  本地与远程"
            },
            showDualPathChoice = profile == ProductProfile.CODEX_STANDALONE_FULL,
            showStudioEngineSelector = studio,
            showRemoteEndpointStep = !selectedKind.isLocal,
            showOptionalV2Step = remoteOnly,
            showBootstrapCard = local,
            showProxyFourChannelCard = local,
            showLocalBinaryCard = local,
            showAuthCard = true,
            authCardOptional = !selectedKind.isLocal,
        )
    }

    fun canComplete(availableKinds: List<EngineKind>, readyKinds: Set<EngineKind>): Boolean =
        availableKinds.any { it in readyKinds }

    fun minimumStorageMb(kind: EngineKind, otherLocalInstalled: Boolean): Int = when {
        !kind.isLocal -> 0
        otherLocalInstalled -> 1024
        kind == EngineKind.CODEX_LOCAL -> 600
        else -> 500
    }

    fun completionButtonLabel(profile: ProductProfile, selectedKind: EngineKind, canComplete: Boolean): String = when {
        canComplete -> if (profile == ProductProfile.STUDIO_DUAL_ENGINE) "完成引导，进入工作台" else "进入 CodexDroid"
        !selectedKind.isLocal -> "请先保存远程开发机配置"
        else -> "请先完成本地安装与登录"
    }

    fun sanitizeRemoteHost(url: String?): String = remoteHostLabel(url)
}
