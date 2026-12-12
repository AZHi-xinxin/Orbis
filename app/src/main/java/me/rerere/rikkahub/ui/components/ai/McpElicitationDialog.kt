package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkahub.data.ai.mcp.McpElicitationField
import me.rerere.rikkahub.data.ai.mcp.McpElicitationFieldKind
import me.rerere.rikkahub.data.ai.mcp.McpElicitationForm
import me.rerere.rikkahub.data.ai.mcp.McpElicitationPrompt
import me.rerere.rikkahub.data.ai.mcp.validateMcpElicitationForm

@Composable
fun McpElicitationDialog(
    prompt: McpElicitationPrompt,
    onRespond: (ElicitResult.Action, JsonObject?) -> Boolean,
) {
    var inputJson by rememberSaveable(prompt.id) {
        mutableStateOf(encodeInputs(prompt.id, initialInputs(prompt.form)))
    }
    val inputs = remember(prompt.id, inputJson) {
        decodeMcpElicitationInputs(prompt.id, inputJson) ?: initialInputs(prompt.form)
    }
    var errors by remember(prompt.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var responseError by rememberSaveable(prompt.id) { mutableStateOf<String?>(null) }
    var resolved by remember(prompt.id) { mutableStateOf(false) }

    fun respond(action: ElicitResult.Action, content: JsonObject? = null) {
        if (resolved) return
        if (onRespond(action, content)) {
            resolved = true
        } else {
            responseError = "请求已结束或无法提交，请返回对话查看结果。"
        }
    }

    AlertDialog(
        // Constrain the dialog above the IME; AlertDialog gives remaining height to its scrollable text.
        modifier = Modifier
            .safeDrawingPadding()
            .imePadding()
            .testTag("mcp_elicitation_dialog"),
        properties = DialogProperties(decorFitsSystemWindows = false),
        onDismissRequest = { respond(ElicitResult.Action.Cancel) },
        title = { Text(prompt.form.title ?: "补充信息") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.6f)
                    .verticalScroll(rememberScrollState())
                    .testTag("mcp_elicitation_fields"),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = prompt.serverName + " · " + prompt.toolName,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.testTag("mcp_elicitation_origin"),
                )
                Text(prompt.message, modifier = Modifier.testTag("mcp_elicitation_message"))
                prompt.form.description?.let { Text(it) }
                prompt.form.fields.forEach { field ->
                    ElicitationField(
                        field = field,
                        value = inputs[field.name],
                        error = errors[field.name],
                        enabled = !resolved,
                        onChange = { value ->
                            val updated = inputs.toMutableMap()
                            if (value == null) updated.remove(field.name) else updated[field.name] = value
                            inputJson = encodeInputs(prompt.id, JsonObject(updated))
                            errors = errors - field.name
                        },
                    )
                }
                responseError?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.testTag("mcp_elicitation_response_error"),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !resolved,
                modifier = Modifier.testTag("mcp_elicitation_submit"),
                onClick = {
                    val content = submittedContent(prompt.form, inputs)
                    errors = validateMcpElicitationForm(prompt.form, content)
                    if (errors.isEmpty()) respond(ElicitResult.Action.Accept, content)
                },
            ) { Text("提交") }
        },
        dismissButton = {
            Row {
                TextButton(
                    enabled = !resolved,
                    modifier = Modifier.testTag("mcp_elicitation_decline"),
                    onClick = { respond(ElicitResult.Action.Decline) },
                ) { Text("拒绝") }
                TextButton(
                    enabled = !resolved,
                    modifier = Modifier.testTag("mcp_elicitation_cancel"),
                    onClick = { respond(ElicitResult.Action.Cancel) },
                ) { Text("取消") }
            }
        },
    )
}

@Composable
private fun ElicitationField(
    field: McpElicitationField,
    value: JsonElement?,
    error: String?,
    enabled: Boolean,
    onChange: (JsonElement?) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("mcp_elicitation_field_" + field.name),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(field.title + if (field.required) " *" else "", style = MaterialTheme.typography.titleSmall)
        field.description?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        when (field.kind) {
            McpElicitationFieldKind.STRING, McpElicitationFieldKind.NUMBER, McpElicitationFieldKind.INTEGER -> {
                val numeric = field.kind != McpElicitationFieldKind.STRING
                OutlinedTextField(
                    value = (value as? JsonPrimitive)?.content.orEmpty(),
                    onValueChange = { text ->
                        val bounded = if (text.codePointCount(0, text.length) > 4097) {
                            text.substring(0, text.offsetByCodePoints(0, 4097))
                        } else text
                        onChange(if (numeric && text.isEmpty()) null else JsonPrimitive(bounded))
                    },
                    enabled = enabled,
                    singleLine = numeric || field.format != null,
                    maxLines = if (numeric || field.format != null) 1 else 5,
                    keyboardOptions = KeyboardOptions(
                        keyboardType = when {
                            numeric -> KeyboardType.Decimal
                            field.format == "email" -> KeyboardType.Email
                            field.format == "uri" -> KeyboardType.Uri
                            else -> KeyboardType.Text
                        },
                    ),
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth().testTag("mcp_elicitation_input_" + field.name),
                )
            }
            McpElicitationFieldKind.BOOLEAN -> {
                if (field.defaultValue != null) {
                    val suggested = if ((field.defaultValue as JsonPrimitive).booleanOrNull == true) "是" else "否"
                    Text("建议值：" + suggested + "，请选择。", style = MaterialTheme.typography.bodySmall)
                }
                listOf(true to "是", false to "否").forEach { (choice, label) ->
                    ChoiceRow(
                        title = label,
                        selected = (value as? JsonPrimitive)?.booleanOrNull == choice,
                        enabled = enabled,
                        tag = "mcp_elicitation_boolean_" + field.name + "_" + choice,
                        onClick = { onChange(JsonPrimitive(choice)) },
                    )
                }
            }
            McpElicitationFieldKind.SINGLE_SELECT -> {
                field.options.forEachIndexed { index, option ->
                    ChoiceRow(
                        title = option.title.ifEmpty { "（空值）" },
                        selected = (value as? JsonPrimitive)?.content == option.value,
                        enabled = enabled,
                        tag = "mcp_elicitation_option_" + field.name + "_" + index,
                        onClick = { onChange(JsonPrimitive(option.value)) },
                    )
                }
            }
            McpElicitationFieldKind.MULTI_SELECT -> {
                val selected = (value as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty()
                field.options.forEachIndexed { index, option ->
                    val checked = option.value in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = checked,
                                enabled = enabled,
                                role = Role.Checkbox,
                                onValueChange = { chosen ->
                                    val changed = if (chosen) selected + option.value else selected - option.value
                                    onChange(JsonArray(changed.map(::JsonPrimitive)))
                                },
                            )
                            .padding(vertical = 4.dp)
                            .testTag("mcp_elicitation_option_" + field.name + "_" + index),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                        Text(option.title.ifEmpty { "（空值）" }, modifier = Modifier.padding(start = 8.dp))
                    }
                }
                if ((field.minItems ?: 0) == 0) {
                    TextButton(
                        enabled = enabled,
                        modifier = Modifier.testTag("mcp_elicitation_empty_" + field.name),
                        onClick = { onChange(JsonArray(emptyList())) },
                    ) { Text("不选择任何项") }
                }
            }
        }
        if (!field.required && value != null) {
            TextButton(
                enabled = enabled,
                modifier = Modifier.testTag("mcp_elicitation_clear_" + field.name),
                onClick = { onChange(null) },
            ) { Text("不提供此项") }
        }
        error?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.testTag("mcp_elicitation_error_" + field.name),
            )
        }
    }
}

@Composable
private fun ChoiceRow(title: String, selected: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Text(title, modifier = Modifier.padding(start = 8.dp))
    }
}

private fun encodeInputs(promptId: String, values: JsonObject): String = JsonObject(
    mapOf("promptId" to JsonPrimitive(promptId), "values" to values),
).toString()

internal fun decodeMcpElicitationInputs(promptId: String, inputJson: String): JsonObject? {
    val saved = runCatching { Json.parseToJsonElement(inputJson).jsonObject }.getOrNull() ?: return null
    val savedId = (saved["promptId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return if (savedId == promptId) saved["values"] as? JsonObject else null
}

private fun initialInputs(form: McpElicitationForm): JsonObject = JsonObject(buildMap {
    form.fields.forEach { field ->
        // A suggested true value must never preselect approval.
        if (field.kind != McpElicitationFieldKind.BOOLEAN) field.defaultValue?.let { default ->
            put(
                field.name,
                if (field.kind == McpElicitationFieldKind.NUMBER || field.kind == McpElicitationFieldKind.INTEGER) {
                    JsonPrimitive((default as JsonPrimitive).content)
                } else default,
            )
        }
    }
})

private fun submittedContent(form: McpElicitationForm, inputs: JsonObject): JsonObject = JsonObject(buildMap {
    form.fields.forEach { field ->
        inputs[field.name]?.let { input ->
            put(
                field.name,
                if (field.kind == McpElicitationFieldKind.NUMBER || field.kind == McpElicitationFieldKind.INTEGER) {
                    val raw = (input as? JsonPrimitive)?.content
                    val number = raw?.takeIf { it.length <= 128 }?.toBigDecimalOrNull()
                    if (number != null) JsonPrimitive(number) else input
                } else input,
            )
        }
    }
})
