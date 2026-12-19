package io.evanescia.agydroid.feature.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.AuthStatus
import io.evanescia.agydroid.core.agent.facade.DeviceControlHostFacade
import io.evanescia.agydroid.core.agent.facade.DeviceControlMode
import io.evanescia.agydroid.core.agent.facade.HostWorkspaceFacade
import io.evanescia.agydroid.core.agent.facade.LocalRuntimeHostFacade
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.runtime.OkHttpProxyFactory
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BootstrapCard(
    local: LocalRuntimeHostFacade, actions: OnboardingActions, installed: Boolean, enabled: Boolean, minimumMb: Int,
) {
    var message by remember { mutableStateOf<String?>(null) }
    SetupCard("1. 运行时底座初始化") {
        if (installed) Text("已就绪 · ${local.lockedBootstrapVersion}")
        Text("本地安装需要至少 $minimumMb MB 可用空间。")
        Text("proot 仅映射路径，不是安全隔离沙盒。", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FeiyingBladeButton(enabled = enabled, onClick = {
                message = "正在准备底座…"
                actions.launch({ message = "底座准备失败：$it" }) {
                    val summary = local.ensureRuntimeReady()
                    message = if (summary.skippedAlreadyCurrent) "已刷新运行环境。" else
                        "已解压 ${summary.extractedFiles} 个文件，创建 ${summary.createdSymlinks} 条软链。"
                }
            }) { Text(if (installed) "校验并刷新底座环境" else "解压运行时底座") }
            FeiyingOutlinedButton(enabled = enabled, onClick = {
                message = "正在自检…"
                actions.launch({ message = "底座自检失败：$it" }) {
                    message = SensitiveLogSanitizer.redact(local.runRuntimeDiagnostics())
                }
            }) { Text("运行 UID/ELF 自检") }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProxyCard(
    host: HostWorkspaceFacade,
    local: LocalRuntimeHostFacade,
    status: AuthStatus,
    supportedModes: Set<AuthMode>,
    actions: OnboardingActions,
    enabled: Boolean,
) {
    var input by remember { mutableStateOf(host.httpProxyUrl.orEmpty()) }
    var report by remember { mutableStateOf<String?>(null) }
    SetupCard("2. 代理与四链路检测") {
        Text("分别检查宿主下载器、proot 内 CLI、系统浏览器和本地回环。回环流量不走代理。", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
            label = { Text("可选 HTTP / SOCKS5 代理") })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FeiyingOutlinedButton(enabled = enabled, onClick = {
                actions.launch({ report = "保存失败：$it" }) {
                    val parsed = OkHttpProxyFactory.parseProxyUrlOrNull(input)
                    host.httpProxyUrl = parsed?.rawUrl
                    report = parsed?.let { "已保存代理：${it.sanitizedDisplayUrl}" } ?: "已清除代理配置。"
                }
            }) { Text("保存代理设置") }
            FeiyingBladeButton(enabled = enabled, onClick = {
                report = "正在检测…"
                actions.launch({ report = "检测失败：$it" }) {
                    val proxy = OkHttpProxyFactory.parseProxyUrlOrNull(input)?.rawUrl
                    host.httpProxyUrl = proxy
                    val browserVerified = status.isAuthenticated &&
                        (status.mode == AuthMode.GOOGLE_OAUTH || status.mode == AuthMode.CHATGPT_OAUTH)
                    val summary = SensitiveLogSanitizer.redact(local.runFourChannelProbe(proxy, browserVerified))
                    // The host's optional advice assumes Google login and its binary download source.
                    report = if (AuthMode.GOOGLE_OAUTH in supportedModes) summary else
                        summary.lineSequence().filterNot { it.trimStart().startsWith("提示：") }.joinToString("\n")
                }
            }) { Text("执行四链路检测") }
        }
        report?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OptionalDeviceControlCard(control: DeviceControlHostFacade, actions: OnboardingActions, enabled: Boolean) {
    var mode by remember { mutableStateOf(control.securitySnapshot().mode) }
    var error by remember { mutableStateOf<String?>(null) }
    SetupCard("2. 可选 · V2 手机操控") {
        Text("仅观察可读取屏幕与界面树。完全控制还允许触控与输入。可在设置的安全中心管理权限与急停。", style = MaterialTheme.typography.bodySmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DeviceControlMode.entries.forEach { target ->
                FilterChip(selected = mode == target, enabled = enabled, onClick = {
                    error = null
                    actions.launchDeviceControl({ error = "切换失败：$it" }) {
                        try {
                            control.configureV2DeviceControlMode(target)
                        } finally {
                            mode = control.securitySnapshot().mode
                        }
                    }
                }, label = {
                    Text(when (target) {
                        DeviceControlMode.DISABLED -> "关闭"
                        DeviceControlMode.OBSERVE_ONLY -> "仅观察"
                        DeviceControlMode.FULL_CONTROL -> "完全控制"
                    })
                })
            }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
