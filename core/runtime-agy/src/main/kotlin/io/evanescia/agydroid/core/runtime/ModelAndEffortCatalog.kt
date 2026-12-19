package io.evanescia.agydroid.core.runtime

import io.evanescia.agydroid.core.acp.protocol.SessionConfigOption

object ModelAndEffortCatalog {
    const val BRIDGE_PLACEHOLDER_GEMINI_MODEL = "gemini-2.5-pro"

    val THIRD_PARTY_PRESETS get() = io.evanescia.agydroid.core.runtime.THIRD_PARTY_PRESETS

    val OFFICIAL_MODEL_PRESETS: List<ModelChoiceItem> = listOf(
        ModelChoiceItem(
            value = "",
            label = "跟随默认 (账号 / CLI 默认)",
            subtitle = "不强制锁定模型，交由当前账号与 CLI 自动选择",
            sourceTag = "默认",
        ),
        ModelChoiceItem(
            value = "Orchestrator",
            label = "Orchestrator",
            subtitle = "Antigravity 多子智能体协同编排模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 4 Neon",
            label = "Gemini 4 Neon",
            subtitle = "新一代前沿主力编码与多步推理模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 4 Carbon",
            label = "Gemini 4 Carbon",
            subtitle = "高吞吐均衡软件工程模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 4 Hydrogen",
            label = "Gemini 4 Hydrogen",
            subtitle = "低延迟高速轻量模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 3.8 Flash",
            label = "Gemini 3.8 Flash",
            subtitle = "高频工具调用与快速问答模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Gemini 3.1 Pro",
            label = "Gemini 3.1 Pro",
            subtitle = "长上下文分析与复杂推理模型",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Claude Opus 5.5",
            label = "Claude Opus 5.5",
            subtitle = "深度架构设计与复杂代码审阅 (Google OAuth)",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "Claude Sonnet 5.5",
            label = "Claude Sonnet 5.5",
            subtitle = "敏捷编码与日常重构主力 (Google OAuth)",
            sourceTag = "官方预设",
        ),
        ModelChoiceItem(
            value = "gemini-2.5-pro",
            label = "gemini-2.5-pro",
            subtitle = "Gemini API Key 模式常用旗舰推理模型",
            sourceTag = "Gemini API",
        ),
        ModelChoiceItem(
            value = "gemini-2.5-flash",
            label = "gemini-2.5-flash",
            subtitle = "Gemini API Key 模式常用高速模型",
            sourceTag = "Gemini API",
        ),
    )

    fun buildMergedModelChoices(
        authMode: AgyAuthMode,
        thirdPartyConfig: ThirdPartyApiConfig?,
        acpModelOption: SessionConfigOption?,
        cliDiscoveredModels: List<String>,
    ): List<ModelChoiceItem> {
        val seen = LinkedHashMap<String, ModelChoiceItem>()

        if (authMode == AgyAuthMode.THIRD_PARTY_API && thirdPartyConfig != null) {
            val activeModel = thirdPartyConfig.modelId.trim()
            if (activeModel.isNotEmpty()) {
                seen[activeModel] = ModelChoiceItem(
                    value = activeModel,
                    label = "${thirdPartyConfig.effectiveLabel} ($activeModel)",
                    subtitle = "当前生效的第三方 API 模型 (${thirdPartyConfig.baseUrl})",
                    sourceTag = "第三方当前",
                )
            }
            val preset = THIRD_PARTY_PRESETS.firstOrNull { it.id == thirdPartyConfig.presetId }
            preset?.suggestedModels?.forEach { candidate ->
                if (candidate !in seen) {
                    seen[candidate] = ModelChoiceItem(
                        value = candidate,
                        label = candidate,
                        subtitle = "${preset.name} 常用模型 ID（选择后将直接切换第三方模型）",
                        sourceTag = preset.name,
                    )
                }
            }
        }

        acpModelOption?.options?.forEach { item ->
            if (item.value.isNotBlank() && item.value !in seen) {
                val grpPrefix = item.groupName?.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
                seen[item.value] = ModelChoiceItem(
                    value = item.value,
                    label = item.name.ifBlank { item.value },
                    subtitle = grpPrefix + (item.description?.takeIf { it.isNotBlank() } ?: "当前 ACP 会话实时上报可用模型"),
                    sourceTag = "ACP 实时",
                )
            }
        }

        cliDiscoveredModels.forEach { rawModel ->
            val clean = rawModel.trim()
            if (clean.isNotEmpty() && clean !in seen) {
                seen[clean] = ModelChoiceItem(
                    value = clean,
                    label = clean,
                    subtitle = "由本机 agy models 命令探测返回",
                    sourceTag = "CLI 探测",
                )
            }
        }

        if (authMode != AgyAuthMode.THIRD_PARTY_API) {
            OFFICIAL_MODEL_PRESETS.forEach { preset ->
                if (preset.value !in seen) {
                    seen[preset.value] = preset
                }
            }
        }

        return seen.values.toList()
    }

    fun formatActiveModelBadge(
        authMode: AgyAuthMode,
        selectedModelId: String?,
        thirdPartyConfig: ThirdPartyApiConfig?,
        acpModelOption: SessionConfigOption?,
    ): String {
        if (authMode == AgyAuthMode.THIRD_PARTY_API && thirdPartyConfig != null) {
            return thirdPartyConfig.modelId.ifBlank { thirdPartyConfig.effectiveLabel }.take(24)
        }
        val acpCur = acpModelOption?.currentValue?.takeIf { it.isNotBlank() }
        if (acpCur != null) {
            val matchedName = acpModelOption.options.firstOrNull { it.value == acpCur }?.name
            return (matchedName ?: acpCur).take(24)
        }
        val cleanSelected = selectedModelId?.trim().orEmpty()
        return if (cleanSelected.isEmpty()) "默认" else cleanSelected.take(24)
    }
}
