package me.rerere.rikkahub.ui.pages.backup.tabs

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.datastore.WebDavConfig
import me.rerere.rikkahub.data.sync.importer.ArchiveCapacity
import me.rerere.rikkahub.data.sync.importer.ChatboxPartialImportException
import me.rerere.rikkahub.data.sync.importer.RikkaChatArchive
import me.rerere.rikkahub.data.sync.importer.RikkaPartialImportException
import me.rerere.rikkahub.ui.pages.backup.BackupVM
import me.rerere.rikkahub.ui.pages.orbis.OrbisHelpQuestionButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisOpaqueSectionCard
import me.rerere.rikkahub.ui.pages.orbis.OrbisQaEntry
import me.rerere.rikkahub.ui.pages.orbis.OrbisQaHelpDialog
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonBorder
import me.rerere.rikkahub.ui.pages.orbis.orbisTonalButtonColors
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

@Composable
fun ImportExportTab(vm: BackupVM, onShowRestartDialog: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val colors = OrbisTheme.colors
    val items by vm.localBackupItems.collectAsStateWithLifecycle()
    val deepSeekState by vm.deepSeekImport.state.collectAsStateWithLifecycle()
    val operitState by vm.operitImport.state.collectAsStateWithLifecycle()
    val kelivoState by vm.kelivoImport.state.collectAsStateWithLifecycle()
    val polarisState by vm.polarisImport.state.collectAsStateWithLifecycle()
    val claudeState by vm.claudeImport.state.collectAsStateWithLifecycle()
    val chatGptState by vm.chatGptImport.state.collectAsStateWithLifecycle()
    val universalState by vm.universalImport.state.collectAsStateWithLifecycle()
    var universalGuide by remember { mutableStateOf(false) }
    var activeQa by remember { mutableStateOf<Pair<String, List<OrbisQaEntry>>?>(null) }

    val openUniversal = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.universalImport.preview(uri)
    }
    val rikkaState by vm.rikkaImportState.collectAsStateWithLifecycle()
    val openChatGpt = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.chatGptImport.preview(uri)
    }
    val openClaude = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.claudeImport.preview(uri)
    }
    val openPolaris = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.polarisImport.preview(uri)
    }
    val openKelivo = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.kelivoImport.preview(uri)
    }
    val openOperit = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.operitImport.preview(uri)
    }
    val openDeepSeek = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) vm.deepSeekImport.preview(uri)
    }
    var localBusy by remember { mutableStateOf(false) }
    val busy = localBusy || rikkaState.busy
    var action by remember { mutableStateOf("rikka") }
    var confirm by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<String?>(null) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selectedAction = action
        if (uri != null) scope.launch {
            localBusy = true
            try {
                val summary = if (selectedAction == "rikka") {
                    vm.importRikkaChats(uri)
                    ""
                } else withContext(Dispatchers.IO) {
                    val temp = File.createTempFile("orbis-import-", ".zip", context.cacheDir)
                    try {
                        requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                            val coroutine = currentCoroutineContext()
                            temp.outputStream().use { output ->
                                RikkaChatArchive.copyLimited(
                                    input,
                                    output,
                                    RikkaChatArchive.MAX_ARCHIVE_BYTES,
                                    { coroutine.ensureActive() },
                                    { count -> ArchiveCapacity.requireSpace(context.cacheDir.usableSpace, count.toLong()) },
                                )
                            }
                        }
                        when (selectedAction) {
                            "chatbox" -> vm.restoreFromChatBox(temp).let { "已导入 ${it.importedConversations} 个 ChatBox 聊天；跳过 ${it.skippedExistingConversations} 个已有窗口。" }
                            else -> { vm.restoreFromLocalFile(temp); "本地恢复已就绪，重启后生效。" }
                        }
                    } finally {
                        temp.delete()
                    }
                }
                if (selectedAction == "local") onShowRestartDialog() else if (selectedAction != "rikka") result = summary
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = if (e is RikkaPartialImportException || e is ChatboxPartialImportException) e.message
                else "导入未完成：${ArchiveCapacity.publicError(e)}"
            } finally {
                localBusy = false
            }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            localBusy = true
            try {
                vm.exportToDocument(uri)
                result = "本地备份已保存并校验完成。备份里包含模型连接配置，请自己收好，不要发给别人。"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                result = "导出没成功：${ArchiveCapacity.publicError(e)}。请换个有权限的文件夹试试，现有聊天没受影响。"
            } finally {
                localBusy = false
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            OrbisOpaqueSectionCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("把对话带进来，把这个家留好", color = colors.ink, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                        Text("从别家导入聊天只会「新增」，不会覆盖你现在的聊天；最下面的「恢复 Orbis 备份」才是整机替换。", color = colors.mutedInk, fontSize = 12.sp, lineHeight = 18.sp)
                    }
                    OrbisHelpQuestionButton(
                        contentDescription = "查看导入导出说明",
                        onClick = {
                            activeQa = "导入与备份 · 一句话看懂" to listOf(
                                OrbisQaEntry(
                                    "从别家 App 导入聊天，会覆盖我现在的记录吗？",
                                    "完全不会！所有导入入口（ChatGPT / Claude / DeepSeek / RikkaHub / Kelivo / Operit / 北极星 / 通用 JSON）都只会在新窗口里「追加」聊天，绝不覆盖你现有对话，也不会改动你的模型密钥和设置。",
                                ),
                                OrbisQaEntry(
                                    "为什么导入完照片/附件没一起进来？",
                                    "各家导出格式不同，大多只保留聊天正文、思考过程和时间，图片/附件会留下文字占位说明（RikkaHub 勾选附件导出的包会一并带入图片）。建议原厂导出包也自己留存一份。",
                                ),
                                OrbisQaEntry(
                                    "「导出 / 恢复 Orbis 备份」是干嘛的？",
                                    "那是把你整个 Orbis 打包存成一个 .zip 文件（换手机或大更新前最实用）。恢复时会替换手机里现有的数据，所以恢复前记得先导出一份最新备份兜底！",
                                ),
                            )
                        },
                    )
                }
            }
        }
        if (busy) {
            item {
                OrbisOpaqueSectionCard {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text("正在处理，请稍等一会儿…", fontSize = 12.sp, color = colors.mutedInk)
                }
            }
        }
        rikkaState.receipt?.let { receipt ->
            item {
                OrbisOpaqueSectionCard {
                    Text("RikkaHub 导入回执", fontWeight = FontWeight.Bold)
                    Text(receipt.summary(), fontSize = 12.sp, color = colors.mutedInk)
                    if (!rikkaState.busy) {
                        OutlinedButton(
                            colors = orbisTonalButtonColors(),
                            border = orbisTonalButtonBorder(enabled = true),
                            onClick = { scope.launch { vm.dismissRikkaImportReceipt() } },
                        ) { Text("知道了") }
                    }
                }
            }
        }
        if (rikkaState.storageWarning) {
            item {
                OrbisOpaqueSectionCard {
                    Text("导入回执记录没存上，不过已经导进来的聊天都完好保留；再选一次原包会自动跳过已有窗口。", fontSize = 12.sp, color = colors.mutedInk)
                }
            }
        }
        item {
            OrbisOpaqueSectionCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("通用聊天记录", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    OrbisHelpQuestionButton("查看通用聊天记录说明", onClick = {
                        activeQa = "通用聊天记录导入" to listOf(
                            OrbisQaEntry("什么情况用这个？", "如果你用的聊天软件不在下面列表里，可以点「格式说明与转换提示词」，把提示词发给 AI 让它帮你转成 Orbis 通用 JSON，再选文件预览导入。"),
                            OrbisQaEntry("会覆盖现有聊天吗？", "不会，只追加你勾选的窗口。"),
                        )
                    })
                }
                Text("把其他软件的记录转成通用 JSON 后，先预览再挑会话导入。", fontSize = 12.sp, color = colors.mutedInk, lineHeight = 18.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedButton(
                        enabled = !busy && !universalState.busy,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !busy && !universalState.busy),
                        onClick = { openUniversal.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                    ) { Text("选择通用 JSON") }
                    OutlinedButton(
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = true),
                        onClick = { universalGuide = true },
                    ) { Text("格式说明与转换提示词") }
                }
            }
        }
        item {
            BackupImportCard(
                title = "DeepSeek 官方聊天记录",
                summary = "选择 DeepSeek 官方导出的 ZIP，保留正文、思考与时间。",
                enabled = !busy && !deepSeekState.busy,
                button = "选择 DeepSeek 导出包",
                onHelp = {
                    activeQa = "DeepSeek 官方导出包" to listOf(
                        OrbisQaEntry("怎么选文件？", "直接在 DeepSeek 官网/App 导出数据得到 ZIP 包，这里选中后先预览再勾想导入的窗口和分支。"),
                        OrbisQaEntry("会影响现有聊天和配置吗？", "不会，只新增聊天窗口，不改动你的设置。"),
                    )
                },
                onClick = { openDeepSeek.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
            )
        }
        item {
            BackupImportCard(
                title = "ChatGPT 聊天记录",
                summary = "选择官方导出解压后的 conversations.json（分片文件可逐个选）。",
                enabled = !busy && !chatGptState.busy,
                button = "选择 ChatGPT JSON",
                onHelp = {
                    activeQa = "ChatGPT 导出文件" to listOf(
                        OrbisQaEntry("选哪个文件？", "把 ChatGPT 发给你的导出压缩包解压，选择里面的 conversations.json（如果有 conversations-001.json 这种分片就逐个导入）。"),
                        OrbisQaEntry("分支和图片怎么处理？", "先预览挑想留的对话分支（每个分支会另建窗口）；工具调用转成文字保留，图片等媒体只留占位说明，不会改你的系统设置。"),
                    )
                },
                onClick = { openChatGpt.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
            )
        }
        item {
            BackupImportCard(
                title = "Claude 聊天记录",
                summary = "选择 Claude 导出的 conversations.json，思考过程会单独折叠保留。",
                enabled = !busy && !claudeState.busy,
                button = "选择 Claude JSON",
                onHelp = {
                    activeQa = "Claude 导出文件" to listOf(
                        OrbisQaEntry("怎么导入？", "选 Claude 导出的 conversations.json，预览后勾选要留下的对话；重复导入相同内容会自动跳过。"),
                        OrbisQaEntry("会导入账号或设置吗？", "不会，只导入聊天正文与思考过程，附件保留文字引用。"),
                    )
                },
                onClick = { openClaude.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
            )
        }
        item {
            BackupImportCard(
                title = "RikkaHub 聊天记录",
                summary = "选择 RikkaHub 导出的本地 ZIP，支持带图、正文与分支一并迁入。",
                enabled = !busy,
                button = "选择 RikkaHub 备份",
                onHelp = {
                    activeQa = "RikkaHub 备份迁移" to listOf(
                        OrbisQaEntry("导出时怎么勾选最好？", "在 RikkaHub 导出本地 ZIP 时勾上「聊天记录」，想把图片一起带过来记得顺手勾上「附件」。"),
                        OrbisQaEntry("会覆盖我现在的助手和密钥吗？", "不会！只把聊天追加到当前身份下，不改模型配置，重复导入会自动跳过已有窗口。"),
                    )
                },
                onClick = { confirm = "rikka" },
            )
        }
        item {
            BackupImportCard(
                title = "Kelivo 聊天记录",
                summary = "选择 Kelivo 安卓 v2/v3 导出的 ZIP 备份，只导聊天不改配置。",
                enabled = !busy && !kelivoState.busy,
                button = "选择 Kelivo 备份",
                onHelp = {
                    activeQa = "Kelivo 备份导入" to listOf(
                        OrbisQaEntry("支持哪些包？", "支持包含 SQLite v3 聊天数据库的 Kelivo 安卓 v2/v3 ZIP 备份，先预览再导入，重复窗口自动跳过。"),
                        OrbisQaEntry("原备份要注意什么？", "Kelivo 原备份里可能含你的 API 密钥，Orbis 不会读取它，但原文件请自己私密保管。"),
                    )
                },
                onClick = { openKelivo.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
            )
        }
        item {
            BackupImportCard(
                title = "Operit 聊天记录",
                summary = "选择 Operit 导出的聊天 JSON，先预览再挑会话追加。",
                enabled = !busy && !operitState.busy,
                button = "选择 Operit JSON",
                onHelp = {
                    activeQa = "Operit 聊天导入" to listOf(
                        OrbisQaEntry("支持新旧版本吗？", "支持新旧版 Operit 聊天 JSON，只追加当前选中的回答，不导入模型配置、人格或权限。"),
                    )
                },
                onClick = { openOperit.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
            )
        }
        item {
            BackupImportCard(
                title = "北极星聊天记录",
                summary = "选择北极星导出的 ZIP，按原顺序导入聊天与思考过程。",
                enabled = !busy && !polarisState.busy,
                button = "选择北极星备份",
                onHelp = {
                    activeQa = "北极星聊天导入" to listOf(
                        OrbisQaEntry("导入哪些内容？", "只导入聊天和思考过程，重复窗口自动跳过；图片留文字说明，不改动模型或密钥配置。"),
                    )
                },
                onClick = { openPolaris.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) },
            )
        }
        item {
            BackupImportCard(
                title = "ChatBox 兼容导入",
                summary = "导入 ChatBox Backup v2 备份包。",
                enabled = !busy,
                button = "选择 ChatBox 备份",
                onHelp = {
                    activeQa = "ChatBox 兼容导入" to listOf(
                        OrbisQaEntry("有什么要注意的？", "ChatBox Backup v2 可能附带模型映射与会话系统提示词，请只导入自己的备份。"),
                    )
                },
                onClick = { confirm = "chatbox" },
            )
        }
        item {
            OrbisOpaqueSectionCard {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("导出 Orbis 本地备份", fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    OrbisHelpQuestionButton("查看本地导出说明", onClick = {
                        activeQa = "导出 Orbis 本地备份" to listOf(
                            OrbisQaEntry("会导出哪些东西？", "模型连接配置始终包含；勾上「聊天记录」会存全部对话，勾上「附件、角色小部件…」会把图片、字体、技能、课表、颜文字和角色素材一起打进同一个 ZIP 文件。"),
                            OrbisQaEntry("哪些东西不会打进去？", "桌面小部件绑定、设备授权、围栏和私密陪伴凭据不在这个文件里；因为内含模型连接配置，导出的 ZIP 请自己私密保管。"),
                        )
                    })
                }
                Text("把整个 Orbis 打包存成一个 .zip 文件，换手机前存一份最稳。", fontSize = 12.sp, color = colors.mutedInk)
                WebDavConfig.BackupItem.entries.forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = item in items, enabled = !busy, onCheckedChange = { checked ->
                            vm.updateLocalBackupItems(if (checked) items + item else items - item)
                        })
                        Text(
                            if (item == WebDavConfig.BackupItem.DATABASE) "聊天记录" else "附件、角色小部件、字体、技能、课表与颜文字",
                            fontSize = 13.sp,
                        )
                    }
                }
                OutlinedButton(
                    enabled = !busy,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busy),
                    onClick = {
                        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
                        save.launch("orbis_backup_$stamp.zip")
                    },
                ) { Text("保存到本地文件") }
            }
        }
        item {
            BackupImportCard(
                title = "恢复 Orbis 备份",
                summary = "用之前导出的 Orbis 备份 .zip 整机恢复（会替换现有数据，先备份再点）。",
                enabled = !busy,
                button = "选择要恢复的 Orbis 备份",
                onHelp = {
                    activeQa = "恢复 Orbis 本地备份" to listOf(
                        OrbisQaEntry("跟上面的导入聊天有啥区别？", "这里是整机「替换」恢复，会把连接设置和上面勾选的聊天/素材还原成备份里的样子；如果要合并 RikkaHub 聊天，请点上面的「RikkaHub 聊天记录」。"),
                        OrbisQaEntry("恢复后桌面小部件还在吗？", "小部件素材会按原助手还原回来，只需要在手机桌面重新添加一次绑定即可。"),
                    )
                },
                onClick = { confirm = "local" },
            )
        }
    }

    activeQa?.let { (title, qaItems) ->
        OrbisQaHelpDialog(title = title, items = qaItems, onDismiss = { activeQa = null })
    }
    confirm?.let { kind ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(if (kind == "local") "确认恢复并替换" else "确认导入聊天") },
            text = {
                Text(
                    when (kind) {
                        "rikka" -> "只把聊天追加到当前身份，不改动你的模型、密钥或现有聊天；重复窗口会自动跳过。"
                        "chatbox" -> "按 ChatBox 兼容规则导入（可能带入会话系统提示词），请确认选择自己的备份。"
                        else -> "这会替换你当前的连接设置与勾选数据（建议先导出当前备份兜底）。要合并 RikkaHub 聊天请点取消并用上面的 RikkaHub 入口。"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    action = kind
                    confirm = null
                    open.launch(arrayOf("application/zip", "application/octet-stream"))
                }) { Text("选择文件") }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
    if (universalGuide) UniversalImportGuideDialog { universalGuide = false }
    DeepSeekImportDialogs(vm.universalImport, universalState)
    DeepSeekImportDialogs(vm.deepSeekImport, deepSeekState)
    DeepSeekImportDialogs(vm.operitImport, operitState)
    DeepSeekImportDialogs(vm.kelivoImport, kelivoState)
    DeepSeekImportDialogs(vm.polarisImport, polarisState)
    DeepSeekImportDialogs(vm.claudeImport, claudeState)
    DeepSeekImportDialogs(vm.chatGptImport, chatGptState)
    result?.let { message ->
        AlertDialog(
            onDismissRequest = { result = null },
            title = { Text("处理结果") },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { result = null }) { Text("知道了") } },
        )
    }
}

@Composable
private fun BackupImportCard(
    title: String,
    summary: String,
    enabled: Boolean,
    button: String,
    onHelp: () -> Unit,
    onClick: () -> Unit,
) {
    val colors = OrbisTheme.colors
    OrbisOpaqueSectionCard {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 16.sp, modifier = Modifier.weight(1f))
            OrbisHelpQuestionButton("查看${title}说明", onClick = onHelp)
        }
        Text(summary, fontSize = 12.sp, lineHeight = 18.sp, color = colors.mutedInk)
        OutlinedButton(
            enabled = enabled,
            colors = orbisTonalButtonColors(),
            border = orbisTonalButtonBorder(enabled = enabled),
            onClick = onClick,
        ) { Text(button) }
    }
}
