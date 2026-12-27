package me.rerere.rikkahub.ui.pages.orbis

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.cloudtools.cloudReadBounded
import me.rerere.rikkahub.data.orbis.integration.*

private const val NOTICE = "整理由外部模型完成。它没有原 AI 的上下文与记忆，无法保证完整还原第一视角的情感。对主体性要求高时请慎重考虑。模块一「自我定义」由原 AI 自己书写。搬迁后，可请原窗口的 AI 回看、修整或改写。"

@Composable
private fun MigrationField(label: String, value: String, secret: Boolean = false,
    enabled: Boolean = true, update: (String) -> Unit) {
    OutlinedTextField(value, update, Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true, enabled = enabled,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false,
            keyboardType = if (secret) KeyboardType.Password else KeyboardType.Text))
}

@Composable
private fun MigrationReport(status: MigrationStatus) {
    val headline = when (status.phase) {
        "reading" -> "正在读取来源"
        "running" -> "正在整理并写入 ST"
        "cancelled" -> "已停止，保留已写入的记忆"
        "failed" -> "本次处理已中断"
        else -> if (status.failed + status.unknown > 0) "处理结束，有条目待核对" else "处理完成"
    }
    Text(headline, style = MaterialTheme.typography.titleMedium)
    if (status.total > 0) {
        LinearProgressIndicator(progress = { (status.completed.toFloat() / status.total).coerceIn(0f, 1f) },
            modifier = Modifier.fillMaxWidth())
        Text("已处理 ${status.completed} / ${status.total} 批", style = MaterialTheme.typography.labelLarge)
    } else if (status.inProgress) LinearProgressIndicator(Modifier.fillMaxWidth())
    Text("写入 ${status.stored} 条  ·  跳过 ${status.skipped} 项")
    Text("失败 ${status.failed} 批  ·  待核对 ${status.unknown} 批")
    Text("每批可写入多条记忆。跳过包括重复项和已排除的来源。", style = MaterialTheme.typography.bodySmall)
    if (status.error.isNotBlank()) Text(status.error, color = MaterialTheme.colorScheme.error)
    if (status.unknown > 0) Text("待核对的条目请先在 ST 确认是否已存入。")
    if (status.inProgress) Text("关闭此页后 ST 继续处理。重新连接可查询进度。")
    else if (status.stored > 0) Text("回到 ST 星图刷新，即可查看新星点。")
    var count by remember(status.id) { mutableIntStateOf(10) }
    status.details.take(count).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (status.details.size > count) TextButton({ count += 20 }) { Text("展开更多记录") }
}

@Composable
private fun SessionSelection(preview: ChatPreview, selected: Set<Int>, enabled: Boolean,
    onChange: (Set<Int>) -> Unit) {
    Text("${preview.sourceType}　已选 ${selected.size} / ${preview.sessions.size} 个会话",
        style = MaterialTheme.typography.titleSmall)
    Row {
        TextButton({ onChange(preview.indices) }, enabled = enabled && preview.indices != selected) { Text("全选") }
        TextButton({ onChange(emptySet()) }, enabled = enabled && selected.isNotEmpty()) { Text("清空") }
    }
    OutlinedCard(Modifier.fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
            items(preview.sessions, key = { it.index }) { row ->
                val checked = row.index in selected
                Row(Modifier.fillMaxWidth().toggleable(checked, enabled, Role.Checkbox) {
                    onChange(if (it) selected + row.index else selected - row.index)
                }.heightIn(min = 52.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Checkbox(checked, onCheckedChange = null, enabled = enabled)
                    Text(row.title, Modifier.weight(1f), maxLines = 3, style = MaterialTheme.typography.bodyMedium)
                    Text("${row.messages} 条", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

/** Credentials and document handles live only in this composition. ST owns the ongoing job. */
@Composable
internal fun OrbisAtlasMigrationDialog(initialRoot: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()
    var root by remember { mutableStateOf(initialRoot) }
    var humanToken by remember { mutableStateOf("") }
    var client by remember { mutableStateOf<OrbisAtlasMigrationClient?>(null) }
    var options by remember { mutableStateOf<MigrationOptions?>(null) }
    var status by remember { mutableStateOf<MigrationStatus?>(null) }
    var reporting by remember { mutableStateOf(false) }
    var expectedId by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var library by remember { mutableStateOf(false) }
    var byDay by remember { mutableStateOf(false) }
    var kind by remember { mutableStateOf("file") }
    var format by remember { mutableStateOf("json") }
    var field by remember { mutableStateOf("content") }
    var fileName by remember { mutableStateOf("") }
    var file by remember { mutableStateOf<ByteArray?>(null) }
    var document by remember { mutableStateOf<Uri?>(null) }
    var readingFile by remember { mutableStateOf<Job?>(null) }
    var length by remember { mutableStateOf<Long?>(null) }
    var preview by remember { mutableStateOf<ChatPreview?>(null) }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    var sourceUrl by remember { mutableStateOf("") }
    var sourceKey by remember { mutableStateOf("") }
    var modelUrl by remember { mutableStateOf("") }
    var modelId by remember { mutableStateOf("") }
    var modelKey by remember { mutableStateOf("") }
    var drafts by remember(options) { mutableStateOf(options?.recommended ?: MigrationPrompts("", "")) }
    var confirmation by remember(options, library, kind, drafts) { mutableStateOf<MigrationInput?>(null) }

    fun action(work: suspend () -> Unit) {
        if (busy) return
        busy = true
        problem = null
        scope.launch {
            try { work() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem = (e as? MigrationProblem)?.message ?: "操作未确认，请检查连接和文件。" }
            finally { busy = false }
        }
    }

    fun clearPreview(consumed: Boolean = false) {
        val old = preview
        val owner = client
        preview = null
        selected = emptySet()
        if (!consumed && old != null && owner != null) scope.launch {
            try { owner.discard(old) }
            catch (_: MigrationProblem) { /* Unused previews also expire on ST. */ }
        }
    }

    fun source(value: String, consumed: Boolean = false) {
        clearPreview(consumed)
        document = null
        length = null
        kind = value
        field = "content"
        format = "json"
        fileName = ""
        file = null
        sourceKey = ""
        sourceUrl = ""
    }

    fun updateStatus(fresh: MigrationStatus) {
        if (expectedId != null && expectedId != fresh.id)
            throw MigrationProblem("尚未找到这批回执，请稍后查询。重新连接可查看 ST 最新一批。")
        if (status == null && expectedId == fresh.id) {
            source(kind, consumed = true)
            modelKey = ""
        }
        status = fresh
        if (!fresh.inProgress) expectedId = null
    }

    val session = client
    val setup = options
    val report = status
    val upload = if (library) null else setup?.chatPreview
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && setup != null) action {
            source("file")
            val (name, size, bytes) = withContext(Dispatchers.IO) {
                if (uri.scheme != "content") throw MigrationProblem("请从文件选择器选取文档。")
                val info = try {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                        null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            fun column(key: String) = cursor.getColumnIndex(key).takeIf { it >= 0 && !cursor.isNull(it) }
                            column(OpenableColumns.DISPLAY_NAME)?.let { cursor.getString(it) } to
                                column(OpenableColumns.SIZE)?.let { cursor.getLong(it) }?.takeIf { it > 0 }
                        } else null
                    }
                } catch (_: IllegalArgumentException) { null } // Provider omits document metadata.
                val name = info?.first ?: "已选文件"
                val size = info?.second
                if (upload != null) {
                    // Keep a mislabeled document selectable so the user can correct its format.
                    val limit = upload.formats.maxOf(upload::uploadLimit)
                    if (size != null && size > limit)
                        throw MigrationProblem("文件超过 ${uploadSize(limit)}，请拆分后再导入。")
                    return@withContext Triple(name, size, null)
                }
                val bytes = try {
                    resolver.openInputStream(uri)?.use { it.cloudReadBounded(setup.maxBytes) }
                } catch (_: IllegalArgumentException) {
                    throw MigrationProblem("文件超过 ${setup.maxBytes / 1024} KB，请分批导入。")
                }
                if (bytes == null || bytes.isEmpty()) throw MigrationProblem("文件为空，请重新选择。")
                Triple(name, bytes.size.toLong(), bytes)
            }
            document = if (upload != null) uri else null
            fileName = name
            length = size
            file = bytes
            format = upload?.inferFormat(name)
                ?: name.substringAfterLast('.', "").lowercase().takeIf { it in migrationLibraryFormats } ?: "txt"
        }
    }

    // Disconnects pause status polling. Reconnect by reading GET status, never by replaying a POST.
    LaunchedEffect(session, report?.id, report?.inProgress, busy, problem, reporting) {
        if (session != null && reporting && report?.inProgress == true && !busy && problem == null) {
            try {
                while (status?.inProgress == true) {
                    delay(1800)
                    updateStatus(session.status())
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { problem = "进度查询中断，可手动刷新。" }
        }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(reporting, session) { scroll.scrollTo(0) }
    val secure = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.SecureOn,
        dismissOnClickOutside = false, dismissOnBackPress = !busy)
    Dialog(onDismissRequest = onDismiss, properties = secure) {
        Surface(modifier = Modifier.padding(12.dp).widthIn(max = 560.dp).fillMaxWidth().fillMaxHeight(.95f),
            shape = MaterialTheme.shapes.extraLarge) {
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("导入/搬迁记忆", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onDismiss, enabled = !busy) { Text("关闭") }
                }
                HorizontalDivider()
                Column(Modifier.weight(1f).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (session == null || setup == null) {
                        Text("先确认要写入的 ST", style = MaterialTheme.typography.titleMedium)
                        Text("可从聊天中整理新记忆，或保留旧记忆原文，补上一句话、摘要和至少 5 个命中关键词。")
                        MigrationField("ST 网关地址", root, enabled = !busy) { root = it; humanToken = "" }
                        MigrationField("人类令牌", humanToken, secret = true, enabled = !busy) { humanToken = it }
                        Text("部署配置中的 STBRAIN_HUMAN_TOKEN，仅用于本次连接。连接后仅读取推荐提示词和上次进度。",
                            style = MaterialTheme.typography.bodySmall)
                        Card { Text(NOTICE, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium) }
                    } else if (reporting) {
                        Text(session.root, style = MaterialTheme.typography.bodySmall)
                        if (report != null) MigrationReport(report)
                        else Text("正在核对开始回执…")
                    } else {
                        Text("写入 ${session.root}", style = MaterialTheme.typography.bodySmall)
                        if (report != null && report.phase != "idle") TextButton({ reporting = true }, enabled = !busy) {
                            Text("查看上一批结果 · 已写入 ${report.stored} 条")
                        }
                        Text("01   选择来源", style = MaterialTheme.typography.titleMedium)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(!library, { if (library) { library = false; source("file") } }, { Text("导入聊天记录") }, enabled = !busy)
                            FilterChip(library, { if (!library) { library = true; source("file") } }, { Text("搬迁已有记忆") }, enabled = !busy)
                        }
                        if (library) {
                            Text("支持 Ombre（OB）和其他记忆库的导出文件。旧记忆保留原文，模型补充分类和检索信息。")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                mapOf("file" to "导出文件", "ombre_password" to "Ombre 登录", "url" to "导出链接", "ombre" to "Ombre 会话")
                                    .forEach { (k, title) -> FilterChip(kind == k, { if (kind != k) source(k) }, { Text(title) }, enabled = !busy) }
                            }
                        } else {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FilterChip(!byDay, { byDay = false }, { Text("按事件") }, enabled = !busy)
                                FilterChip(byDay, { byDay = true }, { Text("按天") }, enabled = !busy)
                            }
                            Text(if (byDay) "按手机时区分组，缺少时间的消息归入「日期未注明」。" else "由模型按话题和事件分段。",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        if (kind == "file") {
                            OutlinedButton({ picker.launch(arrayOf("*/*")) }, enabled = !busy) {
                                Text(if (file == null && document == null) "选择文件" else "重新选择文件")
                            }
                            if (fileName.isNotBlank()) Text(fileName + (length?.let { " · ${(it + 1023) / 1024} KB" } ?: ""))
                            if (upload == null) {
                                Text("UTF-8 · 最多 ${setup.maxBytes / 1024} KB · JSON、JSONL、TXT、MD" + if (library) " 或 Ombre 导出 ZIP" else "",
                                    style = MaterialTheme.typography.bodySmall)
                            } else {
                                Text("当前 ST 支持 " + upload.frontends.joinToString("、"), style = MaterialTheme.typography.bodySmall)
                                val limits = upload.formats.groupBy(upload::uploadLimit).entries.joinToString(" · ") { (limit, types) ->
                                    types.joinToString("、") { if (it == "auto") "自动识别" else it.uppercase() } + " ${uploadSize(limit)}"
                                }
                                Text("上传上限 · $limits" +
                                    (upload.maxDataBytes?.let { " · 解压后文本上限 ${uploadSize(it)}" } ?: ""),
                                    style = MaterialTheme.typography.bodySmall)
                            }
                        } else {
                            MigrationField(if (kind == "url") "HTTPS 导出链接" else "Ombre 后台根地址（HTTPS）", sourceUrl, enabled = !busy) {
                                sourceUrl = it; sourceKey = ""
                            }
                            MigrationField(when (kind) {
                                "ombre_password" -> "Ombre 后台密码"
                                "ombre" -> "ombre_session 会话值"
                                else -> "来源 Bearer 密钥（选填）"
                            }, sourceKey, secret = true, enabled = !busy) { sourceKey = it }
                        }
                        val uri = document
                        if (upload != null && uri != null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                upload.formats.forEach { fmt ->
                                    FilterChip(format == fmt, {
                                        if (format != fmt) { clearPreview(); format = fmt }
                                    }, { Text(if (fmt == "auto") "自动识别" else fmt.uppercase()) }, enabled = !busy)
                                }
                            }
                            val limit = upload.uploadLimit(format)
                            val tooLarge = length?.let { it > limit } == true
                            if (tooLarge) Text("所选格式上限为 ${uploadSize(limit)}，请核对格式或拆分文件。",
                                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                            if (format == "auto") Text("ST 会根据文件内容识别格式，再按对应上限检查。纯文本请选择 TXT 或 MD。",
                                style = MaterialTheme.typography.bodySmall)
                            val ttl = if (upload.ttlSeconds % 60 == 0) "${upload.ttlSeconds / 60} 分钟" else "${upload.ttlSeconds} 秒"
                            Text("备份可能含设置和密钥，请核对 ST 地址。点「读取会话」把整份文件上传到此 ST 预览，$ttl 后过期。确认后，整理模型只收到所选会话的文字、角色、日期及提示词。",
                                style = MaterialTheme.typography.bodySmall)
                            if (readingFile != null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                TextButton({ readingFile?.cancel() }) { Text("正在上传并读取会话 · 停止读取") }
                            } else OutlinedButton({
                                action {
                                    clearPreview()
                                    readingFile = currentCoroutineContext().job
                                    try {
                                        val result = session.preview(upload, format, length, context.cacheDir) {
                                            resolver.openInputStream(uri)
                                        }
                                        preview = result
                                        selected = result.initialSelection
                                    } finally { readingFile = null }
                                }
                            }, enabled = !busy && !tooLarge) { Text(if (preview == null) "读取会话" else "重新读取会话") }
                            preview?.let { result ->
                                key(result.uploadId) { SessionSelection(result, selected, !busy) { selected = it } }
                            }
                        } else if (kind == "url" || kind == "file" && file != null) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                (if (library && kind == "file") migrationLibraryFormats else migrationChatFormats).forEach {
                                    FilterChip(format == it, { format = it }, { Text(it.uppercase()) }, enabled = !busy)
                                }
                            }
                            if (library && format in setOf("json", "jsonl"))
                                MigrationField("正文字段", field, enabled = !busy) { field = it }
                        }
                        HorizontalDivider()
                        Text("02   外部整理模型", style = MaterialTheme.typography.titleMedium)
                        if (!library && format in setOf("md", "txt")) Text("若记录使用昵称，请在提示词中补充谁是原 AI。",
                            style = MaterialTheme.typography.bodySmall)
                        MigrationField("OpenAI 兼容地址（HTTPS）", modelUrl, enabled = !busy) { modelUrl = it; modelKey = "" }
                        MigrationField("模型 ID", modelId, enabled = !busy) { modelId = it }
                        MigrationField("API Key", modelKey, secret = true, enabled = !busy) { modelKey = it }
                        val editingLibrary = library
                        key(editingLibrary) {
                            val prompt = drafts[editingLibrary]
                            val recommended = setup.recommended[editingLibrary]
                            OutlinedTextField(prompt, { if (it.length <= 8000) drafts = drafts.edited(editingLibrary, it) },
                                Modifier.fillMaxWidth(), enabled = !busy, minLines = 4, maxLines = 9,
                                label = { Text(if (editingLibrary) "旧记忆搬迁提示词" else "聊天导入提示词") })
                            TextButton({ drafts = drafts.edited(editingLibrary, recommended) },
                                enabled = !busy && prompt != recommended) { Text("恢复推荐提示词") }
                        }
                        Card { Text(NOTICE, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium) }
                    }
                }
                problem?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                if (busy && readingFile == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (session == null || setup == null) {
                    Button({ action {
                        val connection = OrbisAtlasMigrationClient(root, humanToken)
                        val data = connection.options()
                        val last = connection.status()
                        humanToken = ""
                        client = connection
                        options = data
                        status = last
                        reporting = last.inProgress
                        expectedId = last.id.takeIf { last.inProgress }
                    } }, enabled = !busy && root.isNotBlank() && humanToken.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
                        Text("连接 ST 并查询进度")
                    }
                } else if (reporting) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (report?.inProgress == true)
                            OutlinedButton({ action { updateStatus(session.cancel(report.id)) } }, enabled = !busy) { Text("停止处理") }
                        if (report == null || report.inProgress)
                            Button({ action { updateStatus(session.status()) } }, enabled = !busy) { Text("刷新进度") }
                        else Button({ reporting = false; problem = null }, enabled = !busy) { Text("整理下一批") }
                    }
                } else {
                    Button({ action {
                        val input = MigrationInput(library, byDay, if (upload == null) kind else "preview",
                            format, file, field, sourceUrl, sourceKey, modelUrl, modelId, modelKey, drafts[library],
                            preview, selected)
                        input.validate(setup.maxBytes)
                        confirmation = input
                    } }, Modifier.fillMaxWidth(), enabled = !busy && (upload == null || selected.isNotEmpty())) {
                        Text(if (upload != null && selected.isEmpty()) "请先读取并勾选会话" else "核对来源与去向")
                    }
                }
            }
        }
    }

    confirmation?.let { input ->
        if (session != null && setup != null) AlertDialog(onDismissRequest = { confirmation = null },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(if (library) "确认搬迁已有记忆？" else "确认整理聊天记录？") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("来源 · " + if (kind == "file") "$fileName  ·  ${input.preview?.sourceType ?: format.uppercase()}" else sourceUrl)
                input.preview?.let { data ->
                    val count = data.sessions.filter { it.index in input.selected }.sumOf { it.messages.toLong() }
                    Text("已选 ${input.selected.size} 个会话，共 $count 条消息")
                }
                Text(when {
                    kind.startsWith("ombre") -> "读取后台中可迁移的普通记忆，含归档。"
                    library -> "保留原文并补充分类和摘要。"
                    byDay -> "按天整理 · ${java.time.ZoneId.systemDefault().id}"
                    else -> "按事件整理"
                })
                Text("整理 · $modelId\n$modelUrl")
                Text(if (input.prompt == setup.recommended[input.library]) "使用当前模式的推荐提示词" else "使用当前模式的自定义提示词")
                Text("写入 · ${session.root}")
                Text("ST 将接收本次所填的模型和来源凭据，读取所选资料，将正文与提示词交给外部模型整理后写入记忆库。模型服务可能计费。")
                Text("仅授权处理这批普通记忆。归入规划类的记忆将成为 ST 活跃计划。")
                Text(NOTICE, style = MaterialTheme.typography.bodySmall)
            } },
            confirmButton = {
                Button(onClick = {
                    confirmation = null
                    action {
                        val id = UUID.randomUUID().toString()
                        expectedId = id
                        reporting = true
                        status = null
                        try {
                            updateStatus(session.start(input, setup.maxBytes, id))
                        } catch (e: MigrationProblem) {
                            if (e.rejected) {
                                expectedId = null
                                reporting = false
                            }
                            throw e
                        }
                    }
                }) { Text(if (library) "一键搬迁" else "一键导入") }
            }, dismissButton = { TextButton({ confirmation = null }) { Text("返回修改") } })
    }
}
