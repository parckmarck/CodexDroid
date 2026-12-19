package io.evanescia.agydroid.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.RateLimitSummary
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun SettingsEngineSelectorCard(
    orchestrator: EngineOrchestrator,
    activeKind: EngineKind,
    readyKinds: List<EngineKind>,
    enabled: Boolean,
) {
    val scope = rememberCoroutineScope()
    var switching by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    FeiyingCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp).selectableGroup()) {
            Text("引擎与就绪状态", style = MaterialTheme.typography.titleMedium, color = EvanesciaPalette.SakuraSoft)
            orchestrator.availableKinds.forEach { kind ->
                val selected = kind == activeKind
                val ready = kind in readyKinds
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected, enabled && !switching, Role.RadioButton) {
                            if (selected || switching) return@selectable
                            switching = true
                            error = null
                            scope.launch {
                                try {
                                    orchestrator.switchTo(kind).getOrThrow()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    error = SensitiveLogSanitizer.redact(e.message ?: "切换引擎失败")
                                } finally {
                                    switching = false
                                }
                            }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RadioButton(selected, onClick = null, enabled = enabled && !switching)
                    Text(kind.displayName, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (ready) "已就绪" else "未就绪",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (ready) EvanesciaPalette.ArbiterGoldBright else EvanesciaPalette.BlossomMutedText,
                    )
                }
            }
            if (switching) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
internal fun SettingsRateLimitCard(rateLimit: RateLimitSummary) {
    var now by remember(rateLimit) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(rateLimit) {
        val reset = rateLimit.resetsAtEpochMs ?: return@LaunchedEffect
        while (reset > now) {
            delay((reset - now - 1) % 60_000L + 1)
            now = System.currentTimeMillis()
        }
    }
    FeiyingCard(Modifier.fillMaxWidth(), accentColor = EvanesciaPalette.ArbiterGold) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("使用配额", style = MaterialTheme.typography.titleMedium, color = EvanesciaPalette.SakuraSoft)
            LinearProgressIndicator(
                progress = { rateLimit.remainingPercent.coerceIn(0.0, 100.0).let { if (it.isNaN()) 0f else it.toFloat() / 100 } },
                modifier = Modifier.fillMaxWidth(),
                color = EvanesciaPalette.ArbiterGoldBright,
            )
            Text(SettingsProfileModel.formatRateLimitSummary(rateLimit, now), style = MaterialTheme.typography.bodyMedium)
        }
    }
}
