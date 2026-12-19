package io.evanescia.agydroid.feature.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.evanescia.agydroid.core.agent.engine.EngineOrchestrator
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** Scoped to one engine selection. Recheck after acquiring the same lock used by chat. */
internal class OnboardingActions(
    private val scope: CoroutineScope,
    private val orchestrator: EngineOrchestrator,
    private val kind: EngineKind,
) {
    var busy by mutableStateOf(false)
        private set
    var revision by mutableIntStateOf(0)
        private set

    private suspend fun <T> runBusy(action: suspend () -> T): T {
        check(!busy) { "请等待当前操作完成" }
        busy = true
        try {
            return action()
        } finally {
            revision++
            busy = false
        }
    }

    suspend fun <T> guarded(action: suspend () -> T): T = runBusy {
        orchestrator.withActiveEngine(kind) { engine ->
            check(engine.state.value.turnPhase == TurnPhase.IDLE) { "请先停止当前对话" }
            action()
        }
    }

    fun launch(onFailure: (String) -> Unit, action: suspend () -> Unit) =
        launchReporting(onFailure) { guarded(action) }

    // Device control acquires the orchestrator lock inside the host.
    fun launchDeviceControl(onFailure: (String) -> Unit, action: suspend () -> Unit) =
        launchReporting(onFailure) { runBusy(action) }

    private fun launchReporting(onFailure: (String) -> Unit, action: suspend () -> Unit) {
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure(SensitiveLogSanitizer.redact(e.message ?: "操作失败，请重试"))
            }
        }
    }
}
