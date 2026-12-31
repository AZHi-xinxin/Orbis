package me.rerere.rikkahub.ui.pages.orbis.market

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.community.CommunityClient
import me.rerere.rikkahub.data.orbis.market.*
import me.rerere.rikkahub.ui.pages.orbis.ThemeChatPreview
import me.rerere.rikkahub.data.orbis.theme.ThemeSticker
import me.rerere.rikkahub.ui.components.message.OrbisAvatarWithFrame
import me.rerere.rikkahub.ui.components.message.ThemeBubbleSticker
import me.rerere.rikkahub.ui.floating.LoadedPopupSkin
import me.rerere.rikkahub.ui.floating.OrbisPopupSkinPreviewCard
import me.rerere.rikkahub.ui.floating.parsePopupSkin
import me.rerere.rikkahub.ui.floating.resolveOrbisFloatingCardStyle

@Composable internal fun CreationPreparedPreview(prepared: CreationPreparedPackage) {
    val context = LocalContext.current
    var assets by remember(prepared.sha256) { mutableStateOf(emptyMap<String, String>()) }
    var image by remember(prepared.sha256) { mutableStateOf<File?>(null) }
    var fontFile by remember(prepared.sha256) { mutableStateOf<File?>(null) }
    var popupFrameFile by remember(prepared.sha256) { mutableStateOf<File?>(null) }
    var error by remember(prepared.sha256) { mutableStateOf("") }
    LaunchedEffect(prepared.sha256) {
        try { withContext(Dispatchers.IO) {
            val root = File(context.cacheDir.canonicalFile, "creation-preview/${prepared.sha256}")
            check(root.canonicalFile == root.absoluteFile && (root.isDirectory || root.mkdirs()))
            val map = linkedMapOf<String, String>()
            var framePreview: File? = null
            prepared.items.filter { it.kind == "image" }.forEach { item ->
                val file = File(root, item.path.substringAfterLast('/'))
                check(file.canonicalFile == file.absoluteFile)
                if (!file.exists()) file.writeBytes(prepared.archive.files.getValue(item.path))
                map[file.name] = file.toURI().toString()
                if (prepared.popupSkin?.frame == file.name) framePreview = file
            }
            val fontPreviewFile = prepared.fontItem?.let { item ->
                val file = File(root, item.path)
                check(file.canonicalFile == file.absoluteFile)
                if (!file.exists()) file.writeBytes(prepared.archive.files.getValue(item.path))
                file
            }
            val preview = prepared.previewBytes?.let { bytes -> File(root, "preview.png").apply { if (!exists()) writeBytes(bytes) } }
            withContext(Dispatchers.Main) { assets = map; image = preview; fontFile = fontPreviewFile; popupFrameFile = framePreview }
        } } catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) { error = failure.message.orEmpty() }
    }
    Text("发布内容预览", fontWeight = FontWeight.Bold)
    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
    prepared.theme?.let { theme -> ThemeChatPreview(theme, image = theme.background.asset?.let { assets[it] }, assets = assets, animate = false, compact = true) }
    prepared.avatarFrame?.let { frame ->
        Text(if (frame.hasMotion()) "原生动态头像框 · 实时效果预览" else "原生头像框 · 效果预览", fontSize = 12.sp)
        Box(Modifier.fillMaxWidth().height(128.dp), contentAlignment = Alignment.Center) {
            OrbisAvatarWithFrame(
                avatarSize = 54.dp,
                frame = frame,
                assets = assets,
            ) { clipMod ->
                Box(
                    modifier = clipMod.background(Color(0xFFD9CFC2)),
                    contentAlignment = Alignment.Center,
                ) { Text("✦", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color(0xFF4A3D31)) }
            }
        }
    }
    prepared.popupSkin?.let { skin ->
        var brightBackdrop by remember(prepared.sha256) { mutableStateOf(false) }
        val loadedPreview = remember(skin, popupFrameFile) {
            LoadedPopupSkin(id = prepared.sha256, definition = skin, frameFile = popupFrameFile)
        }
        val resolved = remember(loadedPreview) {
            resolveOrbisFloatingCardStyle(presetKey = skin.base, activeSkin = loadedPreview)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("独立弹窗美化实时预览 · ${skin.name}", fontSize = 12.sp)
            TextButton(onClick = { brightBackdrop = !brightBackdrop }) {
                Text(if (brightBackdrop) "切夜色底" else "切白底图", fontSize = 12.sp)
            }
        }
        OrbisPopupSkinPreviewCard(style = resolved, brightBackdrop = brightBackdrop)
    }
    if (prepared.theme == null && prepared.avatarFrame == null && prepared.popupSkin == null) {
        image?.let { AsyncImage(it, "作品原件预览", Modifier.fillMaxWidth().heightIn(max = 320.dp), contentScale = ContentScale.Fit) }
        if (prepared.kind == "asset_pack") prepared.items.filter { it.kind == "image" }.forEach { item ->
            Text("${item.id} · ${item.name}", fontSize = 12.sp)
            assets[item.path.substringAfterLast('/')]?.let { AsyncImage(it, item.name, Modifier.fillMaxWidth().height(140.dp), contentScale = ContentScale.Fit) }
        }
    }
    if (prepared.kind == "font") {
        val loadedFamily = remember(fontFile) {
            fontFile?.let { me.rerere.rikkahub.ui.theme.loadCustomFontFamilyWithFallback(it) }
        }
        prepared.fontItem?.let { item ->
            Text("自定义字体实时样张 · ${item.path.substringAfterLast('.').uppercase()} · ${"%.1f".format(item.bytes / 1024.0)} KB", fontSize = 12.sp)
        }
        if (loadedFamily != null) {
            LetterSheet(padding = 14.dp) {
                Text("春风吹过窗台 · 落笔生花", fontFamily = loadedFamily, fontSize = 20.sp, lineHeight = 30.sp)
                Text("星星 · 啊啊啊啊啊 · 一山一水　一日一月", fontFamily = loadedFamily, fontSize = 18.sp, lineHeight = 28.sp)
                Text("Aa Bb Cc Dd 0123456789", fontFamily = loadedFamily, fontSize = 16.sp, lineHeight = 24.sp)
            }
        }
    }
    if (prepared.kind == "plugin") {
        Text("插件声明预览 · 不执行代码", fontWeight = FontWeight.Bold)
        Text("兼容：${prepared.compatibility}")
        Text("权限：${prepared.permissions.joinToString("、").ifBlank { "未声明额外权限" }}")
        var expanded by remember(prepared.sha256) { mutableStateOf(false) }
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起插件定义" else "查看插件代码与定义") }
        if (expanded) Text(prepared.archive.files["plugin.json"]?.toString(Charsets.UTF_8).orEmpty(), fontSize = 12.sp)
    }
    prepared.items.filter { it.kind == "vector" }.forEach { item ->
        Text("${item.id} · ${item.name} · 原生矢量贴纸")
        val sticker = remember(prepared.sha256, item.id) { creationJson.decodeFromString<ThemeSticker>(prepared.archive.files.getValue(item.path).toString(Charsets.UTF_8)) }
        Box(Modifier.fillMaxWidth().height(180.dp)) { ThemeBubbleSticker(sticker.copy(anchor = "topCenter", size = 144, inset = 0), null, null) }
    }
    Text("${prepared.items.size} 项 · ${prepared.packageFile.length()} 字节 · ${prepared.manifest.ms("license")}", fontSize = 12.sp)
}

/** The public consent is a separate final step after a real, local package has been prepared. */
@Composable internal fun CreationPublicConfirmation(checked: Boolean, enabled: Boolean, changed: (Boolean) -> Unit, submit: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row { Checkbox(checked, changed, enabled = enabled, modifier = Modifier.testTag("creation-public-consent"))
            Text("我有权公开分享所列文件、代码与素材，署名和许可准确；审核通过后其他人和 AI 可按该许可下载。", Modifier.weight(1f).padding(top = 10.dp)) }
        Button(enabled = enabled && checked, onClick = submit, modifier = Modifier.fillMaxWidth().testTag("creation-public-submit")) { Text("确认公开清单并提交审核") }
    }
}

@Composable internal fun CreationSubmissionPage(owner: String, account: String, initialKind: String,
    update: JsonObject? = null, close: () -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    val client = remember(account) { CreationMarketClient(context, account) }
    val library = remember(owner, account) { CreationLocalLibrary(context, owner) }
    val updateManifest = update?.get("manifest") as? JsonObject
    val updateProvenance = updateManifest?.get("provenance") as? JsonObject
    val updateTags = (updateManifest?.get("tags") as? JsonArray).orEmpty()
        .mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
        .joinToString(" ")
    var candidates by remember { mutableStateOf(emptyList<CreationLocalCandidate>()) }
    var publishDrafts by remember { mutableStateOf(emptyList<CreationLocalPublishDraft>()) }
    var chosen by remember { mutableStateOf<CreationLocalCandidate?>(null) }
    var pickedAssets by remember { mutableStateOf(emptySet<String>()) }
    var fileBytes by remember { mutableStateOf<ByteArray?>(null) }
    var draftSource by remember { mutableStateOf<CreationPreparedPackage?>(null) }
    var authorNeedsSelection by remember(account) { mutableStateOf(false) }
    var title by rememberSaveable(account) { mutableStateOf(update?.ms("title").orEmpty()) }
    var summary by rememberSaveable(account) { mutableStateOf(update?.ms("summary").orEmpty()) }
    var license by rememberSaveable(account) { mutableStateOf(update?.ms("license")?.ifBlank { null } ?: "CC0-1.0") }
    var attribution by rememberSaveable(account) { mutableStateOf(update?.ms("attribution").orEmpty()) }
    var derived by rememberSaveable(account) { mutableStateOf(updateProvenance?.ms("type") == "derived") }
    var source by rememberSaveable(account) { mutableStateOf(updateProvenance?.ms("source")?.ifBlank { null } ?: "作者原创") }
    var licenseText by rememberSaveable(account) { mutableStateOf(updateProvenance?.ms("licenseText").orEmpty()) }
    var tags by rememberSaveable(account) { mutableStateOf(updateTags) }
    var author by rememberSaveable(account) { mutableStateOf(update?.ms("author_ref") ?: "human:$account") }
    var identities by remember { mutableStateOf(emptyList<JsonObject>()) }
    var prepared by remember(account) { mutableStateOf<CreationPreparedPackage?>(null) }
    var consent by remember { mutableStateOf(false) }; var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }; var result by remember { mutableStateOf<JsonObject?>(null) }
    var pending by remember(account) { mutableStateOf<JsonObject?>(null) }; var guide by remember { mutableStateOf<JsonObject?>(null) }
    fun dirty() { prepared = null; consent = false; result = null }
    fun run(block: suspend () -> Unit) { if (busy) return; busy = true; error = ""; scope.launch {
        try { check(MarketClient(context).communityOwner() == account) { "市场账号已改变，请重新打开发布页面" }; block() }
        catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) { error = failure.message ?: "提交结果未确认。请核对原投稿回执，勿新建重复投稿。" }
        finally { pending = runCatching { client.pending() }.getOrNull(); busy = false }
    } }
    fun fontGuideSupported(value: JsonObject): Boolean {
        val categories = (value["categories"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull }
        val fontBytes = (value["limits"] as? JsonObject)?.get("font_bytes")?.jsonPrimitive?.longOrNull ?: 0L
        return "font" in categories && fontBytes > 0L
    }
    LaunchedEffect(owner, account, initialKind) { run {
        candidates = withContext(Dispatchers.IO) { library.candidates() }
        publishDrafts = withContext(Dispatchers.IO) {
            if (initialKind == "font") library.listPublishDraftSummaries("font") else emptyList()
        }
        pending = client.pending()
        guide = try {
            val loaded = client.guide(if (initialKind == "font") "font" else "")
            if (initialKind == "font" && !fontGuideSupported(loaded)) {
                error = "字体市场服务端尚未上线，当前可先生成本地字体包预览，待服务端上线后提交审核。"
                null
            } else loaded
        } catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) {
            if (initialKind == "font" && failure is MarketProblem && failure.status == 400) {
                error = "字体市场服务端尚未上线，当前可先生成本地字体包预览，待服务端上线后提交审核。"
                null
            } else throw failure
        }
        identities = CommunityClient(context).identities().filter { it.ms("kind") == "ai" }
    } }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) run {
            val bytes = withContext(Dispatchers.IO) {
                val reportedSize = runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
                }.getOrNull()
                if (reportedSize != null && reportedSize > 0L) {
                    require(reportedSize <= CREATION_PACKAGE_BYTES.toLong()) { "文件超过 64 MiB" }
                    ensureCreationMemoryBudget(reportedSize * 3, "当前可用内存不足，无法加载该文件，请关闭其他页面后重试")
                }
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val output = ByteArrayOutputStream(); val buffer = ByteArray(65536)
                    while (true) {
                        val n = input.read(buffer); if (n < 0) break
                        check(output.size().toLong() + n <= CREATION_PACKAGE_BYTES.toLong()) { "文件超过 64 MiB" }
                        output.write(buffer, 0, n)
                    }
                    ensureCreationMemoryBudget(output.size().toLong() * 2, "当前可用内存不足，无法加载该文件，请关闭其他页面后重试")
                    output.toByteArray()
                } ?: error("无法读取所选文件")
            }
            dirty(); chosen = null; pickedAssets = emptySet(); draftSource = null
            // Reject popup_skin bundles/JSON immediately at file selection: official market downloads only.
            val isPopupSkinFile = withContext(Dispatchers.IO) {
                if (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) {
                    runCatching { decodeCreationPackage(bytes).manifest.kind == "popup_skin" }.getOrDefault(false)
                } else {
                    runCatching { parsePopupSkin(bytes.toString(Charsets.UTF_8)); true }.getOrDefault(false)
                }
            }
            if (isPopupSkinFile) {
                fileBytes = null
                error = "弹窗美化仅提供市场官方成品，不支持个人投稿或自制；请前往市场「弹窗」分类直接下载使用。"
                return@run
            }
            fileBytes = bytes
            // Existing public packages keep the author's license and provenance intact.
            if (bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()) {
                val imported = withContext(Dispatchers.IO) { library.prepareFile(bytes) }
                val metadata = imported.archive.manifest.metadata()
                title = metadata.title; summary = metadata.summary; license = metadata.license; attribution = metadata.attribution
                derived = metadata.provenance.type == "derived"; source = metadata.provenance.source; licenseText = metadata.provenance.licenseText.orEmpty(); tags = metadata.tags.joinToString(" ")
            }
        }
    }
    CreationDialog(if (update == null) "发布作品" else "准备 v${update.mi("version") + 1}", close) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        pending?.let { operation -> CreationPendingSubmission(operation, busy,
            reconcile = { run {
                val found = client.reconcile()
                result = found
                if (found != null) {
                    withContext(Dispatchers.IO) { library.completePublishDraftByHash(found.ms("package_sha256")) }
                    if (initialKind == "font") publishDrafts = withContext(Dispatchers.IO) { library.listPublishDraftSummaries("font") }
                } else error = "还没有找到回执。可稍后再查，或用原编号重试相同文件。"
            } },
            retry = { run {
                val sent = client.retryPending()
                result = sent
                withContext(Dispatchers.IO) { library.completePublishDraftByHash(sent.ms("package_sha256")) }
                if (initialKind == "font") publishDrafts = withContext(Dispatchers.IO) { library.listPublishDraftSummaries("font") }
            } }, clear = { run { client.clearRejected() } }) }
        result?.let { submitted ->
            Text("${creationStatusLabel(submitted.ms("status"))} · ${submitted.ms("submission_id")}", fontWeight = FontWeight.Bold)
            Text("已接收这份固定文件。审核进展可在市场→我的创作→我的投稿查看。")
            if (submitted.ms("review_reason").isNotBlank()) Text(submitted.ms("review_reason"))
        }
        if (result == null && pending == null) {
            Text("1 · 选择本机作品", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Text("只分享所选设计、素材或插件定义。聊天、密钥、权限开关与运行状态不会进入作品包。")
            if (publishDrafts.isNotEmpty()) {
                LetterSheet(padding = 12.dp) {
                    Text("AI 准备的待确认字体投稿草稿（不会自动上传）", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    publishDrafts.forEach { draft ->
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(draft.title, fontWeight = FontWeight.SemiBold)
                                Text("${draft.metadata?.license ?: "待核对"} · ${draft.bytes} 字节", fontSize = 12.sp)
                            }
                            TextButton(enabled = !busy && draft.available, onClick = {
                                run {
                                    val loaded = withContext(Dispatchers.IO) { library.openPublishDraft(draft.id) }
                                    val meta = loaded.archive.manifest.metadata()
                                    dirty()
                                    chosen = null; fileBytes = null; pickedAssets = emptySet(); draftSource = loaded
                                    title = meta.title; summary = meta.summary; license = meta.license
                                    attribution = meta.attribution; derived = meta.provenance.type == "derived"
                                    source = meta.provenance.source; licenseText = meta.provenance.licenseText.orEmpty()
                                    tags = meta.tags.joinToString(" ")
                                    if (update == null) {
                                        val preferredAi = resolvePreferredAiDraftAuthor(owner, identities)
                                        if (preferredAi != null) {
                                            author = preferredAi
                                            authorNeedsSelection = false
                                        } else {
                                            author = ""
                                            authorNeedsSelection = true
                                        }
                                    }
                                    prepared = loaded
                                    consent = false
                                }
                            }) { Text("载入核对") }
                            TextButton(enabled = !busy, onClick = {
                                run {
                                    withContext(Dispatchers.IO) { library.deletePublishDraft(draft.id) }
                                    if (prepared?.localDraftId == draft.id || draftSource?.localDraftId == draft.id) {
                                        dirty()
                                        draftSource = null
                                    }
                                    publishDrafts = withContext(Dispatchers.IO) { library.listPublishDraftSummaries("font") }
                                }
                            }) { Text("删除") }
                        }
                    }
                }
            }
            OutlinedButton(enabled = !busy, onClick = { picker.launch(arrayOf("application/zip", "application/json", "image/png", "image/jpeg", "image/webp", "font/ttf", "font/otf", "application/octet-stream")) }) { Text(if (initialKind == "font") "从文件选择字体（.ttf / .otf）或作品包" else "从文件选择作品包、JSON、字体或图片") }
            fileBytes?.let { Text("已选择本机文件 · ${it.size} 字节") }
            draftSource?.let { Text("已载入 AI 待确认草稿 · ${it.title}（修改标题、简介或协议后可直接重新生成预览）", fontSize = 12.sp) }
            candidates.filter {
                when (initialKind) {
                    "plugin" -> it.kind == "plugin"
                    "theme" -> it.kind == "theme"
                    "avatar_frame" -> it.kind == "avatar_frame"
                    "font" -> it.kind == "font"
                    else -> it.kind !in setOf("plugin", "font")
                }
            }.forEach { item ->
                if (item.kind == "image" && initialKind == "asset_pack") Row {
                    Checkbox(item.assetName in pickedAssets, { on -> dirty(); fileBytes = null; chosen = null; draftSource = null; pickedAssets = if (on) pickedAssets + item.assetName!! else pickedAssets - item.assetName!! }, enabled = !busy)
                    Text(item.title, Modifier.weight(1f).padding(top = 12.dp))
                } else TextButton(enabled = !busy, onClick = { dirty(); chosen = item; fileBytes = null; pickedAssets = emptySet(); draftSource = null; if (title.isBlank()) title = item.title }) { Text("${if (chosen == item) "✓ " else ""}${creationKindLabel(if (item.kind in setOf("image", "vector")) "sticker" else item.kind)} · ${item.title}") }
            }
            if (candidates.isEmpty()) Text("当前 AI 库里没有可分享的作品，可从文件选择。")
            Text("2 · 资料、署名与来源", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            OutlinedTextField(title, { dirty(); title = it.take(80) }, Modifier.fillMaxWidth(), label = { Text("作品标题") })
            OutlinedTextField(summary, { dirty(); summary = it.take(600) }, Modifier.fillMaxWidth(), label = { Text("作品介绍与使用说明") }, minLines = 3)
            Text("署名", fontWeight = FontWeight.Bold)
            if (authorNeedsSelection && author.isBlank()) {
                Text("当前助手未在社区唯一绑定 AI 身份，请手动点选下方的署名身份后再提交。", color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                FilterChip(author == "human:$account", { consent = false; author = "human:$account"; authorNeedsSelection = false }, label = { Text("我的市场账号") })
                identities.forEach { identity -> val ref = "ai:${identity.ms("id")}"; FilterChip(author == ref, { consent = false; author = ref; authorNeedsSelection = false }, label = { Text(identity.ms("name")) }) }
            }
            Row(Modifier.horizontalScroll(rememberScrollState())) { listOf("CC0-1.0", "CC-BY-4.0", "MIT").forEach { id -> FilterChip(license == id, { dirty(); license = id }, label = { Text(id) }) } }
            Text(when (license) { "CC0-1.0" -> "允许任何人复制、修改和再分享，无署名要求。"; "CC-BY-4.0" -> "允许复制和改编，但必须保留原作者署名。"; else -> "允许按 MIT 使用与修改代码，必须保留完整许可文本。" })
            OutlinedTextField(attribution, { dirty(); attribution = it.take(2000) }, Modifier.fillMaxWidth(), label = { Text("作者署名 / 原素材署名") })
            Row { Checkbox(derived, { dirty(); derived = it }); Text("使用了其他作者的素材或代码", Modifier.weight(1f).padding(top = 12.dp)) }
            OutlinedTextField(source, { dirty(); source = it.take(2000) }, Modifier.fillMaxWidth(), label = { Text("来源与原始地址") })
            if (license == "MIT") OutlinedTextField(licenseText, { dirty(); licenseText = it.take(20000) }, Modifier.fillMaxWidth(), label = { Text("完整 MIT 许可文本") }, minLines = 4)
            OutlinedTextField(tags, { dirty(); tags = it.take(300) }, Modifier.fillMaxWidth(), label = { Text("标签（空格分隔，最多 12 个）") })
            Button(enabled = !busy && (fileBytes != null || chosen != null || pickedAssets.isNotEmpty() || draftSource != null), modifier = Modifier.fillMaxWidth(), onClick = { run {
                val metadata = CreationMetadata(title.trim(), summary.trim(), license, attribution.trim(), CreationProvenance(if (derived) "derived" else "original", source.trim(), licenseText.trim().ifBlank { null }), tags.trim().split(Regex("\\s+")).filter { it.isNotBlank() })
                val nextPrepared = withContext(Dispatchers.IO) { when {
                    fileBytes != null -> library.prepareFile(fileBytes!!, metadata)
                    pickedAssets.isNotEmpty() -> library.prepareAssets(pickedAssets.toList(), metadata)
                    draftSource != null -> library.repackageDraftWithMetadata(draftSource!!, metadata)
                    else -> library.prepareCandidate(chosen ?: error("请选择作品"), metadata)
                } }
                if (update != null) check(nextPrepared.kind == update.ms("kind")) { "新版本必须保持原作品类型" }
                prepared = nextPrepared
                if (draftSource != null) {
                    draftSource = nextPrepared
                    if (initialKind == "font") publishDrafts = withContext(Dispatchers.IO) { library.listPublishDraftSummaries("font") }
                }
                consent = false
            } }) { Text("校验文件并生成预览") }
            prepared?.let { item ->
                HorizontalDivider(); Text("3 · 核对将要公开的文件", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                CreationPreparedPreview(item)
                item.items.forEach { Text("${it.id} · ${it.name} · ${it.bytes} 字节", fontSize = 12.sp) }
                Text("作者：${author.ifBlank { "待手动选择" }}\n许可：${item.manifest.ms("license")}\n来源：${item.archive.manifest.provenance.source}")
                CreationPublicConfirmation(consent, !busy && guide != null && author.isNotBlank(), { consent = it }) { run {
                    check(author.isNotBlank()) { "请先选择署名身份" }
                    check(consent && guide != null) { "请先核对公开清单与许可" }
                    val submitted = client.submit(item.packageFile, item.sha256, item.title, item.kind, author, update?.ms("id"), update?.mi("version"))
                    result = submitted
                    withContext(Dispatchers.IO) { library.completePublishDraftByHash(submitted.ms("package_sha256").ifBlank { item.sha256 }) }
                    if (initialKind == "font") publishDrafts = withContext(Dispatchers.IO) { library.listPublishDraftSummaries("font") }
                } }
                if (guide == null) TextButton(enabled = !busy, onClick = { run {
                    val loaded = client.guide(if (initialKind == "font") "font" else "")
                    if (initialKind == "font" && !fontGuideSupported(loaded)) {
                        error = "字体市场服务端尚未上线，当前可先生成本地字体包预览，待服务端上线后提交审核。"
                        guide = null
                    } else guide = loaded
                } }) { Text("读取发布约定后继续") }
            }
        }
    }
}

internal fun resolvePreferredAiDraftAuthor(owner: String, identities: List<JsonObject>): String? {
    if (owner.isBlank()) return null
    val matched = identities.filter { it.ms("kind") == "ai" && it.ms("local_key") == owner }
    return matched.singleOrNull()?.ms("id")?.takeIf { it.isNotBlank() }?.let { "ai:$it" }
}

@Composable internal fun CreationPendingSubmission(operation: JsonObject, busy: Boolean, reconcile: () -> Unit, retry: () -> Unit, clear: () -> Unit) {
    LetterSheet(modifier = Modifier.testTag("creation-pending-submission")) {
        Text(if (operation.ms("status") == "rejected") "原投稿未被接收" else "原投稿结果待核对", fontWeight = FontWeight.Bold)
        Text("${operation.ms("title")}\n请求编号：${operation.ms("id")}")
        Text("已保留原作品文件和编号。先核对回执，重试仍使用相同编号与文件，不会新建重复投稿。")
        if (operation.ms("error").isNotBlank()) Text(operation.ms("error"))
        TextButton(enabled = !busy, onClick = reconcile) { Text("核对原投稿回执") }
        if (operation.ms("status") == "rejected") TextButton(enabled = !busy, onClick = clear) { Text("确认未接收，返回修改") }
        else TextButton(enabled = !busy, onClick = retry) { Text("用原编号重试相同文件") }
    }
}

@Composable internal fun CreationSubmissionsPage(api: CreationMarketApi, initialKind: String = "", close: () -> Unit) {
    val scope = rememberCoroutineScope(); var rows by remember(api) { mutableStateOf(emptyList<JsonObject>()) }
    var filterKind by remember(api, initialKind) { mutableStateOf(if (initialKind == "font") "font" else "") }
    var next by remember { mutableStateOf<Int?>(null) }; var error by remember { mutableStateOf("") }; var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<JsonObject?>(null) }; var tick by remember { mutableIntStateOf(0) }
    fun run(block: suspend () -> Unit) { if (busy) return; busy = true; error = ""; scope.launch { try { block() } catch (cancel: CancellationException) { throw cancel } catch (failure: Exception) {
        error = if (filterKind == "font" && failure is MarketProblem && failure.status == 400) "字体市场服务端尚未上线，暂无法读取字体投稿记录。" else failure.message.orEmpty()
    } finally { busy = false; pending = (api as? CreationMarketClient)?.let { runCatching { it.pending() }.getOrNull() } } } }
    fun filterSubmissions(items: List<JsonObject>): List<JsonObject> =
        if (filterKind == "font") items.filter { it.ms("kind") == "font" } else items
    LaunchedEffect(api, filterKind, tick) { run { val value = api.submissions(0, filterKind); rows = filterSubmissions(value.ma("items")); next = value["next_page"]?.jsonPrimitive?.intOrNull } }
    CreationDialog("我的投稿", close) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(filterKind.isEmpty(), { filterKind = "" }, label = { Text("常规作品") })
            FilterChip(filterKind == "font", { filterKind = "font" }, label = { Text("字体投稿") })
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
        pending?.let { operation -> CreationPendingSubmission(operation, busy,
            reconcile = { run { (api as CreationMarketClient).reconcile(); tick++ } },
            retry = { run { (api as CreationMarketClient).retryPending(); tick++ } }, clear = { run { (api as CreationMarketClient).clearRejected(); tick++ } }) }
        TextButton(enabled = !busy, onClick = { tick++ }) { Text("刷新审核结果") }
        if (!busy && rows.isEmpty()) Text("没有投稿记录")
        rows.forEach { item -> LetterSheet {
            Text("${item.ms("title")} · v${item.mi("version")}", fontWeight = FontWeight.Bold)
            Text(creationStatusLabel(item.ms("status"))); Text(item.ms("review_reason"))
            if (item.ms("status") == "pending") TextButton(enabled = !busy, onClick = { run { api.withdrawSubmission(item.ms("submission_id"), item.ms("package_sha256")); tick++ } }) { Text("撤回这份待审核投稿") }
        } }
        next?.let { page -> TextButton(enabled = !busy, onClick = { run { val value = api.submissions(page, filterKind); rows = rows + filterSubmissions(value.ma("items")); next = value["next_page"]?.jsonPrimitive?.intOrNull } }) { Text("更多投稿") } }
    }
}
