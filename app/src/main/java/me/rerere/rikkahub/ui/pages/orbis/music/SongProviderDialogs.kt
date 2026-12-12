package me.rerere.rikkahub.ui.pages.orbis.music

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.rikkahub.data.ai.mcp.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.orbis.music.creation.*
import org.koin.compose.koinInject

/** Full-screen sheets use the same backdrop, surfaces and spacing as the music library. */
@Composable internal fun SongServicePage(title: String, subtitle: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = MusicNight) {
            MusicLibraryBackdrop(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding().padding(horizontal = 18.dp)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = close) { Text("‹ 返回") }
                        Text(title, Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.Medium)
                        TextButton(onClick = close) { Text("完成") }
                    }
                    Text(subtitle, Modifier.align(Alignment.CenterHorizontally).padding(bottom = 18.dp), color = MusicMuted, fontSize = 12.sp)
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = 28.dp), verticalArrangement = Arrangement.spacedBy(16.dp), content = content)
                }
            }
        }
    }
}

@Composable internal fun SongServiceCard(title: String, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    GalaxySurface(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, fontSize = 20.sp, fontWeight = FontWeight.Medium)
            subtitle?.let { Text(it, color = MusicMuted, fontSize = 12.sp) }
            content()
        }
    }
}

@Composable internal fun SongConnections(runtime: SongCreationRuntime, settingsStore: SettingsStore, close: () -> Unit,
                                          importAudio: () -> Unit, action: (suspend () -> Unit) -> Unit) {
    val context = LocalContext.current
    val settings by settingsStore.settingsFlow.collectAsState()
    val owner = settings.getCurrentAssistant().id.toString()
    val plugins = rememberSongPlugins(owner)
    val sunoPlugin = plugins.firstOrNull { it.provider == "suno" }
    val kitsPlugin = plugins.firstOrNull { it.provider == "kits" }
    val manager = koinInject<McpManager>()
    val status by manager.syncingStatus.collectAsState()
    val suno = sunoPlugin?.let { binding -> settings.mcpServers.firstOrNull { it.id.toString() == OfficialSongPlugins.serverId(context, binding) } }
    var key by remember { mutableStateOf("") }
    var keySaved by remember { mutableStateOf(false) }
    var keyExists by remember { mutableStateOf(false) }
    var voiceCount by remember { mutableStateOf<Int?>(null) }
    var saving by remember { mutableStateOf(false) }
    LaunchedEffect(owner, kitsPlugin, keySaved) { keyExists = withContext(Dispatchers.IO) { runCatching { runtime.hasKitsKey(owner) }.getOrDefault(false) } }
    fun website(url: String) { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    SongServicePage("歌曲连接", "一份作品，按需要选择不同服务", close) {
        if(sunoPlugin != null) SongServiceCard("Suno", "生成歌曲与分轨 · 已安装官方插件") {
            val connectionState = status[suno?.id]
            val publicStatus = connectionState.publicConnectionStatus(suno?.commonOptions?.enable)
            Text(publicStatus.message, fontSize = 14.sp,
                color = if(publicStatus.status == "error") MaterialTheme.colorScheme.error else MusicInk)
            Button(onClick = { action {
                runtime.ensureSuno(owner, settingsStore)
            } }, enabled = connectionState != McpStatus.Authorizing && connectionState != McpStatus.Connecting,
                modifier = Modifier.fillMaxWidth()) {
                Text(when {
                    publicStatus.status == "error" -> "重试 Suno 连接"
                    suno?.commonOptions?.oauth?.isAuthorized == true -> "刷新 Suno 连接"
                    else -> "连接 Suno"
                })
            }
            Text("启用与卸载在插件区管理", color = MusicMuted, fontSize = 12.sp)
            Text("使用账号现有额度，作品回到 Suno 曲库", color = MusicMuted, fontSize = 12.sp)
        }
        if(kitsPlugin != null) SongServiceCard("Kits", "分离音轨与声音转换 · 已安装官方插件") {
            Text(if(keyExists) "API Token 已保存在本机" else "API Token", color = MusicMuted, fontSize = 12.sp)
            OutlinedTextField(key, { key = it.take(4096); keySaved = false }, label = { Text(if(keyExists) "替换 Token（留空保留）" else "填入 Token") }, visualTransformation = PasswordVisualTransformation(), singleLine = true, modifier = Modifier.fillMaxWidth())
            Button(onClick = { action {
                saving = true
                try {
                    if(key.isNotBlank()) runtime.saveKitsKey(owner, key)
                    key = ""; keySaved = true
                    voiceCount = runtime.voices(owner, true).size
                } finally { saving = false }
            } }, enabled = (key.isNotBlank() || keyExists) && !saving, modifier = Modifier.fillMaxWidth()) { Text(if(saving) "读取音色中…" else "保存并读取我的音色") }
            voiceCount?.let { Text("已读取 $it 个自建音色", color = MusicMint, fontSize = 12.sp) }
            TextButton(onClick = { website("https://app.kits.ai/api-access") }) { Text("获取 Token ↗") }
            TextButton(onClick = { website("https://app.kits.ai/voices") }) { Text("在 Kits 创建或管理音色 ↗") }
            Text("在官网上传 MP3 创建声音，准备完成后回来刷新音色。", color = MusicMuted, fontSize = 12.sp)
            Text("首次建立音色请在 Kits 完成，之后可在这里选择自己的音色。", fontSize = 12.sp, color = MusicMuted)
        }
        SongServiceCard("其他创作平台", "导入已有歌曲、人声或伴奏继续制作") {
            OutlinedButton(onClick = { close(); importAudio() }, modifier = Modifier.fillMaxWidth()) { Text("导入本地音频") }
            Text("海绵等平台的文件也可以继续换声、合成并加入星河音乐。", fontSize = 12.sp, color = MusicMuted)
        }
    }
}

@Composable internal fun SunoSongDialog(project: SongProject, runtime: SongCreationRuntime, settingsStore: SettingsStore,
                                         close: () -> Unit, connect: () -> Unit, action: (suspend () -> Unit) -> Unit) {
    val settings by settingsStore.settingsFlow.collectAsState()
    val manager = koinInject<McpManager>()
    val states by manager.syncingStatus.collectAsState()
    val context = LocalContext.current
    val plugins = rememberSongPlugins(project.owner)
    val binding = plugins.firstOrNull { it.provider == "suno" }
    val server = binding?.let { b -> settings.mcpServers.firstOrNull { it.id.toString() == OfficialSongPlugins.serverId(context, b) && it.commonOptions.enable } }
    val tools = server?.commonOptions?.tools.orEmpty().filter { it.enable && it.inputSchema is InputSchema.Obj }
    var toolName by remember { mutableStateOf<String?>(null) }
    val tool = tools.firstOrNull { it.name == toolName }
    val fields = remember(tool?.name, tool?.inputSchema, project.id) { mutableStateMapOf<String, String>().apply {
        val schema = tool?.inputSchema as? InputSchema.Obj
        schema?.let { s ->
            songMcpDefaults(s.properties, project).forEach { (k, v) -> put(k, if(v is JsonPrimitive && v.isString) v.content else v.toString()) }
            s.required.orEmpty().forEach { key -> if(schemaType(s.properties[key] as? JsonObject) == "boolean" && key !in this) put(key, "false") }
        }
    } }
    var advanced by remember(tool?.name) { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    SongServicePage("Suno 创作", project.title, close) {
        if(server == null || states[server.id] != McpStatus.Connected) {
            SongServiceCard("连接你的 Suno", "登录授权后即可使用账户提供的创作能力") {
                Button(onClick = { close(); connect() }, modifier = Modifier.fillMaxWidth()) { Text("连接 Suno") }
            }
        } else {
            SongServiceCard("创作与分轨", "选择 Suno 提供的操作，核对内容后提交") {
                if(tools.isEmpty()) Text("连接尚未返回创作选项，请在连接页刷新。")
                else SongChoice(tool?.name ?: "选择创作 / 分轨 / 查询", tools.map { it.name }) { toolName = it }
                tool?.description?.takeIf { it.isNotBlank() }?.let { Text(it.take(1000), fontSize = 12.sp, color = MusicMuted) }
            }
            tool?.let { selected ->
                val schema = selected.inputSchema as InputSchema.Obj
                val usual = setOf("title", "song_title", "lyrics", "style", "style_prompt", "tags", "prompt", "instrumental")
                val (main, extra) = schema.properties.entries.partition { it.key.lowercase() in usual || it.key in schema.required.orEmpty() }
                SongServiceCard("这次提交的内容", "歌名、歌词与风格已按实际支持的字段从草稿填入") {
                    main.forEach { (name, property) -> SongSunoField(name, property, name in schema.required.orEmpty(), fields) }
                    if(main.isEmpty()) Text("此操作不需要常用创作参数。", color = MusicMuted, fontSize = 12.sp)
                    if(extra.isNotEmpty()) {
                        TextButton(onClick = { advanced = !advanced }) { Text(if(advanced) "收起其他选项 ⌃" else "其他选项 ⌄") }
                        if(advanced) extra.forEach { (name, property) -> SongSunoField(name, property, false, fields) }
                    }
                }
            }
            Button(enabled = tool != null && !submitting, modifier = Modifier.fillMaxWidth(), onClick = {
                val selected = tool ?: return@Button
                action {
                    submitting = true
                    try {
                        val schema = selected.inputSchema as InputSchema.Obj
                        val args = buildJsonObject { schema.properties.forEach { (name, spec) ->
                            val value = fields[name] ?: return@forEach
                            if(value.isEmpty() && name !in schema.required.orEmpty()) return@forEach
                            val type = schemaType(spec as? JsonObject)
                            put(name, if(type == "string" || type == null) JsonPrimitive(value) else songJson.parseToJsonElement(value))
                        } }
                        runtime.submitSuno(project.id, settingsStore, manager, server.id, selected, args); close()
                    } finally { submitting = false }
                }
            }) { Text(if(submitting) "提交中" else "提交此请求") }
            Text("生成与分轨使用你的 Suno 账户。提交回执保存在作品中，处理未完成时可查询原任务。", fontSize = 12.sp, color = MusicMuted)
        }
    }
}

@Composable private fun SongSunoField(name: String, element: JsonElement, required: Boolean, fields: MutableMap<String, String>) {
    val property = element as? JsonObject ?: return
    val label = fieldLabel(name, property) + if(required) " *" else ""
    val type = schemaType(property)
    val options = (property["enum"] as? JsonArray)?.map { if(it is JsonPrimitive && it.isString) it.content else it.toString() }
    if(type == "boolean") Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(fields[name] == "true", { fields[name] = it.toString() }); Text(label)
    } else if(!options.isNullOrEmpty()) {
        Text(label, fontSize = 12.sp, color = MusicMuted)
        SongChoice(fields[name] ?: "请选择", options) { fields[name] = it }
    } else OutlinedTextField(fields[name].orEmpty(), { fields[name] = it }, label = { Text(label) },
        supportingText = { Text((property["description"] as? JsonPrimitive)?.content.orEmpty().take(250) + if(type in setOf("array", "object")) "（高级结构参数，按此选项填写 JSON）" else "", fontSize = 10.sp) },
        minLines = if(name.lowercase() in setOf("lyrics", "prompt", "style", "style_prompt")) 3 else 1, modifier = Modifier.fillMaxWidth())
}

private fun schemaType(value: JsonObject?): String? = when(val type = value?.get("type")) {
    is JsonPrimitive -> type.contentOrNull
    is JsonArray -> type.filterIsInstance<JsonPrimitive>().firstOrNull { it.content != "null" }?.content
    else -> null
}
private fun fieldLabel(name: String, value: JsonObject): String = (value["title"] as? JsonPrimitive)?.contentOrNull ?: when(name.lowercase()) {
    "title", "song_title" -> "歌名"; "lyrics" -> "歌词"; "style", "style_prompt", "tags" -> "风格提示"; "prompt" -> "创作要求"; "instrumental" -> "纯伴奏"; else -> name
}

@Composable internal fun KitsSongDialog(project: SongProject, runtime: SongCreationRuntime, converting: Boolean,
                                         close: () -> Unit, connect: () -> Unit, action: (suspend () -> Unit) -> Unit) {
    val context = LocalContext.current
    val preferred = if(converting) SongFileRole.VOCALS else SongFileRole.ORIGINAL
    var sourceId by remember { mutableStateOf(project.files.lastOrNull { it.role == preferred }?.id ?: project.files.lastOrNull()?.id) }
    var voices by remember { mutableStateOf<List<KitsVoice>>(emptyList()) }
    var voiceId by remember { mutableStateOf<Long?>(null) }
    var allVoices by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    val plugins = rememberSongPlugins(project.owner)
    val enabled = plugins.any { it.provider == "kits" }
    var keyExists by remember { mutableStateOf(false) }
    LaunchedEffect(project.owner, enabled) { keyExists = withContext(Dispatchers.IO) { runtime.hasKitsKey(project.owner) } }
    SongServicePage(if(converting) "换成想听的声音" else "分离人声与伴奏", "保留原曲、人声、伴奏和新成品", close) {
        if(!enabled || !keyExists) SongServiceCard("连接 Kits") {
            Text("请先连接你的 Kits 账户。")
            Button(onClick = { close(); connect() }, modifier = Modifier.fillMaxWidth()) { Text("连接 Kits") }
        }
        if(converting) SongServiceCard("想听的声音", "从 Kits 音色列表选择，也可以前往创建") {
            Row(verticalAlignment = Alignment.CenterVertically) { Checkbox(allVoices, { allVoices = it; voices = emptyList(); voiceId = null }); Text("也显示可用公共音色", fontSize = 12.sp) }
            OutlinedButton(onClick = { action { loading = true; try { voices = runtime.voices(project.owner, !allVoices) } finally { loading = false } } }, enabled = enabled && keyExists && !loading, modifier = Modifier.fillMaxWidth()) { Text(if(loading) "读取音色中…" else "读取我的音色") }
            if(voices.isNotEmpty()) {
                val labels = voices.map { "${it.title} · ${it.id}" + if(it.isUsable) "" else " · 尚未就绪" }
                SongChoice(labels.getOrNull(voices.indexOfFirst { it.id == voiceId }) ?: "选择声音", labels, optionEnabled = { voices[labels.indexOf(it)].isUsable }) { voiceId = voices[labels.indexOf(it)].id }
            }
            TextButton(onClick = { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://app.kits.ai/voices"))) }) { Text("在 Kits 创建或管理音色 ↗") }
            Text("在官网上传 MP3 创建声音，准备完成后回来刷新音色。", color = MusicMuted, fontSize = 12.sp)
        }
        SongServiceCard(if(converting) "待转换的人声" else "待分轨的歌曲", if(converting) "选择原曲人声" else "选择需要分离的整首歌曲") {
            val fileLabels = project.files.map { "${it.role.title} · ${it.name} · ${it.id.take(6)}" }
            SongChoice(fileLabels.getOrNull(project.files.indexOfFirst { it.id == sourceId }).orEmpty(), fileLabels) { sourceId = project.files[fileLabels.indexOf(it)].id }
            project.files.firstOrNull { it.id == sourceId }?.let { Text("${it.durationMs / 1000} 秒 · ${"%.1f".format(it.bytes / 1048576.0)} MB", color = MusicMuted, fontSize = 12.sp) }
            Button(enabled = enabled && keyExists && sourceId != null && (!converting || voices.any { it.id == voiceId && it.isUsable }) && !submitting, modifier = Modifier.fillMaxWidth(), onClick = { action {
                submitting = true; try { runtime.submitKits(project.id, if(converting) "convert" else "separate", sourceId!!, voiceId); close() } finally { submitting = false }
            } }) { Text(if(submitting) "提交中" else if(converting) "开始换声" else "开始分轨") }
        }
        Text("只上传你选中的这份音轨，使用 Kits 账户处理。提交后可离开页面，进度保存在作品中；完成后自动保存音轨。", fontSize = 12.sp, color = MusicMuted)
    }
}

@Composable internal fun SongMixDialog(project: SongProject, runtime: SongCreationRuntime, close: () -> Unit, action: (suspend () -> Unit) -> Unit) {
    var back by remember { mutableStateOf(project.files.lastOrNull { it.role == SongFileRole.BACKING }?.id) }
    var voice by remember { mutableStateOf(project.files.lastOrNull { it.role == SongFileRole.CONVERTED }?.id ?: project.files.lastOrNull { it.role == SongFileRole.VOCALS }?.id) }
    var backGain by remember { mutableFloatStateOf(1f) }; var voiceGain by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf("0") }
    var submitting by remember { mutableStateOf(false) }
    val labels = project.files.map { "${it.role.title} · ${it.name} · ${it.id.take(6)}" }
    SongServicePage("合成歌曲", "新的人声 + 原伴奏，另存一份成品", close) {
        SongServiceCard("这次合成的音轨") {
            Text("人声", color = MusicMuted, fontSize = 12.sp)
            SongChoice(labels.getOrNull(project.files.indexOfFirst { it.id == voice }).orEmpty(), labels) { voice = project.files[labels.indexOf(it)].id }
            Text("伴奏", color = MusicMuted, fontSize = 12.sp)
            SongChoice(labels.getOrNull(project.files.indexOfFirst { it.id == back }).orEmpty(), labels) { back = project.files[labels.indexOf(it)].id }
        }
        SongServiceCard("音量与时间对齐") {
            Row { Text("人声音量", Modifier.weight(1f)); Text("${(voiceGain * 100).toInt()}%", color = MusicMuted) }
            Slider(voiceGain, { voiceGain = it }, valueRange = 0f..2f)
            Row { Text("伴奏音量", Modifier.weight(1f)); Text("${(backGain * 100).toInt()}%", color = MusicMuted) }
            Slider(backGain, { backGain = it }, valueRange = 0f..2f)
            OutlinedTextField(offset, { offset = it }, label = { Text("人声偏移（毫秒）") }, supportingText = { Text("正数延后，负数提前；范围 -5000 到 5000") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { offset = ((offset.toIntOrNull() ?: 0) - 10).coerceAtLeast(-5000).toString() }, modifier = Modifier.weight(1f)) { Text("提前 10 ms") }
                OutlinedButton(onClick = { offset = ((offset.toIntOrNull() ?: 0) + 10).coerceAtMost(5000).toString() }, modifier = Modifier.weight(1f)) { Text("延后 10 ms") }
            }
            Text("如果叠加峰值过高，会共同降低音量避免破音。", color = MusicMuted, fontSize = 12.sp)
        }
        Button(enabled = back != null && voice != null && back != voice && offset.toIntOrNull()?.let { it in -5000..5000 } == true && !submitting, modifier = Modifier.fillMaxWidth(), onClick = { action {
            submitting = true; try { runtime.mix(project.id, back!!, voice!!, backGain, voiceGain, offset.toInt()); close() } finally { submitting = false }
        } }) { Text(if(submitting) "准备中" else "合成并保存成品") }
        Text("原曲和分轨保持。完成后可播放、导出，加入星河音乐。", color = MusicMuted, fontSize = 12.sp)
    }
}
