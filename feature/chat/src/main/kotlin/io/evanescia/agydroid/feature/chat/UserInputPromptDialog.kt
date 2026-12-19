package io.evanescia.agydroid.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import io.evanescia.agydroid.core.agent.model.PendingUserInputPrompt
import io.evanescia.agydroid.core.designsystem.FeiyingBladeButton

internal fun toggleAnswer(selected: List<String>, label: String, multiSelect: Boolean): List<String> = when {
    label in selected -> selected - label
    multiSelect -> selected + label
    else -> listOf(label)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun UserInputPromptDialog(
    prompt: PendingUserInputPrompt,
    onSubmit: (Map<String, List<String>>) -> Unit,
    onCancel: () -> Unit,
) = key(prompt.requestKey) {
    // Answers can contain credentials. Keep them out of saved instance state.
    val selected = remember { mutableStateMapOf<String, List<String>>() }
    val custom = remember { mutableStateMapOf<String, String>() }
    fun answer(id: String) = (selected[id].orEmpty() + listOfNotNull(custom[id])).filter { it.isNotBlank() }.distinct()

    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Column {
                Text("补充信息")
                PromptCountdown(prompt.expiresAtEpochMs, onCancel)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                prompt.questions.forEach { question ->
                    val id = question.id
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (question.header.isNotBlank()) {
                            Text(question.header, style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary)
                        }
                        Text(question.question + if (question.multiSelect) "（可多选）" else "",
                            style = MaterialTheme.typography.bodyMedium)
                        if (question.options.isNotEmpty()) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                question.options.forEach { option ->
                                    FilterChip(
                                        selected = option.label in selected[id].orEmpty(),
                                        onClick = {
                                            if (!question.multiSelect) custom.remove(id)
                                            selected[id] = toggleAnswer(selected[id].orEmpty(), option.label, question.multiSelect)
                                        },
                                        label = { Text(option.label) },
                                    )
                                }
                            }
                            question.options.filter { it.label in selected[id].orEmpty() && it.description.isNotBlank() }
                                .forEach {
                                    Text(it.description, style = MaterialTheme.typography.bodySmall)
                                }
                        }
                        if (question.options.isEmpty() || question.isOther) {
                            OutlinedTextField(
                                value = custom[id].orEmpty(),
                                onValueChange = {
                                    if (!question.multiSelect) selected.remove(id)
                                    custom[id] = it
                                },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text(if (question.options.isEmpty()) "回答" else "其他回答") },
                                singleLine = question.isSecret,
                                visualTransformation = if (question.isSecret) PasswordVisualTransformation()
                                    else VisualTransformation.None,
                                keyboardOptions = if (question.isSecret) KeyboardOptions(keyboardType = KeyboardType.Password)
                                    else KeyboardOptions.Default,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            FeiyingBladeButton(
                enabled = prompt.questions.all { answer(it.id).isNotEmpty() },
                onClick = { onSubmit(prompt.questions.associate { it.id to answer(it.id) }) },
            ) { Text("提交回答") }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text("取消") } },
    )
}
