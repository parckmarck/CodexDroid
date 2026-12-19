package io.evanescia.agydroid.core.runtime.codex

import io.evanescia.agydroid.core.agent.facade.ModelHostFacade
import io.evanescia.agydroid.core.agent.model.ConfigOptionItem
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.codex.engine.CodexAppServerEngine
import io.evanescia.agydroid.core.runtime.HostSecretStore
import io.evanescia.agydroid.core.runtime.ModelChoiceItem
import io.evanescia.agydroid.core.runtime.ReasoningEffortLevel

class CodexModelHostFacade(
    private val engine: CodexAppServerEngine,
    private val store: HostSecretStore,
) : ModelHostFacade {
    private val preferences = CodexEnginePreferences(store, engine.kind)
    override val selectedModelId get() = preferences.selectedModelId
    override val selectedEffort get() = ReasoningEffortLevel.fromCliValue(preferences.selectedEffortLevel)
    override val effortLevels = ReasoningEffortLevel.entries
    private val configuredModelId: String?
        get() = if (engine.kind == EngineKind.CODEX_LOCAL && store.codexAuthModeName == CodexAuthMode.THIRD_PARTY_PROXY.name) {
            store.codexThirdPartyApiConfig?.modelId?.trim()?.takeIf { it.isNotEmpty() }
        } else null

    private fun isCodexChoice(value: String): Boolean = value.isNotBlank() &&
        !value.contains("gemini", ignoreCase = true) && !value.contains("antigravity", ignoreCase = true) &&
        !value.equals("Orchestrator", ignoreCase = true) && !value.startsWith("agy", ignoreCase = true)

    override suspend fun queryAvailableModels() = engine.refreshModels(force = true).filter(::isCodexChoice)

    override fun buildMergedModelChoices(modelOption: ConfigOptionItem?, discoveredModels: List<String>): List<ModelChoiceItem> {
        val choices = linkedMapOf<String, ModelChoiceItem>()
        fun add(id: String, source: String, label: String = id, description: String? = null) {
            val value = id.trim()
            if (value !in choices && isCodexChoice(value)) {
                choices[value] = ModelChoiceItem(value, label.trim().takeIf(::isCodexChoice) ?: value,
                    description.orEmpty(), source)
            }
        }
        configuredModelId?.let { choices[it] = ModelChoiceItem(it, it, "", "第三方配置") }
        modelOption?.options?.forEach { add(it.value, "Codex 实时", it.name, it.description) }
        discoveredModels.forEach { add(it, "Codex 实时") }
        modelOption?.currentValue?.let { add(it, "当前模型") }
        selectedModelId?.let { add(it, "已选模型") }
        listOf("gpt-5.4", "gpt-5.3-codex", "gpt-5.2-codex", "o4-mini").forEach { add(it, "Codex 预设") }
        return choices.values.toList()
    }

    override fun formatActiveModelBadge(modelOption: ConfigOptionItem?): String {
        val id = modelOption?.currentValue?.trim()?.takeIf(::isCodexChoice)
            ?: configuredModelId
            ?: selectedModelId?.trim()?.takeIf(::isCodexChoice) ?: return "默认"
        val label = modelOption?.options?.firstOrNull { it.value == id }?.name?.trim()?.takeIf(::isCodexChoice)
        return (label ?: id).take(24)
    }
}
