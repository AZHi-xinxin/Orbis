package me.rerere.rikkahub.ui.pages.orbis

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.gallery.*
import java.text.DateFormat
import java.util.Date

@Composable
internal fun GalleryDetail(
    repo: GalleryRepository, item: GalleryItem, answerRefs: List<GalleryAnswerRef>, busy: Boolean,
    onTask: (suspend () -> String?) -> Unit, onReturn: (String) -> Unit, onDeleted: () -> Unit, onReload: () -> Unit,
    fullScreen: Boolean = false, onFullScreen: (Boolean) -> Unit = {},
) {
    var content by remember(item.id, item.current.revision) { mutableStateOf<String?>(null) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var revision by remember(item.id) { mutableIntStateOf(item.current.revision) }
    var raw by remember(item.id) { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var versions by remember { mutableStateOf(false) }
    var edit by remember { mutableStateOf(false) }
    var editText by remember { mutableStateOf("") }
    var restore by remember { mutableStateOf(false) }
    var answersOpen by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<GalleryAnswers?>(null) }
    var rendererFailed by remember(item.id, revision) { mutableStateOf(false) }
    var exportDialogOpen by remember(item.id) { mutableStateOf(false) }
    var exportFormat by remember(item.id) { mutableStateOf(GalleryExportFormat.HTML) }
    var pendingExportFormat by remember(item.id) { mutableStateOf<GalleryExportFormat?>(null) }
    val context = LocalContext.current
    val scriptsEnabled = remember { gallerySupportsSafeScripts() }
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { activityResult ->
        val chosenFormat = pendingExportFormat
        pendingExportFormat = null
        val uri = activityResult.data?.data
        if (activityResult.resultCode == Activity.RESULT_OK && uri != null && uri.scheme == "content" && chosenFormat != null) {
            val capturedBody = content
            val capturedRevision = revision
            onTask {
                withContext(Dispatchers.IO) {
                    val bodyText = capturedBody ?: repo.body(item.id, capturedRevision)
                    val loadedAnswers = if (item.kind == "questionnaire") {
                        answerRefs.mapNotNull { ref -> runCatching { repo.answers(ref.id) }.getOrNull() }
                    } else emptyList()
                    val bytes = exportGalleryItemBytes(item, capturedRevision, bodyText, loadedAnswers, chosenFormat)
                    (context.contentResolver.openOutputStream(uri, "w") ?: error("gallery_file_unavailable")).use { out ->
                        out.write(bytes)
                        out.flush()
                    }
                }
                "已导出《${item.title}》（${chosenFormat.extension.uppercase()}），本机原作品未改动。"
            }
        }
    }
    BackHandler(enabled = fullScreen) { onFullScreen(false) }
    LaunchedEffect(item.id, revision, item.current.revision) {
        content = null; error = null
        try { content = withContext(Dispatchers.IO) { repo.body(item.id, revision) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { error = galleryErrorText(failure) }
    }
    Box(Modifier.fillMaxSize().background(OrbisTheme.colors.page)) {
    Column(Modifier.fillMaxSize().padding(horizontal = if (fullScreen) 0.dp else 14.dp)) {
        if (!fullScreen) {
        Text((if (item.pinned) "已置顶 · " else "") + item.title, style = MaterialTheme.typography.headlineSmall)
        Text("第 $revision 版 · ${if (item.author == "ai") "伙伴创作" else "人类导入"} · ${(item.versions.firstOrNull { it.revision == revision }?.bytes ?: 0) / 1024} KiB", style = MaterialTheme.typography.labelSmall)
        Row {
            TextButton(enabled = !busy, onClick = { onTask { withContext(Dispatchers.IO) { repo.favorite(item.id, !item.favorite) }; null } }) { Text(if (item.favorite) "取消收藏" else "收藏") }
            TextButton(onClick = { versions = true }) { Text("版本") }
            TextButton(onClick = { raw = !raw }) { Text(if (raw) "预览" else "原文") }
            TextButton(enabled = content != null && !busy, onClick = { exportFormat = GalleryExportFormat.HTML; exportDialogOpen = true }) { Text("导出") }
            TextButton(enabled = !busy, onClick = { remove = true }) { Text("删除") }
        }
        Row {
            TextButton(enabled = content != null && !busy && revision == item.current.revision, onClick = {
                if ((content?.toByteArray()?.size ?: 0) > 1024 * 1024) error = "长作品请让 AI 用分块写作工具修改；原文和旧版本完整保留。手机编辑器每次最多 1 MiB。"
                else { editText = content.orEmpty(); edit = true }
            }) { Text("编辑") }
            if (item.kind in setOf("html", "questionnaire")) TextButton(enabled = content != null && !rendererFailed, onClick = {
                raw = false; onFullScreen(true)
            }) { Text(if (item.kind == "questionnaire") "全屏填写" else "全屏阅读") }
            if (revision != item.current.revision) TextButton(enabled = !busy, onClick = { restore = true }) { Text("恢复此版本为新版") }
            if (item.kind == "questionnaire") TextButton(onClick = { answersOpen = true }) { Text("已填答案 (${answerRefs.size})") }
        }
        if (item.kind == "html") Text(gallerySandboxNotice(scriptsEnabled), style = MaterialTheme.typography.labelSmall)
        if (item.kind == "html") Text("HTML 内的表单不保存或回传答案；需要 AI 查看结果时，请从「导入问卷」入口转为原生问卷。", style = MaterialTheme.typography.labelSmall)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error); TextButton(onClick = onReload) { Text("刷新核对") } }
        }
        val source = content
        if (source == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (raw || item.kind == "text" || rendererFailed) GalleryPagedText(source, Modifier.weight(1f))
        else if (item.kind == "html") OrbisGalleryWebView("${item.id}:$revision", source, Modifier.weight(1f),
            scriptsEnabled = scriptsEnabled, backgroundColor = OrbisTheme.colors.page, onFailure = {
                rendererFailed = true; onFullScreen(false)
                error = "渲染已停止，作品文件仍在，已切换为原文。"
            })
        else {
            val form = remember(source) { runCatching { parseGalleryQuestionnaire(source) }.getOrNull() }
            if (form == null) Text("问卷格式未通过校验，原文仍保留。")
            else if (form.respondent == "ai") {
                GalleryReadOnlyQuestions(form, Modifier.weight(1f), fullScreen)
                Button(enabled = revision == item.current.revision && !busy, onClick = {
                    onReturn("请回答格子中的问卷《${item.title}》。作品 id=${item.id}，revision=$revision。用orbis_gallery_read分页读取全部题目，填写你自己的答案，再用orbis_gallery_answer保存。长答案可用answer_begin / append / answer_publish分块，跨回合续写。")
                }, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)) { Text("请 AI 填写 · 带回聊天") }
            } else GalleryHumanForm(form, item, revision, repo, busy || revision != item.current.revision, Modifier.weight(1f), onTask, onReturn, fullScreen)
        }
    }
    if (fullScreen) Surface(Modifier.align(Alignment.TopEnd).safeDrawingPadding().padding(8.dp),
        shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surface.copy(alpha = .9f),
        shadowElevation = 2.dp) {
        TextButton(onClick = { onFullScreen(false) }, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)) {
            Text("退出全屏", style = MaterialTheme.typography.labelMedium)
        }
    }
    }
    if (remove) AlertDialog(onDismissRequest = { remove = false }, title = { Text("删除这件作品？") }, text = { Text("会从格子与 AI 普通目录中隐藏。旧版本、已填答案和删除记录保留用于恢复与备份，不会删除聊天。") },
        confirmButton = { TextButton(onClick = { remove = false; onTask { withContext(Dispatchers.IO) { repo.delete(item.id, item.current.revision, "human") }; onDeleted(); "已移出格子，删除记录保留。" } }) { Text("确认删除") } },
        dismissButton = { TextButton(onClick = { remove = false }) { Text("取消") } })
    if (versions) AlertDialog(onDismissRequest = { versions = false }, title = { Text("每一版都留着") }, text = {
        LazyColumn(Modifier.heightIn(max = 400.dp)) { items(item.versions.reversed()) { version -> TextButton(onClick = { revision = version.revision; versions = false }) {
            Text("第 ${version.revision} 版 · ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(version.createdAt))} · ${if (version.actor == "ai") "AI" else "人类"}")
        } } }
    }, confirmButton = { TextButton(onClick = { versions = false }) { Text("关闭") } })
    if (edit) AlertDialog(onDismissRequest = { edit = false }, title = { Text("编辑作品 · 保存为新版本") }, text = {
        OutlinedTextField(editText, { if (it.toByteArray().size <= 1024 * 1024) editText = it }, Modifier.fillMaxWidth().heightIn(max = 380.dp), minLines = 8)
    }, confirmButton = { TextButton(enabled = !busy && editText.isNotBlank(), onClick = { edit = false; onTask {
        val saved = withContext(Dispatchers.IO) { repo.save(item.title, item.kind, editText, id = item.id, expectedRevision = item.current.revision) }; revision = saved.current.revision; "已保存新版本，原版仍在。"
    } }) { Text("保存") } }, dismissButton = { TextButton(onClick = { edit = false }) { Text("取消") } })
    if (restore) AlertDialog(onDismissRequest = { restore = false }, title = { Text("使用第 $revision 版？") }, text = { Text("将这个版本另存为最新版本，不会移除已有版本或答案。") },
        confirmButton = { TextButton(onClick = { restore = false; onTask {
            val saved = withContext(Dispatchers.IO) { repo.save(item.title, item.kind, repo.body(item.id, revision), id = item.id, expectedRevision = item.current.revision) }; revision = saved.current.revision; "旧版已另存为最新版本。"
        } }) { Text("确认") } }, dismissButton = { TextButton(onClick = { restore = false }) { Text("取消") } })
    if (answersOpen) AlertDialog(onDismissRequest = { answersOpen = false }, title = { Text("提交记录") }, text = {
        LazyColumn(Modifier.heightIn(max = 400.dp)) {
            if (answerRefs.isEmpty()) item { Text("还没有已提交答案。填写但未提交的内容不会交给 AI。") }
            items(answerRefs.reversed(), key = { it.id }) { ref -> TextButton(enabled = !busy, onClick = { onTask { result = withContext(Dispatchers.IO) { repo.answers(ref.id) }; answersOpen = false; null } }) {
                Text("${if (ref.actor == "human") "由人类本人填写" else "由 AI 填写"} · 第 ${ref.revision} 版\n${DateFormat.getDateTimeInstance().format(Date(ref.createdAt))}")
            } }
        }
    }, confirmButton = { TextButton(onClick = { answersOpen = false }) { Text("关闭") } })
    result?.let { response -> AlertDialog(onDismissRequest = { result = null }, title = { Text(if (response.ref.actor == "human") "由人类本人填写" else "由 AI 填写") }, text = {
        LazyColumn(Modifier.heightIn(max = 480.dp)) {
            item { Text(DateFormat.getDateTimeInstance().format(Date(response.ref.createdAt)), style = MaterialTheme.typography.labelSmall) }
            items(response.questions) { q -> Column(Modifier.padding(vertical = 8.dp)) { Text(q.text); SelectionContainer { Text(response.answers[q.id].orEmpty().joinToString("；").ifBlank { "未填写" }, style = MaterialTheme.typography.bodySmall) } } }
        }
    }, confirmButton = { TextButton(onClick = { onReturn(galleryAnswerChatText(item.title, response.ref)); result = null }) { Text("带回聊天") } }, dismissButton = { TextButton(onClick = { result = null }) { Text("关闭") } }) }
    if (exportDialogOpen) {
        GalleryExportFormatDialog(
            title = "导出这件作品",
            subtitle = "默认导出 HTML（礼物网页原样保留，文字与问卷会生成离线可读网页）；也可切换纯文本、Markdown 或原样 JSON。",
            selected = exportFormat,
            onSelect = { exportFormat = it },
            onDismiss = { exportDialogOpen = false },
            onConfirm = { chosen ->
                exportDialogOpen = false
                pendingExportFormat = chosen
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = chosen.mimeType
                    putExtra(Intent.EXTRA_TITLE, gallerySuggestedSingleFileName(item.title, chosen))
                }
                exportLauncher.launch(intent)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GalleryExportFormatDialog(
    title: String,
    subtitle: String,
    selected: GalleryExportFormat,
    onSelect: (GalleryExportFormat) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: (GalleryExportFormat) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GalleryExportFormat.entries.forEach { format ->
                        FilterChip(
                            selected = selected == format,
                            onClick = { onSelect(format) },
                            label = { Text(format.label) },
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(selected) }) { Text("选择保存位置") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

internal fun galleryAnswerChatText(title: String, ref: GalleryAnswerRef) =
    "格子问卷《$title》已有提交。由${if (ref.actor == "human") "我本人" else "AI"}填写，提交时间=${java.time.Instant.ofEpochMilli(ref.createdAt)}。answer_id=${ref.id}，作品 id=${ref.itemId}，revision=${ref.revision}。可用orbis_gallery_answers分页读取。"

@Composable internal fun GalleryPagedText(source: String, modifier: Modifier = Modifier, previewPage: Int = 0) {
    val bytes = remember(source) { source.toByteArray() }
    var offset by remember(source) { mutableIntStateOf(run {
        var start = 0
        repeat(previewPage.coerceIn(0,20)) { gallerySlice(bytes,start).second?.let { start = it } }
        start
    }) }
    val history = remember(source) { mutableStateListOf<Int>() }
    val page = remember(source, offset) { gallerySlice(bytes, offset) }
    Column(modifier) {
        LazyColumn(Modifier.weight(1f)) { item { SelectionContainer { Text(page.first, Modifier.padding(vertical = 12.dp)) } } }
        Row { Text("${offset + 1} / ${bytes.size} 字节", Modifier.weight(1f), style = MaterialTheme.typography.labelSmall)
            if (history.isNotEmpty()) TextButton(onClick = { offset = history.removeAt(history.lastIndex) }) { Text("上一段") }
            page.second?.let { next -> TextButton(onClick = { history += offset; offset = next }) { Text("下一段") } }
        }
    }
}
