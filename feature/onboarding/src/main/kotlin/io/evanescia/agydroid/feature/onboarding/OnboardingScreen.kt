package io.evanescia.agydroid.feature.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.agent.model.EngineKind
import io.evanescia.agydroid.core.agent.model.TurnPhase
import io.evanescia.agydroid.core.designsystem.EvanesciaCrestBanner
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.EvanesciaScreenBackdrop
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingCard
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
fun OnboardingScreen(hostFacade: HostWorkspaceFacade, onOnboardingCompleted: () -> Unit) {
    val orchestrator = hostFacade.engineOrchestrator
    val activeEngine by orchestrator.activeEngine.collectAsStateWithLifecycle()
    val profile = hostFacade.productProfile
    val kinds = orchestrator.availableKinds
    val scope = rememberCoroutineScope()
    var chosenPathId by rememberSaveable { mutableStateOf<String?>(null) }
    var switching by remember { mutableStateOf(false) }
    var switchError by remember { mutableStateOf<String?>(null) }
    key(activeEngine) {
        val kind = activeEngine.kind
        val local = hostFacade.localRuntime
        val visibility = OnboardingProfileModel.resolve(profile, kinds, kind, local != null)
        val session by activeEngine.state.collectAsStateWithLifecycle()
        val remote = activeEngine.remoteEndpointCapability
        val endpoint = remote?.endpoint?.collectAsStateWithLifecycle()?.value
        val auth = hostFacade.authFor(kind)
        val login by auth.loginFlowState.collectAsStateWithLifecycle()
        val loginPending = login is OAuthLoginFlowState.StartingProcess ||
            login is OAuthLoginFlowState.AwaitingBrowserCallback || login is OAuthLoginFlowState.AwaitingDeviceCode
        val engineScope = rememberCoroutineScope()
        val actions = remember { OnboardingActions(engineScope, orchestrator, kind) }
        val status = remember(actions.revision, login, endpoint) { auth.currentAuthStatus() }
        val readyKinds = remember(actions.revision, login, endpoint) {
            kinds.filterTo(mutableSetOf(), hostFacade::isEngineReady)
        }
        val canComplete = OnboardingProfileModel.canComplete(kinds, readyKinds)
        val idle = session.turnPhase == TurnPhase.IDLE
        val enabled = idle && !actions.busy && !switching
        val canChange = enabled && !loginPending
        val showPath = !visibility.showDualPathChoice || chosenPathId == kind.id || loginPending

        fun choose(target: EngineKind, finish: Boolean = false) {
            if (!canChange || switching) return
            switching = true
            switchError = null
            // Completion may select another ready engine. Its coroutine must survive the key change.
            scope.launch {
                try {
                    orchestrator.switchTo(target).getOrThrow()
                    chosenPathId = target.id
                    if (finish) {
                        check(hostFacade.isEngineReady(target)) { "引擎尚未就绪，请检查配置。" }
                        hostFacade.onboardingCompleted = true
                        onOnboardingCompleted()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    switchError = SensitiveLogSanitizer.redact(e.message ?: "切换引擎失败")
                } finally {
                    switching = false
                }
            }
        }

        EvanesciaScreenBackdrop {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                EvanesciaCrestBanner(visibility.bannerTitle, visibility.bannerSubtitle, badgeText = visibility.bannerBadge)
                if (visibility.showDualPathChoice || visibility.showStudioEngineSelector) {
                    val choices = if (visibility.showDualPathChoice) kinds.sortedBy { it.isLocal } else kinds
                    choices.forEach { target ->
                        val label = when {
                            visibility.showStudioEngineSelector -> target.displayName
                            target.isLocal -> "初始化本机离线 Linux 环境（一键安装 Codex + 8 位设备码 / API Key 登录）"
                            else -> "直接连接远程开发机（免解压立即可用）"
                        }
                        EngineChoiceCard(label, showPath && target == kind, target in readyKinds, canChange) {
                            choose(target)
                        }
                    }
                }
                if (!idle) Text("请先停止当前对话，再配置或切换引擎。")
                if (switching) LinearProgressIndicator(Modifier.fillMaxWidth())
                switchError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (showPath) {
                    val bootstrapReady = remember(actions.revision) { kind.isLocal && local?.isBootstrapInstalled() == true }
                    val binary = local?.binaries?.get(kind)
                    val binaryReady = remember(actions.revision) { binary?.isInstalled() == true }
                    if (visibility.showBootstrapCard && local != null) {
                        val otherInstalled = remember(actions.revision) {
                            local.binaries.any { (other, manager) -> other.isLocal && other != kind && manager.isInstalled() }
                        }
                        BootstrapCard(local, actions, bootstrapReady, canChange,
                            OnboardingProfileModel.minimumStorageMb(kind, otherInstalled))
                    }
                    if (visibility.showProxyFourChannelCard && local != null) {
                        ProxyCard(hostFacade, local, status, auth.supportedModes, actions, canChange)
                    }
                    if (visibility.showLocalBinaryCard && binary != null) {
                        OnboardingBinaryCard(binary, actions, binaryReady, canChange && bootstrapReady)
                    }
                    if (visibility.showRemoteEndpointStep && remote != null) {
                        OnboardingRemoteEndpointCard(remote, actions, canChange)
                    }
                    if (visibility.showOptionalV2Step) {
                        OptionalDeviceControlCard(hostFacade.deviceControl, actions, canChange)
                    }
                    if (visibility.showAuthCard) {
                        key(endpoint?.url, endpoint?.hasSavedToken) {
                            OnboardingAuthCard(
                                authManager = auth,
                                status = status,
                                login = login,
                                actions = actions,
                                optional = visibility.authCardOptional,
                                enabled = enabled && if (kind.isLocal) bootstrapReady && binaryReady else endpoint != null,
                            )
                        }
                    }
                }
                if (canComplete && kind !in readyKinds) {
                    Text("将使用 ${readyKinds.first().displayName} 进入工作台。", style = MaterialTheme.typography.bodySmall)
                }
                FeiyingBladeButton(
                    modifier = Modifier.fillMaxWidth(),
                    enabled = canComplete && canChange,
                    onClick = { choose(if (kind in readyKinds) kind else readyKinds.first(), finish = true) },
                ) { Text(OnboardingProfileModel.completionButtonLabel(profile, kind, canComplete)) }
            }
        }
    }
}

@Composable
private fun EngineChoiceCard(label: String, selected: Boolean, ready: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FeiyingCard(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, enabled, Role.RadioButton, onClick),
        accentColor = if (selected) EvanesciaPalette.SakuraPrimary else EvanesciaPalette.BladeOutline,
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RadioButton(selected, onClick = null, enabled = enabled)
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(if (ready) "已就绪" else "待配置", style = MaterialTheme.typography.labelMedium,
                color = if (ready) EvanesciaPalette.ArbiterGoldBright else EvanesciaPalette.BlossomMutedText)
        }
    }
}

@Composable
internal fun SetupCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    FeiyingCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = EvanesciaPalette.SakuraSoft)
            content()
        }
    }
}
