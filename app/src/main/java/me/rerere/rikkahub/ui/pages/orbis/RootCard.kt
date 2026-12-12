package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.root.OrbisRoot

@Composable
internal fun RootCard(enabled: Boolean, editable: Boolean, toggle: (Boolean) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(OrbisRoot.status()) }
    var result by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var authState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    var testState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    var disconnectState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    LaunchedEffect(Unit) { while(isActive) { delay(1500); status = OrbisRoot.status() } }
    fun request(action: String) { scope.launch {
        working = true
        if (action == "authorize") authState = OrbisActionState.Working("申请中…")
        else testState = OrbisActionState.Working("测试中…")
        try {
            val reply = OrbisRoot.request(context, buildJsonObject { put("action",action); if(action == "exec") put("command","id") })
            val ok = reply["ok"]?.jsonPrimitive?.boolean == true
            result = if(ok) reply["stdout"]?.jsonPrimitive?.content ?: "已获得Root授权，实际UID 0"
                else reply["message"]?.jsonPrimitive?.content ?: reply.toString()
            val next = if (ok) OrbisActionState.Success(if (action == "authorize") "已授权" else "身份正常")
                else OrbisActionState.Failure("未通过")
            if (action == "authorize") authState = next else testState = next
            disconnectState = OrbisActionState.Idle
        } finally { working = false; status = OrbisRoot.status() }
    } }
    Card(Modifier.fillMaxWidth().testTag("root-card")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Root 系统能力", style = MaterialTheme.typography.titleLarge)
            Text("手机已有Root时，直接让AI和插件使用系统最高权限。无需Shizuku或Termux。")
            Text(if(status["ready"]?.jsonPrimitive?.boolean == true) "已连接 · 实际UID 0" else "尚未连接Root", Modifier.testTag("root-status"))
            Text("点击申请后，在Magisk、KernelSU等权限管理器里授权Orbis。手机未Root时，此入口不会替你解锁、刷机或获取Root。",style = MaterialTheme.typography.bodySmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OrbisActionButton(
                    label = "申请Root授权",
                    enabled = !working,
                    tone = OrbisActionTone.TONAL,
                    state = authState,
                    buttonModifier = Modifier.testTag("root-authorize"),
                    onClick = { request("authorize") },
                )
                OrbisActionButton(
                    label = "测试身份（id）",
                    enabled = !working,
                    tone = OrbisActionTone.TONAL,
                    state = testState,
                    buttonModifier = Modifier.testTag("root-test"),
                    onClick = { request("exec") },
                )
                OrbisActionButton(
                    label = "断开连接",
                    enabled = !working,
                    tone = OrbisActionTone.SUBTLE,
                    state = disconnectState,
                    onClick = {
                        scope.launch {
                            OrbisRoot.disconnect(); status = OrbisRoot.status()
                            result = "已断开Root连接，正在执行的命令已停止。"
                            disconnectState = OrbisActionState.Success("已断开")
                            authState = OrbisActionState.Idle; testState = OrbisActionState.Idle
                        }
                    },
                )
            }
            HorizontalDivider()
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text("允许当前助手使用Root", Modifier.weight(1f))
                Switch(enabled,toggle,enabled=editable,modifier=Modifier.testTag("root-toggle"))
            }
            Text("可执行系统权限允许的命令，包括修改系统及其他应用文件。AI沿用工具确认设置；插件单独申请root权限。撤回管理器授权后，建议同时断开现有连接。",style=MaterialTheme.typography.bodySmall)
            if(result.isNotEmpty()) Text(result,Modifier.testTag("root-result"),style=MaterialTheme.typography.bodySmall)
        }
    }
}
