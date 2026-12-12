package me.rerere.rikkahub.ui.pages.orbis

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.ConversationPageResult
import me.rerere.rikkahub.data.orbis.wake.*
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.VoiceWakeRuntime
import me.rerere.rikkahub.service.VoiceWakeService
import org.koin.compose.koinInject
import kotlin.uuid.Uuid
import kotlin.math.roundToInt

@Composable
internal fun VoiceWakeSettingsDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val store = remember { VoiceWakeSettings.get(context) }
    val saved by store.state.collectAsStateWithLifecycle()
    val runtime = remember { VoiceWakeRuntime.get(context) }
    val status by runtime.state.collectAsStateWithLifecycle()
    var bindings by remember { mutableStateOf(saved.bindings) }
    var selecting by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saveState by remember { mutableStateOf<OrbisActionState>(OrbisActionState.Idle) }
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) {
            runCatching { VoiceWakeService.start(context) }.onFailure { error = "系统未允许启动监听，请重新进入此页开启" }
        } else error = "未获得麦克风权限，监听没有开启"
    }
    fun save(start: Boolean) {
        scope.launch {
            saving = true; error = null
            if (!start) saveState = OrbisActionState.Working("正在保存…")
            try {
                val value = store.state.value.copy(bindings = bindings.map { it.copy(phrase = it.phrase.trim()) })
                validateWakeBindings(value.bindings)
                if (start) {
                    check(value.bindings.isNotEmpty()) { "请至少设置一个唤醒词" }
                    check(settings.getSelectedASRProvider() != null) { "请先在语音服务中选择语音识别" }
                    check(settings.getSelectedTTSProvider() != null) { "请先选择朗读服务和音色" }
                }
                withContext(Dispatchers.IO) { store.save(value) }
                if (!start) saveState = OrbisActionState.Success("已保存", "语音唤醒设置已保存。")
                if (start) permission.launch(buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                }.toTypedArray())
            } catch (cancelled: CancellationException) {
                if (!start) saveState = OrbisActionState.Idle
                throw cancelled
            } catch (failure: Exception) {
                val msg = failure.message ?: "设置未能保存"
                error = msg
                if (!start) saveState = OrbisActionState.Failure("未保存", msg)
            } finally { saving = false }
        }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(.95f).fillMaxHeight(.92f), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("语音唤醒", style = MaterialTheme.typography.headlineSmall)
                    TextButton(onClick = onDismiss) { Text("关闭页面") }
                }
                Text("喊一声，把话带回你选定的窗口。最多三个唤醒词，可以全部绑定同一个窗口。")
                Text("把唤醒词和要说的话连着说完，例如“哥哥，我睡不着”。停顿约两秒后结束收音；等助手回复后想再说一句，需要再次带上唤醒词。持续交谈请使用语音通话。", style = MaterialTheme.typography.bodySmall)
                Text("先开启监听，再切到后台或锁屏。绑定窗口会收到你的话，可以调用朗读工具回应；连续往来保存在卡片里，详细记录仍可查询。", style = MaterialTheme.typography.bodySmall)
                Text("${if (status.running) "● " else "○ "}${status.message}", color = MaterialTheme.colorScheme.primary)
                (error ?: status.error)?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("自动总结语音唤醒")
                        Text("关闭后只折叠原文卡片，原文继续保留在聊天上下文；重新开启不补总结已选择保留的记录。", style = MaterialTheme.typography.bodySmall)
                    }
                    val chat = koinInject<me.rerere.rikkahub.service.ChatService>()
                    Switch(checked = saved.autoSummarize, enabled = !saving, onCheckedChange = { value ->
                        scope.launch {
                            saving = true
                            try { chat.setMicrophoneWakeSummaryEnabled(value) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { error = "总结设置未能完整保存，请重新检查" }
                            finally { saving = false }
                        }
                    }, modifier = Modifier.testTag("wake-auto-summary"))
                }
                bindings.forEachIndexed { index, binding ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedTextField(value = binding.phrase,
                                onValueChange = { text -> if (text.length <= 32) bindings = bindings.map { if (it.id == binding.id) it.copy(phrase = text) else it } },
                                label = { Text("唤醒词 ${index + 1}") }, placeholder = { Text("例如：阿止在吗") },
                                enabled = !status.running && !saving, singleLine = true, modifier = Modifier.fillMaxWidth())
                            TextButton(enabled = !status.running && !saving, onClick = { selecting = binding.id }) {
                                Text(binding.windowName.ifBlank { "选择回应窗口" })
                            }
                            VoiceWakeSensitivityControl(binding, enabled = !status.running && !saving) { level ->
                                bindings = bindings.map { if (it.id == binding.id) it.copy(sensitivity = level) else it }
                            }
                            TextButton(enabled = !status.running && !saving, onClick = { bindings = bindings.filterNot { it.id == binding.id } }) { Text("移除这个词") }
                        }
                    }
                }
                if (bindings.size < 3) OutlinedButton(
                    enabled = !status.running && !saving,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !status.running && !saving),
                    onClick = {
                        saveState = OrbisActionState.Idle
                        bindings = bindings + VoiceWakeBinding(phrase = "", assistantId = "", conversationId = "", windowName = "")
                    },
                ) { Text("添加唤醒词") }
                me.rerere.rikkahub.ui.pages.setting.components.AsrTermCorrectionConfigure(
                    value = settings.asrCorrections,
                    onSave = { correction -> scope.launch { settingsStore.update { it.copy(asrCorrections = correction) } } })
                Text("与普通语音共用同一套纠正规则。语音唤醒的连续往来收进卡片，开启自动总结时，等你手工发消息后由已配置的通话归档模型后台总结。", style = MaterialTheme.typography.bodySmall)
                Text("等待时在本机识别唤醒词；听到后，才把这一次的话交给你选定的语音识别服务。常驻通知可随时关闭收音。", style = MaterialTheme.typography.bodySmall)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        itemVerticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            enabled = !status.running && !saving,
                            colors = orbisTonalButtonColors(),
                            border = orbisTonalButtonBorder(enabled = !status.running && !saving, state = saveState),
                            onClick = { save(false) },
                        ) { Text(if (saving && saveState is OrbisActionState.Working) "保存中…" else "保存设置") }
                        Button(enabled = !saving, onClick = {
                            if (status.running) VoiceWakeService.stop(context) else save(true)
                        }) { Text(if (status.running) "关闭监听" else "开启监听") }
                        if (saveState !is OrbisActionState.Working) {
                            OrbisActionStatusBadge(state = saveState)
                        }
                    }
                    OrbisActionDetailCallout(state = saveState)
                }
                Text("修改唤醒词或灵敏度前请先关闭监听，修改后重新开启即生效。退出应用或系统停止服务后，需要回来重新开启。", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
    selecting?.let { id -> WakeWindowPicker(
        preferredAssistantId = bindings.firstOrNull { it.id == id }?.assistantId?.let { runCatching { Uuid.parse(it) }.getOrNull() },
        onDismiss = { selecting = null }) { assistant, conversation ->
        bindings = bindings.map { if (it.id == id) it.copy(assistantId = assistant.first, conversationId = conversation.id.toString(),
            windowName = assistant.second + " · " + conversation.title.ifBlank { "未命名窗口" }.take(180)) else it }
        selecting = null
    } }
}

@Composable
internal fun VoiceWakeSensitivityControl(binding: VoiceWakeBinding, enabled: Boolean, onChange: (Int) -> Unit) {
    val label = listOf("较低", "偏低", "标准", "偏高", "较高")[binding.sensitivity - 1]
    Text("这个词的灵敏度：$label", style = MaterialTheme.typography.bodyMedium)
    Slider(value = binding.sensitivity.toFloat(), onValueChange = { onChange(it.roundToInt().coerceIn(1, 5)) },
        valueRange = 1f..5f, steps = 3, enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("wake-sensitivity-${binding.id}"))
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text("更稳妥", style = MaterialTheme.typography.labelSmall)
        Text("更灵敏", style = MaterialTheme.typography.labelSmall)
    }
    Text("只影响这个唤醒词。漏听时逐档调高；误唤醒变多时调低。", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun WakeWindowPicker(preferredAssistantId: Uuid?, onDismiss: () -> Unit,
    onSelect: (Pair<String, String>, Conversation) -> Unit) {
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val repository = koinInject<ConversationRepository>()
    VoiceWakeWindowPicker(settings.assistants, preferredAssistantId ?: settings.assistantId,
        loadPage = { id, offset -> withContext(Dispatchers.IO) {
            repository.getConversationsOfAssistantPage(id, offset, 20)
        } }, onDismiss, onSelect)
}

/** Keep the selected assistant visible while only the window list scrolls. */
@Composable
internal fun VoiceWakeWindowPicker(
    assistants: List<Assistant>,
    preferredAssistantId: Uuid?,
    loadPage: suspend (Uuid, Int) -> ConversationPageResult,
    onDismiss: () -> Unit,
    onSelect: (Pair<String, String>, Conversation) -> Unit,
) {
    var chosenAssistantId by remember { mutableStateOf<Uuid?>(null) }
    // Do not capture the first/default assistant before settings finish loading.
    val assistant = assistants.firstOrNull { it.id == chosenAssistantId }
        ?: assistants.firstOrNull { it.id == preferredAssistantId } ?: assistants.firstOrNull()
    val assistantId = assistant?.id
    val latestAssistantId by rememberUpdatedState(assistantId)
    val latestLoadPage by rememberUpdatedState(loadPage)
    var windows by remember { mutableStateOf(emptyList<Conversation>()) }
    var next by remember { mutableStateOf<Int?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var menu by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val scroll = rememberLazyListState()
    suspend fun page(offset: Int) {
        val id = assistantId ?: return
        loading = true; error = null
        try {
            val result = latestLoadPage(id, offset)
            if (latestAssistantId == id) {
                windows = ((if (offset == 0) emptyList() else windows) +
                    result.items.filter { it.assistantId == id && !it.isConsultation }).distinctBy { it.id }
                next = result.nextOffset
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { if (latestAssistantId == id) error = "窗口列表读取失败，请重试" }
        finally { if (latestAssistantId == id) loading = false }
    }
    LaunchedEffect(assistantId) {
        windows = emptyList(); next = null; error = null; loading = false
        scroll.scrollToItem(0); page(0)
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(.94f).fillMaxHeight(.82f), shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择回应窗口", style = MaterialTheme.typography.titleLarge)
                Box(Modifier.fillMaxWidth()) {
                    OutlinedButton(enabled = assistants.isNotEmpty(), onClick = { menu = true },
                        modifier = Modifier.fillMaxWidth().testTag("wake-assistant-selector")) {
                        Text("助手：${assistant?.name?.ifBlank { "未命名助手" } ?: "暂无助手"}",
                            Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("切换 ▾")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        assistants.forEach { option -> DropdownMenuItem(text = { Text(option.name.ifBlank { "未命名助手" }) },
                            onClick = { chosenAssistantId = option.id; menu = false }) }
                    }
                }
                Text("选择这个助手的聊天窗口", style = MaterialTheme.typography.bodySmall)
                val visibleWindows = windows.filter { it.assistantId == assistantId }
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("wake-window-list"), state = scroll,
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    items(visibleWindows, key = { it.id.toString() }) { window ->
                        TextButton(onClick = {
                            val owner = assistant ?: return@TextButton
                            if (window.assistantId == owner.id) onSelect(owner.id.toString() to owner.name.ifBlank { "未命名助手" }, window)
                        }, modifier = Modifier.fillMaxWidth()) {
                            Text(window.title.ifBlank { "未命名窗口" }, Modifier.fillMaxWidth(),
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (loading) item { Text("正在读取…", Modifier.padding(8.dp)) }
                    else if (visibleWindows.isEmpty() && error == null) item { Text("这个助手还没有可绑定的窗口") }
                    error?.let { problem -> item {
                        Text(problem, color = MaterialTheme.colorScheme.error)
                        TextButton(onClick = { scope.launch { page(next ?: 0) } }) { Text("重试") }
                    } }
                    next?.let { offset -> if (!loading && error == null) item {
                        TextButton(onClick = { scope.launch { page(offset) } }, modifier = Modifier.fillMaxWidth()) { Text("更多窗口") }
                    } }
                }
                TextButton(onClick = onDismiss) { Text("返回") }
            }
        }
    }
}
