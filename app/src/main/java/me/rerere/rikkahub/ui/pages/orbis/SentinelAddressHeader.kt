package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.orbis.sentinel.SentinelAddressSettings
import me.rerere.rikkahub.data.orbis.sentinel.validateSentinelAddress

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SentinelAddressHeader(settings: SentinelAddressSettings, saving: Boolean,
    notice: String?, onSave: (Boolean, String) -> Unit) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var draft by rememberSaveable(settings.name) { mutableStateOf(settings.name) }
    val valid = runCatching { validateSentinelAddress(draft) }.isSuccess
    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("哨兵与自我唤醒", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 12.dp))
        TextButton(onClick = { expanded = !expanded }, enabled = !saving,
            modifier = Modifier.testTag("sentinel-address-open")) { Text("使用自定义称呼") }
    }
    if (settings.enabled) Text("全局称呼：${settings.name}", style = MaterialTheme.typography.bodySmall)
    if (expanded) {
        OutlinedTextField(value = draft, onValueChange = { draft = it }, singleLine = true,
            label = { Text("自定义称呼") }, enabled = !saving,
            supportingText = { Text("1–40字。后续本机哨兵使用此称呼，AI 单条设置优先。外部通知与观察原文保持。") },
            isError = draft.isNotEmpty() && !valid,
            modifier = Modifier.fillMaxWidth().testTag("sentinel-address-input"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onSave(true, draft) }, enabled = !saving && valid,
                modifier = Modifier.testTag("sentinel-address-save")) { Text(if (saving) "正在保存…" else "保存") }
            if (settings.enabled) TextButton(onClick = { onSave(false, settings.name) }, enabled = !saving,
                modifier = Modifier.testTag("sentinel-address-default")) { Text("恢复默认称呼") }
            TextButton(onClick = { draft = settings.name; expanded = false }, enabled = !saving) { Text("收起") }
        }
    }
    notice?.let { Text(it, style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.testTag("sentinel-address-notice")) }
}
