package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun filterPhoneApps(apps: List<Pair<String, String>>, query: String): List<Pair<String, String>> {
    val term = query.trim()
    return if (term.isEmpty()) apps else apps.filter { (pkg, label) ->
        label.contains(term, ignoreCase = true) || pkg.contains(term, ignoreCase = true)
    }
}

@Composable
internal fun PhoneAppSelectionDialog(
    apps: List<Pair<String, String>>,
    allowed: Set<String>,
    busy: Boolean,
    error: String?,
    select: (Set<String>, Boolean) -> Unit,
    close: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(apps, query) { filterPhoneApps(apps, query) }
    val targets = remember(filtered) { filtered.mapTo(mutableSetOf()) { it.first } }
    val selectedInResults = targets.count { it in allowed }
    AlertDialog(
        onDismissRequest = { if (!busy) close() },
        title = { Text("选择允许的应用") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 500.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("搜索应用名称或包名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("phone-app-search"),
                )
                Text("已选 ${allowed.size} 个应用 · 当前结果 ${targets.size} 个，已选 $selectedInResults 个",
                    modifier = Modifier.testTag("phone-app-selection-count"), style = MaterialTheme.typography.bodySmall)
                Text("更改立即保存；批量操作只影响当前搜索结果。",
                    style = MaterialTheme.typography.bodySmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        enabled = !busy && selectedInResults < targets.size,
                        onClick = { select(targets, true) },
                        modifier = Modifier.testTag("phone-app-select-results"),
                    ) { Text("选择当前结果") }
                    TextButton(
                        enabled = !busy && selectedInResults > 0,
                        onClick = { select(targets, false) },
                        modifier = Modifier.testTag("phone-app-clear-results"),
                    ) { Text("取消当前结果") }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (filtered.isEmpty()) Text(if (apps.isEmpty()) "没有可选择的应用" else "没有匹配的应用")
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).testTag("phone-app-results")) {
                    items(filtered, key = { it.first }) { (pkg, label) ->
                        Row(Modifier.fillMaxWidth().testTag("phone-app-$pkg").toggleable(
                            value = pkg in allowed,
                            enabled = !busy,
                            role = Role.Checkbox,
                            onValueChange = { select(setOf(pkg), it) },
                        ).padding(vertical = 4.dp)) {
                            Checkbox(checked = pkg in allowed, onCheckedChange = null, enabled = !busy)
                            Column(Modifier.weight(1f)) {
                                Text(label)
                                Text(pkg, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = !busy, onClick = close) { Text("完成") } },
    )
}
