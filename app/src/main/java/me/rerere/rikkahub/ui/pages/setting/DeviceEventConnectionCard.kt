package me.rerere.rikkahub.ui.pages.setting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.DeviceEventConnection
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.web.WebServerState
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionDetailCallout
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionState
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionTone
import me.rerere.rikkahub.ui.pages.orbis.OrbisCopyButton
import me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonBorder
import me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonColors
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

/** Only explicit human actions provision/reveal keys; opening the page never creates a grant. */
@Composable
internal fun DeviceEventConnectionCard(server: WebServerState, refreshAddress: suspend () -> Unit) {
    val context = LocalContext.current
    val settings = LocalSettings.current
    val service = koinInject<ChatService>()
    val conversations = koinInject<ConversationRepository>()
    val scope = rememberCoroutineScope()
    var selectedAssistant by remember { mutableStateOf(settings.assistantId) }
    var selectedConversation by remember(selectedAssistant) { mutableStateOf<Uuid?>(null) }
    val targets by remember(selectedAssistant) { conversations.getConversationsOfAssistant(selectedAssistant) }
        .collectAsStateWithLifecycle(initialValue = emptyList())
    var name by remember { mutableStateOf("") }
    var allowWake by remember { mutableStateOf(false) }
    var picker by remember { mutableIntStateOf(0) }
    var filter by remember(picker) { mutableStateOf("") }
    var connections by remember { mutableStateOf<List<DeviceEventConnection>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Pair<String, String>?>(null) }
    suspend fun refresh() { connections = withContext(Dispatchers.IO) { service.orbisEvents.devices.list() } }
    LaunchedEffect(Unit) { try { refresh() } catch (e: CancellationException) { throw e }
        catch (_: Exception) { notice = "设备列表读取失败，原配置保留。" } }
    val host = if (server.localhostOnly) "127.0.0.1" else server.address ?: server.hostname
    val base = host?.let { "http://${if (':' in it && !it.startsWith('[')) "[$it]" else it}:${server.port}" }
    fun operation(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { block(); refresh() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                notice = "操作结果未能确认，请刷新列表核对后再操作；已有聊天不会被删除。"
                runCatching { refresh() }
            } finally { busy = false }
        }
    }
    fun copy(device: DeviceEventConnection) {
        if (!server.isRunning || base == null) return
        operation {
            val config = withContext(Dispatchers.IO) {
                check(service.orbisEvents.inbox.binding(device.source) == device.binding()) { "device_binding_incomplete" }
                val token = service.orbisEvents.devices.credentialForHuman(device.id)
                buildJsonObject {
                    put("name", device.name)
                    put("event_url", "$base/api/orbis/devices/events")
                    put("status_url", "$base/api/orbis/devices/events/status")
                    put("receipt_url", "$base/api/orbis/devices/events/receipt")
                    put("headers", buildJsonObject { put("Authorization", "Bearer $token"); put("Content-Type", "application/json") })
                    put("body_example", buildJsonObject {
                        put("event_id", "replace-with-a-new-event-id")
                        put("text", "填写设备实际发生的事件")
                        put("wake", device.allowWake)
                    })
                    put("instructions", "先GET status_url，确认target_available=true。每次真实事件用唯一event_id；同一次未知结果先GET receipt_url?event_id=原ID，不换ID重复投递。可选occurred_at必须为事件实际发生时的Unix毫秒。只允许向手机已绑定窗口上报文字，不能传source/助手/会话/附件，也不能读取聊天。网络配置变化后重新复制地址；重新配对会使旧密钥失效。")
                }.toString()
            }
            val clip = ClipData.newPlainText("Orbis 设备事件配置", config)
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
            notice = "配置已复制，粘贴到你要连接的设备或转发程序中。"
        }
    }
    Surface(Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("device-event-connections"),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("外部设备事件接入", style = MaterialTheme.typography.titleMedium)
            Text("将设备或自动化程序的文字事件送进指定聊天。每个设备单独配对，可随时撤销。",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(name, onValueChange = { name = it.take(80) }, label = { Text("设备名称") }, singleLine = true,
                enabled = !busy, modifier = Modifier.fillMaxWidth())
            OutlinedButton(
                onClick = { picker = 1 },
                enabled = !busy,
                colors = orbisTonalButtonColors(),
                border = orbisTonalButtonBorder(enabled = !busy),
            ) {
                Text("助手：${settings.assistants.firstOrNull { it.id == selectedAssistant }?.name ?: "请选择"}")
            }
            OutlinedButton(
                onClick = { picker = 2 },
                enabled = !busy,
                colors = orbisTonalButtonColors(),
                border = orbisTonalButtonBorder(enabled = !busy),
            ) {
                Text("聊天：${targets.firstOrNull { it.id == selectedConversation }?.title?.ifBlank { "未命名聊天" } ?: "请选择接收窗口"}", maxLines = 2)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("收到事件时允许 AI 回复")
                    Text("关闭时只投递文字；打开后可能产生模型用量。", style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = allowWake, onCheckedChange = { allowWake = it }, enabled = !busy)
            }
            Button(enabled = !busy && name.isNotBlank() && selectedConversation != null,
                onClick = {
                    val conversationId = selectedConversation ?: return@Button
                    val assistantId = selectedAssistant
                    val label = name
                    val wake = allowWake
                    operation {
                        val target = conversations.getConversationSummaryOfAssistant(conversationId, assistantId)
                        check(target != null && target.assistantId == assistantId && !target.isConsultation) { "device_target_unavailable" }
                        val device = withContext(Dispatchers.IO) {
                            service.orbisEvents.devices.create(label, assistantId.toString(), conversationId.toString(), wake)
                        }
                        try { service.bindOrbisEvents(setOf(device.source), device.binding()) }
                        catch (e: Exception) {
                            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { service.orbisEvents.devices.revoke(device.id) }
                            throw e
                        }
                        name = ""; notice = "设备已添加。启动 Web 服务后，点下方“复制连接配置”。"
                    }
                }) { Text("添加设备") }
            if (!server.isRunning) Text("Web 服务尚未启动，当前不会接收设备事件。", style = MaterialTheme.typography.bodySmall)
            else if (server.localhostOnly) Text("当前仅限本机访问。外部设备需使用本页的局域网访问设置。", style = MaterialTheme.typography.bodySmall)
            else if (base == null) Text("连接 Wi-Fi 后，点下方的刷新设备列表，重新获取局域网地址。", style = MaterialTheme.typography.bodySmall)
            var copiedDeviceId by remember(base) { mutableStateOf<String?>(null) }
            var refreshState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
            connections.forEach { device ->
                val bindingReady = service.orbisEvents.inbox.state.value.bindings[device.source] == device.binding()
                HorizontalDivider()
                Text(device.name, style = MaterialTheme.typography.titleSmall)
                Text(if (!device.enabled) "已撤销" else if (!bindingReady) "绑定未完成，请撤销后重新添加"
                    else "已配对 · ${if (device.allowWake) "允许 AI 回复" else "仅接收事件"}",
                    style = MaterialTheme.typography.bodySmall)
                Text("助手：${settings.assistants.firstOrNull { it.id.toString() == device.assistantId }?.name ?: "原助手已不在"}",
                    style = MaterialTheme.typography.bodySmall)
                if (device.enabled) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    OrbisActionButton(
                        label = "复制连接配置",
                        enabled = !busy && bindingReady && server.isRunning && base != null,
                        tone = OrbisActionTone.TONAL,
                        state = if (copiedDeviceId == device.id) OrbisActionState.Success("已复制") else OrbisActionState.Idle,
                        onClick = { copy(device); copiedDeviceId = device.id },
                    )
                    TextButton(onClick = { confirm = device.id to "rotate" }, enabled = !busy) { Text("重新配对") }
                    TextButton(onClick = { confirm = device.id to "revoke" }, enabled = !busy) { Text("撤销连接") }
                }
            }
            OrbisActionButton(
                label = "刷新设备列表",
                enabled = !busy,
                tone = OrbisActionTone.SUBTLE,
                state = refreshState,
                onClick = {
                    refreshState = OrbisActionState.Working("刷新中…")
                    operation {
                        refreshAddress()
                        notice = null
                        refreshState = OrbisActionState.Success("已刷新")
                    }
                },
            )
            notice?.let { msg ->
                val isErr = msg.contains("失败") || msg.contains("未能确认")
                OrbisActionDetailCallout(
                    state = if (isErr) OrbisActionState.Failure(detail = msg) else OrbisActionState.Success(detail = msg),
                )
            }
        }
    }
    if (picker != 0) AlertDialog(onDismissRequest = { picker = 0 }, title = { Text(if (picker == 1) "选择助手" else "选择接收窗口") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OutlinedTextField(filter, onValueChange = { filter = it }, label = { Text("搜索名称") }, singleLine = true)
            LazyColumn(Modifier.heightIn(max = 360.dp)) {
                if (picker == 1) items(settings.assistants.filter { it.name.contains(filter, true) }, key = { it.id.toString() }) { a ->
                    Text(a.name, Modifier.fillMaxWidth().clickable { selectedAssistant = a.id; picker = 0 }.padding(12.dp))
                } else items(targets.filter { !it.isConsultation && it.title.contains(filter, true) }, key = { it.id.toString() }) { c ->
                    Text(c.title.ifBlank { "未命名聊天" }, Modifier.fillMaxWidth().clickable { selectedConversation = c.id; picker = 0 }.padding(12.dp))
                }
            }
        } }, confirmButton = { TextButton(onClick = { picker = 0 }) { Text("返回") } })
    confirm?.let { (id, action) -> AlertDialog(onDismissRequest = { confirm = null },
        title = { Text(if (action == "rotate") "重新配对？" else "撤销这个设备？") },
        text = { Text(if (action == "rotate") "旧密钥会失效。随后复制新配置到设备，接收窗口保持原样。"
            else "这个设备将不能继续上报。已有事件和聊天保留；需要时可重新添加设备。") },
        confirmButton = { TextButton(onClick = {
            confirm = null
            operation {
                withContext(Dispatchers.IO) {
                    if (action == "rotate") service.orbisEvents.devices.rotateForHuman(id)
                    else service.orbisEvents.devices.revoke(id)
                }
                notice = if (action == "rotate") "配对已更新，请重新复制连接配置。" else "连接已撤销。"
            }
        }) { Text("确认") } }, dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } }) }
}
