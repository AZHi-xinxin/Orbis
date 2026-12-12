package me.rerere.rikkahub.ui.pages.extensions.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.db.entity.WorkspaceEntity
import me.rerere.rikkahub.data.orbis.workspace.WorkspaceSessionHost

@Composable
internal fun WorkspaceSessionCard(workspace: WorkspaceEntity) {
    val context=LocalContext.current
    val host=remember(context) { WorkspaceSessionHost.get(context) }
    val revision by host.changes.collectAsStateWithLifecycle()
    val scope=rememberCoroutineScope()
    var enabled by remember(workspace.root) { mutableStateOf(host.enabled(workspace.root)) }
    var error by remember(workspace.root) { mutableStateOf<String?>(null) }
    var rows by remember(workspace.root) { mutableStateOf(emptyList<me.rerere.workspace.WorkspaceSessionState>()) }
    LaunchedEffect(workspace.root,revision) {
        runCatching { withContext(Dispatchers.IO) { host.sessions.humanList(workspace.root) } }
            .onSuccess { rows=it }.onFailure { error="会话记录暂时无法读取，未重新执行任何命令。" }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("工作区持续会话",style=MaterialTheme.typography.titleMedium)
            Text("让 AI 在多次调用之间继续使用同一个 Linux 进程，保留当前目录和环境。需要已安装 Rootfs；普通单次命令不受影响。",style=MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                Text("允许持续会话",Modifier.weight(1f))
                Switch(enabled,onCheckedChange={ value -> scope.launch {
                    runCatching { withContext(Dispatchers.IO) { host.setEnabled(workspace.root,value) } }
                        .onSuccess { enabled=value }.onFailure { error="设置未保存，请重试。" }
                } })
            }
            Text("默认关闭。关闭后结束此工作区的所有持续会话；返回聊天发起新一轮后工具列表会更新。启动与输入沿用下方 Shell 审批设置。",style=MaterialTheme.typography.bodySmall)
            Text("运行时会显示通知，可在这里或通知中停止。系统回收后标记为中断，不自动重跑；输出只保留最近 128 KiB，不作为备份。需允许 Orbis 通知。",style=MaterialTheme.typography.bodySmall)
            error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
            if(rows.none { it.active }) Text("当前没有运行中的会话。",style=MaterialTheme.typography.bodySmall)
            if(rows.any { it.active }) OutlinedButton(onClick={ scope.launch(Dispatchers.IO) { host.sessions.stopRoot(workspace.root) } }) { Text("停止此工作区全部会话") }
            rows.sortedByDescending { it.active }.take(8).forEach { session ->
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text("会话 ${session.id.take(8)} · "+when(session.phase) {
                        "pending","starting" -> "正在启动"; "running" -> "运行中"; "stopping" -> "正在停止"
                        "interrupted" -> "已中断，未恢复"; "exited" -> "已退出（${session.exitCode ?: "未知"}）"
                        "failed" -> "启动或读写失败"; else -> "已停止"
                    })
                    session.code?.let { Text(it,style=MaterialTheme.typography.bodySmall) }
                    if(session.active) TextButton(onClick={ scope.launch(Dispatchers.IO) { host.sessions.humanStop(workspace.root,session.id) } }) { Text("停止此会话") }
                }
            }
        }
    }
}
