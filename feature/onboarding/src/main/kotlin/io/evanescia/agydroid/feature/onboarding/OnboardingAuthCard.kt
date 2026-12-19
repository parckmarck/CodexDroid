package io.evanescia.agydroid.feature.onboarding

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.facade.AuthHostFacade
import io.evanescia.agydroid.core.agent.facade.AuthMode
import io.evanescia.agydroid.core.agent.facade.AuthStatus
import io.evanescia.agydroid.core.agent.facade.OAuthLoginFlowState
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import io.evanescia.agydroid.core.runtime.SensitiveLogSanitizer
import io.evanescia.agydroid.core.runtime.ThirdPartyApiConfig
import io.evanescia.agydroid.core.runtime.ThirdPartyProtocol
import kotlinx.coroutines.delay
import java.net.URI
import java.util.Locale

private val modeLabels = mapOf(
    AuthMode.CHATGPT_DEVICE_CODE to "ChatGPT 设备码",
    AuthMode.CHATGPT_OAUTH to "ChatGPT 浏览器登录",
    AuthMode.GOOGLE_OAUTH to "Google 账号 OAuth",
    AuthMode.OPENAI_API_KEY to "OpenAI API Key",
    AuthMode.GEMINI_API_KEY to "Gemini API Key",
    AuthMode.THIRD_PARTY_API to "第三方 API",
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OnboardingAuthCard(
    authManager: AuthHostFacade,
    status: AuthStatus,
    login: OAuthLoginFlowState,
    actions: OnboardingActions,
    optional: Boolean,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val modes = modeLabels.filterKeys { it in authManager.supportedModes }
    var selected by remember { mutableStateOf(status.mode.takeIf { it in modes } ?: modes.keys.firstOrNull()) }
    var feedback by remember { mutableStateOf<String?>(null) }
    val pending = login is OAuthLoginFlowState.StartingProcess || login is OAuthLoginFlowState.AwaitingDeviceCode ||
        login is OAuthLoginFlowState.AwaitingBrowserCallback
    val onFailure: (String) -> Unit = { feedback = if (optional) "远程操作失败，请检查连接和账号凭据。" else it }
    fun cancel() {
        actions.launch(onFailure) {
            if (authManager.loginFlowState.value == login) authManager.cancelActiveOAuthLogin()
        }
    }
    fun open(url: String, markBrowser: Boolean) {
        val result = CustomTabsLauncher.openAuthUrl(context, url)
        if (result == CustomTabsLauncher.LaunchMode.NO_BROWSER_AVAILABLE) {
            feedback = "未检测到可用浏览器。请在其他设备完成验证。"
        } else if (markBrowser) {
            authManager.markBrowserLaunched()
        }
    }
    LaunchedEffect(login) {
        when (login) {
            is OAuthLoginFlowState.Completed -> feedback = login.message
            is OAuthLoginFlowState.CancelledOrFailed -> feedback = login.message
            is OAuthLoginFlowState.AwaitingDeviceCode -> selected = AuthMode.CHATGPT_DEVICE_CODE
            is OAuthLoginFlowState.AwaitingBrowserCallback ->
                selected = modes.keys.firstOrNull { it == AuthMode.CHATGPT_OAUTH || it == AuthMode.GOOGLE_OAUTH }
            else -> Unit
        }
    }

    SetupCard(if (optional) "可选 · 远程账号登录" else "4. 账号授权与认证") {
        Text("当前状态：${status.summary}", style = MaterialTheme.typography.bodyMedium)
        if (optional) {
            Text("开发机上的 Codex 已登录时，无需在手机上再次登录。", style = MaterialTheme.typography.bodySmall)
            FeiyingOutlinedButton(enabled = enabled && !pending, onClick = {
                actions.launch(onFailure) { feedback = authManager.refreshAccountStatus().summary }
            }) { Text("刷新远程账号状态") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            modes.forEach { (mode, label) ->
                FilterChip(
                    selected = selected == mode, enabled = !pending && !actions.busy,
                    onClick = { selected = mode; feedback = null }, label = { Text(label) },
                )
            }
        }
        when (login) {
            is OAuthLoginFlowState.StartingProcess -> {
                Text(login.message)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is OAuthLoginFlowState.AwaitingDeviceCode -> {
                Text(login.userCode, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.headlineMedium,
                    color = EvanesciaPalette.ArbiterGoldBright)
                Text(verificationLabel(login.verificationUrl), style = MaterialTheme.typography.bodySmall)
                LoginCountdown(login.deadlineAtEpochMs, ::cancel)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FeiyingBladeButton(onClick = {
                        feedback = copySensitive(context, "设备码", login.userCode)
                    }) { Text("一键复制设备码") }
                    FeiyingOutlinedButton(onClick = { open(login.verificationUrl, false) }) { Text("打开验证页面") }
                }
            }
            is OAuthLoginFlowState.AwaitingBrowserCallback -> {
                val url = login.authUrl
                var callback by remember(login.deadlineAtEpochMs) { mutableStateOf("") }
                LaunchedEffect(url) {
                    if (!url.isNullOrBlank() && !login.returnedFromBrowserWithoutCompletion) open(url, true)
                }
                Text(login.statusMessage, style = MaterialTheme.typography.bodySmall)
                LoginCountdown(login.deadlineAtEpochMs, ::cancel)
                if (!url.isNullOrBlank()) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FeiyingOutlinedButton(onClick = { open(url, true) }) { Text("重新打开浏览器") }
                        FeiyingOutlinedButton(onClick = {
                            feedback = copySensitive(context, "授权链接", url)
                        }) { Text("复制授权链接") }
                    }
                }
                val hint = if (login.usesStdinCodePrompt) "授权码或回调链接" else
                    "手动回调链接" + (login.expectedCallbackPort?.let { " (127.0.0.1:$it)" } ?: "")
                SecretInput(callback, { callback = it }, hint, enabled)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FeiyingOutlinedButton(enabled = enabled, onClick = {
                        val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                        if (clip != null && clip.itemCount > 0) callback = clip.getItemAt(0).text?.toString().orEmpty().trim()
                    }) { Text("从剪贴板填入") }
                    FeiyingBladeButton(enabled = enabled && callback.isNotBlank(), onClick = {
                        actions.launch(onFailure) {
                            val result = authManager.replayManualCallbackUrl(callback)
                            if (result.success) callback = ""
                            feedback = result.message
                        }
                    }) { Text("提交授权码 / 回调链接") }
                }
            }
            else -> when (val mode = selected) {
                AuthMode.CHATGPT_DEVICE_CODE, AuthMode.CHATGPT_OAUTH, AuthMode.GOOGLE_OAUTH ->
                    FeiyingBladeButton(enabled = enabled, onClick = {
                        feedback = null
                        actions.launch(onFailure) { authManager.startOAuthLogin(mode) }
                    }) { Text(if (mode == AuthMode.CHATGPT_DEVICE_CODE) "获取设备码" else "打开浏览器登录") }
                AuthMode.OPENAI_API_KEY, AuthMode.GEMINI_API_KEY -> {
                    var apiKey by remember(mode) { mutableStateOf("") }
                    var verify by remember { mutableStateOf(authManager.supportsOnlineApiKeyVerification) }
                    SecretInput(apiKey, { apiKey = it }, authManager.apiKeyLabel, enabled)
                    if (authManager.supportsOnlineApiKeyVerification) {
                        VerificationCheckbox(verify, enabled) { verify = it }
                    }
                    FeiyingBladeButton(enabled = enabled && apiKey.isNotBlank(), onClick = {
                        actions.launch(onFailure) {
                            feedback = authManager.configureApiKey(apiKey, verifyConnectivity = verify).summary
                            apiKey = ""
                        }
                    }) { Text(if (verify) "验证并保存 API Key" else "保存 API Key") }
                }
                AuthMode.THIRD_PARTY_API -> ThirdPartyForm(authManager, actions, enabled) { feedback = it }
                else -> Unit
            }
        }
        if (pending) {
            FeiyingOutlinedButton(enabled = !actions.busy, onClick = ::cancel) { Text("取消登录") }
        } else if (status.isAuthenticated) {
            FeiyingOutlinedButton(enabled = enabled, onClick = {
                actions.launch(onFailure) { feedback = authManager.logoutDetailed().message }
            }) { Text(if (optional) "退出远程账号" else "退出当前账号") }
        }
        feedback?.let { Text(SensitiveLogSanitizer.redact(it), style = MaterialTheme.typography.bodySmall) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThirdPartyForm(auth: AuthHostFacade, actions: OnboardingActions, enabled: Boolean, feedback: (String) -> Unit) {
    val presets = auth.thirdPartyPresets
    val protocols = presets.map { it.protocol }.distinct()
    val initial = remember { auth.thirdPartyApiConfig ?: ThirdPartyApiConfig() }
    var presetId by remember { mutableStateOf(initial.presetId) }
    var protocol by remember { mutableStateOf(initial.protocol.takeIf { it in protocols } ?: protocols.firstOrNull()) }
    var base by remember { mutableStateOf(initial.baseUrl) }
    var model by remember { mutableStateOf(initial.modelId) }
    var key by remember { mutableStateOf("") }
    var verify by remember { mutableStateOf(true) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        presets.forEach { preset ->
            FilterChip(selected = preset.id == presetId, enabled = enabled, onClick = {
                presetId = preset.id
                protocol = preset.protocol
                base = preset.defaultBaseUrl
                model = preset.defaultModelId
                key = ""
            }, label = { Text(preset.name) })
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        protocols.forEach { item ->
            FilterChip(selected = protocol == item, enabled = enabled, onClick = { protocol = item },
                label = { Text(if (item == ThirdPartyProtocol.GEMINI_COMPATIBLE) "Gemini 兼容" else "OpenAI 兼容") })
        }
    }
    OutlinedTextField(base, { base = it; key = "" }, Modifier.fillMaxWidth(), enabled = enabled,
        singleLine = true, label = { Text("第三方 Base URL") })
    OutlinedTextField(model, { model = it }, Modifier.fillMaxWidth(), enabled = enabled,
        singleLine = true, label = { Text("模型 ID") })
    val reuse = auth.hasSavedThirdPartyApiKey && auth.thirdPartyApiConfig?.baseUrl == base.trim()
    SecretInput(key, { key = it }, if (reuse) "第三方 API Key（留空沿用）" else "第三方 API Key", enabled)
    VerificationCheckbox(verify, enabled) { verify = it }
    FeiyingBladeButton(
        enabled = enabled && protocol != null && base.isNotBlank() && model.isNotBlank() && (key.isNotBlank() || reuse),
        onClick = {
            actions.launch(feedback) {
                val preset = presets.firstOrNull { it.id == presetId }
                val config = ThirdPartyApiConfig(
                    presetId = presetId, protocol = checkNotNull(protocol), baseUrl = base.trim(), modelId = model.trim(),
                    displayLabel = preset?.let { "${it.name} (${model.trim()})" } ?: model.trim(),
                    supportsImages = preset?.supportsImagesByDefault ?: true,
                    supportsThinking = preset?.supportsThinkingByDefault ?: true,
                )
                feedback(auth.configureThirdPartyApi(config, key.takeIf { it.isNotBlank() }, verify).summary)
                key = ""
            }
        },
    ) { Text("启用第三方 API") }
}

@Composable
private fun VerificationCheckbox(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange, enabled = enabled)
        Text("保存前在线校验连通性", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SecretInput(value: String, onChange: (String) -> Unit, label: String, enabled: Boolean) {
    OutlinedTextField(
        value, onChange, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true, label = { Text(label) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
}

@Composable
private fun LoginCountdown(deadlineAtEpochMs: Long, onExpire: () -> Unit) {
    val expire by rememberUpdatedState(onExpire)
    var now by remember(deadlineAtEpochMs) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(deadlineAtEpochMs) {
        while (now < deadlineAtEpochMs) {
            delay(minOf(1_000L, deadlineAtEpochMs - now))
            now = System.currentTimeMillis()
        }
        expire()
    }
    val seconds = ((deadlineAtEpochMs - now + 999) / 1000).coerceAtLeast(0)
    Text("剩余时间 %d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60), style = MaterialTheme.typography.labelMedium)
}

private fun verificationLabel(raw: String): String = runCatching {
    val uri = URI(raw)
    val host = requireNotNull(uri.host)
    "${uri.scheme}://$host${uri.rawPath.orEmpty()}"
}.getOrDefault("验证页面")

private fun copySensitive(context: Context, label: String, value: String): String = runCatching {
    val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
    clipboard.setPrimaryClip(ClipData.newPlainText(label, value).apply {
        description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
    })
    "已复制$label"
}.getOrDefault("复制失败")
