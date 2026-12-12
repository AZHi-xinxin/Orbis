package me.rerere.rikkahub.ui.pages.orbis

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.shizuku.OrbisShizuku
import rikka.shizuku.Shizuku

@Composable
internal fun ShizukuCard(enabled: Boolean, editable: Boolean, toggle: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(OrbisShizuku.status(context)) }
    var result by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var testState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    fun refresh() { status = OrbisShizuku.status(context) }
    fun action(block: () -> Unit) {
        try { block(); refresh() }
        catch (e: Exception) { result = e.message ?: "操作失败" }
    }
    DisposableEffect(Unit) {
        val received = Shizuku.OnBinderReceivedListener { refresh() }
        val dead = Shizuku.OnBinderDeadListener { refresh() }
        val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(dead)
        Shizuku.addRequestPermissionResultListener(permission)
        onDispose {
            Shizuku.removeBinderReceivedListener(received)
            Shizuku.removeBinderDeadListener(dead)
            Shizuku.removeRequestPermissionResultListener(permission)
        }
    }
    LaunchedEffect(Unit) { while (isActive) { delay(1500); refresh() } }
    val installed = status["installed"]?.jsonPrimitive?.boolean == true
    val running = status["running"]?.jsonPrimitive?.boolean == true
    val authorized = status["authorized"]?.jsonPrimitive?.boolean == true
    val ready = status["ready"]?.jsonPrimitive?.boolean == true
    Card(Modifier.fillMaxWidth().testTag("shizuku-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Shizuku 系统能力", style = MaterialTheme.typography.titleLarge)
            Text("让AI和插件直接执行Android系统命令、打开应用。需先在手机安装并启动Shizuku，再授权Orbis。")
            Text("服务：${if(running) "已启动" else "未连接"} · 授权：${if(authorized) "已授权" else "未授权"}",
                modifier = Modifier.testTag("shizuku-status"))
            status["uid"]?.jsonPrimitive?.intOrNull?.let { uid ->
                Text("当前身份：${if(uid == 0) "Root" else "ADB Shell"}（UID $uid）")
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { action {
                        val intent = context.packageManager.getLaunchIntentForPackage(OrbisShizuku.MANAGER)
                            ?: Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/"))
                        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } },
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = true),
                ) { Text(if(installed) "打开Shizuku" else "获取Shizuku") }
                OutlinedButton(
                    onClick = { action { OrbisShizuku.requestPermission() } },
                    enabled = running && !authorized,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = running && !authorized),
                ) { Text("授权Orbis") }
                TextButton(onClick = { action { context.startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://shizuku.rikka.app/guide/setup/"))) } }) { Text("启动说明") }
            }
            HorizontalDivider()
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("允许当前助手使用Shizuku", Modifier.weight(1f))
                Switch(enabled, toggle, enabled = editable, modifier = Modifier.testTag("shizuku-toggle"))
            }
            Text("授予此能力后，可执行Shizuku权限范围内的系统命令，包括更改设置和文件。AI执行沿用工具确认设置；插件在自己的权限页单独授权。", style = MaterialTheme.typography.bodySmall)
            Text("无需Root。ADB模式不能读取其他应用私有数据；手机重启后通常需重新启动Shizuku。", style = MaterialTheme.typography.bodySmall)
            OrbisActionButton(
                label = "测试连接（只查询身份）",
                enabled = ready && !testing,
                tone = OrbisActionTone.TONAL,
                state = testState,
                buttonModifier = Modifier.testTag("shizuku-test"),
                onClick = {
                    scope.launch {
                        testing = true
                        testState = OrbisActionState.Working("测试中…")
                        try {
                            val reply = OrbisShizuku.request(context, buildJsonObject { put("action", "exec"); put("command", "id") })
                            val ok = reply["ok"]?.jsonPrimitive?.boolean == true
                            result = if(ok) "直连测试成功：${reply["stdout"]?.jsonPrimitive?.content.orEmpty().trim()}"
                                else "测试未完成：${reply["message"]?.jsonPrimitive?.content ?: reply.toString()}"
                            testState = if (ok) OrbisActionState.Success("直连通过") else OrbisActionState.Failure("未通过")
                        } finally { testing = false; refresh() }
                    }
                },
            )
            if(result.isNotEmpty()) Text(result, modifier = Modifier.testTag("shizuku-result"), style = MaterialTheme.typography.bodySmall)
        }
    }
}
