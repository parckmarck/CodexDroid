package io.evanescia.agydroid.feature.chat

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.engine.ReviewTargetSpec
import io.evanescia.agydroid.core.agent.model.EngineCapabilitySet
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton

@Composable
internal fun CodexQuickActionsBar(
    capabilities: EngineCapabilitySet,
    enabled: Boolean,
    onReview: (ReviewTargetSpec) -> Unit,
    onFork: () -> Unit,
    onCompact: () -> Unit,
    onRevert: () -> Unit,
) {
    var showReview by remember { mutableStateOf(false) }
    var confirmRevert by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (capabilities.supportsInlineCodeReview) {
            AssistChip(enabled = enabled, onClick = { showReview = true }, label = { Text("/review") })
        }
        if (capabilities.supportsThreadForkAndRevert) {
            AssistChip(enabled = enabled, onClick = onFork, label = { Text("Fork") })
            AssistChip(enabled = enabled, onClick = onCompact, label = { Text("Compact") })
            AssistChip(enabled = enabled, onClick = { confirmRevert = true }, label = { Text("Revert") })
        }
    }
    if (showReview && capabilities.supportsInlineCodeReview) {
        ReviewTargetDialog(
            enabled = enabled,
            onDismiss = { showReview = false },
            onReview = { spec ->
                showReview = false
                onReview(spec)
            },
        )
    }
    if (confirmRevert && capabilities.supportsThreadForkAndRevert) {
        AlertDialog(
            onDismissRequest = { confirmRevert = false },
            title = { Text("撤销上一轮变更？") },
            confirmButton = {
                FeiyingBladeButton(
                    enabled = enabled,
                    isDanger = true,
                    onClick = {
                        confirmRevert = false
                        onRevert()
                    },
                ) { Text("撤销上一轮") }
            },
            dismissButton = { TextButton(onClick = { confirmRevert = false }) { Text("取消") } },
        )
    }
}

private enum class ReviewTarget(val label: String) {
    CHANGES("未提交变更"), BRANCH("对比分支"), COMMIT("指定提交"), CUSTOM("自定义审查指令"),
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReviewTargetDialog(enabled: Boolean, onDismiss: () -> Unit, onReview: (ReviewTargetSpec) -> Unit) {
    var target by remember { mutableStateOf(ReviewTarget.CHANGES) }
    var branch by remember { mutableStateOf("main") }
    var sha by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var instructions by remember { mutableStateOf("") }
    val spec = when (target) {
        ReviewTarget.CHANGES -> ReviewTargetSpec.UncommittedChanges
        ReviewTarget.BRANCH -> branch.trim().takeIf { it.isNotEmpty() }?.let { ReviewTargetSpec.BaseBranch(it) }
        ReviewTarget.COMMIT -> sha.trim().takeIf { it.isNotEmpty() }?.let {
            ReviewTargetSpec.Commit(it, title.trim().takeIf { text -> text.isNotEmpty() })
        }
        ReviewTarget.CUSTOM -> instructions.trim().takeIf { it.isNotEmpty() }?.let { ReviewTargetSpec.Custom(it) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("代码审查") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ReviewTarget.entries.forEach { item ->
                        FilterChip(selected = item == target, onClick = { target = item }, label = { Text(item.label) })
                    }
                }
                when (target) {
                    ReviewTarget.CHANGES -> Unit
                    ReviewTarget.BRANCH -> OutlinedTextField(
                        branch, { branch = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("基准分支") },
                    )
                    ReviewTarget.COMMIT -> {
                        OutlinedTextField(
                            sha, { sha = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("提交 SHA") },
                        )
                        OutlinedTextField(
                            title, { title = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("标题（可选）") },
                        )
                    }
                    ReviewTarget.CUSTOM -> OutlinedTextField(
                        instructions, { instructions = it }, Modifier.fillMaxWidth(),
                        minLines = 3, label = { Text("审查指令") },
                    )
                }
            }
        },
        confirmButton = {
            FeiyingBladeButton(enabled = enabled && spec != null, onClick = { spec?.let(onReview) }) {
                Text("开始审查")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
