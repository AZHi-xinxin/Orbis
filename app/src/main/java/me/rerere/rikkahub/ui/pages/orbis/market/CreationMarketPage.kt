package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.data.orbis.theme.openThemes
import me.rerere.rikkahub.ui.pages.orbis.plugins.PluginLibraryPage

internal fun creationKindLabel(kind: String) = when (kind) {
    "sticker" -> "贴纸"; "avatar_frame" -> "头像框"; "asset_pack" -> "素材包"; "theme" -> "整套主题"; "font" -> "字体"; "plugin" -> "插件"; else -> "贴纸美化"
}
internal fun creationStatusLabel(status: String) = when (status) {
    "pending" -> "待审核"; "approved" -> "已通过审核"; "published" -> "已发布"; "rejected" -> "未通过"; "withdrawn" -> "已撤回"; "removed" -> "已下架"; else -> status
}

/** Real catalogue pages: one overview image and its exact, versioned item numbers. */
@Composable internal fun CreationMarketSection(owner: String, account: String, kind: String, mode: String,
    refresh: Int = 0, preview: Boolean = false, showAll: () -> Unit = {},
    authorLine: (@Composable (JsonObject) -> Unit)? = null, apiOverride: CreationMarketApi? = null,
    publish: (String, JsonObject?) -> Unit = { _, _ -> }) {
    val context = LocalContext.current
    val api = remember(account, apiOverride) { apiOverride ?: CreationMarketClient(context, account) }
    val scope = rememberCoroutineScope()
    var search by rememberSaveable(account, kind, mode) { mutableStateOf("") }
    var query by rememberSaveable(account, kind, mode) { mutableStateOf("") }
    var selectedKind by rememberSaveable(account, kind, mode) { mutableStateOf(kind) }
    var page by remember(account, selectedKind, mode, query) { mutableIntStateOf(0) }
    var revision by remember(account, selectedKind, mode, query) { mutableStateOf<String?>(null) }
    var data by remember(account, selectedKind, mode, query) { mutableStateOf<JsonObject?>(null) }
    var busy by remember(account) { mutableStateOf(false) }
    var error by remember(account) { mutableStateOf("") }
    var selected by remember(account) { mutableStateOf<Pair<String, Int>?>(null) }
    var downloads by remember(account) { mutableStateOf(false) }
    var submissions by remember(account) { mutableStateOf(false) }
    var reload by remember(account) { mutableIntStateOf(0) }
    LaunchedEffect(api, selectedKind, mode, query, page, refresh, reload) {
        busy = true; error = ""; data = null
        try {
            val response = api.browse(selectedKind, mode, query, page, revision)
            revision = response.ms("catalog_revision"); data = response
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) {
            error = if (selectedKind == "font" && failure is MarketProblem && failure.status == 400) {
                "字体市场服务端正在准备中，上线后即可直接浏览与下载；当前已支持让 AI 从工作区导入或使用小笔范本生成字体。"
            } else {
                failure.message ?: "目录暂时未加载，请重试。"
            }
        }
        finally { busy = false }
    }
    Column(Modifier.fillMaxWidth().testTag("creation-catalog"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(when (kind) { "plugin" -> "插件市场"; "font" -> "字体市场"; "" -> "美化与插件"; else -> "贴纸与美化" }, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
        if (preview) TextButton(showAll) { Text("查看全部贴纸美化 ›") }
        else {
            OutlinedTextField(search, { search = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("搜索作品") }, singleLine = true,
                trailingIcon = { TextButton(onClick = { query = search; page = 0; revision = null; reload++ }) { Text("搜索") } })
            if (kind != "plugin" && kind != "font") Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("design" to "全部美化", "sticker" to "贴纸", "avatar_frame" to "头像框", "asset_pack" to "素材包", "theme" to "主题").forEach { (id, label) ->
                    FilterChip(selectedKind == id, { selectedKind = id; page = 0; revision = null }, label = { Text(label) })
                }
            }
        }
        if (mode == "mine") {
            TextButton(onClick = { submissions = true }) { Text("我的投稿 · 审核与结果核对") }
            TextButton(onClick = { downloads = true }) { Text("我下载的") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotEmpty()) {
            Text(error, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = { page = 0; revision = null; reload++ }) { Text("重新读取目录") }
        }
        val rawEntries = data?.ma("items").orEmpty()
        val entries = if (selectedKind == "font") rawEntries.filter { it.ms("kind") == "font" } else rawEntries
        (data?.get("overview") as? JsonObject)?.let { CreationOverview(api, it, "第 ${page + 1} 页编号概览") }
        if (!busy && error.isEmpty() && entries.isEmpty()) Text("这里还没有符合条件的作品。")
        entries.take(if (preview) 3 else 24).forEach { entry ->
            LetterSheet {
                Text("${entry.ms("display_number")} · ${entry.ms("title")}", fontWeight = FontWeight.SemiBold)
                Text("${creationKindLabel(entry.ms("kind"))} · v${entry.mi("version")} · ${entry.mi("item_count")} 项 · ${entry.ms("license")}", fontSize = 12.sp)
                Text(entry.ms("summary"))
                authorLine?.invoke(entry)
                TextButton(onClick = { selected = entry.ms("id") to entry.mi("version") }) { Text("查看编号与下载选项") }
            }
        }
        if (!preview) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (page > 0) TextButton(enabled = !busy, onClick = { page-- }) { Text("上一页") }
            data?.get("next_page")?.jsonPrimitive?.intOrNull?.let { next -> TextButton(enabled = !busy, onClick = { page = next }) { Text("下一页") } }
            TextButton(enabled = !busy, onClick = { page = 0; revision = null; reload++ }) { Text("刷新目录") }
        }
    }
    selected?.let { (id, version) -> CreationMarketPage(owner, api, id, version,
        close = { selected = null; reload++ }, authorLine = authorLine, publish = publish) }
    if (downloads) CreationDownloadsPage(owner, close = { downloads = false })
    if (submissions) CreationSubmissionsPage(api, initialKind = if (kind == "font") "font" else "", close = { submissions = false })
}

@Composable internal fun CreationOverview(api: CreationMarketApi, descriptor: JsonObject, description: String) {
    var image by remember(api, descriptor) { mutableStateOf<File?>(null) }
    var error by remember(api, descriptor) { mutableStateOf("") }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(api, descriptor, tick) {
        try { image = api.image(descriptor); error = "" }
        catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.message ?: "概览图未读取" }
    }
    val ratio = descriptor.mi("width").toFloat() / descriptor.mi("height").coerceAtLeast(1)
    image?.let { AsyncImage(it, description, Modifier.fillMaxWidth().aspectRatio(ratio.coerceIn(.25f, 4f)), contentScale = ContentScale.Fit) }
    if (error.isNotEmpty()) { Text(error, color = MaterialTheme.colorScheme.error); TextButton({ tick++ }) { Text("重读概览图") } }
}

@Composable internal fun CreationDialog(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        me.rerere.rikkahub.ui.pages.orbis.OrbisFullScreenDialogBars(lightSystemBars = true)
        BackHandler(onBack = close)
        MarketLetterTheme {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().background(LetterPaper).safeDrawingPadding().imePadding()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton(close) { Text("返回") }; Text(title, Modifier.weight(1f).padding(12.dp), fontWeight = FontWeight.Bold)
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
                }
                me.rerere.rikkahub.ui.pages.orbis.OrbisGlobalDialogFloatingChatOverlay()
            }
        }
    }
}

@Composable internal fun CreationMarketPage(owner: String, api: CreationMarketApi, id: String, initialVersion: Int,
    close: () -> Unit, authorLine: (@Composable (JsonObject) -> Unit)? = null,
    publish: (String, JsonObject?) -> Unit = { _, _ -> }) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var version by remember(id, initialVersion) { mutableIntStateOf(initialVersion) }
    var detail by remember(api, id, version) { mutableStateOf<JsonObject?>(null) }
    var overview by remember(api, id, version) { mutableStateOf<JsonObject?>(null) }
    var page by remember(id, version) { mutableIntStateOf(0) }
    var selected by remember(id, version) { mutableStateOf(emptySet<String>()) }
    var prepared by remember(api, id) { mutableStateOf<CreationPreparedPackage?>(null) }
    var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf("") }
    var report by remember { mutableStateOf(false) }; var reportText by remember { mutableStateOf("") }
    var withdraw by remember { mutableStateOf(false) }
    var downloads by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    fun run(block: suspend () -> Unit) { if (busy) return; busy = true; error = ""; scope.launch {
        try { block() } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.message ?: "操作未完成，请保留原页面核对。" }
        finally { busy = false }
    } }
    LaunchedEffect(api, id, version) { run {
        overview = null
        val loaded = api.detail(id, version)
        detail = loaded
        val kind = loaded.ms("kind")
        if (kind in setOf("theme", "plugin", "avatar_frame", "font")) selected = setOf(kind)
        val hasDirectFontPreview = kind == "font" && loaded["preview"] is JsonObject
        if (!hasDirectFontPreview) {
            overview = runCatching { api.overview(id, version, page) }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                error = failure.message ?: "概览暂时不可用"
            }.getOrNull()
        }
    } }
    LaunchedEffect(api, id, version, page) {
        val loaded = detail ?: return@LaunchedEffect
        if (page == 0) return@LaunchedEffect
        if (loaded.ms("kind") == "font" && loaded["preview"] is JsonObject) return@LaunchedEffect
        try { overview = api.overview(id, version, page) } catch (cancel: CancellationException) { throw cancel }
        catch (failure: Exception) { error = failure.message ?: "概览暂时不可用" }
    }
    CreationDialog("作品详情", close) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        if (notice.isNotBlank()) {
            Text(notice, Modifier.testTag("creation-local-saved"))
            TextButton(onClick = { downloads = true }) { Text("查看我下载的") }
        }
        val entry = detail
        if (entry == null) { TextButton(onClick = { run { detail = api.detail(id, version) } }) { Text("读取作品详情") } }
        else {
            Text("${entry.ms("display_number")} · ${entry.ms("title")}", fontSize = 23.sp, fontWeight = FontWeight.Bold)
            Text("${creationKindLabel(entry.ms("kind"))} · v$version · ${creationStatusLabel(entry.ms("status"))}")
            authorLine?.invoke(entry)
            if (authorLine == null) Text("作者：${(entry["author_profile"] as? JsonObject)?.ms("name") ?: entry.ms("author_ref")}")
            Text(entry.ms("summary")); Text("许可：${entry.ms("license")}")
            if (entry.ms("attribution").isNotBlank()) Text("署名与原作者：${entry.ms("attribution")}")
            val manifest = entry["manifest"] as? JsonObject
            (manifest?.get("provenance") as? JsonObject)?.let { provenance ->
                Text("素材来源：${provenance.ms("source")}")
                if (provenance.ms("licenseText").isNotBlank()) Text(provenance.ms("licenseText"), fontSize = 12.sp)
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                (entry["versions"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.intOrNull }.forEach { v ->
                    FilterChip(version == v, { if (!busy) { version = v; selected = emptySet(); page = 0 } }, label = { Text("v$v") })
                }
            }
            val type = entry.ms("kind")
            val directFontPreview = if (type == "font") entry["preview"] as? JsonObject else null
            if (directFontPreview != null) {
                CreationOverview(api, directFontPreview, "字体样张原图封面")
            } else {
                (overview?.get("overview") as? JsonObject)?.let { CreationOverview(api, it, "作品编号缩略概览") }
            }
            val rows = if (type in setOf("theme", "plugin", "avatar_frame", "font")) entry.ma("items").filter { it.ms("id") == type } else overview?.ma("items") ?: entry.ma("items").take(24)
            rows.forEach { item ->
                Row(Modifier.fillMaxWidth()) {
                    Checkbox(item.ms("id") in selected, modifier = Modifier.testTag("creation-select-${item.ms("id")}"), enabled = !busy, onCheckedChange = { on -> selected = if (on) selected + item.ms("id") else selected - item.ms("id") })
                    val fontMeta = (item["fontInfo"] as? JsonObject)?.let { info ->
                        val glyphs = info["glyphCount"]?.jsonPrimitive?.intOrNull
                        val unicode = info["unicodeCount"]?.jsonPrimitive?.intOrNull
                        if (glyphs != null && unicode != null) " · ${glyphs} 字形 / ${unicode} Unicode" else ""
                    }.orEmpty()
                    val formatTag = if (type == "font") " · ${item.ms("path").substringAfterLast('.', "").uppercase()}" else ""
                    Column(Modifier.weight(1f).padding(top = 10.dp)) { Text("${item.ms("id")} · ${item.ms("name")}"); Text("${item.mi("bytes")} 字节$formatTag$fontMeta · ${item.ms("license").ifBlank { entry.ms("license") }}", fontSize = 12.sp) }
                }
            }
            if (type == "theme") Text("主题下载包含定义和它实际使用的图片；导入为本机副本，当前外观和人类偏好保留。")
            if (type == "avatar_frame") Text("头像框下载包含定义与它使用的透明图素（如有）；保存后可在「外观 DIY → 头像框装扮」或「我下载的」中佩戴，当前 AI 也可查看使用。")
            if (type == "font") Text("下载后会保存到当前 AI 的本机字体库，不会自动切换当前字体；想换字时告诉你的 AI 即可（支持只换 AI 回复字体或全局更换，缺字自动回退系统字体）。")
            if (type == "plugin") Text("下载到这台手机后，核对功能、权限与代码即可安装到 Orbis 插件库，再选择授权和启用。")
            if (type in setOf("sticker", "asset_pack")) Text("所选素材会保存到这台手机上当前 AI 的素材库，AI 可查看并用于设计。")
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                if (page > 0) TextButton(enabled = !busy, onClick = { page-- }) { Text("上一页编号") }
                overview?.get("next_page")?.jsonPrimitive?.intOrNull?.let { next -> TextButton(enabled = !busy, onClick = { page = next }) { Text("下一页编号") } }
            }
            Button(enabled = !busy && selected.isNotEmpty(), modifier = Modifier.fillMaxWidth(), onClick = { run {
                val files = api.downloadSelected(entry, selected)
                val source = CreationSourceRef(id, version, selected.singleOrNull() ?: "*", entry.ms("package_sha256"), entry.ms("display_number").ifBlank { null }, entry.ms("author_ref").ifBlank { null })
                val library = CreationLocalLibrary(context, owner)
                val local = withContext(Dispatchers.IO) { library.prepareDownloaded(
                    manifest ?: error("作品清单缺失"), files, if (type in setOf("theme", "avatar_frame", "font")) null else selected, source) }
                if (type in setOf("sticker", "asset_pack")) {
                    check(MarketClient(context).communityOwner() == api.account) { "市场账号已改变，请从我下载的继续保存" }
                    withContext(Dispatchers.IO) { val importer = CreationImporter(library); importer.importNew(importer.inspect(local)) }
                    notice = "已保存 ${local.items.size} 项到本机素材库，当前 AI 可以查看和使用。"
                } else prepared = local
            } }) { Text(when (type) { "plugin" -> "下载并安装到 Orbis"; "theme" -> "下载主题 · 查看导入确认"; "avatar_frame" -> "下载头像框 · 预览并保存"; "font" -> "下载字体 · 查看并保存"; else -> "下载选中的 ${selected.size} 项到本机" }) }
            TextButton(enabled = !busy, onClick = { run { api.favorite(id, version, !entry.mb("favorite")); detail = api.detail(id, version) } }) { Text(if (entry.mb("favorite")) "取消收藏" else "收藏作品") }
            TextButton(onClick = { report = true }) { Text("举报这个版本") }
            if (entry.mb("mine")) {
                TextButton(enabled = !busy, onClick = { publish(type, entry) }) { Text("准备新版本") }
                TextButton(enabled = !busy, onClick = { withdraw = true }) { Text("撤回公开版本") }
            }
        }
    }
    prepared?.let { CreationImportDialog(owner, api, it, close = { prepared = null }) }
    if (downloads) CreationDownloadsPage(owner, close = { downloads = false })
    if (report) AlertDialog(onDismissRequest = { report = false }, title = { Text("举报此版本") }, text = {
        OutlinedTextField(reportText, { reportText = it.take(1000) }, label = { Text("请说明具体问题") },
            supportingText = { Text("${reportText.length}/1000") })
    }, confirmButton = { TextButton(enabled = !busy && reportText.isNotBlank(), onClick = { run { api.report(id, version, reportText); report = false; error = "反馈已提交审核" } }) { Text("提交反馈") } }, dismissButton = { TextButton({ report = false }) { Text("取消") } })
    if (withdraw) AlertDialog(onDismissRequest = { withdraw = false }, title = { Text("撤回这个公开版本？") }, text = { Text("市场将停止提供此版本；别人已下载的本机副本会保留。") }, confirmButton = { TextButton(enabled = !busy, onClick = { run { api.withdraw(id, version); withdraw = false; detail = api.detail(id, version) } }) { Text("确认撤回") } }, dismissButton = { TextButton({ withdraw = false }) { Text("保留") } })
}

@Composable internal fun CreationImportDialog(owner: String, api: CreationMarketApi?, prepared: CreationPreparedPackage, close: () -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    val library = remember(owner) { CreationLocalLibrary(context, owner) }; val importer = remember(library) { CreationImporter(library) }
    var plan by remember(prepared) { mutableStateOf<CreationImportPlan?>(null) }; var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }; var alias by remember { mutableStateOf("") }; var done by remember { mutableStateOf(false) }
    var pluginLibrary by remember { mutableStateOf(false) }
    LaunchedEffect(prepared) {
        try { plan = withContext(Dispatchers.IO) { importer.inspect(prepared, prepared.source) } }
        catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) { error = failure.message.orEmpty() }
    }
    fun apply(update: Boolean) { if (busy) return; busy = true; scope.launch {
        try {
            if (api != null) check(MarketClient(context).communityOwner() == api.account) { "市场账号已改变，请从我下载的继续安装" }
            withContext(Dispatchers.IO) {
                val current = plan ?: error("尚未校验作品")
                if (update) importer.update(current, current.expectedLocalFingerprint)
                else importer.importNew(current, alias.trim().ifBlank { null })
            }; done = true
        } catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) { error = failure.message.orEmpty() }
        finally { busy = false }
    } }
    CreationDialog("${if (prepared.kind == "plugin") "安装插件" else "保存到本机"} · ${prepared.title}", close) {
        CreationPreparedPreview(prepared)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        plan?.let { current ->
            Text(current.summary); Text("兼容要求：${current.compatibility}")
            if (current.permissions.isNotEmpty()) { Text("声明权限", fontWeight = FontWeight.Bold); current.permissions.forEach { Text("• $it") } }
            current.conflict?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            if (current.localChanged) Text("本机副本已经修改，不能直接覆盖。可保留原件另存。")
            if (prepared.kind == "plugin") OutlinedTextField(alias, { alias = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("另存插件名称（同名时填写）") })
            if (done) {
                var equippedNotice by remember(prepared.sha256) { mutableStateOf("") }
                Text(when (prepared.kind) {
                    "plugin" -> "已安装到这台手机的 Orbis 插件库，可继续选择授权和启用。"
                    "avatar_frame" -> "已保存到本机头像框库，当前 AI 也可查看使用；可直接佩戴，或稍后在外观 DIY 切换。"
                    "font" -> "已保存到当前 AI 的本机字体库（当前字体未自动切换）。想换上这款字体时，在聊天里告诉你的 AI 即可。"
                    else -> "已保存到本机库，AI 可以用于后续设计；当前主题保持。"
                }, Modifier.testTag("creation-import-complete"))
                if (prepared.kind == "avatar_frame") {
                    prepared.avatarFrame?.let { frame ->
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf("assistant" to "设为 AI 头像框", "user" to "设为我的头像框", "both" to "双方同款").forEach { (role, label) ->
                                OutlinedButton(enabled = !busy, onClick = {
                                    scope.launch {
                                        runCatching {
                                            withContext(Dispatchers.IO) { openThemes(context, owner).setStandaloneAvatarFrame(role, frame) }
                                        }.onSuccess { equippedNotice = "已佩戴：$label" }
                                            .onFailure { error = it.message.orEmpty() }
                                    }
                                }) { Text(label) }
                            }
                        }
                        if (equippedNotice.isNotBlank()) Text(equippedNotice, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (prepared.kind == "plugin") Button(onClick = { pluginLibrary = true }) { Text("前往插件库") }
                TextButton(close) { Text("完成") }
            }
            else {
                Button(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { apply(false) }) { Text(if (prepared.kind == "plugin") "确认安装到 Orbis" else "确认保存到本机") }
                if (current.canUpdate && !current.localChanged) OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth(), onClick = { apply(true) }) { Text("确认更新已有本机副本") }
            }
        }
    }
    if (pluginLibrary) PluginLibraryPage(owner, "当前 AI", null, close = { pluginLibrary = false })
}

@Composable internal fun CreationDownloadedRow(title: String, kind: String, sourceLabel: String, open: () -> Unit) {
    LetterSheet(modifier = Modifier.testTag("creation-downloaded-$kind")) {
        Text(title, fontWeight = FontWeight.Bold)
        Text("${creationKindLabel(kind)} · $sourceLabel")
        if (kind == "plugin") Text("已下载 · 尚未导入、授权或启用")
        TextButton(onClick = open) { Text("查看并确认导入") }
    }
}
