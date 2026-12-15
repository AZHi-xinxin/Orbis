package me.rerere.rikkahub.ui.pages.orbis.music

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.orbis.music.creation.*
import org.koin.compose.koinInject

@Composable internal fun SongCreationPage(close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsState()
    val assistant = settings.getCurrentAssistant()
    val owner = assistant.id.toString()
    val runtime by produceState<SongCreationRuntime?>(null) { value = withContext(Dispatchers.IO) { SongCreationRuntime.get(context) } }
    val r = runtime ?: return
    val installed = rememberSongPlugins(owner)
    if(installed.isEmpty()) return
    val state by r.store.state.collectAsState()
    val message by r.message.collectAsState()
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var edit by remember { mutableStateOf<SongProject?>(null) }
    var creating by remember { mutableStateOf(false) }
    var connections by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun action(block: suspend () -> Unit) { scope.launch { try { block() } catch(e: CancellationException) { throw e } catch(e: Exception) { error = e.message?.take(200) ?: "操作未完成" } } }
    val projects = state.projects.filter { it.owner == owner }
    val project = projects.firstOrNull { it.id == selected }
    val connectionImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri != null) action {
            val target = withContext(Dispatchers.IO) { selected?.let { r.store.get(it) } ?: r.store.create(owner, "我", "导入的歌曲", "", "", false) }
            selected = target.id
            r.import(target.id, SongFileRole.ORIGINAL, uri)
        }
    }
    Dialog(onDismissRequest = { if(selected != null) selected = null else close() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisFullScreenDialogBars(lightSystemBars = LocalMusicLight.current)
        val colors = if(LocalMusicLight.current) lightColorScheme(primary = MusicMint, secondary = MusicGold, background = MusicNight, surface = MusicNight, onSurface = MusicInk, onBackground = MusicInk, onSurfaceVariant = MusicMuted)
            else darkColorScheme(primary = MusicMint, secondary = MusicGold, background = MusicNight, surface = MusicNight, onSurface = MusicInk, onBackground = MusicInk, onSurfaceVariant = MusicMuted)
        MaterialTheme(colorScheme = colors) {
            Surface(Modifier.fillMaxSize(), color = MusicNight) { MusicLibraryBackdrop(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(horizontal = 18.dp)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { if(selected != null) selected = null else close() }) { Text("‹ 返回") }
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("歌曲创作", fontSize = 20.sp, fontWeight = FontWeight.Medium)
                            Text("把想说的话，写成一首歌", color = MusicMuted, fontSize = 11.sp)
                        }
                        TextButton(onClick = { connections = true }) { Text("连接") }
                    }
                    if(r.store.loadError != null) Text(r.store.loadError.orEmpty(), Modifier.padding(16.dp), color = MusicGold)
                    else if(project == null) {
                        Button(onClick = { creating = true }, modifier = Modifier.fillMaxWidth().padding(vertical = 14.dp).testTag("song-create-project")) { Text("＋ 新建歌曲") }
                        GalaxySurface(Modifier.fillMaxWidth()) { Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("让${assistant.name.ifBlank { "当前AI" }}写歌曲草稿")
                                Text("仅保存草稿，由你提交生成；需同时开启本助手的星河音乐工具", color = MusicMuted, fontSize = 12.sp)
                            }
                            Switch(checked = r.store.draftEnabled(owner), onCheckedChange = { enabled -> action { withContext(Dispatchers.IO) { r.store.enableDraft(owner, enabled) } } }, modifier = Modifier.testTag("song-draft-enabled"))
                        } }
                        if(projects.isEmpty()) Column(Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("♫", color = MusicGold, fontSize = 42.sp)
                            Text("第一首歌，从一句想法开始", Modifier.padding(top = 16.dp))
                            Text("也可以导入已有歌曲或分轨，接着换声和合成", Modifier.padding(top = 8.dp), color = MusicMuted, fontSize = 12.sp)
                        } else LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            items(projects, key = { it.id }) { p -> GalaxySurface(Modifier.fillMaxWidth().clickable { selected = p.id }.testTag("song-project-${p.id}")) {
                                Column(Modifier.padding(18.dp)) {
                                    Text(p.title, fontWeight = FontWeight.Medium, fontSize = 17.sp)
                                    Text(p.style.ifBlank { "还没有填写风格" }, Modifier.padding(top = 6.dp), color = MusicMuted, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                                    Text("${p.author} · ${p.files.size} 份音轨${p.jobs.lastOrNull()?.let { " · " + songJobLabel(it.state) }.orEmpty()}", Modifier.padding(top = 12.dp), color = MusicGold, fontSize = 11.sp)
                                }
                            } }
                        }
                    } else SongProjectContent(project, r, settingsStore, { edit = project }, { connections = true }, ::action)
                }
            } }
            if(creating || edit != null) SongDraftEditor(edit, { creating = false; edit = null }) { title, lyrics, style, instrumental ->
                val old = edit
                action {
                    val p = withContext(Dispatchers.IO) { if(old == null) r.store.create(owner, "我", title, lyrics, style, instrumental)
                        else r.store.edit(old.id, old.revision, title, lyrics, style, instrumental) }
                    creating = false; edit = null; selected = p.id
                }
            }
            if(connections) SongConnections(r, settingsStore, { connections = false }, { connectionImport.launch(arrayOf("audio/*", "video/webm")) }, ::action)
            (error ?: message)?.let { text -> AlertDialog(onDismissRequest = { error = null; r.dismissMessage() }, title = { Text("歌曲创作") }, text = { Text(text) },
                confirmButton = { TextButton(onClick = { error = null; r.dismissMessage() }) { Text("知道了") } }) }
        }
        me.rerere.rikkahub.ui.pages.orbis.OrbisGlobalDialogFloatingChatOverlay(ownerAssistantId = owner)
    }
}

@Composable private fun SongDraftEditor(old: SongProject?, close: () -> Unit, save: (String, String, String, Boolean) -> Unit) {
    var title by remember(old?.id) { mutableStateOf(old?.title.orEmpty()) }
    var lyrics by remember(old?.id) { mutableStateOf(old?.lyrics.orEmpty()) }
    var style by remember(old?.id) { mutableStateOf(old?.style.orEmpty()) }
    var instrumental by remember(old?.id) { mutableStateOf(old?.instrumental ?: false) }
    AlertDialog(onDismissRequest = close, title = { Text(if(old == null) "新建歌曲" else "编辑草稿") },
        text = { Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(title, { title = it.take(200) }, label = { Text("歌曲名称") }, modifier = Modifier.fillMaxWidth().testTag("song-draft-title"))
            OutlinedTextField(style, { style = it.take(8000) }, label = { Text("风格提示") }, placeholder = { Text("曲风、情绪、节奏、乐器……") }, minLines = 3, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(lyrics, { lyrics = it.take(40000) }, label = { Text("歌词") }, minLines = 6, modifier = Modifier.fillMaxWidth())
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(instrumental, { instrumental = it }); Text("纯伴奏") }
        } }, confirmButton = { TextButton(enabled = title.isNotBlank(), onClick = { save(title, lyrics, style, instrumental) }) { Text("保存草稿") } },
        dismissButton = { TextButton(onClick = close) { Text("取消") } })
}

@Composable private fun SongProjectContent(project: SongProject, runtime: SongCreationRuntime, settingsStore: SettingsStore,
                                           edit: () -> Unit, connect: () -> Unit, action: (suspend () -> Unit) -> Unit) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val plugins = rememberSongPlugins(project.owner)
    val hasSuno = plugins.any { it.provider == "suno" }
    val hasKits = plugins.any { it.provider == "kits" }
    var importRole by remember { mutableStateOf(SongFileRole.ORIGINAL) }
    var suno by remember { mutableStateOf(false) }
    var separate by remember { mutableStateOf(false) }
    var convert by remember { mutableStateOf(false) }
    var mixing by remember { mutableStateOf(false) }
    var downloadRole by remember { mutableStateOf(SongFileRole.ORIGINAL) }
    var downloadUrl by remember { mutableStateOf<String?>(null) }
    var receipt by remember { mutableStateOf<SongJob?>(null) }
    var attachJob by remember { mutableStateOf<SongJob?>(null) }
    var resolveJob by remember { mutableStateOf<SongJob?>(null) }
    var exporting by remember { mutableStateOf<SongFile?>(null) }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if(uri != null) runtime.local { runtime.import(project.id, importRole, uri) } }
    val saveFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("audio/*")) { uri ->
        val f = exporting; exporting = null; if(uri != null && f != null) runtime.local { runtime.export(f, uri) }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item { GalaxySurface(Modifier.fillMaxWidth()) { Column(Modifier.padding(18.dp)) {
            Text(project.title, fontSize = 24.sp, fontWeight = FontWeight.Medium)
            Text(project.style.ifBlank { "为这首歌写下风格" }, Modifier.padding(top = 8.dp), color = MusicMuted)
            if(project.lyrics.isNotBlank()) Text(project.lyrics, Modifier.padding(top = 12.dp), maxLines = 5, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
            Row(Modifier.fillMaxWidth().padding(top = 10.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = edit) { Text("编辑草稿") }
                me.rerere.rikkahub.ui.pages.orbis.OrbisCopyButton(
                    label = "复制歌名、歌词与风格",
                    copiedLabel = "草稿已复制",
                    textProvider = { project.draftText() },
                )
            }
        } } }
        item { SongStep("01", "生成原曲", if(hasSuno) "连接Suno生成，也可以导入其他平台已有作品" else "导入已有歌曲，接着制作音轨") {
            if(hasSuno) Button(onClick = { suno = true }, modifier = Modifier.fillMaxWidth().testTag("song-open-suno")) { Text("使用 Suno") }
            OutlinedButton(onClick = { importRole = SongFileRole.ORIGINAL; filePicker.launch(arrayOf("audio/*", "video/webm")) }, modifier = Modifier.fillMaxWidth()) { Text("导入已有原曲") }
        } }
        item { SongStep("02", "分离人声与伴奏", "使用同一首歌的音轨，保留原曲") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if(hasKits) OutlinedButton(onClick = { separate = true }, modifier = Modifier.weight(1f), enabled = project.files.isNotEmpty()) { Text("Kits 分轨") }
                if(hasSuno) OutlinedButton(onClick = { suno = true }, modifier = Modifier.weight(1f)) { Text("Suno 分轨") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { importRole = SongFileRole.VOCALS; filePicker.launch(arrayOf("audio/*")) }, modifier = Modifier.weight(1f)) { Text("导入人声") }
                TextButton(onClick = { importRole = SongFileRole.BACKING; filePicker.launch(arrayOf("audio/*")) }, modifier = Modifier.weight(1f)) { Text("导入伴奏") }
            }
        } }
        if(hasKits) item { SongStep("03", "换成想听的声音", "选择你在Kits建立的音色，为原人声换声") {
            Button(onClick = { convert = true }, modifier = Modifier.fillMaxWidth(), enabled = project.files.isNotEmpty()) { Text("选择音色并换声") }
            TextButton(onClick = { importRole = SongFileRole.CONVERTED; filePicker.launch(arrayOf("audio/*")) }, modifier = Modifier.fillMaxWidth()) { Text("导入已经换好的新人声") }
        } }
        item { SongStep("04", "合成歌曲", "调整人声、伴奏音量与对齐，另存成品") {
            Button(onClick = { mixing = true }, enabled = project.files.size >= 2, modifier = Modifier.fillMaxWidth().testTag("song-open-mix")) { Text("本机合成") }
        } }
        if(project.files.isNotEmpty()) item { Text("项目音轨", fontWeight = FontWeight.Medium, fontSize = 18.sp) }
        items(project.files, key = { it.id }) { f -> GalaxySurface(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp)) {
            Text(f.role.title + " · " + f.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${f.durationMs / 1000} 秒 · ${"%.1f".format(f.bytes / 1048576.0)} MB", color = MusicMuted, fontSize = 12.sp)
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                TextButton(onClick = { runtime.local { runtime.addToLibrary(project.id, f.id) } }) { Text(if(f.trackId == null) "加入星河音乐" else "已入库 · 再次加入") }
                TextButton(onClick = { runtime.local { runtime.play(project.id, f.id) } }) { Text("入库并播放") }
                TextButton(onClick = { exporting = f; saveFile.launch(f.name) }) { Text("导出音轨") }
            }
        } } }
        if(project.jobs.isNotEmpty()) item { Text("处理记录", fontWeight = FontWeight.Medium, fontSize = 18.sp) }
        items(project.jobs.asReversed(), key = { it.id }) { j -> GalaxySurface(Modifier.fillMaxWidth()) { Column(Modifier.padding(14.dp)) {
            Text("${if(j.provider == "local") "本机合成" else j.provider.replaceFirstChar { it.uppercase() }} · ${songJobLabel(j.state)}", color = MusicGold)
            Text(j.detail.ifBlank { "正在提交，请勿重复操作" }, Modifier.padding(top = 6.dp), fontSize = 12.sp)
            j.externalId?.let { Text("任务 $it", color = MusicMuted, fontSize = 11.sp) }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
                if(hasKits && j.provider == "kits" && j.externalId != null) TextButton(onClick = { runtime.local { runtime.queryKits(project.id, j.id) } }) { Text("查询原任务") }
                if(hasKits && j.provider == "kits" && j.externalId == null) TextButton(onClick = { attachJob = j }) { Text("填入官网任务ID核对") }
                if(j.result.isNotBlank()) TextButton(onClick = { receipt = j }) { Text("查看回执") }
                if(j.state == "unknown") TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(if(j.provider == "kits") "https://app.kits.ai" else "https://suno.com/me"))) }) { Text("去官网核对") }
                if(j.state == "unknown") TextButton(onClick = { resolveJob = j }) { Text("核对后结束此记录") }
            }
            if(j.provider == "kits" && j.state == "success") {
                val files = runCatching { songJson.parseToJsonElement(j.result).jsonObject["files"]!!.jsonArray }.getOrNull().orEmpty()
                files.forEach { value ->
                    val role = runCatching { SongFileRole.valueOf(value.jsonObject["role"]!!.jsonPrimitive.content) }.getOrNull()
                    val url = value.jsonObject["url"]?.jsonPrimitive?.content
                    if(role != null && url != null) TextButton(onClick = { runtime.local { runtime.download(project.id, role, url, j.id) } }) { Text(if(role.name in j.savedDownloads) "已保存${role.title}" else "保存${role.title}") }
                }
            } else j.urls.forEachIndexed { index, url -> TextButton(onClick = { downloadRole = SongFileRole.ORIGINAL; downloadUrl = url }) { Text("保存返回文件 ${index + 1}") } }
        } } }
        item { TextButton(onClick = { downloadUrl = "" }, modifier = Modifier.fillMaxWidth()) { Text("从音频下载地址导入") } }
    }
    if(suno && hasSuno) SunoSongDialog(project, runtime, settingsStore, { suno = false }, connect, action)
    if((separate || convert) && hasKits) KitsSongDialog(project, runtime, convert, { separate = false; convert = false }, connect, action)
    if(mixing) SongMixDialog(project, runtime, { mixing = false }, action)
    downloadUrl?.let { initial ->
        var url by remember(initial) { mutableStateOf(initial) }
        AlertDialog(onDismissRequest = { downloadUrl = null }, title = { Text("保存项目音轨") }, text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
            OutlinedTextField(url, { url = it }, label = { Text("音频下载地址") }, modifier = Modifier.fillMaxWidth())
            Text("请选择这份文件的用途", Modifier.padding(top = 12.dp))
            SongChoice(downloadRole.title, SongFileRole.entries.map { it.title }) { title -> downloadRole = SongFileRole.entries.first { it.title == title } }
            Text("网页地址不能当音频使用；下载后保存在本机项目中", color = MusicMuted, fontSize = 12.sp)
        } }, confirmButton = { TextButton(enabled = url.isNotBlank(), onClick = { val role = downloadRole; downloadUrl = null; runtime.local { runtime.download(project.id, role, url) } }) { Text("下载保存") } }, dismissButton = { TextButton(onClick = { downloadUrl = null }) { Text("取消") } })
    }
    resolveJob?.let { j -> AlertDialog(onDismissRequest = { resolveJob = null }, title = { Text("结束待核对记录") }, text = {
        Text("确认已经到服务商作品/任务记录核对，没有仍需等待的任务后，再结束这条记录。结束后可重新提交；不会取消服务商已有任务。")
    }, confirmButton = { TextButton(onClick = { resolveJob = null; action { withContext(Dispatchers.IO) {
        runtime.store.updateJob(project.id, j.id) { check(it.state == "unknown") { "任务状态已改变，请重新查看" }; it.copy(state = "cancelled", detail = "人类核对后结束待确认记录；未调用服务商取消接口") }
    } } }) { Text("已核对，结束记录") } }, dismissButton = { TextButton(onClick = { resolveJob = null }) { Text("继续保留") } }) }
    receipt?.let { j -> AlertDialog(onDismissRequest = { receipt = null }, title = { Text("服务回执") }, text = {
        SelectionContainer { Text(j.result, Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), fontSize = 12.sp) }
    }, confirmButton = { TextButton(onClick = { receipt = null }) { Text("关闭") } }) }
    attachJob?.let { j ->
        var id by remember(j.id) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { attachJob = null }, title = { Text("核对已有Kits任务") }, text = { Column {
            Text("在Kits官网找到这次任务后填写ID。这里只查询，不会重新提交。")
            OutlinedTextField(id, { id = it }, label = { Text("任务ID") })
        } }, confirmButton = { TextButton(onClick = { attachJob = null; runtime.local { runtime.attachKitsJob(project.id, j.id, id.trim()) } }, enabled = id.toLongOrNull() != null) { Text("查询") } }, dismissButton = { TextButton(onClick = { attachJob = null }) { Text("取消") } })
    }
}

@Composable private fun SongStep(number: String, title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    GalaxySurface(Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$number  $title", color = MusicGold, fontWeight = FontWeight.Medium)
        Text(subtitle, color = MusicMuted, fontSize = 12.sp)
        content()
    } }
}

@Composable internal fun SongChoice(value: String, options: List<String>, optionEnabled: (String) -> Boolean = { true }, select: (String) -> Unit) {
    var opened by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { opened = true }, modifier = Modifier.fillMaxWidth()) { Text(value.ifBlank { "请选择" }, Modifier.weight(1f), maxLines = 2); Text("⌄") }
        DropdownMenu(opened, { opened = false }, modifier = Modifier.heightIn(max = 340.dp)) {
            options.forEach { choice -> DropdownMenuItem(text = { Text(choice, maxLines = 3, overflow = TextOverflow.Ellipsis) }, enabled = optionEnabled(choice), onClick = { select(choice); opened = false }) }
        }
    }
}

internal fun songJobLabel(state: String) = when(state) {
    "submitting" -> "处理中"; "running" -> "服务处理中"; "success" -> "已完成"; "received" -> "已收到回执"
    "unknown" -> "结果待核对"; "cancelled" -> "记录已结束"; else -> "未完成"
}
