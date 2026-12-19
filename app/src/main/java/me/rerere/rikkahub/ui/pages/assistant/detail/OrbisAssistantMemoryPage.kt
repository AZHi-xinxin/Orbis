package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryMode
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRepository
import me.rerere.rikkahub.data.orbis.memory.OrbisMemoryStats
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisMemoryAtlasPage
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsScaffold
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsTopBar
import org.koin.compose.koinInject

/** Human resource controls only. This page never subscribes to a body/summary/version stream. */
@Composable
internal fun OrbisAssistantMemoryPage(id: String) {
    val context = LocalContext.current
    val store = koinInject<SettingsStore>()
    val settings by store.settingsFlow.collectAsStateWithLifecycle()
    val assistant = settings.assistants.firstOrNull { it.id.toString() == id }
    val database = koinInject<AppDatabase>()
    val repository = remember(database) { OrbisMemoryRepository(database) }
    val scope = rememberCoroutineScope()
    var stats by remember(id) { mutableStateOf<OrbisMemoryStats?>(null) }
    var notice by remember(id) { mutableStateOf<String?>(null) }
    var saving by remember(id) { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var exportPending by rememberSaveable { mutableStateOf<String?>(null) }
    var exportStarted by rememberSaveable { mutableStateOf(false) }
    var showAtlas by rememberSaveable(id) { mutableStateOf(false) }
    LaunchedEffect(id, assistant?.id, repository) {
        stats = null
        if (assistant == null) return@LaunchedEffect
        try { repository.observeStats(id).collect { stats = it } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { notice = "记忆数量暂未读完，未将其当作空库。" }
    }
    LaunchedEffect(Unit) {
        if (exportStarted) {
            notice = "上次导出可能中断，请检查目标文件；未确认完整前不要当作备份。"
            exportStarted = false
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val owner = exportPending.also { exportPending = null }
        if (uri != null && (owner != id || store.settingsFlow.value.assistants.none { it.id.toString() == owner })) {
            notice = "AI 归属已变化，未导出；所选位置可能留下空文件。"
        } else if (uri != null && owner != null) scope.launch {
            exporting = true; exportStarted = true
            var finished = false
            try {
                withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openOutputStream(uri, "wt")).use { output ->
                        repository.export(owner, output)
                    }
                }
                notice = "已导出保全文件，原记忆未修改。"
                finished = true
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                notice = "导出未完成，目标文件可能不完整；原记忆未修改，请重新导出。"
                finished = true
            } finally { exporting = false; if (finished) exportStarted = false }
        }
    }
    fun update(mode: OrbisMemoryMode? = null, autoInject: Boolean? = null, semantic: Boolean? = null,
        shared: Boolean? = null, history: Boolean? = null, acrossAssistants: Boolean? = null) {
        if (saving || assistant == null) return
        saving = true
        scope.launch {
            try {
                withContext(NonCancellable) {
                    store.update { latest ->
                        check(!latest.init && latest.assistants.any { it.id.toString() == id })
                        latest.copy(assistants = latest.assistants.map { target ->
                            if (target.id.toString() == id) target.copy(
                                orbisMemoryMode = mode ?: target.orbisMemoryMode,
                                orbisMemoryAutoInject = autoInject ?: target.orbisMemoryAutoInject,
                                orbisSemanticRecall = semantic ?: target.orbisSemanticRecall,
                                orbisSharedMemory = shared ?: target.orbisSharedMemory,
                                enableRecentChatsReference = history ?: target.enableRecentChatsReference,
                                orbisHistoryAcrossAssistants = acrossAssistants ?: target.orbisHistoryAcrossAssistants,
                            ) else target
                        })
                    }
                }
                notice = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notice = "设置尚未确认保存成功，请重试；记忆内容未改动。" }
            finally { saving = false }
        }
    }
    if (showAtlas) {
        OrbisMemoryAtlasPage(assistantIdOverride = id, onNavigateBack = { showAtlas = false })
        return
    }
    OrbisSettingsScaffold(topBar = {
        OrbisSettingsTopBar(title = { Text("本机助手记忆") }, navigationIcon = { BackButton() },
            subtitle = { Text(if (assistant?.orbisSharedMemory == true) "已开启跨助手记忆" else "同一 AI 跨会话延续") })
    }) { padding ->
        me.rerere.rikkahub.ui.pages.orbis.OrbisSettingsBodyContainer(padding) {
        if (settings.init || assistant == null) {
            Text(if (settings.init) "正在读取 AI 配置…" else "此 AI 已不存在，未读取其他 AI 的记忆。",
                Modifier.padding(20.dp))
        } else Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            OrbisAssistantMemorySettingsContent(assistant.orbisMemoryMode, assistant.orbisMemoryAutoInject,
                stats, enabled = !saving, onMode = { update(mode = it) },
                onAutoInject = { update(autoInject = it) })
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("跨助手记忆", style = MaterialTheme.typography.titleSmall)
                    Text("连通同样开启此项的助手记忆库，AI 可查阅和维护彼此的记忆。保留原归属和版本，关闭后恢复隔离。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = assistant.orbisSharedMemory, enabled = !saving,
                    onCheckedChange = { update(shared = it) }, modifier = Modifier.testTag("local_memory_shared"))
            }
            if (assistant.orbisSharedMemory) {
                val linked = settings.assistants.filter { it.id != assistant.id && it.orbisSharedMemory }
                Text(if (linked.isEmpty()) "还没有其他助手开启；可到对方的本机助手记忆页开启。"
                    else "已连通：" + linked.joinToString("、") { it.name }, style = MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("参考历史聊天记录", style = MaterialTheme.typography.titleSmall)
                    Text("让 AI 按需搜索聊天并分页读原文；选择所有助手可跨助手查找。独立于记忆库连通开关。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = assistant.enableRecentChatsReference, enabled = !saving,
                    onCheckedChange = { update(history = it) },
                    modifier = Modifier.testTag("local_memory_history"))
            }
            if (assistant.enableRecentChatsReference) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = !assistant.orbisHistoryAcrossAssistants, enabled = !saving,
                        onClick = { update(acrossAssistants = false) }, label = { Text("仅此助手") })
                    FilterChip(selected = assistant.orbisHistoryAcrossAssistants, enabled = !saving,
                        onClick = { update(acrossAssistants = true) }, label = { Text("所有助手") })
                }
                Text(if (assistant.orbisHistoryAcrossAssistants)
                    "可搜索其他助手的普通聊天；咨询对话仍限本助手，私密工具内容不提供。读到聊天不代表获准对外发布。"
                    else "可查同一助手的其他窗口。", style = MaterialTheme.typography.bodySmall)
            }
            Text("三档都能按需查询；自动带入仍按所选档位运行。记忆内容由 AI 自己整理。",
                style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("按意思想起旧对话", style = MaterialTheme.typography.titleSmall)
                    Text("标准档、独立档自动找回相关压缩摘要，不用 AI 查工具。完全在本机处理；" +
                        "准备中或超时就正常回复，不等待。轻档和停止自动带入仍优先生效。",
                        style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = assistant.orbisSemanticRecall, enabled = !saving,
                    onCheckedChange = { update(semantic = it) }, modifier = Modifier.testTag("local_memory_semantic"))
            }
            Text("旧压缩记录会在后台逐步准备；每位助手先索引最近最多 8192 个短片段。" +
                "原记录不删不改。明确改为仅存档、暂停或删除的记录不参与；不会把摘要当作当年的逐字原话。",
                style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { showAtlas = true }, modifier = Modifier.testTag("local_memory_atlas")) { Text("记忆星图") }
                OutlinedButton(onClick = {
                    if (!exporting && exportPending == null) {
                        exportPending = id
                        export.launch("orbis-memory-backup.json")
                    }
                }, enabled = !exporting && exportPending == null, modifier = Modifier.testTag("local_memory_export")) {
                    Text(if (exporting) "正在导出…" else "导出保全")
                }
            }
            Text("导出文件包含此 AI 的完整记忆与保留版本，请妥善保存；这里只提供保全，不展示内容。",
                style = MaterialTheme.typography.bodySmall)
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        }
    }
}

@Composable
internal fun OrbisAssistantMemorySettingsContent(
    mode: OrbisMemoryMode,
    autoInject: Boolean,
    stats: OrbisMemoryStats?,
    enabled: Boolean = true,
    onMode: (OrbisMemoryMode) -> Unit,
    onAutoInject: (Boolean) -> Unit,
) {
    Text("AI 管理自己的随身便签", style = MaterialTheme.typography.titleMedium)
    Text("写、改、删、恢复、标签和浮现规则由 AI 决定。需要某条暂停时，请在对话中告诉 AI；这里不提供内容列表或审批。",
        style = MaterialTheme.typography.bodySmall)
    OrbisMemoryMode.entries.forEach { option ->
        val label = when (option) {
            OrbisMemoryMode.LIGHT -> "轻档"
            OrbisMemoryMode.STANDARD -> "标准档"
            OrbisMemoryMode.INDEPENDENT -> "独立档"
        }
        val explanation = when (option) {
            OrbisMemoryMode.LIGHT -> "已有 ST 等外置记忆：本机只保存和按需查询，零自动带入。"
            OrbisMemoryMode.STANDARD -> "常驻便签与相关旧摘要自动带入，条件与语义命中最多 900 token。"
            OrbisMemoryMode.INDEPENDENT -> "以本机为主：常驻、条件与相关旧摘要合计最多 2000 token。"
        }
        Row(Modifier.fillMaxWidth().testTag("local_memory_mode_${option.name.lowercase()}")
            .clickable(enabled = enabled) { onMode(option) }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            RadioButton(selected = mode == option, enabled = enabled, onClick = { onMode(option) })
            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                Text(label, style = MaterialTheme.typography.titleSmall)
                Text(explanation, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("停止自动带入", style = MaterialTheme.typography.titleSmall)
            Text("只停注入；不删除、不更改记忆，AI 仍可保存和查询。", style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = !autoInject, onCheckedChange = { onAutoInject(!it) }, enabled = enabled,
            modifier = Modifier.testTag("local_memory_stop_auto"))
    }
    Text(if (stats == null) "正在读取匿名数量…" else
        "本机 ${stats.total - stats.deleted} 条 · 已暂停 ${stats.paused} 条 · 软删保留 ${stats.deleted} 条",
        style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("local_memory_counts"))
    stats?.let {
        Text("已置顶 ${it.pinned} 条" + when {
            mode == OrbisMemoryMode.LIGHT -> "，当前档位不注入"
            !autoInject -> "，自动带入已停止"
            else -> " · 最多 7 条、350 token"
        }, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("local_memory_pinned_count"))
    }
    Text("切档只改变预算，不删除记忆、不替 AI 改规则。", style = MaterialTheme.typography.bodySmall)
}
