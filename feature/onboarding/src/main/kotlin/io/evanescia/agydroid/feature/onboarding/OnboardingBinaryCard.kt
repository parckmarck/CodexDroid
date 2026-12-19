package io.evanescia.agydroid.feature.onboarding

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.facade.BinaryInstallResult
import io.evanescia.agydroid.core.agent.facade.CustomImportCandidate
import io.evanescia.agydroid.core.agent.facade.LocalBinaryHostFacade
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun OnboardingBinaryCard(
    binaryManager: LocalBinaryHostFacade,
    actions: OnboardingActions,
    installed: Boolean,
    enabled: Boolean,
) {
    val context = LocalContext.current
    val metadata = remember(actions.revision) { binaryManager.activeMetadata() }
    val canRollback = remember(actions.revision) { binaryManager.canRollback() }
    val consent = binaryManager.officialInstallConsentText
    var agreed by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var installing by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Float?>(null) }
    var pending by remember { mutableStateOf<CustomImportCandidate?>(null) }

    fun installedMessage(result: BinaryInstallResult): String {
        val backup = if (result.backedUpPreviousBinary) "，旧版已保存至 ${binaryManager.backupLabel}" else ""
        return "已安装 ${result.metadata.version} 并通过自检$backup。"
    }

    DisposableEffect(binaryManager) {
        onDispose { pending?.let(binaryManager::discardCustomCandidate) }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        message = "正在检查导入文件…"
        actions.launch({ message = "导入检查失败：$it" }) {
            val name = withContext(Dispatchers.IO) { resolveDocumentDisplayName(context, uri) }
            pending = binaryManager.prepareCustomImportCandidate(
                openInput = { context.contentResolver.openInputStream(uri) ?: error("无法读取所选文件") },
                sourceLabel = name,
            )
            message = null
        }
    }

    SetupCard("3. 安装与校验 ${binaryManager.displayName}") {
        Text(when {
            !installed -> "尚未安装"
            metadata == null -> "已安装 ${binaryManager.displayName}"
            else -> {
                val trust = if (metadata.officialHashVerified) "官方来源已校验" else "手动导入，未验证官方签名"
                "${metadata.version} · $trust\nSHA-256: ${metadata.sha256}"
            }
        }, style = MaterialTheme.typography.bodySmall)
        if (consent != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(agreed, { agreed = it }, enabled = enabled)
                Text(consent, style = MaterialTheme.typography.bodySmall)
            }
        }
        FeiyingBladeButton(
            enabled = enabled && (consent == null || agreed),
            onClick = {
                actions.launch({ message = "安装或自检失败：$it" }) {
                    installing = true
                    message = null
                    try {
                        val result = binaryManager.installFromOfficialRelease { downloaded, total ->
                            progress = if (total > 0) (downloaded.toFloat() / total).coerceIn(0f, 1f) else null
                        }
                        message = installedMessage(result)
                    } finally {
                        progress = null
                        installing = false
                    }
                }
            },
        ) { Text(if (installed) binaryManager.officialUpgradeActionLabel else binaryManager.officialInstallActionLabel) }
        FeiyingOutlinedButton(enabled = enabled, onClick = { picker.launch(arrayOf("*/*")) }) {
            Text(binaryManager.customImportActionLabel)
        }
        if (canRollback) {
            FeiyingOutlinedButton(enabled = enabled, onClick = {
                actions.launch({ message = "回滚失败：$it" }) {
                    message = if (binaryManager.rollbackToBackup()) "已从 ${binaryManager.backupLabel} 恢复。"
                        else "没有可用的 ${binaryManager.backupLabel}。"
                }
            }) { Text("回滚至 ${binaryManager.backupLabel}") }
        }
        if (installing) {
            val current = progress
            if (current == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { current }, modifier = Modifier.fillMaxWidth())
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }

    pending?.let { candidate ->
        var riskAccepted by remember(candidate) { mutableStateOf(false) }
        fun discard() {
            binaryManager.discardCustomCandidate(candidate)
            pending = null
        }
        AlertDialog(
            onDismissRequest = ::discard,
            title = { Text("高风险动态二进制导入确认") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(candidate.untrustedWarningBanner, color = MaterialTheme.colorScheme.error)
                    Text(
                        buildString {
                            appendLine("文件来源：${candidate.sourceLabel}")
                            appendLine("解压体积：${candidate.fileSizeBytes / 1024} KB")
                            appendLine("实际 SHA-256：${candidate.actualSha256}")
                            appendLine("ELF64 ARM64：${if (candidate.isArm64) "是" else "否 (machine=${candidate.machine})"}")
                            appendLine("PT_LOAD 最小对齐：0x${candidate.minLoadAlignment.toString(16)}")
                            append("16KB 页兼容：${if (candidate.is16KbPageAligned) "是" else "否"}")
                        },
                        style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(riskAccepted, { riskAccepted = it })
                        Text("我已知悉该文件无官方哈希校验，确认来源可信并同意在应用空间执行。")
                    }
                }
            },
            confirmButton = {
                FeiyingBladeButton(enabled = enabled && riskAccepted && candidate.isArm64, isDanger = true, onClick = {
                    actions.launch({ message = "导入失败：$it" }) {
                        pending = null
                        try {
                            val result = binaryManager.installCustomCandidate(candidate, userExplicitlyAcceptedRisk = riskAccepted)
                            message = installedMessage(result)
                        } finally {
                            binaryManager.discardCustomCandidate(candidate)
                        }
                    }
                }) { Text("确认导入并自检") }
            },
            dismissButton = { TextButton(onClick = ::discard) { Text("取消丢弃") } },
        )
    }
}

private fun resolveDocumentDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { return it }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/') ?: "import"
}
