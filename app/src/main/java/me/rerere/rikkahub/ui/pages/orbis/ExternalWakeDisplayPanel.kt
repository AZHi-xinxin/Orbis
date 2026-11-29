package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.sentinel.ExternalWakeDisplayRule
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun ExternalWakeDisplayPanel() {
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    var ownerId by remember { mutableStateOf(settings.assistantId) }
    val owner = settings.assistants.firstOrNull { it.id == ownerId } ?: settings.assistants.firstOrNull()
    var choosingOwner by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ExternalWakeDisplayRule?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    fun save(id: Uuid, transform: (List<ExternalWakeDisplayRule>) -> List<ExternalWakeDisplayRule>) {
        scope.launch {
            try {
                check(store.update { latest -> latest.copy(assistants = latest.assistants.map {
                    if (it.id == id) it.copy(externalWakeDisplayRules = transform(it.externalWakeDisplayRules)) else it
                }) }) { "保存失败，请重试。" }
                notice = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { notice = error.message ?: "保存失败，请重试。" }
        }
    }
    SentinelReadOnlyDisclosure("external-wake-display", "外部唤醒折叠显示",
        subtitle = "按来源或消息特征显示为哨兵时间卡片") {
        Text("适用于花园、Leto 等外接唤醒。原文和附件仍完整保留，点时间可展开；AI 收到的内容不变。已有和新消息都会按规则显示，停用或删除规则即可恢复原来的显示。",
            style = MaterialTheme.typography.bodySmall)
        Box {
            TextButton(onClick = { choosingOwner = true }) { Text("AI：${owner?.name ?: "未选择"}") }
            DropdownMenu(expanded = choosingOwner, onDismissRequest = { choosingOwner = false }) {
                settings.assistants.forEach { ai -> DropdownMenuItem(text = { Text(ai.name.ifBlank { "未命名 AI" }) },
                    onClick = { ownerId = ai.id; choosingOwner = false; editing = null }) }
            }
        }
        owner?.let { ai ->
            ai.externalWakeDisplayRules.forEach { rule ->
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(rule.name, modifier = Modifier.weight(1f))
                        Switch(checked = rule.enabled, onCheckedChange = { enabled ->
                            save(ai.id) { list -> list.map { if (it.id == rule.id) it.copy(enabled = enabled) else it } }
                        })
                    }
                    Text(listOfNotNull(rule.source.takeIf { it.isNotBlank() }?.let { "来源含：$it" },
                        rule.pattern.takeIf { it.isNotBlank() }?.let { "${externalWakeMatchLabel(rule.match)}：$it" }).joinToString("；"),
                        style = MaterialTheme.typography.bodySmall)
                    Row {
                        TextButton(onClick = { editing = rule }) { Text("修改") }
                        TextButton(onClick = { save(ai.id) { it.filterNot { item -> item.id == rule.id } } }) { Text("删除规则") }
                    }
                }
            }
            TextButton(onClick = { editing = ExternalWakeDisplayRule() }) { Text("添加显示规则") }
            editing?.let { initial ->
                key(ai.id, initial.id) {
                    var name by remember { mutableStateOf(initial.name) }
                    var source by remember { mutableStateOf(initial.source) }
                    var pattern by remember { mutableStateOf(initial.pattern) }
                    var match by remember { mutableStateOf(initial.match) }
                    var error by remember { mutableStateOf<String?>(null) }
                    AlertDialog(onDismissRequest = { editing = null }, title = { Text("外部唤醒显示规则") }, text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(name, { name = it }, label = { Text("名称") })
                            OutlinedTextField(source, { source = it }, label = { Text("来源包含（可空）") })
                            Text("没有来源标记的旧桥接消息，可只填下面的文字特征。两项都填时须同时匹配。", style = MaterialTheme.typography.bodySmall)
                            Row { listOf("contains", "prefix", "exact").forEach { mode ->
                                TextButton(onClick = { match = mode }) { Text((if (mode == match) "● " else "") + externalWakeMatchLabel(mode)) }
                            } }
                            OutlinedTextField(pattern, { pattern = it }, label = { Text("消息文字特征（可空）") }, minLines = 2)
                            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                        }
                    }, confirmButton = { TextButton(onClick = {
                        val rule = runCatching { initial.copy(name = name, source = source, pattern = pattern, match = match).validated() }
                        rule.fold(onSuccess = { saved ->
                            save(ai.id) { list -> if (list.any { it.id == saved.id }) list.map { if (it.id == saved.id) saved else it } else list + saved }
                            editing = null
                        }, onFailure = { error = it.message })
                    }) { Text("保存") } }, dismissButton = { TextButton(onClick = { editing = null }) { Text("取消") } })
                }
            }
        }
        notice?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

private fun externalWakeMatchLabel(mode: String) = when (mode) { "prefix" -> "开头是"; "exact" -> "全文是"; else -> "包含" }
