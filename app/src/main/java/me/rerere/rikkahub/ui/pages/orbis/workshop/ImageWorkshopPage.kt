package me.rerere.rikkahub.ui.pages.orbis.workshop

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.Idea01
import me.rerere.hugeicons.stroke.Image02
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.NovelAiImageApi
import me.rerere.rikkahub.data.orbis.character.CharacterAssetKind
import me.rerere.rikkahub.data.orbis.character.WorkshopDecodedWidgetImage
import me.rerere.rikkahub.data.orbis.character.characterError
import me.rerere.rikkahub.data.orbis.character.classifyWorkshopWidgetAsset
import me.rerere.rikkahub.data.orbis.character.importCharacterImageFile
import me.rerere.rikkahub.data.orbis.character.openCharacterStore
import me.rerere.rikkahub.data.orbis.character.planWorkshopWidgetInstall
import me.rerere.rikkahub.data.orbis.workshop.*
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage
import me.rerere.rikkahub.ui.pages.orbis.OrbisCollapsibleHint
import me.rerere.rikkahub.ui.pages.orbis.OrbisHeaderIconButton
import me.rerere.rikkahub.ui.pages.orbis.OrbisInterfaceTheme
import me.rerere.rikkahub.ui.pages.orbis.OrbisPageHeader
import me.rerere.rikkahub.ui.pages.orbis.OrbisPageSurface
import me.rerere.rikkahub.ui.pages.orbis.OrbisPanelCard
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.pages.orbis.orbisWorkshopAssistant
import me.rerere.rikkahub.ui.widget.OrbisCharacterWidget
import org.koin.compose.koinInject
import java.util.UUID

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImageWorkshopPage(assistantId: String? = null, conversationId: String? = null,
    onBack: () -> Unit, onConfigureProviders: () -> Unit) {
    OrbisInterfaceTheme {
        ImageWorkshopContent(assistantId, conversationId, onBack, onConfigureProviders)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ImageWorkshopContent(assistantId: String? = null, conversationId: String? = null,
    onBack: () -> Unit, onConfigureProviders: () -> Unit) {
    val context = LocalContext.current
    val settingsStore = koinInject<SettingsStore>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val opened by produceState<Result<ImageWorkshop>?>(null) {
        value = withContext(Dispatchers.IO) { runCatching { ImageWorkshop.open(context) } }
    }
    val workshop = opened?.getOrNull()
    val colors = OrbisTheme.colors
    if (settings.init || opened == null || workshop == null) {
        OrbisPageSurface {
            Scaffold(
                containerColor = Color.Transparent,
                topBar = {
                    OrbisPageHeader(
                        title = "AI 生图工坊",
                        subtitle = "正在准备画室…",
                        avatar = { Icon(HugeIcons.Image02, contentDescription = null) },
                        navigationIcon = {
                            OrbisHeaderIconButton(onClick = onBack, backgroundOpacity = 1f) {
                                Icon(HugeIcons.ArrowLeft01, contentDescription = "返回")
                            }
                        },
                        modifier = Modifier.statusBarsPadding(),
                    )
                },
            ) { padding ->
                Column(Modifier.padding(padding).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (opened?.isFailure == true) {
                        OrbisPanelCard(title = "工坊记录暂时无法读取") {
                            Text("原记录和图片都已保留，请先返回检查本机存储，无需重复提交。",
                                style = MaterialTheme.typography.bodyMedium, color = colors.mutedInk)
                        }
                    } else {
                        CircularProgressIndicator()
                        Text("正在读取工坊…", color = colors.mutedInk)
                    }
                }
            }
        }
        return
    }
    val state by workshop.state.collectAsStateWithLifecycle()
    // Pin this page to its opening owner; another visible chat must not retarget imports/retries.
    val owner = rememberSaveable(assistantId) { assistantId ?: settings.assistantId.toString() }
    val ownerAssistant = orbisWorkshopAssistant(settings, owner, conversationId)
    if (ownerAssistant == null) {
        OrbisPageSurface {
            Scaffold(
                containerColor = Color.Transparent,
                topBar = {
                    OrbisPageHeader(
                        title = "AI 生图工坊",
                        avatar = { Icon(HugeIcons.Image02, contentDescription = null) },
                        navigationIcon = {
                            OrbisHeaderIconButton(onClick = onBack, backgroundOpacity = 1f) {
                                Icon(HugeIcons.ArrowLeft01, contentDescription = "返回")
                            }
                        },
                        modifier = Modifier.statusBarsPadding(),
                    )
                },
            ) { padding ->
                Column(Modifier.padding(padding).padding(24.dp)) {
                    OrbisPanelCard(title = "原助手配置不可用") {
                        Text("未切换到其他助手，也没有提交任务。请返回原对话再打开工坊。",
                            style = MaterialTheme.typography.bodyMedium, color = colors.mutedInk)
                    }
                }
            }
        }
        return
    }
    val scope = rememberCoroutineScope()
    var prompt by rememberSaveable(owner) { mutableStateOf("") }
    var requestId by rememberSaveable(owner) { mutableStateOf(UUID.randomUUID().toString()) }
    var chosen by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    val modelId = chosen ?: state.defaultModel ?: settings.imageGenerationModelId.toString()
    val makers = settings.providers.filter { it.enabled }.flatMap { provider -> provider.models.filter {
        ImageWorkshop.supports(it.providerOverwrite ?: provider, it)
    }.map { it.id.toString() to workshopMakerLabel(provider, it) } }
    var expanded by remember { mutableStateOf(false) }
    var novelAiDialog by remember { mutableStateOf(false) }
    val selectedModel = runCatching { settings.findModelById(kotlin.uuid.Uuid.parse(modelId)) }.getOrNull()
    val selectedProvider = selectedModel?.findProvider(settings.providers)
    val nativeNai = selectedProvider?.let(NovelAiImageApi::isConnection) == true
    val preciseSupported = nativeNai && selectedModel?.modelId == NovelAiImageApi.MODEL
    val referenceLimit = if (nativeNai) 1 else 4
    val kitSupported = selectedProvider?.let(ImageWorkshop::supportsWidgetKit) ?: false
    var referenceMode by rememberSaveable(owner) { mutableStateOf("img2img") }
    var referenceStrength by rememberSaveable(owner) { mutableFloatStateOf(0.6f) }
    LaunchedEffect(preciseSupported) { if (!preciseSupported) referenceMode = "img2img" }
    val editingSupported = selectedProvider?.let(ImageWorkshop::supportsEditing) ?: true
    LaunchedEffect(makers.isEmpty()) { if (makers.isEmpty()) expanded = false }
    var references by rememberSaveable(owner) { mutableStateOf(emptyList<String>()) }
    var referenceIds by rememberSaveable(owner) { mutableStateOf(emptyList<String>()) }
    val library = state.referenceLibrary.filter { it.assistantId == owner }
    val allReferenceFiles = (references + library.filter { it.id in referenceIds }.map { it.asset.file }).distinct()
    var referenceEditor by remember { mutableStateOf(false) }
    var editingReference by remember { mutableStateOf<WorkshopReference?>(null) }
    var referenceSeed by remember { mutableStateOf<WorkshopAsset?>(null) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var kitDialog by remember { mutableStateOf(false) }
    var kitSpecAppearance by remember { mutableStateOf<String?>(null) }
    var promptViewerJob by remember { mutableStateOf<WorkshopJob?>(null) }
    var resumeMissingJob by remember { mutableStateOf<WorkshopJob?>(null) }
    var retry by remember { mutableStateOf<WorkshopJob?>(null) }
    var deletion by remember { mutableStateOf<Triple<WorkshopJob, String?, Int?>?>(null) }
    var installJobDialog by remember { mutableStateOf<WorkshopJob?>(null) }
    var installSingleAsset by remember { mutableStateOf<WorkshopAsset?>(null) }
    var installSingleKind by remember { mutableStateOf(CharacterAssetKind.POSE) }
    var installSingleEmotion by remember { mutableStateOf("calm") }
    var exportAssetJson by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var exportAssetsJson by rememberSaveable(owner) { mutableStateOf<String?>(null) }
    var showAll by remember { mutableStateOf(false) }
    var showGuideDialog by remember { mutableStateOf(false) }
    var jobFilter by rememberSaveable(owner) { mutableStateOf("all") }
    val ownedJobs = state.jobs.filter { it.assistantId == owner && !it.deleted }.asReversed()
    LaunchedEffect(ownedJobs, jobFilter) {
        if (jobFilter != "all" && ownedJobs.isNotEmpty()) {
            val hasMatch = when (jobFilter) {
                "ai" -> ownedJobs.any { it.byAi }
                "human" -> ownedJobs.any { !it.byAi }
                else -> true
            }
            if (!hasMatch) jobFilter = "all"
        }
    }
    fun copyText(label: String, text: String, toast: String) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText(label, text))
        notice = toast
    }
    fun launchTask(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { action() } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { notice = workshopError(error.message) }
            finally { busy = false }
        }
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val asset = exportAssetJson?.let { runCatching { Json.decodeFromString<WorkshopAsset>(it) }.getOrNull() }
        if (uri != null && asset == null) notice = "导出选择未能恢复，请重新选择原图导出。"
        if (uri != null && asset != null) launchTask {
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { output ->
                workshop.assetFile(asset.file).inputStream().use { it.copyTo(output) }
            } ?: error("workshop_export") }
            notice = "原图已导出（未重压缩）"
        }
    }
    val exportZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val assets = exportAssetsJson?.let { runCatching { Json.decodeFromString<List<WorkshopAsset>>(it) }.getOrNull() }
        if (uri != null && assets == null) notice = "导出选择未能恢复，请重新选择打包导出。"
        if (uri != null && assets != null) launchTask {
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { output ->
                java.util.zip.ZipOutputStream(output).use { zip -> assets.forEachIndexed { index, asset ->
                    zip.putNextEntry(java.util.zip.ZipEntry("${index + 1}-${asset.label}.${asset.file.substringAfterLast('.')}"))
                    workshop.assetFile(asset.file).inputStream().use { it.copyTo(zip) }; zip.closeEntry()
                } }
            } ?: error("workshop_export") }
            notice = "全部原图已打包导出（这是普通原图 ZIP，非小部件角色包；要装进小部件请直接点「一键导入小部件」）"
        }
    }
    fun installAssetsIntoWidget(
        assets: List<WorkshopAsset>,
        kindOverride: CharacterAssetKind? = null,
        emotionOverride: String? = null,
    ) = launchTask {
        val result = withContext(Dispatchers.IO) {
            val decoded = assets.map { asset ->
                val normalized = importCharacterImageFile(workshop.assetFile(asset.file))
                WorkshopDecodedWidgetImage(
                    label = asset.label,
                    png = normalized.png,
                    sha256 = normalized.pack.sha256,
                    width = normalized.pack.width,
                    height = normalized.pack.height,
                    kindOverride = kindOverride,
                    emotionOverride = emotionOverride,
                )
            }
            val store = openCharacterStore(context, owner)
            val current = store.read()
            val portraitBytes = current.pack?.let(store::imageBytes)
            val existingSizes = current.presentation.assets.distinctBy { it.sha256 }.associate { existing ->
                existing.sha256 to store.assetBytes(existing).size.toLong()
            }
            val plan = planWorkshopWidgetInstall(
                current = current,
                existingPortraitBytes = portraitBytes,
                existingAssetByteSizes = existingSizes,
                incoming = decoded,
            )
            plan.draft?.let { draft -> store.install(draft, current.revision) }
            plan
        }
        if (result.addedCount > 0) {
            OrbisCharacterWidget.refresh(context)
            val dupNote = if (result.skippedDuplicateCount > 0) "，跳过已存在 ${result.skippedDuplicateCount} 张" else ""
            val exprHint = if (result.addedExpressionsCount > 0) {
                "表情图可在「小部件设置 → 高级设置」完成面部配准。"
            } else {
                "可在「小部件设置 → 人物与素材」预览或导出标准角色包。"
            }
            notice = "已导入 ${result.addedCount} 张素材到当前助手的小部件（动作 ${result.addedPosesCount}、表情 ${result.addedExpressionsCount}$dupNote）。$exprHint"
        } else {
            notice = "所选图片均已在当前助手的小部件素材中，未重复添加。"
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        launchTask {
            val imported = withContext(Dispatchers.IO) { uris.take((referenceLimit - allReferenceFiles.size).coerceAtLeast(0)).map { workshop.importReference(it).file } }
            references = (references + imported).distinct()
        }
    }
    fun submit(kit: Boolean) = launchTask {
        val accepted = workshop.submit(owner, conversationId, false, modelId, prompt, kit, references, requestId,
            notifyConversation = false, referenceMode = referenceMode, referenceStrength = referenceStrength.toDouble(), referenceIds = referenceIds)
        notice = if (accepted.error == "workshop_schedule_pending") "任务已保存，正在等待后台调度。无需重复提交，下次启动会继续安排。"
            else "已交给后台制作，可以离开本页继续聊天。"
        prompt = ""; references = emptyList(); referenceIds = emptyList(); requestId = UUID.randomUUID().toString()
    }
    OrbisPageSurface {
        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                OrbisPageHeader(
                    title = "AI 生图工坊",
                    subtitle = "当前伙伴：${ownerAssistant.name.ifBlank { "未命名助手" }}",
                    avatar = { Icon(HugeIcons.Image02, contentDescription = null) },
                    navigationIcon = {
                        OrbisHeaderIconButton(onClick = onBack, backgroundOpacity = 1f) {
                            Icon(HugeIcons.ArrowLeft01, contentDescription = "返回")
                        }
                    },
                    titleAccessory = {
                        IconButton(onClick = { showGuideDialog = true }) {
                            Icon(HugeIcons.Idea01, contentDescription = "生图工坊说明", modifier = Modifier.size(20.dp), tint = colors.accent)
                        }
                    },
                    modifier = Modifier.statusBarsPadding(),
                )
            },
        ) { padding ->
            LazyColumn(
                Modifier.fillMaxSize().padding(padding).navigationBarsPadding(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 36.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                notice?.let { message ->
                    item {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = colors.sand,
                            contentColor = colors.onSand,
                            border = BorderStroke(1.dp, colors.border.copy(alpha = 0.55f)),
                        ) {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(message, Modifier.weight(1f), fontSize = 12.sp, lineHeight = 18.sp)
                                TextButton(
                                    onClick = { notice = null },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) { Text("知道了", fontSize = 12.sp) }
                            }
                        }
                    }
                }
                item {
                    OrbisPanelCard(
                        title = "创作台",
                        supportingText = "你亲手画的图只留在工坊；伙伴自己画的才会送到聊天。",
                    ) {
                        Box(Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = { expanded = makers.isNotEmpty() },
                                enabled = makers.isNotEmpty(),
                                shape = RoundedCornerShape(14.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = if (makers.isEmpty()) "尚未配置可用生图模型"
                                    else makers.firstOrNull { it.first == modelId }?.second ?: "选择已配置的生图模型",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            DropdownMenu(expanded && makers.isNotEmpty(), onDismissRequest = { expanded = false }) {
                                makers.forEach { maker ->
                                    DropdownMenuItem(text = { Text(maker.second) }, onClick = {
                                        chosen = maker.first; expanded = false
                                        launchTask { withContext(Dispatchers.IO) { workshop.ledger.preferences(defaultModel = maker.first) } }
                                    })
                                }
                            }
                        }
                        if (makers.isEmpty()) {
                            Text(
                                "先配置一个生图模型接口，再回来选择制作者。",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSand,
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = onConfigureProviders,
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text("模型与密钥", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            OutlinedButton(
                                onClick = { novelAiDialog = true },
                                enabled = !busy,
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text("连接 NovelAI", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                        OutlinedTextField(
                            value = prompt,
                            onValueChange = { prompt = it.take(12000) },
                            label = { Text("描述想画的内容，或填写 Q 版人物外貌") },
                            minLines = 3,
                            maxLines = 8,
                            shape = RoundedCornerShape(16.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        WorkshopReferenceSection(library, referenceIds, !busy, workshop::assetFile,
                            onSelect = { id ->
                                if (id in referenceIds) referenceIds = referenceIds - id
                                else if (!editingSupported) notice = "当前模型不支持参考图，请换一个支持改图的模型。"
                                else if ((allReferenceFiles + library.first { it.id == id }.asset.file).distinct().size > referenceLimit)
                                    notice = "当前模型最多使用 $referenceLimit 张参考图，请先取消其他选择。"
                                else referenceIds = referenceIds + id
                            }, onCreate = { editingReference = null; referenceSeed = null; notice = null; referenceEditor = true },
                            onEdit = { editingReference = it; referenceSeed = null; notice = null; referenceEditor = true })
                        if (references.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            items(references) { file ->
                                Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = colors.raisedPanel,
                                    border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.6f)),
                                ) {
                                    Column(Modifier.padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                        AsyncImage(
                                            model = workshop.assetFile(file),
                                            contentDescription = "参考图",
                                            modifier = Modifier.size(76.dp).clip(RoundedCornerShape(10.dp)),
                                            contentScale = ContentScale.Crop,
                                        )
                                        TextButton(
                                            onClick = { references = references - file },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                        ) { Text("移除", fontSize = 11.sp) }
                                    }
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { pick.launch(arrayOf("image/png", "image/jpeg", "image/webp")) },
                                enabled = editingSupported && allReferenceFiles.size < referenceLimit && !busy,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) { Text("＋ 添加临时参考图（最多 $referenceLimit 张）", fontSize = 12.sp) }
                        }
                        if (allReferenceFiles.size > referenceLimit) {
                            Text("当前模型只接受 $referenceLimit 张参考图，请移除多余图片。",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        if (nativeNai && allReferenceFiles.isNotEmpty()) {
                            NovelAiReferenceControls(preciseSupported, referenceMode, referenceStrength, !busy,
                                { referenceMode = it }, { referenceStrength = it })
                        }
                        if (nativeNai && allReferenceFiles.isEmpty()) {
                            OrbisCollapsibleHint(
                                summary = "Opus 单张 ≤1024²、≤28 步可享免费额度。",
                                detail = "Opus 文生图：单张、至多 1024×1024 像素面积、至多 28 步可享对应免费额度；V5 另有持续恢复的用量限制。超出条件可能消耗 Anlas。",
                            )
                        }
                        Button(
                            onClick = { submit(false) },
                            enabled = !busy && prompt.isNotBlank() && makers.any { it.first == modelId } && (editingSupported || allReferenceFiles.isEmpty()) && allReferenceFiles.size <= referenceLimit,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp),
                        ) {
                            Text(if (allReferenceFiles.isEmpty()) "开始生图" else "按参考生图", fontWeight = FontWeight.SemiBold)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { kitDialog = true },
                                enabled = kitSupported && !busy && prompt.isNotBlank() && makers.any { it.first == modelId } && allReferenceFiles.size <= referenceLimit,
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text("生成小部件套图", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            OutlinedButton(
                                onClick = { kitSpecAppearance = prompt },
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                                modifier = Modifier.weight(1f),
                            ) { Text("14 项提示词规范", fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                        OrbisCollapsibleHint(
                            summary = "Q 版套图含 7 动作 + 7 表情，可导出原图或直导小部件。",
                            detail = "Q 版套组包含 7 个动作与 7 种表情，透明效果取决于所选模型（成图后会检查并提示，不会把棋盘格当成透明）。\n\n工坊原图与人物参考暂不随常规聊天备份打包，重要作品请用下方「导出原图」留存。",
                        )
                    }
                }
                item {
                    OrbisPanelCard(title = "工坊偏好") {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text("允许伙伴调用工坊", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text("画完后原图自动回到发起任务的聊天", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            }
                            Switch(checked = state.allowAi, onCheckedChange = { enabled ->
                                launchTask { withContext(Dispatchers.IO) { workshop.ledger.preferences(allowAi = enabled) } }
                            }, enabled = !busy)
                        }
                        OrbisCollapsibleHint(
                            summary = "全局开关 · 默认开启 · 不限次",
                            detail = "伙伴提交任务后即可继续聊天，成图只回到原对话。全局哨兵暂停时不会主动唤醒，作品仍保存在工坊。关闭开关会停止尚未开始的 AI 任务，已发出的请求可能已计费。",
                        )
                        HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
                        Text("参考图上传压缩", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                WorkshopReferenceUploadCompression.ORIGINAL to "原图直传",
                                WorkshopReferenceUploadCompression.BALANCED to "均衡 · 800KB",
                                WorkshopReferenceUploadCompression.COMPACT to "中转兼容 · 240KB",
                            ).forEach { (mode, label) ->
                                FilterChip(
                                    selected = state.referenceUploadCompression == mode,
                                    enabled = !busy,
                                    onClick = {
                                        if (state.referenceUploadCompression != mode) {
                                            launchTask {
                                                withContext(Dispatchers.IO) {
                                                    workshop.ledger.preferences(referenceUploadCompression = mode)
                                                }
                                            }
                                        }
                                    },
                                    label = { Text(label, fontSize = 12.sp) },
                                )
                            }
                        }
                        Text(
                            text = when (state.referenceUploadCompression) {
                                WorkshopReferenceUploadCompression.ORIGINAL -> "按原图画质发送，本机原图始终无损保留。"
                                WorkshopReferenceUploadCompression.BALANCED -> "发送前临时压缩至约 800KB，适合手机网络；本机原图不变。"
                                WorkshopReferenceUploadCompression.COMPACT -> "发送前压缩至约 240KB，适合限体积的中转站防超时；本机原图不变。"
                            },
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = colors.mutedInk,
                        )
                    }
                }
                val filteredJobs = when (jobFilter) {
                    "ai" -> ownedJobs.filter { it.byAi }
                    "human" -> ownedJobs.filter { !it.byAi }
                    else -> ownedJobs
                }
                item {
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("制作记录", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = colors.ink)
                            if (ownedJobs.isNotEmpty()) {
                                Surface(shape = RoundedCornerShape(999.dp), color = colors.tintedPanel, contentColor = colors.mutedInk) {
                                    Text("${ownedJobs.size}", fontSize = 11.sp, fontWeight = FontWeight.Medium,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp))
                                }
                            }
                        }
                        if ((ownedJobs.any { it.byAi } && ownedJobs.any { !it.byAi }) || jobFilter != "all") {
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf("all" to "全部", "ai" to "伙伴", "human" to "我的").forEach { (key, label) ->
                                    val selectedChip = jobFilter == key
                                    Surface(
                                        onClick = { jobFilter = key },
                                        shape = RoundedCornerShape(999.dp),
                                        color = if (selectedChip) colors.accent else colors.raisedPanel,
                                        contentColor = if (selectedChip) colors.onAccent else colors.mutedInk,
                                        border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.6f)),
                                    ) {
                                        Text(label, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp))
                                    }
                                }
                            }
                        }
                    }
                }
                items(if (showAll) filteredJobs else filteredJobs.take(20), key = { it.id }) { job ->
                    val plannedVariants = remember(job.id, job.widgetKit, job.targetVariants) { resolveWorkshopJobVariants(job) }
                    val missingVariants = remember(job.id, job.widgetKit, job.targetVariants, job.assets, job.deleted) {
                        missingWidgetKitVariantsForJob(job)
                    }
                    val assetUris = remember(job.id, job.assets) {
                        job.assets.map { Uri.fromFile(workshop.assetFile(it.file)).toString() }
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(22.dp),
                        color = colors.panel,
                        contentColor = colors.ink,
                        border = BorderStroke(1.dp, colors.border.copy(alpha = 0.68f)),
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = if (job.byAi) colors.sand else colors.tintedPanel,
                                    contentColor = if (job.byAi) colors.onSand else colors.ink,
                                ) {
                                    Text(
                                        if (job.byAi) "伙伴创作" else "我的创作",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(999.dp),
                                    color = colors.raisedPanel,
                                    contentColor = colors.mutedInk,
                                    border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.55f)),
                                ) {
                                    val kitTag = if (job.widgetKit) " · ${job.assets.size}/${plannedVariants.size}" else ""
                                    Text(
                                        "${workshopStatus(job.status)}$kitTag",
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    onClick = { deletion = Triple(job, null, null) },
                                    enabled = !busy && job.status !in setOf(WorkshopStatus.QUEUED, WorkshopStatus.RUNNING),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                ) { Text("删除记录", fontSize = 11.sp, color = colors.mutedInk) }
                            }
                            Text(job.maker, fontSize = 11.sp, color = colors.mutedInk, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(job.prompt, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                TextButton(
                                    onClick = { promptViewerJob = job },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) { Text("完整提示词（${job.prompt.length} 字）", fontSize = 11.sp) }
                                TextButton(
                                    onClick = {
                                        copyText("orbis-workshop-prompt", job.prompt, "完整提示词已复制（共 ${job.prompt.length} 字）。")
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                ) { Text("复制", fontSize = 11.sp) }
                                if (job.widgetKit) {
                                    TextButton(
                                        onClick = { kitSpecAppearance = job.prompt },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) { Text("14 项规范", fontSize = 11.sp) }
                                }
                            }
                            if (job.namedReferences.isNotEmpty()) {
                                Text("人物参考：${job.namedReferences.joinToString { it.name }}",
                                    fontSize = 11.sp, color = colors.mutedInk)
                            }
                            job.error?.let {
                                Text(workshopError(it), color = MaterialTheme.colorScheme.error, fontSize = 12.sp, lineHeight = 17.sp)
                            }
                            if (job.assets.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                itemsIndexed(job.assets, key = { idx, a -> "$idx:${a.file}:${a.label}" }) { idx, asset ->
                                    val assetUri = assetUris.getOrNull(idx)
                                    Surface(
                                        modifier = Modifier.width(164.dp),
                                        shape = RoundedCornerShape(16.dp),
                                        color = colors.raisedPanel,
                                        border = BorderStroke(0.8.dp, colors.border.copy(alpha = 0.6f)),
                                    ) {
                                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                            Box(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .height(148.dp)
                                                    .clip(RoundedCornerShape(12.dp)),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                ZoomableAsyncImage(
                                                    model = assetUri,
                                                    contentDescription = asset.label,
                                                    modifier = Modifier.fillMaxSize(),
                                                    contentScale = ContentScale.Crop,
                                                    previewImages = assetUris,
                                                    previewIndex = idx,
                                                )
                                            }
                                            Text(
                                                asset.label,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = colors.ink,
                                            )
                                            if (job.widgetKit && !asset.transparent) {
                                                Text("未检测到透明背景", color = MaterialTheme.colorScheme.error, fontSize = 10.sp)
                                            }
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                TextButton(
                                                    onClick = { exportAssetJson = Json.encodeToString(asset); export.launch("${asset.label}.${asset.file.substringAfterLast('.')}") },
                                                    enabled = !busy,
                                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) { Text("导出", fontSize = 11.sp, maxLines = 1) }
                                                TextButton(
                                                    onClick = { references = listOf(asset.file); notice = "已作为参考图，请在上方填写修改要求。" },
                                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) { Text("改图", fontSize = 11.sp, maxLines = 1) }
                                            }
                                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                TextButton(
                                                    onClick = {
                                                        val mapped = classifyWorkshopWidgetAsset(asset.label)
                                                        installSingleKind = mapped.kind
                                                        installSingleEmotion = mapped.emotion
                                                        installSingleAsset = asset
                                                    },
                                                    enabled = !busy,
                                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) { Text("小部件", fontSize = 11.sp, maxLines = 1) }
                                                TextButton(
                                                    onClick = { editingReference = null; referenceSeed = asset; notice = null; referenceEditor = true },
                                                    enabled = !busy,
                                                    contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                                    modifier = Modifier.weight(1f),
                                                ) { Text("存参考", fontSize = 11.sp, maxLines = 1) }
                                            }
                                            TextButton(
                                                onClick = { deletion = Triple(job, asset.file, idx) },
                                                enabled = !busy && job.status !in setOf(WorkshopStatus.QUEUED, WorkshopStatus.RUNNING),
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.align(Alignment.End),
                                            ) { Text("删除此图", fontSize = 10.sp, color = colors.mutedInk) }
                                        }
                                    }
                                }
                            }
                            if (job.assets.isNotEmpty() && job.status !in setOf(WorkshopStatus.QUEUED, WorkshopStatus.RUNNING)) {
                                FilledTonalButton(
                                    onClick = { installJobDialog = job },
                                    enabled = !busy,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text(
                                        if (job.widgetKit) "一键导入小部件（按标签归类 · ${job.assets.size} 张）"
                                        else "一键导入小部件（${job.assets.size} 张）",
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                            if (job.assets.size > 1) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text("ZIP 仅用于相册备份，导入小部件请点上方按钮。",
                                        modifier = Modifier.weight(1f), fontSize = 11.sp, color = colors.mutedInk)
                                    TextButton(
                                        onClick = { exportAssetsJson = Json.encodeToString(job.assets); exportZip.launch("orbis-images-${job.id.take(8)}.zip") },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    ) { Text("打包导出 ZIP", fontSize = 11.sp) }
                                }
                            }
                            if (job.status in setOf(WorkshopStatus.FAILED, WorkshopStatus.INTERRUPTED)) {
                                if (job.widgetKit && job.assets.isNotEmpty() && missingVariants.isNotEmpty()) {
                                    FilledTonalButton(
                                        onClick = { resumeMissingJob = job },
                                        enabled = !busy,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("仅补画缺失项（缺 ${missingVariants.size} 张 · 不重画已有 ${job.assets.size} 张）", fontSize = 12.sp)
                                    }
                                    TextButton(onClick = { retry = job }, enabled = !busy) { Text("重做全部（会重新计费）", fontSize = 12.sp) }
                                } else {
                                    TextButton(onClick = { retry = job }, enabled = !busy) { Text("重新制作（会再次调用接口）", fontSize = 12.sp) }
                                }
                            }
                            if (job.status == WorkshopStatus.QUEUED) TextButton(onClick = { launchTask {
                                withContext(Dispatchers.IO) { workshop.ledger.update(job.id) { if (it.status == WorkshopStatus.QUEUED) it.copy(status = WorkshopStatus.CANCELLED) else it } }
                            } }) { Text("取消排队", fontSize = 12.sp) }
                            if (job.status !in setOf(WorkshopStatus.QUEUED, WorkshopStatus.RUNNING) && job.canNotifyConversation() && !job.delivered) {
                                TextButton(onClick = { launchTask { workshop.deliver(job); notice = "已尝试投递原对话；不会重新生图。" } }) {
                                    Text("重投结果通知（不重新生图）", fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
                if (filteredJobs.isEmpty()) {
                    item {
                        OrbisPanelCard {
                            Text(
                                if (ownedJobs.isEmpty()) "还没有作品，第一张从你的描述开始吧。"
                                else "当前筛选下还没有作品。",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.mutedInk,
                            )
                            if (ownedJobs.isNotEmpty() && jobFilter != "all") {
                                TextButton(onClick = { jobFilter = "all" }) { Text("查看全部作品") }
                            }
                        }
                    }
                }
                if (!showAll && filteredJobs.size > 20) {
                    item {
                        TextButton(onClick = { showAll = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("显示全部记录（共 ${filteredJobs.size} 条）")
                        }
                    }
                }
            }
        }
    }
    if (showGuideDialog) {
        AlertDialog(
            onDismissRequest = { showGuideDialog = false },
            title = { Text("生图工坊小贴士") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("• 你手动创作或修改的作品只留在工坊，伙伴看不到；伙伴自己调用工坊画的图才会送到聊天。", style = MaterialTheme.typography.bodySmall)
                    Text("• 存入「人物参考」并允许伙伴使用后，当前伙伴可以在不同聊天里按名字选用这张参考图。", style = MaterialTheme.typography.bodySmall)
                    Text("• 点击制作记录里的任意成图，可以全屏缩放并左右滑动浏览同组作品。", style = MaterialTheme.typography.bodySmall)
                    Text("• 工坊原图和人物参考暂不随常规聊天备份导出，重要作品请用「导出原图」或「打包导出 ZIP」另存。", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { showGuideDialog = false }) { Text("知道了") } },
        )
    }
    if (referenceEditor) WorkshopReferenceEditor(workshop, owner, editingReference, referenceSeed, busy, notice,
        onDismiss = { referenceEditor = false }, onSave = { reference, revision -> launchTask {
            withContext(Dispatchers.IO) { workshop.saveReference(reference, revision) }
            referenceEditor = false; notice = "人物参考已保存，可在上方选用。"
        } }, onDelete = { id -> launchTask {
            withContext(Dispatchers.IO) { workshop.deleteReference(id, owner) }
            referenceIds = referenceIds - id; referenceEditor = false; notice = "人物参考已删除，已有作品保留。"
        } })
    deletion?.let { (job, file, assetIndex) -> WorkshopDeleteDialog(file != null,
        onDismiss = { deletion = null }, onConfirm = {
            deletion = null
            launchTask {
                withContext(Dispatchers.IO) { workshop.delete(job.id, owner, file, assetIndex) }
                references = references.filterNot { name ->
                    if (file != null) {
                        val stillInJob = assetIndex != null && job.assets.filterIndexed { i, _ -> i != assetIndex }.any { it.file == file }
                        name == file && !stillInJob
                    } else {
                        job.assets.any { it.file == name }
                    }
                }
                notice = "已从工坊删除。已发送到聊天的图片保留；删除不会触发重新制作。"
            }
        }) }
    if (novelAiDialog) NovelAiConnectionDialog(
        existing = settings.providers.filterIsInstance<ProviderSetting.OpenAI>().firstOrNull(NovelAiImageApi::isConnection),
        busy = busy, onDismiss = { novelAiDialog = false }, onSave = { provider, modelId -> launchTask {
            settingsStore.update { current ->
                current.copy(providers = current.providers.filterNot { it.id == provider.id } + provider)
            }
            val selected = provider.models.first { it.modelId == modelId }.id.toString()
            withContext(Dispatchers.IO) { workshop.ledger.preferences(defaultModel = selected) }
            chosen = selected; novelAiDialog = false
            notice = "NovelAI 连接已保存，已选为工坊制作者。"
        } })
    if (kitDialog) AlertDialog(onDismissRequest = { kitDialog = false }, title = { Text("制作整套小部件素材") },
        text = { Text("将把你填写的外貌与内置提示词组合，依次请求 14 张原图（7 个动作、7 种表情），会多次调用所选服务并按所选接口计费。会使用首张成图保持人物一致；接口须支持改图。可以离开本页，后台继续制作。") },
        confirmButton = { TextButton(onClick = { kitDialog = false; submit(true) }) { Text("开始整套制作") } },
        dismissButton = { TextButton(onClick = { kitDialog = false }) { Text("取消") } })
    promptViewerJob?.let { targetJob ->
        AlertDialog(
            onDismissRequest = { promptViewerJob = null },
            title = { Text("完整提示词（共 ${targetJob.prompt.length} 字）") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SelectionContainer {
                        Text(targetJob.prompt, style = MaterialTheme.typography.bodyMedium)
                    }
                    if (targetJob.widgetKit) {
                        HorizontalDivider()
                        Text(
                            "本条为小部件套图任务，制作时会将上方角色外貌与内置 14 项 Q 版规范拼装请求。可点击下方按钮查看/复制 14 项规范提示词。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = {
                            val appearance = targetJob.prompt
                            promptViewerJob = null
                            kitSpecAppearance = appearance
                        }) { Text("查看 / 复制 14 项套图完整规范") }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    copyText("orbis-workshop-prompt", targetJob.prompt, "完整提示词已复制（共 ${targetJob.prompt.length} 字）。")
                    promptViewerJob = null
                }) { Text("复制全文") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        prompt = targetJob.prompt.take(12000)
                        promptViewerJob = null
                        notice = "已将完整提示词填入上方输入框。"
                    }) { Text("填入输入框") }
                    TextButton(onClick = { promptViewerJob = null }) { Text("关闭") }
                }
            },
        )
    }
    kitSpecAppearance?.let { appearance ->
        val fullSpec = remember(appearance) { formatWidgetKitSpecForCopy(appearance) }
        AlertDialog(
            onDismissRequest = { kitSpecAppearance = null },
            title = { Text("小部件 14 项套图提示词规范") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "可直接复制整套规范或单张提示词，粘贴到 ChatGPT / Gemini 官端等任意外部生图工具使用；成图后在本页或「小部件设置 → 人物与素材」导入即可。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                        SelectionContainer {
                            Text(fullSpec, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider()
                    Text("按单张一键复制提示词", style = MaterialTheme.typography.labelLarge)
                    WIDGET_KIT_VARIANTS.forEachIndexed { idx, (label, desc) ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text("${idx + 1}. $label", style = MaterialTheme.typography.labelMedium)
                                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            TextButton(onClick = {
                                val single = widgetKitVariantPrompt(appearance, label).orEmpty()
                                copyText("orbis-kit-$label", single, "已复制「$label」单张完整提示词。")
                            }) { Text("复制") }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    copyText("orbis-widget-kit-spec", fullSpec, "已复制全部 14 项小部件套图规范提示词。")
                    kitSpecAppearance = null
                }) { Text("一键复制全部规范") }
            },
            dismissButton = { TextButton(onClick = { kitSpecAppearance = null }) { Text("关闭") } },
        )
    }
    resumeMissingJob?.let { old ->
        val missing = remember(old.id, old.assets, old.targetVariants) { missingWidgetKitVariantsForJob(old) }
        AlertDialog(
            onDismissRequest = { resumeMissingJob = null },
            title = { Text("仅补画缺失的 ${missing.size} 张素材？") },
            text = {
                Text(
                    "只为尚未生成的 ${missing.size} 项发起接口请求，不会重复绘制或计费已成功的 ${old.assets.size} 张原图；会自动沿用首张成图作为角色一致性参考（不超过参考图上限）。\n\n待补画项：${missing.joinToString("、") { it.first }}",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        resumeMissingJob = null
                        launchTask {
                            val labels = missing.map { it.first }
                            require(labels.isNotEmpty()) { "workshop_target_variants" }
                            val anchor = old.assets.firstOrNull()?.file?.takeIf { workshop.assetFile(it).isFile }
                            val looseRefs = widgetKitResumeLooseReferences(old, anchor)
                            workshop.ledger.validateReferences(old.assistantId, false, old.namedReferences)
                            workshop.submit(
                                assistantId = old.assistantId,
                                conversationId = old.conversationId,
                                byAi = false,
                                modelId = old.modelId,
                                prompt = old.prompt,
                                widgetKit = true,
                                references = looseRefs,
                                requestId = "resume-${old.id}",
                                notifyConversation = false,
                                referenceMode = old.referenceMode,
                                referenceStrength = old.referenceStrength,
                                referenceIds = old.namedReferences.map { it.id },
                                targetVariants = labels,
                                resumeSourceJobId = old.id,
                            )
                            notice = "已提交补画任务（仅补 ${labels.size} 张缺失项，不重画已有 ${old.assets.size} 张）。对同一记录重复点击不会重复计费。"
                        }
                    },
                ) { Text("开始补画（${missing.size} 张）") }
            },
            dismissButton = { TextButton(onClick = { resumeMissingJob = null }) { Text("取消") } },
        )
    }
    retry?.let { old -> AlertDialog(onDismissRequest = { retry = null }, title = { Text("确认重新制作？") },
        text = { Text("上次请求可能已被接口计费，重新制作会发起新的请求。已有原图保留，新图只存在工坊，不通知伙伴。") },
        confirmButton = { TextButton(onClick = { retry = null; launchTask {
            workshop.ledger.validateReferences(old.assistantId, false, old.namedReferences)
            workshop.submit(old.assistantId, old.conversationId, false, old.modelId, old.prompt, old.widgetKit,
                old.references.filterNot { file -> old.namedReferences.any { it.asset.file == file } },
                "retry-${old.id}", notifyConversation = false, referenceMode = old.referenceMode, referenceStrength = old.referenceStrength,
                referenceIds = old.namedReferences.map { it.id })
            notice = "重做任务已接收。对同一记录重复点击不会重复制作；若重做仍失败，请在新的记录中确认重试。"
        } }) { Text("确认重新制作") } }, dismissButton = { TextButton(onClick = { retry = null }) { Text("取消") } }) }
    installJobDialog?.let { targetJob ->
        val previewMappings = targetJob.assets.map { classifyWorkshopWidgetAsset(it.label) }
        val poseCount = previewMappings.count { it.kind == CharacterAssetKind.POSE }
        val exprCount = previewMappings.count { it.kind == CharacterAssetKind.EXPRESSION }
        AlertDialog(
            onDismissRequest = { installJobDialog = null },
            title = { Text("一键导入小部件？") },
            text = {
                Text(
                    "将把本条记录中的 ${targetJob.assets.size} 张图片（预计动作 $poseCount 张、表情 $exprCount 张）追加到当前助手（${ownerAssistant.name.ifBlank { "未命名助手" }}）的小部件素材中；已添加过的同内容图片会自动去重，原有角色、台词与小部件设置不会被覆盖。" +
                        if (exprCount > 0) "\n\n导入完成后，如需让表情图叠在动作上换脸，请前往「小部件设置 → 高级设置」完成面部配准。" else "",
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val assets = targetJob.assets
                        installJobDialog = null
                        installAssetsIntoWidget(assets)
                    },
                ) { Text("确认导入") }
            },
            dismissButton = { TextButton(onClick = { installJobDialog = null }) { Text("取消") } },
        )
    }
    installSingleAsset?.let { asset ->
        val emotionOptions = listOf(
            "calm" to "平静",
            "smile" to "开心",
            "shy" to "害羞",
            "think" to "思考",
            "sleepy" to "困倦",
            "angry" to "生气",
            "cry" to "难过",
            "excited" to "激动",
        )
        AlertDialog(
            onDismissRequest = { installSingleAsset = null },
            title = { Text("添加到小部件素材") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("将「${asset.label}」追加到当前助手的小部件素材（自动去重，不覆盖原有素材）。", style = MaterialTheme.typography.bodySmall)
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        listOf(CharacterAssetKind.POSE to "作为动作", CharacterAssetKind.EXPRESSION to "作为表情").forEachIndexed { idx, (k, text) ->
                            SegmentedButton(
                                selected = installSingleKind == k,
                                onClick = { installSingleKind = k },
                                shape = SegmentedButtonDefaults.itemShape(idx, 2),
                            ) { Text(text) }
                        }
                    }
                    Text("情绪标签", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        emotionOptions.forEach { (id, label) ->
                            FilterChip(
                                selected = installSingleEmotion == id,
                                onClick = { installSingleEmotion = id },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val target = asset
                        val kind = installSingleKind
                        val emotion = installSingleEmotion
                        installSingleAsset = null
                        installAssetsIntoWidget(listOf(target), kindOverride = kind, emotionOverride = emotion)
                    },
                ) { Text("确认添加") }
            },
            dismissButton = { TextButton(onClick = { installSingleAsset = null }) { Text("取消") } },
        )
    }
}

private fun workshopStatus(status: WorkshopStatus) = when (status) {
    WorkshopStatus.QUEUED -> "等待制作"; WorkshopStatus.RUNNING -> "后台制作中"; WorkshopStatus.COMPLETE -> "已完成"
    WorkshopStatus.FAILED -> "制作未完成"; WorkshopStatus.INTERRUPTED -> "已中断，未自动重试"; WorkshopStatus.CANCELLED -> "已取消"
}
private fun workshopError(code: String?) = when {
    code?.startsWith("character_") == true -> characterError(IllegalStateException(code))
    else -> when (code) {
    "workshop_reference_name" -> "人物名字请填 1–32 个字，不含换行。"
    "workshop_reference_name_duplicate" -> "当前伙伴已有这个名字的参考，请编辑原参考或换个名字。"
    "workshop_reference_library_full" -> "当前伙伴已保存 32 份人物参考，请先整理不再使用的。"
    "workshop_reference_missing", "workshop_reference_changed" -> "人物参考已更换、删除或关闭授权，请重新选择后制作。"
    "workshop_reference_limit" -> "一次最多使用 4 张参考图，请取消多余选择。"
    "workshop_delete_busy" -> "图片仍在排队或制作中，请先取消排队或等制作结束再删除。"
    "workshop_deleted" -> "这条制作记录已删除，不会重新提交或计费。"
    "workshop_request_deleted" -> "这次提交用了已删除作品的旧编号，并非图片过期；本次未请求生图接口。新的创作需使用新编号。"
    "workshop_single_reference_only" -> "NovelAI 每次只能使用一张参考图，请移除多余图片。"
    "workshop_reference_mode" -> "当前模型不支持所选参考方式。V5 请用原图重绘；角色与画风精确参考请选择 NAI 4.5。"
    "workshop_reference", "workshop_reference_local_required" -> "参考图暂时无法读取，请重新添加本地图片。"
    "workshop_widget_kit_unsupported" -> "这个模型暂不支持小部件套图，请改用单张生成。"
    "workshop_target_variants" -> "待补画的小部件素材清单无效或已完整，请刷新后重试。"
    "workshop_text_to_image_only" -> "此制作者当前支持文生图，请移除参考图并选择单张制作。"
    "workshop_novelai_parameters" -> "NovelAI 参数不适用。支持 width/height（64的倍数）、steps（1–50）、scale（0–10）、seed、sampler 和 negative_prompt；每次生成一张。"
    "workshop_image_credit" -> "NovelAI 生图点数不足，请查看账户 Anlas 余额。"
    "workshop_video_model" -> "Seedance 是视频模型，请改选已开通的 Seedream 图片模型。"
    "workshop_single_image_only", "workshop_seedream_parameters" -> "方舟图片接口当前每次制作一张。请移除 n、stream、组图或图层拆分等自定义参数后重试；不会自动重做。"
    "workshop_image_auth" -> "图片接口鉴权失败，请检查这个连接的 API Key；不要把 ChatGPT 套餐授权填在这里。"
    "workshop_image_access", "workshop_image_model" -> "图片模型没有访问权限或不存在，请核对所选服务的账号权益及模型 ID。"
    "workshop_image_limit" -> "图片接口达到用量或速率限制，请检查额度；没有自动重试。"
    "workshop_configuration_changed" -> "提供方配置已变化，未继续调用。请检查模型后重新提交。"
    "workshop_ai_disabled" -> "人类已关闭伙伴调用工坊。"
    "workshop_schedule_pending" -> "任务已保存，等待后台调度。请勿重复提交；下次启动会继续安排。"
    "workshop_request_conflict" -> "这次提交标识已有不同内容的已接收任务，请先检查制作记录，避免重复制作。"
    "workshop_interrupted_no_recharge" -> "制作被中断；为避免重复收费，不会自动重做。已收到的图片仍可导出。"
    "workshop_timeout" -> "本次制作等待超过 5 分钟，已停止等待且不会自动重复调用。接口可能已经计费，已保存的原图仍可导出。如带参考图遇中转站超时，可在下方「参考图上传压缩」改选「中转兼容 · 目标 240KB」再试。"
    "workshop_model_missing" -> "请先选择支持生图的模型并配置接口与密钥。"
    "workshop_provider_unsupported" -> "所选连接不能作为工坊生图后端。ChatGPT 套餐可用于下单，但制作图片需要独立图片 API，费用不包含在订阅中；没有自动切换到其他接口。"
    "workshop_target_changed", "workshop_owner_missing" -> "原助手或原对话已不存在，未转发到其他对话。"
    "workshop_image_large", "workshop_image_invalid", "workshop_image_format" -> "图片格式或大小不适合导入，请使用 PNG、JPEG、WebP（每张不超过24MB）。"
    "workshop_export" -> "无法写入所选文件，请重新选择导出位置。"
    "workshop_storage_unverified", "workshop_storage_large" -> "工坊记录暂时无法安全写入，已停止提交，避免重复调用。请先导出现有原图并检查本机存储。"
    else -> "操作未完成，请检查接口、模型和网络后手动重试。没有自动重复调用。"
    }
}
