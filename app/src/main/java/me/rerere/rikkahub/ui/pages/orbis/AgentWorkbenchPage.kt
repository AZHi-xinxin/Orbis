package me.rerere.rikkahub.ui.pages.orbis

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.ai.tools.local.withNativeToolSelection
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.agentwork.*
import me.rerere.rikkahub.service.ChatService
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable internal fun AgentWorkbenchPage(owner: String, close: () -> Unit) {
    val context = LocalContext.current
    val settings = koinInject<SettingsStore>()
    val live by settings.settingsFlow.collectAsStateWithLifecycle()
    val assistant = live.assistants.firstOrNull { it.id.toString() == owner }
    val chat = koinInject<ChatService>()
    val tasks = remember(owner) { agentTasks(context, owner) }
    val grants = remember(owner) { PhoneGrants(context, owner) }
    val change by tasks.changes.collectAsStateWithLifecycle()
    var entries by remember(owner) { mutableStateOf<List<AgentTask>>(emptyList()) }
    var allowed by remember(owner) { mutableStateOf(emptySet<String>()) }
    var catalog by remember(owner) { mutableStateOf<AgentCatalogReceipt?>(null) }
    var apps by remember(owner) { mutableStateOf<List<Pair<String,String>>>(emptyList()) }
    var showApps by remember { mutableStateOf(false) }
    var showFoldingManager by remember { mutableStateOf(false) }
    var phoneConsent by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    var tab by remember { mutableIntStateOf(0) }
    var connected by remember { mutableStateOf(PhoneControlService.instance != null) }
    val scope = rememberCoroutineScope()
    val agentEnabled = assistant?.localTools?.contains(LocalToolOption.AgentWork) == true
    val phoneEnabled = assistant?.localTools?.contains(LocalToolOption.PhoneControl) == true
    fun perform(block: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "操作未完成或记录已更新，请重新查看后再试。原记录保留。" }
            finally { busy = false }
        }
    }
    fun toggle(option: LocalToolOption, enabled: Boolean) = perform {
        settings.update { it.withNativeToolSelection(Uuid.parse(owner), option, enabled) }
    }
    fun selectApps(packages: Set<String>, selected: Boolean) = perform {
        allowed = withContext(Dispatchers.IO) { grants.updateSelection(packages, selected) }
    }
    LaunchedEffect(owner, change) {
        try {
            withContext(Dispatchers.IO) { tasks.list() to grants.read() }.let { entries = it.first; allowed = it.second }
            catalog = catalogPrefs(context).getString(owner, null)?.let { Json.decodeFromString<AgentCatalogReceipt>(it) }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "任务或目录暂时无法读取；请保留原数据。" }
    }
    // While this visible page is open, refresh the connection indicator on return from system settings.
    LaunchedEffect(owner) { while (true) { connected = PhoneControlService.instance != null; delay(1000) } }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        OrbisFullScreenDialogBars()
        OrbisInterfaceTheme {
        val colors = OrbisTheme.colors
        OrbisPageSurface {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("任务与能力", style = MaterialTheme.typography.titleLarge, color = colors.ink)
                        Text(assistant?.name ?: "当前助手不可用", style = MaterialTheme.typography.labelMedium, color = colors.mutedInk)
                    }
                    TextButton(onClick = close) { Text("返回") }
                }
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("工具与诊断", "任务卡", "手机操作", "Shizuku", "Root").forEachIndexed { index, title ->
                        FilterChip(tab == index, { tab = index }, label = { Text(title) }, modifier = Modifier.testTag("agent-tab-$index"))
                    }
                }
                error?.let { Text(it, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.error) }
                notice?.let { Text(it, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = colors.mutedInk) }
                LazyColumn(Modifier.fillMaxSize().testTag("agent-workbench"), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (tab == 0) {
                        item { AgentSwitch("允许工具发现与任务卡", "AI 可按用途查找工具、排查故障并建立多步任务卡，不会自动打开其他权限。",
                            agentEnabled, !busy && assistant != null) { toggle(LocalToolOption.AgentWork,it) } }
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                AgentSwitch(
                                    "低频工具按需折叠（省 Token）",
                                    "把不常用的工具先收进目录，需要时由 AI 按需展开，大幅降低每轮对话开销。",
                                    assistant?.orbisDeferredToolsEnabled == true,
                                    !busy && assistant != null,
                                ) { enabled ->
                                    perform {
                                        settings.update { current ->
                                            orbisSettingsWithDeferredToolsEnabled(current, owner, enabled)
                                        }
                                    }
                                }
                                if (assistant != null) {
                                    OutlinedButton(
                                        enabled = !busy,
                                        onClick = { showFoldingManager = true },
                                        modifier = Modifier.testTag("agent-open-folding-manager"),
                                    ) {
                                        val compactTag = if (assistant.orbisToolFolding.compactDirectDescriptions) " · 全部精简已开" else ""
                                        Text("自定义折叠与精简列表$compactTag")
                                    }
                                }
                            }
                        }
                        item { SelfCheckCard(owner, LocalToolOption.SelfCheck in assistant?.localTools.orEmpty(),
                            { toggle(LocalToolOption.SelfCheck,it) }) }
                        item {
                            Text("最近一次生成准备的工具目录", style = MaterialTheme.typography.titleMedium)
                            Text(catalog?.let { "${it.names.size} 项 · ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date(it.at))}。${it.scope}。" }
                                ?: "尚无目录记录，聊一轮后会自动记在这里。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            if ((catalog?.names?.size ?: 0) > 128) Text("目录超过 128 项，部分服务商可能拒绝且消耗较多 Token，建议开启上方「低频工具按需折叠」。", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            OutlinedTextField(filter,{ filter = it.take(80) },label = { Text("筛选工具名") },modifier = Modifier.fillMaxWidth())
                        }
                        items(catalog?.names.orEmpty().filter { it.contains(filter,true) }.take(300)) { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                    if (tab == 1) {
                        item {
                            OrbisCollapsibleHint(
                                summary = "多步任务卡由 AI 维护进度，实际工具结果由 Orbis 如实记账。",
                                detail = "多步任务由 AI 建卡；标题、步骤和完成声明由 AI 填写，实际工具回执由 Orbis 记录。关闭应用后卡片保留，不会自动重放任务。",
                            )
                        }
                        if (!agentEnabled) item { Text("先在“工具与诊断”开启任务卡；已有记录仍可查看。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk) }
                        if (entries.isEmpty()) item { Text("还没有任务卡。开启后可以在聊天里让 AI 先建卡再逐步推进。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk) }
                        items(entries.sortedByDescending { it.updatedAt }, key = { it.id }) { task ->
                            AgentTaskCard(task, busy) { action -> perform {
                                withContext(Dispatchers.IO) { tasks.control(task.id,task.revision,action) }
                                if (action != "resume") chat.stopGeneration(Uuid.parse(task.conversation), stopGatewayWait = true)
                                notice = if (action == "resume") "已恢复任务记录，回原聊天发「继续」即可接着做。"
                                    else "已${if (action == "pause") "暂停" else "取消"}并停止该聊天；已执行的外部动作无法撤回。"
                            } }
                        }
                    }
                    if (tab == 4) {
                        item { RootCard(LocalToolOption.Root in assistant?.localTools.orEmpty(),
                            !busy && assistant != null) { toggle(LocalToolOption.Root, it) } }
                    }
                    if (tab == 3) {
                        item { ShizukuCard(LocalToolOption.Shizuku in assistant?.localTools.orEmpty(),
                            !busy && assistant != null) { toggle(LocalToolOption.Shizuku, it) } }
                    }
                    if (tab == 2) {
                        item { AgentSwitch("允许当前助手操作手机", "仅限你勾选的应用，随时可关闭，不影响其他助手。",
                            phoneEnabled, !busy && assistant != null) { if (it) phoneConsent = true else toggle(LocalToolOption.PhoneControl,false) } }
                        item { Text(if (connected) "系统通道：已连接" else "系统通道：尚未连接", style = MaterialTheme.typography.titleMedium)
                            Text("需同时开启系统无障碍、当前助手开关并勾选允许的应用。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) { Text("前往系统无障碍设置") } }
                        item { Text("允许的应用（${allowed.size}）", style = MaterialTheme.typography.titleMedium)
                            Text("只勾选你放心交给这位 AI 操作的应用。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            OutlinedButton(enabled = !busy, onClick = { perform {
                                apps = withContext(Dispatchers.IO) { context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),0)
                                    .map { it.activityInfo.packageName to it.loadLabel(context.packageManager).toString() }
                                    .distinctBy { it.first }.filter { PhoneControlPolicy.allowedPackage(it.first,context.packageName) }.sortedBy { it.second } }
                                showApps = true
                            } }) { Text("选择应用") }
                        }
                        items(allowed.sorted()) { pkg -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(pkg,Modifier.weight(1f),style = MaterialTheme.typography.bodySmall)
                            TextButton(enabled = !busy,onClick = { selectApps(setOf(pkg), false) }) { Text("移除") }
                        } }
                        item {
                            OrbisCollapsibleHint(
                                summary = "建议先用计算器等简单应用试用，锁屏与密码页不支持。",
                                detail = "先用计算器等简单应用验证。页面变化或票据过期时，AI 需要重新读屏；系统接受点击不代表目标已完成。锁屏、密码、系统授权页面不支持。",
                            )
                        }
                    }
                }
            }
        }
        }
        OrbisGlobalDialogFloatingChatOverlay(ownerAssistantId = owner)
    }
    if (phoneConsent) AlertDialog(onDismissRequest = { phoneConsent = false }, title = { Text("允许这位助手操作手机？") },
        text = { Text("开启并选择应用、完成系统授权后，AI可按需读取这些应用的界面并执行点击、输入、滚动。读到的内容会交给你配置的模型服务；执行沿用你的工具确认设置。不会持续记录屏幕，你可以随时关闭。") },
        confirmButton = { TextButton(onClick = { phoneConsent = false; toggle(LocalToolOption.PhoneControl,true) }) { Text("了解并开启") } },
        dismissButton = { TextButton(onClick = { phoneConsent = false }) { Text("取消") } })
    if (showFoldingManager && assistant != null) {
        OrbisToolFoldingManagerDialog(
            assistant = assistant,
            settings = live,
            busy = busy,
            onSave = { nextEnabled, nextConfig ->
                perform {
                    settings.update { current ->
                        orbisSettingsWithToolFolding(current, owner, nextEnabled, nextConfig)
                    }
                }
            },
            onDismiss = { showFoldingManager = false },
        )
    }
    if (showApps) PhoneAppSelectionDialog(
        apps = apps, allowed = allowed, busy = busy, error = error,
        select = ::selectApps, close = { showApps = false },
    )
}

@Composable private fun AgentSwitch(title: String, hint: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    val colors = OrbisTheme.colors
    Surface(
        Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        color = colors.panel,
        contentColor = colors.ink,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.border.copy(alpha = 0.65f)),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked, change, enabled = enabled)
            }
            Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
    }
}
@Composable internal fun AgentTaskCard(task: AgentTask, busy: Boolean, control: (String) -> Unit) {
    val labels = mapOf("active" to "待推进", "waiting" to "等待条件", "blocked" to "遇到阻碍", "paused" to "已暂停", "completed" to "AI报告完成", "cancelled" to "已取消")
    Card(Modifier.fillMaxWidth().testTag("agent-task-${task.id}")) { Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(task.title,style = MaterialTheme.typography.titleMedium)
        Text(labels[task.state].orEmpty(),style = MaterialTheme.typography.labelLarge)
        task.steps.forEachIndexed { i, step -> Text("${i+1}. ${when(step.state) { "done" -> "✓"; "running" -> "进行中 ·"; else -> "待做 ·" }} ${step.title}", style = MaterialTheme.typography.bodyMedium) }
        if(task.summary.isNotBlank()) Text(task.summary,style = MaterialTheme.typography.bodySmall)
        Text("宿主工具记录 ${task.receipts.size} 条（最多保留100条）",style = MaterialTheme.typography.labelMedium)
        task.receipts.takeLast(5).forEach { Text("${it.tool} · ${when(it.state) { "returned" -> "已返回，请核对结果"; "failed" -> "返回失败"; else -> "结果未确认，请勿重放" }}",style = MaterialTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if(task.state in setOf("active","waiting","blocked")) TextButton(enabled = !busy,onClick = { control("pause") }) { Text("暂停") }
            if(task.state == "paused") TextButton(enabled = !busy,onClick = { control("resume") }) { Text("恢复记录") }
            if(task.state in AgentTaskStore.openStates) TextButton(enabled = !busy,onClick = { control("cancel") }) { Text("取消任务") }
        }
    } }
}
