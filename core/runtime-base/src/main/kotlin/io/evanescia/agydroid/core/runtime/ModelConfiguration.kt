package io.evanescia.agydroid.core.runtime

import kotlinx.serialization.Serializable

enum class ReasoningEffortLevel(
    val cliValue: String,
    val shortBadge: String,
    val title: String,
    val description: String,
) {
    DEFAULT(
        cliValue = "",
        shortBadge = "默认",
        title = "跟随默认",
        description = "使用当前模型默认推理预算，不额外强制覆盖",
    ),
    LOW(
        cliValue = "low",
        shortBadge = "Low",
        title = "Low (极速轻量)",
        description = "最小思考开销，响应最快，适合简单问答与轻量修改",
    ),
    MEDIUM(
        cliValue = "medium",
        shortBadge = "Medium",
        title = "Medium (均衡标准)",
        description = "平衡推理深度与响应速度，适合日常编码与调试",
    ),
    HIGH(
        cliValue = "high",
        shortBadge = "High",
        title = "High (深度推理)",
        description = "充分展开多步推理，适合复杂排障与多文件重构",
    ),
    XHIGH(
        cliValue = "xhigh",
        shortBadge = "Extra",
        title = "Extra / xhigh (超高预算)",
        description = "高强度深度思考档位（对应 CLI xhigh / Extra）",
    ),
    MAX(
        cliValue = "max",
        shortBadge = "Max",
        title = "Max (极限推演)",
        description = "最高思考令牌预算，适合系统架构设计与疑难算法攻坚",
    ),
    ;

    fun toOpenAiReasoningEffort(): String? = when (this) {
        DEFAULT -> null
        LOW -> "low"
        MEDIUM -> "medium"
        HIGH, XHIGH, MAX -> "high"
    }

    companion object {
        fun fromCliValue(raw: String?): ReasoningEffortLevel {
            val clean = raw?.trim()?.lowercase().orEmpty()
            if (clean.isEmpty() || clean == "default" || clean == "auto") return DEFAULT
            if (clean == "extra") return XHIGH
            return entries.firstOrNull { it.cliValue == clean } ?: DEFAULT
        }
    }
}

@Serializable
enum class ThirdPartyProtocol {
    OPENAI_COMPATIBLE,
    GEMINI_COMPATIBLE,
}

@Serializable
data class ThirdPartyApiConfig(
    val presetId: String = "DEEPSEEK",
    val protocol: ThirdPartyProtocol = ThirdPartyProtocol.OPENAI_COMPATIBLE,
    val baseUrl: String = "https://api.deepseek.com/v1",
    val modelId: String = "deepseek-chat",
    val displayLabel: String = "DeepSeek (deepseek-chat)",
    val maxTokens: Int = 128_000,
    val supportsImages: Boolean = true,
    val supportsThinking: Boolean = true,
    val nativeToolCalling: Boolean = true,
) {
    val effectiveLabel: String
        get() = displayLabel.trim().ifBlank { modelId.trim().ifBlank { "Custom API Model" } }
}

data class ThirdPartyProviderPreset(
    val id: String,
    val name: String,
    val protocol: ThirdPartyProtocol,
    val defaultBaseUrl: String,
    val defaultModelId: String,
    val suggestedModels: List<String>,
    val supportsImagesByDefault: Boolean = true,
    val supportsThinkingByDefault: Boolean = true,
)

data class ModelChoiceItem(
    val value: String,
    val label: String,
    val subtitle: String,
    val sourceTag: String,
)
