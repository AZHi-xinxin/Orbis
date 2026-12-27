package me.rerere.rikkahub.ui.pages.setting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.WebServerState
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionDetailCallout
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionState
import me.rerere.rikkahub.ui.pages.orbis.OrbisActionTone
import org.koin.compose.koinInject

/** Credentials are created/copied only by a human click, never rendered or sent to a model. */
@Composable
internal fun StackchanConnectionCard(server: WebServerState, refreshAddress: suspend () -> Unit) {
    val context = LocalContext.current
    val chat = koinInject<ChatService>()
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf("正在读取本机接收状态…") }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var copyState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    var confirmRotate by remember { mutableStateOf(false) }
    suspend fun refresh() {
        status = withContext(Dispatchers.IO) {
            runCatching {
                val (enabled, count) = chat.orbisTouchStatus()
                val receipt = chat.latestOrbisTouchReceipt()
                val last = receipt?.let {
                    val outcome = touchReceiptOutcome(it)
                    "最近接收：${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.receivedAtMs))}，$outcome"
                } ?: "还没有收到通过鉴权的真实触摸。"
                "自动唤醒：${if (enabled) "开启" else "关闭"} · 已启用触摸规则：$count 条\n$last"
            }.getOrDefault("状态读取失败，原规则和凭据未改动。")
        }
    }
    LaunchedEffect(Unit) { refresh() }
    val host = if (server.localhostOnly) "127.0.0.1" else server.address ?: server.hostname
    val base = host?.let { "http://${if (':' in it && !it.startsWith('[')) "[$it]" else it}:${server.port}" }
    fun copyConfiguration() {
        if (busy || !server.isRunning || base == null) return
        busy = true
        copyState = OrbisActionState.Working("正在复制…")
        scope.launch {
            try {
                val config = withContext(Dispatchers.IO) {
                    val token = chat.orbisEvents.touchCredentialForHuman()
                    buildJsonObject {
                        put("touch_url", "$base/api/orbis/sentinels/touch")
                        put("status_url", "$base/api/orbis/sentinels/touch/status")
                        put("receipt_url", "$base/api/orbis/sentinels/touch/receipt")
                        put("method", "POST")
                        put("headers", buildJsonObject { put("Authorization", "Bearer $token"); put("Content-Type", "application/json") })
                        put("body_fields", buildJsonObject { put("event_id", "每次真实触摸的唯一字符串ID；重试同一次事件保持不变")
                            put("occurred_at", "实际触摸发生时取得的Unix毫秒整数；不是秒，不是配置时写死的示例时间") })
                        put("instructions", "先GET status_url验证鉴权，并用server_time_ms核对设备时钟。只在真实触摸时POST；先前触摸不会因规则新建或恢复而补发。不要发送prompt或目标助手。超时先用receipt_url?event_id=原ID查回执，核对reason、occurred_at和received_at；不换ID或改时间重放旧事件。")
                    }.toString()
                }
                val clip = ClipData.newPlainText("StackChan 设备接入配置", config)
                clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
                notice = "设备配置已复制（含专用密钥），请粘贴到你信任的触摸转发程序配置中；不要发到普通聊天或群。"
                copyState = OrbisActionState.Success("已复制")
            } catch (cancelled: CancellationException) { copyState = OrbisActionState.Idle; throw cancelled }
            catch (_: Exception) {
                notice = "复制未完成，请重试；没有发送触摸事件。"
                copyState = OrbisActionState.Failure("复制失败")
            }
            finally { busy = false }
        }
    }
    Surface(modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp).testTag("stackchan-connection"),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("StackChan 设备接入", style = MaterialTheme.typography.titleMedium)
            Text("让机器人或转发程序报告真实触摸。AI 自己设置触摸哨兵；人类在这里配置设备连接。", style = MaterialTheme.typography.bodyMedium)
            Text(status, style = MaterialTheme.typography.bodySmall)
            Text(if (!server.isRunning) "先启动本页的 Web 服务，再复制设备配置。"
                else if (server.localhostOnly) "当前仅本机访问，外部机器人不能直接连接；如需局域网连接，请停止服务后修改访问范围。"
                else base?.let { "接收地址：$it/api/orbis/sentinels/touch" } ?: "连接 Wi-Fi 后，点下方的刷新接收状态，重新获取局域网地址。",
                style = MaterialTheme.typography.bodySmall)
            Text("先让转发程序读取状态接口验证连接，成功后再摸一次设备，并刷新这里。401 表示设备密钥不匹配；Web 登录密码或登录令牌不能代替它。局域网直连需在可信网络内；远程使用私有网络或 HTTPS 转发。", style = MaterialTheme.typography.bodySmall)
            var refreshState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
            OrbisActionButton(
                label = "复制设备配置（含密钥）",
                enabled = !busy && server.isRunning && base != null,
                tone = OrbisActionTone.PRIMARY,
                state = copyState,
                buttonModifier = Modifier.testTag("stackchan-copy-config"),
                onClick = ::copyConfiguration,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                OrbisActionButton(
                    label = "刷新接收状态",
                    tone = OrbisActionTone.SUBTLE,
                    state = refreshState,
                    onClick = {
                        scope.launch {
                            refreshState = OrbisActionState.Working("刷新中…")
                            refreshAddress()
                            refresh()
                            refreshState = OrbisActionState.Success("已刷新")
                        }
                    },
                )
                TextButton(onClick = { confirmRotate = true }, enabled = !busy) { Text("重新配对") }
            }
            notice?.let { msg ->
                val isErr = msg.contains("未完成") || msg.contains("未能确认") || msg.contains("失败")
                OrbisActionDetailCallout(
                    state = if (isErr) OrbisActionState.Failure(detail = msg) else OrbisActionState.Success(detail = msg),
                )
            }
        }
    }
    if (confirmRotate) AlertDialog(onDismissRequest = { confirmRotate = false }, title = { Text("重新配对设备？") },
        text = { Text("通过本入口复制的旧设备密钥会失效。请随后复制新配置并更新转发程序；已有哨兵规则和聊天记录保留。") },
        confirmButton = { TextButton(onClick = {
            confirmRotate = false; busy = true
            scope.launch {
                try { withContext(Dispatchers.IO) { chat.orbisEvents.rotateTouchCredentialForHuman(); Unit }
                    notice = "旧设备密钥已撤销，请复制新配置。"
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { notice = "配对更新未能确认，请重新复制配置后核验。" }
                finally { busy = false }
            }
        }) { Text("重新配对") } }, dismissButton = { TextButton(onClick = { confirmRotate = false }) { Text("取消") } })
}
