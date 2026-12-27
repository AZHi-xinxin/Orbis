package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

internal fun gatewayReviewComplete(
    rows: List<String>,
    checked: Set<Int>,
    requireLocalHoldAck: Boolean = false,
    localHoldChecked: Boolean = false,
): Boolean =
    rows.isNotEmpty() && rows.size == checked.size && rows.indices.all { it in checked && rows[it].isNotBlank() } &&
        (!requireLocalHoldAck || localHoldChecked)

@Composable
internal fun GatewayConflictDialog(
    conversationName: String,
    rows: List<String>,
    ready: Boolean,
    onConfirm: (Set<Int>) -> Unit,
    onDismiss: () -> Unit,
    localHoldReasonLabels: List<String> = emptyList(),
    requireLocalHoldAck: Boolean = false,
) {
    // Approval is local to the open dialog. Reopening or recreating it starts unchecked.
    var checked by remember(rows, ready, requireLocalHoldAck, localHoldReasonLabels) { mutableStateOf(emptySet<Int>()) }
    var localHoldChecked by remember(rows, ready, requireLocalHoldAck, localHoldReasonLabels) { mutableStateOf(false) }
    var closed by remember(rows, requireLocalHoldAck, localHoldReasonLabels) { mutableStateOf(false) }
    val enabled = ready && !closed
    val dismiss: () -> Unit = {
        if (!closed) {
            closed = true
            onDismiss()
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(if (requireLocalHoldAck) "逐条核对旧连接并确认本地保护" else "逐条核对旧连接") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(conversationName, style = MaterialTheme.typography.titleSmall)
                Text("请逐条核实旧连接已结束，再勾选对应项。确认后会查询仍可识别的连接，检查当前网关是否空闲。只恢复后续哨兵，旧任务不补发。")
                if (!ready) Text("状态已变化，请取消后重新核对。", color = MaterialTheme.colorScheme.error)
                rows.forEachIndexed { index, label ->
                    val selected = index in checked
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("sentinel-gateway-row-$index")
                            .toggleable(value = selected, enabled = enabled, role = Role.Checkbox) { value ->
                                checked = if (value) checked + index else checked - index
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
                        Column(Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.bodyMedium)
                            Text("已确认结束", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
                if (requireLocalHoldAck) {
                    Text(
                        "同时检测到历史本地保护记录：",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                    localHoldReasonLabels.forEach { reason ->
                        Text("• $reason", style = MaterialTheme.typography.bodySmall)
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .testTag("sentinel-gateway-local-hold-ack")
                            .toggleable(value = localHoldChecked, enabled = enabled, role = Role.Checkbox) {
                                localHoldChecked = it
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Checkbox(checked = localHoldChecked, onCheckedChange = null, enabled = enabled)
                        Text(
                            "我已核对本窗口聊天与执行记录，一并解除上述本地保护（旧事件不补发）",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("sentinel-gateway-confirm"),
                enabled = enabled && gatewayReviewComplete(rows, checked, requireLocalHoldAck, localHoldChecked),
                onClick = {
                    if (ready && !closed && gatewayReviewComplete(rows, checked, requireLocalHoldAck, localHoldChecked)) {
                        closed = true
                        onConfirm(checked)
                    }
                },
            ) { Text("确认恢复后续（${checked.size}/${rows.size}）") }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("sentinel-gateway-cancel")) { Text("取消") }
        },
    )
}

@Composable
internal fun LocalAutomaticHoldReviewDialog(
    conversationName: String,
    reasonLabels: List<String>,
    hasTransportHold: Boolean,
    ready: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var checked by remember(reasonLabels, ready) { mutableStateOf(false) }
    var closed by remember(reasonLabels) { mutableStateOf(false) }
    val enabled = ready && !closed
    val dismiss: () -> Unit = {
        if (!closed) {
            closed = true
            onDismiss()
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("核对本地保护并恢复后续哨兵") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(conversationName, style = MaterialTheme.typography.titleSmall)
                Text(
                    "本窗口因历史本地保护记录暂停了后续自动唤醒：" +
                        (if (hasTransportHold) "确认后会同时核对当前 ST 网关是否空闲（若远端仍在运行不会强行停止）。" else ""),
                    style = MaterialTheme.typography.bodySmall,
                )
                reasonLabels.forEach { reason ->
                    Text("• $reason", style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    "说明：旧积压提醒将标记为不再补发，旧回复、旧工具与旧通话均不重做，聊天记录不删除。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!ready) Text("状态已变化，请取消后重新核对。", color = MaterialTheme.colorScheme.error)
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .testTag("sentinel-local-hold-ack")
                        .toggleable(value = checked, enabled = enabled, role = Role.Checkbox) { checked = it }
                        .padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
                    Text("我已核对本窗口聊天与执行记录，确认只恢复今后的哨兵", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("sentinel-local-hold-confirm"),
                enabled = enabled && checked,
                onClick = {
                    if (ready && !closed && checked) {
                        closed = true
                        onConfirm()
                    }
                },
            ) { Text("确认检查并恢复") }
        },
        dismissButton = {
            TextButton(onClick = dismiss, modifier = Modifier.testTag("sentinel-local-hold-cancel")) { Text("取消") }
        },
    )
}
