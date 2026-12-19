package io.evanescia.agydroid.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.model.ApprovalKind
import io.evanescia.agydroid.core.agent.model.PendingApprovalPrompt
import io.evanescia.agydroid.core.designsystem.EvanesciaPalette
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton
import io.evanescia.agydroid.core.designsystem.FeiyingOutlinedButton
import kotlinx.coroutines.delay

private val addedColor = Color(0xFF8EE5B2)
private val removedColor = Color(0xFFFF9EAC)

@Composable
internal fun UnifiedDiffBlock(rawDiff: String, modifier: Modifier = Modifier, maxHeightDp: Int = 260) {
    val document = remember(rawDiff) { UnifiedDiffParser.parse(rawDiff) }
    UnifiedDiffBlock(document, modifier, maxHeightDp)
}

@Composable
internal fun UnifiedDiffBlock(document: DiffDocument, modifier: Modifier = Modifier, maxHeightDp: Int = 260) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DisableSelection { DiffSummary(document) }
        if (document.lines.isEmpty()) {
            DisableSelection { Text("暂无补丁预览", style = MaterialTheme.typography.bodySmall) }
        } else {
            DiffLines(document, maxHeightDp)
        }
        if (document.truncatedLineCount > 0) {
            DisableSelection {
                Text("预览已省略 ${document.truncatedLineCount} 行", color = EvanesciaPalette.ArbiterGold,
                    style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun DiffSummary(document: DiffDocument) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("+${document.addedCount}", color = addedColor, style = MaterialTheme.typography.labelMedium)
        Text("-${document.removedCount}", color = removedColor, style = MaterialTheme.typography.labelMedium)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            document.files.forEach { file ->
                Text(
                    file,
                    modifier = Modifier.background(EvanesciaPalette.MoonVioletContainer, RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
private fun DiffLines(document: DiffDocument, maxHeightDp: Int) {
    Column(
        Modifier.fillMaxWidth().heightIn(max = maxHeightDp.dp)
            .background(EvanesciaPalette.NightPlumBg)
            .verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())
            .width(IntrinsicSize.Max),
    ) {
        document.lines.forEach { line ->
            val color = when (line.kind) {
                DiffLineKind.ADDED -> addedColor
                DiffLineKind.REMOVED -> removedColor
                DiffLineKind.HUNK_HEADER -> EvanesciaPalette.MoonViolet
                DiffLineKind.FILE_HEADER -> EvanesciaPalette.BlossomMutedText
                DiffLineKind.CONTEXT -> EvanesciaPalette.FrostText
            }
            val tint = when (line.kind) {
                DiffLineKind.CONTEXT -> Color.Transparent
                DiffLineKind.FILE_HEADER -> EvanesciaPalette.MistSurfaceVariant
                else -> color.copy(alpha = 0.14f)
            }
            Text(
                line.text,
                modifier = Modifier.fillMaxWidth().background(tint).padding(horizontal = 6.dp),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = color,
                softWrap = false,
            )
        }
    }
}

@Composable
internal fun PromptCountdown(expiresAtEpochMs: Long, onCancel: () -> Unit) {
    val cancel by rememberUpdatedState(onCancel)
    fun remainingMs() = (expiresAtEpochMs - System.currentTimeMillis()).coerceAtLeast(0L)
    var seconds by remember(expiresAtEpochMs) { mutableLongStateOf((remainingMs() + 999) / 1000) }
    LaunchedEffect(expiresAtEpochMs) {
        while (true) {
            val remaining = remainingMs()
            seconds = (remaining + 999) / 1000
            if (remaining == 0L) {
                cancel()
                break
            }
            delay(minOf(1_000L, remaining))
        }
    }
    Text(
        "超时自动取消倒计时：%d:%02d".format(seconds / 60, seconds % 60),
        style = MaterialTheme.typography.labelSmall,
        color = if (seconds <= 30) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PermissionApprovalDialog(
    prompt: PendingApprovalPrompt,
    onSelectOption: (String) -> Unit,
    onCancel: () -> Unit,
) = key(prompt.requestKey) {
    val diff = prompt.unifiedDiff?.takeIf { it.isNotBlank() }
    val preview = prompt.detailPreview?.takeIf { it.isNotBlank() }
    val patch = prompt.kind == ApprovalKind.FILE_PATCH || diff != null
    val aggregate = prompt.turnUnifiedDiff?.takeIf { patch && diff == null && it.isNotBlank() }
    val toolKind = prompt.toolKind ?: when (prompt.kind) {
        ApprovalKind.COMMAND -> "execute"
        ApprovalKind.FILE_PATCH -> "edit"
        else -> "other"
    }
    val highRisk = prompt.kind == ApprovalKind.COMMAND || toolKind in setOf("execute", "delete", "move")
    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Column {
                Text(when {
                    patch -> "代码补丁审批 (Unified Diff)"
                    highRisk -> "高风险工具调用审批"
                    else -> "工具操作权限审批"
                })
                FlowRow {
                    if (diff != null) CopyButton(diff, "复制补丁")
                    else if (preview != null) CopyButton(preview, "复制详情")
                    if (aggregate != null) CopyButton(aggregate, "复制本轮汇总")
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "${toolKindBadge(toolKind)} ${prompt.title}",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (highRisk) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                )
                prompt.toolName?.let { Text("工具标识：$it", style = MaterialTheme.typography.labelSmall) }
                if (prompt.locations.isNotEmpty()) {
                    Text(
                        "目标路径：\n" + prompt.locations.joinToString("\n") { it.path },
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (patch && diff == null) {
                    Text("暂未提供逐行 Diff 补丁", style = MaterialTheme.typography.bodySmall)
                }
                if (preview != null) {
                    SelectionContainer {
                        Text(
                            preview,
                            modifier = Modifier.fillMaxWidth()
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(6.dp))
                                .padding(8.dp),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (diff != null) SelectionContainer { UnifiedDiffBlock(diff) }
                if (aggregate != null) {
                    Text("本轮汇总 Diff（非本项补丁）", style = MaterialTheme.typography.labelMedium)
                    SelectionContainer { UnifiedDiffBlock(aggregate) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    prompt.options.forEach { option ->
                        val label = ChatAdaptivePolicy.resolveApprovalOptionLabel(option)
                        val select = { onSelectOption(option.optionId) }
                        when (option.kind) {
                            "allow_once" -> FeiyingBladeButton(onClick = select) { Text(label) }
                            "reject_always" -> FeiyingBladeButton(onClick = select, isDanger = true) { Text(label) }
                            else -> FeiyingOutlinedButton(onClick = select) { Text(label) }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onCancel) { Text("取消 / 拒绝") } },
        dismissButton = { PromptCountdown(prompt.expiresAtEpochMs, onCancel) },
    )
}
