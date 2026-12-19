package io.evanescia.agydroid.core.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemoteEndpointForm(
    title: String,
    hostLabel: String,
    savedUrl: String?,
    savedWorkspace: String,
    hasSavedToken: Boolean,
    latencyMs: Long?,
    enabled: Boolean,
    probeAfterSave: Boolean,
    onConfigure: suspend (String, String, String) -> Unit,
    onWorkspace: suspend (String) -> Unit,
    onProbe: suspend () -> Long,
    onClear: suspend () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val editableUrl = remember(savedUrl) { remoteAddressForEditor(savedUrl) }
    var url by remember(savedUrl) { mutableStateOf(editableUrl) }
    var token by remember(savedUrl) { mutableStateOf("") }
    var workspace by remember(savedUrl, savedWorkspace) { mutableStateOf(savedWorkspace) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    val sameAddress = editableUrl.isNotEmpty() && url.trim() == editableUrl
    val clearingPathWithSavedToken = sameAddress && hasSavedToken && token.isBlank() &&
        savedWorkspace.isNotBlank() && workspace.isBlank()
    val editable = enabled && !busy

    fun submit(failure: String, action: suspend () -> String) {
        if (busy) return
        busy = true
        message = null
        scope.launch {
            try {
                message = action()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Transport errors may contain the complete request URL or an authorization header.
                message = failure
            } finally {
                busy = false
            }
        }
    }

    FeiyingCard(Modifier.fillMaxWidth(), accentColor = EvanesciaPalette.MoonViolet) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = EvanesciaPalette.SakuraSoft)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(hostLabel, style = MaterialTheme.typography.titleSmall)
                if (hasSavedToken) {
                    Text("已保存 Token", style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.background(EvanesciaPalette.MoonVioletContainer, RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp))
                } else if (savedUrl != null) {
                    Text("未保存 Token", style = MaterialTheme.typography.labelMedium)
                }
                if (latencyMs != null) Text("RTT $latencyMs ms", color = EvanesciaPalette.ArbiterGoldBright)
            }
            if (savedUrl != null) {
                Text("当前工作区：${savedWorkspace.ifBlank { "远端默认目录" }}", style = MaterialTheme.typography.bodySmall)
            }
            Text(
                "公网与局域网/Tailscale 请使用 wss://（如 Tailscale HTTPS）；明文 ws:// 仅支持本机回环 127.0.0.1 / localhost（SSH 或 ADB 端口转发）。",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = url, onValueChange = { url = it; token = ""; message = null }, modifier = Modifier.fillMaxWidth(),
                enabled = editable, singleLine = true, label = { Text("远程地址 (ws:// 或 wss://)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = token, onValueChange = { token = it; message = null }, modifier = Modifier.fillMaxWidth(),
                enabled = editable, singleLine = true, label = { Text("Capability Bearer Token") },
                placeholder = { if (sameAddress && hasSavedToken) Text("留空沿用已保存 Token") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            OutlinedTextField(
                value = workspace, onValueChange = { workspace = it; message = null }, modifier = Modifier.fillMaxWidth(),
                enabled = editable, singleLine = true, label = { Text("远程工作区路径") },
            )
            if (clearingPathWithSavedToken) {
                Text("清空工作区路径时需重新输入 Token。", style = MaterialTheme.typography.bodySmall)
            } else if (hasSavedToken && !sameAddress) {
                Text("更换地址后不会沿用已保存的 Token。", style = MaterialTheme.typography.bodySmall)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FeiyingBladeButton(
                    enabled = editable && url.isNotBlank() && !clearingPathWithSavedToken &&
                        (token.isNotBlank() || (sameAddress && hasSavedToken)),
                    onClick = {
                        submit("保存失败，请检查地址、Token 和工作区路径。") {
                            // Path-only edits must preserve the saved capability without reading it into UI state.
                            val path = workspace.trim()
                            if (sameAddress && token.isBlank() && (path.isNotEmpty() || path == savedWorkspace)) {
                                if (path != savedWorkspace) onWorkspace(path)
                            } else {
                                val address = if (sameAddress) checkNotNull(savedUrl) else url.trim()
                                onConfigure(address, token.trim(), path)
                            }
                            token = ""
                            workspace = path
                            if (!probeAfterSave) "远程配置已保存。" else try {
                                "配置已保存，握手成功，RTT ${onProbe()} ms。"
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                "配置已保存，但握手失败。请检查网络与 Token 后重新测试。"
                            }
                        }
                    },
                ) { Text(if (probeAfterSave) "保存并校验连接" else "保存并应用") }
                FeiyingOutlinedButton(
                    enabled = editable && sameAddress && hasSavedToken && token.isEmpty() && workspace.trim() == savedWorkspace,
                    onClick = { submit("握手失败，请检查网络与 Token。") { "握手成功，RTT ${onProbe()} ms。" } },
                ) { Text("测试握手与延迟") }
                FeiyingOutlinedButton(
                    enabled = editable && savedUrl != null,
                    onClick = {
                        submit("未能清除远程配置。") {
                            onClear()
                            token = ""
                            "远程配置已清除。"
                        }
                    },
                ) { Text("清除配置") }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
    }
}
