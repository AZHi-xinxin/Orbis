package me.rerere.rikkahub.ui.pages.orbis.character

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextClock
import android.widget.TextView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.orbis.character.*
import me.rerere.rikkahub.service.CharacterFloatingPetService
import me.rerere.rikkahub.ui.widget.OrbisCharacterWidget
import me.rerere.rikkahub.ui.widget.characterFaceComposite
import me.rerere.rikkahub.ui.widget.characterWidgetSprite
import me.rerere.rikkahub.ui.widget.characterColoredSprite
import me.rerere.rikkahub.ui.widget.renderWidgetCardBitmap

private val emotionLabels = characterEmotionDisplayNames
private val cardLabels = mapOf(
    WIDGET_CARD_TRANSPARENT to "纯透明",
    WIDGET_CARD_FROSTED_LIGHT to "轻磨砂白",
    WIDGET_CARD_FROSTED_DARK to "轻磨砂黑",
) + characterCardNames.zip(listOf("晴空蓝", "蜜桃奶油", "鼠尾草绿", "浅紫夜色", "拿铁沙色")).toMap()

/** A standalone editor: no room renderer, TTS session, model call or animation is created. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun CharacterWidgetSettings(owner: String, assistantName: String, onClose: () -> Unit, onWorkshop: (() -> Unit)? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember(owner) { openCharacterStore(context, owner) }
    val wardrobeStore = remember(owner) { openCharacterWardrobe(context, owner) }
    var profile by remember(owner) { mutableStateOf<CharacterProfile?>(null) }
    var wardrobeState by remember(owner) { mutableStateOf(CharacterWardrobeState()) }
    var showSaveOutfitDialog by remember(owner) { mutableStateOf(false) }
    var saveOutfitNameDraft by remember(owner) { mutableStateOf("") }
    var outfitPendingRename by remember(owner) { mutableStateOf<CharacterWardrobeOutfit?>(null) }
    var renameOutfitDraft by remember(owner) { mutableStateOf("") }
    var outfitPendingDelete by remember(owner) { mutableStateOf<CharacterWardrobeOutfit?>(null) }
    var busy by remember(owner) { mutableStateOf(false) }
    var notice by remember(owner) { mutableStateOf<String?>(null) }
    var section by rememberSaveable(owner) { mutableIntStateOf(0) }
    var greeting by rememberSaveable(owner) { mutableStateOf("") }
    var greetingDirty by rememberSaveable(owner) { mutableStateOf(false) }
    var unlockGreetingsDraft by rememberSaveable(owner) { mutableStateOf("") }
    var unlockGreetingsDirty by rememberSaveable(owner) { mutableStateOf(false) }
    var todayUnlockCount by remember(owner) { mutableIntStateOf(0) }
    var cardAlphaDraft by remember(owner) { mutableFloatStateOf(1.0f) }
    var customColorHex by rememberSaveable(owner) { mutableStateOf("") }
    var emotion by rememberSaveable(owner) { mutableStateOf("calm") }
    var poseTagDraft by rememberSaveable(owner) { mutableStateOf("pose-neutral") }
    var customPoseLabelDraft by rememberSaveable(owner) { mutableStateOf("") }
    var kind by rememberSaveable(owner) { mutableStateOf(CharacterAssetKind.POSE) }
    var importKind by rememberSaveable(owner) { mutableStateOf<CharacterAssetKind?>(null) }
    var draft by remember(owner) { mutableStateOf<CharacterDraft?>(null) }
    var builtinDraft by remember(owner) { mutableStateOf(false) }
    var confirmClearBuiltin by remember(owner) { mutableStateOf(false) }
    var assetPendingDelete by remember(owner) { mutableStateOf<CharacterAsset?>(null) }
    var editingAsset by remember(owner) { mutableStateOf<CharacterAsset?>(null) }
    var editAssetTag by remember(owner) { mutableStateOf("pose-neutral") }
    var editAssetLabel by remember(owner) { mutableStateOf("") }
    var editAssetEmotion by remember(owner) { mutableStateOf("calm") }
    var faceSetup by remember(owner) { mutableStateOf(false) }
    var exportChoice by remember(owner) { mutableStateOf(false) }
    var exportLines by rememberSaveable(owner) { mutableStateOf(false) }
    var showPetPromptDialog by remember(owner) { mutableStateOf(false) }
    var confirmLeave by remember(owner) { mutableStateOf(false) }
    val floatingPetLive by CharacterFloatingPetRuntime.state.collectAsState()
    var floatingPetState by remember(owner) { mutableStateOf(FloatingPetConfig()) }
    var hasOverlayPermission by remember(owner) { mutableStateOf(Settings.canDrawOverlays(context)) }
    val effectiveFloatingPet = floatingPetLive ?: floatingPetState
    val floatingPetActiveHere = effectiveFloatingPet.active && effectiveFloatingPet.owner == owner
    val floatingPetActiveElsewhere = effectiveFloatingPet.active && effectiveFloatingPet.owner != null && effectiveFloatingPet.owner != owner
    var petScaleDraft by remember(owner) { mutableFloatStateOf(effectiveFloatingPet.scale) }
    var petAlphaDraft by remember(owner) { mutableFloatStateOf(effectiveFloatingPet.alpha) }

    val overlayPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        hasOverlayPermission = Settings.canDrawOverlays(context)
        if (hasOverlayPermission) {
            notice = "已获得悬浮窗权限，现在可以从桌面小部件放出桌宠啦。"
        }
    }

    LaunchedEffect(owner) {
        val loadedPet = withContext(Dispatchers.IO) { CharacterFloatingPetRuntime.reload(context) }
        floatingPetState = loadedPet
        petScaleDraft = loadedPet.scale
        petAlphaDraft = loadedPet.alpha
        hasOverlayPermission = Settings.canDrawOverlays(context)
    }
    LaunchedEffect(effectiveFloatingPet.scale, effectiveFloatingPet.alpha) {
        petScaleDraft = effectiveFloatingPet.scale
        petAlphaDraft = effectiveFloatingPet.alpha
    }

    suspend fun reload() {
        val fresh = withContext(Dispatchers.IO) { ensureBuiltinCharacter(context, store) }
        val freshWardrobe = withContext(Dispatchers.IO) {
            runCatching { wardrobeStore.read() }.getOrDefault(CharacterWardrobeState())
        }
        profile = fresh
        wardrobeState = freshWardrobe.copy(activeOutfitId = freshWardrobe.resolvedActiveOutfitId(fresh))
        cardAlphaDraft = fresh.presentation.widgetCardAlpha
        if (!greetingDirty) greeting = fresh.presentation.greeting
        if (!unlockGreetingsDirty) unlockGreetingsDraft = fresh.presentation.widgetUnlockGreetings.joinToString("\n")
        todayUnlockCount = withContext(Dispatchers.IO) {
            runCatching {
                WidgetUnlockStateStore.forContext(context).todayCount(owner, java.time.LocalDate.now().toString())
            }.getOrDefault(0)
        }
        if (customColorHex.isBlank() && fresh.presentation.widgetTextColor != null) {
            customColorHex = fresh.presentation.widgetTextColor
        }
    }
    fun task(work: suspend () -> Unit) {
        if (busy) return
        busy = true; notice = null
        scope.launch {
            try { work() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                notice = characterError(e)
                // Refresh a conflict without silently replacing the human's unsaved greeting.
                if (e.message == "character_conflict") runCatching { reload() }
            } finally { busy = false }
        }
    }
    fun save(p: CharacterProfile) = task {
        withContext(Dispatchers.IO) { store.save(p, p.revision) }
        reload(); OrbisCharacterWidget.refresh(context)
    }
    fun close() { if (greetingDirty || unlockGreetingsDirty) confirmLeave = true else onClose() }
    LaunchedEffect(owner) { task { reload() } }
    BackHandler { close() }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val target = importKind; importKind = null
        val original = profile
        if (uri != null && target != null && original != null) task {
            withContext(Dispatchers.IO) {
                val image = importCharacterImage(context, uri)
                val id = "custom_" + java.util.UUID.randomUUID().toString().replace("-", "").take(12)
                val assetTag = if (target == CharacterAssetKind.POSE) poseTagDraft else id
                val assetLabel = if (target == CharacterAssetKind.POSE) {
                    customPoseLabelDraft.trim().take(16).takeIf { it.isNotEmpty() && it.none { ch -> ch.isISOControl() } }
                } else null
                val asset = CharacterAsset(id, target, assetTag, image.pack.sha256, image.pack.width, image.pack.height, emotion, label = assetLabel)
                val p = original.presentation.copy(assets = original.presentation.assets + asset,
                    card = if (target == CharacterAssetKind.CARD) id else original.presentation.card,
                    widgetAssetId = if (target == CharacterAssetKind.POSE || original.presentation.widgetAssetId == null && target == CharacterAssetKind.EXPRESSION) id else original.presentation.widgetAssetId)
                // First Q sprite can bootstrap the pack; a full-screen portrait is not required.
                store.install(CharacterDraft(original.pack ?: image.pack, original.interactions,
                    original.pack?.let(store::imageBytes) ?: image.png, p, mapOf(asset.sha256 to image.png)), original.revision)
            }
            if (target == CharacterAssetKind.POSE) customPoseLabelDraft = ""
            reload(); OrbisCharacterWidget.refresh(context); notice = "素材已保存，可以在上方预览。"
        }
    }
    val packagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) task {
            builtinDraft = false
            draft = withContext(Dispatchers.IO) {
                (context.contentResolver.openInputStream(uri)?.use(CharacterArchive::read) ?: error("character_archive"))
                    .also(::verifyCharacterDraft)
            }
        }
    }
    val wardrobePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val original = profile
        if (uris.isNotEmpty() && original != null) task {
            val result = withContext(Dispatchers.IO) {
                val parsed = uris.map { uri ->
                    val displayName = runCatching {
                        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }
                    }.getOrNull()
                    val loaded = (context.contentResolver.openInputStream(uri)?.use(CharacterArchive::read) ?: error("character_archive"))
                        .also(::verifyCharacterDraft)
                    require(loaded.isWidgetGallery()) { "character_archive" }
                    val overrideName = loaded.pack.title.takeIf { it.isNotBlank() && it != "未命名角色" } ?: displayName
                    overrideName to loaded
                }
                wardrobeStore.importMultipleGalleriesToWardrobe(
                    store = store,
                    drafts = parsed,
                    expectedRevision = original.revision,
                    activateFirst = true,
                )
            }
            reload()
            OrbisCharacterWidget.refresh(context)
            val savedNote = if (result.autoSavedOriginal) "（原形象已自动存入衣柜）" else ""
            notice = if (result.importedNames.size == 1) {
                "已将「${result.importedNames.first()}」存入衣柜并换装$savedNote，立绘、台词与卡片背景均已保留。"
            } else {
                "已将 ${result.importedNames.size} 套存入衣柜$savedNote，当前已切换为「${result.activatedName}」，点衣柜卡片或长按桌宠可随时秒换。"
            }
        }
    }
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) task {
            withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { store.export(it, exportLines) } ?: error("character_storage")
            }
            notice = if (exportLines) "素材与台词已导出；分享前请检查私人内容。" else "素材已导出，不含私人台词与助手身份。"
        }
    }
    fun importImage(target: CharacterAssetKind) { importKind = target; imagePicker.launch(arrayOf("image/*")) }
    fun pin() {
        val widgets = AppWidgetManager.getInstance(context)
        notice = if (widgets.isRequestPinAppWidgetSupported && widgets.requestPinAppWidget(ComponentName(context, OrbisCharacterWidget::class.java), null, null))
            "请在桌面确认添加，再选择要绑定的助手。" else "请长按桌面，在小部件中选择 Orbis。"
    }

    Scaffold(topBar = {
        TopAppBar(title = { Column { Text("小部件设置"); Text(assistantName + " · 让 TA 陪在桌面上", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) } },
            navigationIcon = { TextButton(onClick = ::close, modifier = Modifier.semantics { contentDescription = "返回" }) { Text("‹", style = MaterialTheme.typography.headlineMedium) } })
    }, bottomBar = {
        Surface(shadowElevation = 4.dp) {
            Button(onClick = ::pin, enabled = !busy && profile != null,
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp).heightIn(min = 48.dp)) { Text("添加到桌面") }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            notice?.let { Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.secondaryContainer) { Text(it, Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium) } }
            val p = profile
            if (p != null) {
                WidgetSettingsCard("效果预览", "离线预览 · 桌面占位以启动器为准") {
                    CharacterWidgetPreview(
                        store = store,
                        p = p.presentation.copy(greeting = greeting, widgetCardAlpha = cardAlphaDraft),
                        name = assistantName,
                        onCycle = { target -> save(p.copy(presentation = p.presentation.cycle(target, System.currentTimeMillis()))) },
                    )
                    Text("点头换表情 · 点手换动作 · 长寄语点文字可翻页 · 桌面点卡片聊天", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (wardrobeState.outfits.size >= 2) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("衣柜快速换装", style = MaterialTheme.typography.labelLarge)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                wardrobeState.outfits.forEach { outfit ->
                                    FilterChip(
                                        selected = wardrobeState.activeOutfitId == outfit.id,
                                        enabled = !busy,
                                        onClick = {
                                            if (wardrobeState.activeOutfitId != outfit.id) task {
                                                withContext(Dispatchers.IO) {
                                                    wardrobeStore.activateOutfit(store, outfit.id, p.revision)
                                                }
                                                reload()
                                                OrbisCharacterWidget.refresh(context)
                                                notice = "已切换为「${outfit.name}」，立绘、台词与卡片背景均已保留。"
                                            }
                                        },
                                        label = { Text(outfit.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                        modifier = Modifier.testTag("widget-wardrobe-quick-${outfit.id}"),
                                    )
                                }
                            }
                        }
                    }
                }
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf("外观", "人物与素材", "高级设置").forEachIndexed { index, label ->
                        SegmentedButton(selected = section == index, onClick = { section = index }, shape = SegmentedButtonDefaults.itemShape(index, 3)) { Text(label) }
                    }
                }
                when (section) {
                    0 -> {
                        WidgetSettingsCard("卡片背景", "支持纯透明、磨砂半透、内置底图与自定义导入") {
                            val cards = (characterSpecialWidgetCards + characterCardNames + p.presentation.assets.filter { it.kind == CharacterAssetKind.CARD }.map { it.tag }).distinct()
                            cards.chunked(3).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { id ->
                                    val customCardAsset = p.presentation.assets.firstOrNull { it.kind == CharacterAssetKind.CARD && it.tag == id }
                                    WidgetImageTile(
                                        store = store,
                                        p = p.presentation,
                                        card = id,
                                        label = customCardAsset?.displayLabel() ?: cardLabels[id] ?: "自定义",
                                        selected = p.presentation.card == id,
                                        enabled = !busy,
                                        modifier = Modifier.weight(1f),
                                        onClick = { save(p.copy(presentation = p.presentation.copy(card = id))) },
                                        onDelete = customCardAsset?.let { targetCard -> { assetPendingDelete = targetCard } },
                                    )
                                }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            } }
                            if (p.presentation.card != WIDGET_CARD_TRANSPARENT) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                        Text("背景不透明度", style = MaterialTheme.typography.labelLarge)
                                        Text("${(cardAlphaDraft * 100f).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                    }
                                    Slider(
                                        value = cardAlphaDraft,
                                        onValueChange = { cardAlphaDraft = it.coerceIn(0f, 1f) },
                                        onValueChangeFinished = {
                                            val snapped = (cardAlphaDraft * 20f).toInt() / 20f
                                            cardAlphaDraft = snapped
                                            if (kotlin.math.abs(snapped - p.presentation.widgetCardAlpha) >= 0.01f) {
                                                save(p.copy(presentation = p.presentation.copy(widgetCardAlpha = snapped)))
                                            }
                                        },
                                        valueRange = 0f..1f,
                                        enabled = !busy,
                                        modifier = Modifier.testTag("widget-card-alpha-slider"),
                                    )
                                }
                            } else {
                                Text("当前为纯透明底，小部件直接透出桌面壁纸，可搭配下方文字颜色确保清晰。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            OutlinedButton(onClick = { importImage(CharacterAssetKind.CARD) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("＋ 导入卡片底图") }
                        }
                        WidgetSettingsCard("文字颜色", "适配浅色或深色手机壁纸，时间与寄语都更清晰") {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                widgetTextColorPresets.forEach { preset ->
                                    val selected = p.presentation.widgetTextColor.equals(preset.hex, ignoreCase = true) ||
                                        (preset.hex == null && p.presentation.widgetTextColor == null)
                                    FilterChip(
                                        selected = selected,
                                        enabled = !busy,
                                        onClick = {
                                            customColorHex = preset.hex.orEmpty()
                                            save(p.copy(presentation = p.presentation.copy(widgetTextColor = preset.hex)))
                                        },
                                        leadingIcon = {
                                            Box(
                                                Modifier
                                                    .size(14.dp)
                                                    .clip(CircleShape)
                                                    .background(Color(preset.previewArgb))
                                                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f), CircleShape)
                                            )
                                        },
                                        label = { Text(preset.label) },
                                        modifier = Modifier.testTag("widget-text-color-${preset.hex ?: "default"}"),
                                    )
                                }
                            }
                            val parsedCustom = normalizeWidgetTextColorHex(customColorHex)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = customColorHex,
                                    onValueChange = { if (it.length <= 7) customColorHex = it },
                                    enabled = !busy,
                                    singleLine = true,
                                    placeholder = { Text("#FFFFFF") },
                                    label = { Text("自定义色号") },
                                    modifier = Modifier.weight(1f).testTag("widget-text-color-hex"),
                                    shape = RoundedCornerShape(14.dp),
                                )
                                FilledTonalButton(
                                    enabled = !busy && parsedCustom != null,
                                    onClick = {
                                        val hex = parsedCustom ?: return@FilledTonalButton
                                        customColorHex = hex
                                        save(p.copy(presentation = p.presentation.copy(widgetTextColor = hex)))
                                    },
                                ) { Text("应用") }
                            }
                        }
                        WidgetSettingsCard("桌面短句与今日便签", "输入时可预览，长句点桌面文字区可原地翻页看全文") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("优先展示「今日便签」", style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "开启后优先汇总今日闹钟、日程、纪念日与 AI 今日叮嘱；当天无事项时自动回退显示下方短句。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = p.presentation.showTodayNoteOnWidget,
                                    enabled = !busy,
                                    onCheckedChange = { checked ->
                                        save(p.copy(presentation = p.presentation.copy(showTodayNoteOnWidget = checked)))
                                    },
                                    modifier = Modifier.testTag("widget-show-today-note-switch"),
                                )
                            }
                            OutlinedTextField(value = greeting, onValueChange = { if (it.length <= 120) { greeting = it; greetingDirty = true } }, enabled = !busy,
                                modifier = Modifier.fillMaxWidth().testTag("widget-greeting"), minLines = 2, maxLines = 4,
                                supportingText = { Text("${greeting.length}/120") }, shape = RoundedCornerShape(16.dp))
                            Button(enabled = !busy && greetingDirty, onClick = { task {
                                withContext(Dispatchers.IO) { store.save(p.copy(presentation = p.presentation.copy(greeting = greeting)), p.revision) }
                                greetingDirty = false; reload(); OrbisCharacterWidget.refresh(context); notice = "短句已保存。"
                            } }) { Text("保存短句") }
                        }
                        WidgetSettingsCard("桌面悬浮桌宠（与小部件合一）", "把桌面小部件里的 TA 放出成可拖动顶层桌宠，随时一键放回小部件；共用本页全部形象、动作、表情、短句与身体层轻触联动") {
                            hasOverlayPermission = Settings.canDrawOverlays(context)
                            Text(
                                when {
                                    floatingPetActiveHere -> "当前状态：已放出到桌面（长按桌宠可换表情 / 换动作 / 进聊天 / 放回小部件；小部件右上角 ↙ 也可一键收回）"
                                    floatingPetActiveElsewhere -> "当前状态：另一位助手「${effectiveFloatingPet.assistantName.ifBlank { "伙伴" }}」正在桌面陪伴；点下方按钮可切换为 $assistantName。"
                                    else -> "当前状态：停靠在桌面小部件内（桌面小部件右上角 ↗ 也可直接放出）"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (floatingPetActiveHere) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!hasOverlayPermission) {
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = {
                                        val intent = Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}"),
                                        )
                                        overlayPermissionLauncher.launch(intent)
                                    },
                                    modifier = Modifier.fillMaxWidth().testTag("widget-floating-pet-grant-overlay"),
                                ) { Text("前往授予「显示在其他应用上层」权限") }
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                    if (floatingPetActiveHere) {
                                        FilledTonalButton(
                                            enabled = !busy,
                                            onClick = {
                                                val ok = CharacterFloatingPetService.dockBack(context)
                                                notice = if (ok) {
                                                    "已请求把 $assistantName 放回桌面小部件。"
                                                } else {
                                                    "未能通知桌宠服务放回，请直接在桌面上长按桌宠点击「放回」。"
                                                }
                                            },
                                            modifier = Modifier.weight(1f).testTag("widget-floating-pet-dock"),
                                        ) { Text("放回小部件") }
                                    } else {
                                        Button(
                                            enabled = !busy,
                                            onClick = {
                                                val ok = CharacterFloatingPetService.popOut(context, owner, assistantName)
                                                notice = if (ok) {
                                                    "已请求将 $assistantName 放出到桌面；悬浮显示后可自由拖动，长按桌宠可放回。"
                                                } else {
                                                    "未能发起悬浮桌宠服务，请确认系统悬浮窗权限与通知权限已开启。"
                                                }
                                            },
                                            modifier = Modifier.weight(1f).testTag("widget-floating-pet-popout"),
                                        ) { Text("从小部件放出到桌面") }
                                    }
                                }
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("桌宠大小", style = MaterialTheme.typography.labelLarge)
                                    Text("${(petScaleDraft * 100f).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                                Slider(
                                    value = petScaleDraft,
                                    onValueChange = { petScaleDraft = it.coerceIn(FloatingPetPolicy.MIN_SCALE, FloatingPetPolicy.MAX_SCALE) },
                                    onValueChangeFinished = {
                                        val snapped = (petScaleDraft * 20f).toInt() / 20f
                                        petScaleDraft = snapped
                                        task {
                                            val updated = withContext(Dispatchers.IO) {
                                                CharacterFloatingPetStore.forContext(context).updateAppearance(scale = snapped)
                                            }
                                            floatingPetState = updated
                                            CharacterFloatingPetRuntime.publish(updated)
                                            CharacterFloatingPetService.refreshIfRunning(context)
                                        }
                                    },
                                    valueRange = FloatingPetPolicy.MIN_SCALE..FloatingPetPolicy.MAX_SCALE,
                                    enabled = !busy,
                                )
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                    Text("桌宠不透明度", style = MaterialTheme.typography.labelLarge)
                                    Text("${(petAlphaDraft * 100f).toInt()}%", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                }
                                Slider(
                                    value = petAlphaDraft,
                                    onValueChange = { petAlphaDraft = it.coerceIn(FloatingPetPolicy.MIN_ALPHA, FloatingPetPolicy.MAX_ALPHA) },
                                    onValueChangeFinished = {
                                        val snapped = (petAlphaDraft * 20f).toInt() / 20f
                                        petAlphaDraft = snapped
                                        task {
                                            val updated = withContext(Dispatchers.IO) {
                                                CharacterFloatingPetStore.forContext(context).updateAppearance(alpha = snapped)
                                            }
                                            floatingPetState = updated
                                            CharacterFloatingPetRuntime.publish(updated)
                                            CharacterFloatingPetService.refreshIfRunning(context)
                                        }
                                    },
                                    valueRange = FloatingPetPolicy.MIN_ALPHA..FloatingPetPolicy.MAX_ALPHA,
                                    enabled = !busy,
                                )
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text("拖动后自动吸附屏幕边缘", style = MaterialTheme.typography.bodyMedium)
                                    Text("关闭后可自由停留在屏幕任意位置。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(
                                    checked = effectiveFloatingPet.snapToEdge,
                                    enabled = !busy,
                                    onCheckedChange = { checked ->
                                        task {
                                            val updated = withContext(Dispatchers.IO) {
                                                CharacterFloatingPetStore.forContext(context).updateAppearance(snapToEdge = checked)
                                            }
                                            floatingPetState = updated
                                            CharacterFloatingPetRuntime.publish(updated)
                                            CharacterFloatingPetService.refreshIfRunning(context)
                                        }
                                    },
                                )
                            }
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Column(Modifier.weight(1f)) {
                                    Text("轻触桌宠显示问候气泡", style = MaterialTheme.typography.bodyMedium)
                                    Text("轻触切表情/动作时弹出今日便签或问候短句（4.5 秒后自动淡出，不消耗模型额度）。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(
                                    checked = effectiveFloatingPet.showGreetingBubbleOnTap,
                                    enabled = !busy,
                                    onCheckedChange = { checked ->
                                        task {
                                            val updated = withContext(Dispatchers.IO) {
                                                CharacterFloatingPetStore.forContext(context).updateAppearance(showGreetingBubbleOnTap = checked)
                                            }
                                            floatingPetState = updated
                                            CharacterFloatingPetRuntime.publish(updated)
                                            CharacterFloatingPetService.refreshIfRunning(context)
                                        }
                                    },
                                )
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f))
                            Text(
                                "想做专属 16 动作桌宠？一键复制内置规范提示词发给支持生图打包的 AI，附上角色图即可生成可直接导入的标准 ZIP。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                FilledTonalButton(
                                    enabled = !busy,
                                    onClick = {
                                        val cleanName = OrbisPetPromptTemplate.normalizeCharacterTitle(
                                            assistantName.takeUnless { it == "伙伴" || it == "未命名角色" }
                                        )
                                        val ok = copyOrbisPetCreationPrompt(
                                            context,
                                            OrbisPetPromptTemplate.buildPrompt(characterName = cleanName),
                                        )
                                        notice = if (ok) {
                                            "已复制 AI 制作专属桌宠提示词（完整 16 动作规范）；发给支持生图与打包的 AI 并附角色参考图即可。"
                                        } else {
                                            "复制失败，请点右侧「自定义 / 预览」手动复制。"
                                        }
                                    },
                                    modifier = Modifier.weight(1.35f).testTag("widget-pet-prompt-quick-copy"),
                                ) { Text("✦ 复制做桌宠提示词", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { showPetPromptDialog = true },
                                    modifier = Modifier.weight(0.95f).testTag("widget-pet-prompt-open"),
                                ) { Text("自定义 / 预览", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                        }
                    }
                    1 -> {
                        val hasAnyPose = p.presentation.assets.any { it.kind == CharacterAssetKind.POSE }
                        WidgetSettingsCard(
                            "形象衣柜 · 多套并存一键换装",
                            "多套图库独立存放，不占 64 张上限；换装只换动作、表情与桌宠，立绘、台词、短句和卡片背景全部保留",
                        ) {
                            if (wardrobeState.outfits.isEmpty()) {
                                Text(
                                    "还没有存入套装。点下方按钮可一次多选导入多份角色包 ZIP（首次导入时会自动把你当前的形象备份为衣柜里的一套），以后点一下或长按桌宠即可秒换。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else {
                                wardrobeState.outfits.chunked(2).forEach { row ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        row.forEach { outfit ->
                                            WardrobeOutfitTile(
                                                wardrobeStore = wardrobeStore,
                                                outfit = outfit,
                                                selected = wardrobeState.activeOutfitId == outfit.id,
                                                enabled = !busy,
                                                modifier = Modifier.weight(1f),
                                                onActivate = {
                                                    if (wardrobeState.activeOutfitId != outfit.id) task {
                                                        withContext(Dispatchers.IO) {
                                                            wardrobeStore.activateOutfit(store, outfit.id, p.revision)
                                                        }
                                                        reload()
                                                        OrbisCharacterWidget.refresh(context)
                                                        notice = "已切换为「${outfit.name}」，小部件和桌宠均已同步刷新。"
                                                    }
                                                },
                                                onRename = {
                                                    outfitPendingRename = outfit
                                                    renameOutfitDraft = outfit.name
                                                },
                                                onDelete = { outfitPendingDelete = outfit },
                                            )
                                        }
                                        if (row.size == 1) Spacer(Modifier.weight(1f))
                                    }
                                }
                            }
                            Button(
                                onClick = { wardrobePicker.launch(arrayOf("application/zip", "application/octet-stream")) },
                                enabled = !busy && wardrobeState.outfits.size < CharacterWardrobeStore.MAX_OUTFITS,
                                modifier = Modifier.fillMaxWidth().testTag("widget-wardrobe-multi-import"),
                            ) {
                                Text("＋ 导入套装到衣柜（可多选 ZIP）")
                            }
                            OutlinedButton(
                                onClick = {
                                    saveOutfitNameDraft = p.pack?.title
                                        ?.takeIf { it.isNotBlank() && it != "未命名角色" }
                                        ?: CharacterWardrobeStore.DEFAULT_ORIGINAL_NAME
                                    showSaveOutfitDialog = true
                                },
                                enabled = !busy && hasAnyPose && wardrobeState.outfits.size < CharacterWardrobeStore.MAX_OUTFITS,
                                modifier = Modifier.fillMaxWidth().testTag("widget-wardrobe-save-current"),
                            ) {
                                Text("把当前形象存进衣柜（${wardrobeState.outfits.size}/${CharacterWardrobeStore.MAX_OUTFITS}）")
                            }
                        }
                        val hasBuiltinAssets = p.presentation.assets.any { it.colorModel == BuiltinCharacter.COLOR_MODEL }
                        WidgetSettingsCard("基础形象", "无需画图或导入，内置完整动作与表情；不需要时也可一键清除") {
                            Text(
                                if (hasBuiltinAssets) {
                                    "知序 · 蓝发 AI 助手（当前已载入）。不需要默认形象时可一键移除，仅保留你自己的素材，且不会再自动重新装回。"
                                } else {
                                    "当前未使用内置知序形象。想重新使用内置动作与表情时，可随时点击下方按钮恢复。"
                                }
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { task {
                                    builtinDraft = true
                                    draft = withContext(Dispatchers.IO) { loadBuiltinCharacter(context).let { base ->
                                        base.copy(pack = p.pack ?: base.pack, png = p.pack?.let(store::imageBytes) ?: base.png,
                                            interactions = p.interactions, presentation = base.presentation?.copy(
                                                assets = base.presentation.assets + p.presentation.assets.filter {
                                                    it.kind !in setOf(CharacterAssetKind.POSE, CharacterAssetKind.EXPRESSION)
                                                },
                                                greeting = p.presentation.greeting, colors = p.presentation.colors,
                                                scene = p.presentation.scene, card = p.presentation.card,
                                                widgetCardAlpha = p.presentation.widgetCardAlpha,
                                                widgetTextColor = p.presentation.widgetTextColor,
                                                todayNote = p.presentation.todayNote,
                                                todayNoteDate = p.presentation.todayNoteDate,
                                                showTodayNoteOnWidget = p.presentation.showTodayNoteOnWidget,
                                                widgetTouchBodyEnabled = p.presentation.widgetTouchBodyEnabled,
                                                widgetUnlockRefreshEnabled = p.presentation.widgetUnlockRefreshEnabled,
                                                widgetUnlockGreetings = p.presentation.widgetUnlockGreetings,
                                                widgetUnlockQuietStart = p.presentation.widgetUnlockQuietStart,
                                                widgetUnlockQuietEnd = p.presentation.widgetUnlockQuietEnd,
                                                builtinDefaultSuppressed = false))
                                    } }
                                } }, enabled = !busy) { Text(if (hasBuiltinAssets) "重新选用内置知序" else "选择内置基础形象") }
                                if (hasBuiltinAssets) {
                                    OutlinedButton(
                                        onClick = { confirmClearBuiltin = true },
                                        enabled = !busy,
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                                        modifier = Modifier.testTag("widget-clear-builtin-button"),
                                    ) { Text("一键清除内置知序") }
                                }
                            }
                        }
                        if (p.presentation.assets.any { it.colorModel != null }) WidgetSettingsCard("发色与瞳色", "分别选择 · 不改变原始图片") {
                            Text("发色")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { characterPalettes.forEach { palette ->
                                FilterChip(selected = p.presentation.colors.hair == palette.id, enabled = !busy,
                                    onClick = { save(p.copy(presentation = p.presentation.copy(colors = p.presentation.colors.copy(hair = palette.id)))) },
                                    label = { Text(palette.label) }, modifier = Modifier.testTag("character-hair-${palette.id}"))
                            } }
                            Text("日常瞳色")
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { characterPalettes.forEach { palette ->
                                FilterChip(selected = p.presentation.colors.eyes == palette.id, enabled = !busy,
                                    onClick = { save(p.copy(presentation = p.presentation.copy(colors = p.presentation.colors.copy(eyes = palette.id)))) },
                                    label = { Text(palette.label) }, modifier = Modifier.testTag("character-eyes-${palette.id}"))
                            } }
                            Text("生气和激动时暂时使用深红瞳色，恢复其他表情后回到你的选择。配色名称只表示外观，不会切换模型。")
                        }
                        WidgetSettingsCard("人物素材", "动作和表情分开管理，原图不会被裁掉") {
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                listOf(CharacterAssetKind.POSE to "动作", CharacterAssetKind.EXPRESSION to "表情").forEachIndexed { index, (target, label) ->
                                    SegmentedButton(selected = kind == target, onClick = { kind = target }, shape = SegmentedButtonDefaults.itemShape(index, 2)) { Text(label) }
                                }
                            }
                            val assets = p.presentation.selectableSprites().filter { it.kind == kind }
                            val layers = p.presentation.widgetLayers(System.currentTimeMillis())
                            if (assets.isEmpty()) Text("还没有${if (kind == CharacterAssetKind.POSE) "动作" else "表情"}图片，可以导入透明 PNG。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            assets.chunked(3).forEach { row -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                row.forEach { asset -> WidgetImageTile(store, p.presentation, asset = asset,
                                    label = asset.displayLabel(),
                                    selected = asset.id == (if (kind == CharacterAssetKind.POSE) layers.pose?.id else layers.expression?.id),
                                    enabled = !busy, modifier = Modifier.weight(1f), onClick = { task {
                                        val selected = p.presentation.selectSprite(asset.id, System.currentTimeMillis())
                                        withContext(Dispatchers.IO) { store.save(p.copy(presentation = selected), p.revision) }
                                        reload(); OrbisCharacterWidget.refresh(context)
                                    } },
                                    onDelete = { assetPendingDelete = asset },
                                    onEdit = {
                                        editingAsset = asset
                                        editAssetTag = normalizePosePresetTag(asset.tag) ?: asset.tag
                                        editAssetLabel = asset.label.orEmpty()
                                        editAssetEmotion = asset.emotion
                                    }) }
                                repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                            } }
                            if (assets.isNotEmpty()) {
                                Text("点素材选中预览 · 点左上角 × 可单删 · 点名称可改动作/情绪标签", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (kind == CharacterAssetKind.POSE) {
                                val automatic = p.presentation.assets.filter { it.kind == CharacterAssetKind.POSE && it !in assets }
                                if (automatic.isNotEmpty()) {
                                    var manageAutomatic by remember(owner) { mutableStateOf(false) }
                                    TextButton(
                                        onClick = { manageAutomatic = !manageAutomatic },
                                        modifier = Modifier.testTag("widget-automatic-poses"),
                                    ) {
                                        Text(if (manageAutomatic) "收起桌宠自动动作" else "管理桌宠自动动作（${automatic.size}）")
                                    }
                                    if (manageAutomatic) {
                                        Text("桌宠会在移动、停靠和休息时使用这些动作。", style = MaterialTheme.typography.bodySmall)
                                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                            automatic.forEach { sprite ->
                                                OutlinedButton(
                                                    enabled = !busy,
                                                    onClick = { assetPendingDelete = sprite },
                                                    modifier = Modifier.testTag("widget-tile-delete-${sprite.id}"),
                                                ) { Text("移除 ${sprite.displayLabel()}") }
                                            }
                                        }
                                    }
                                }
                                Text("新动作的预设名称标签", style = MaterialTheme.typography.labelLarge)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    characterPosePresets.forEach { (tagId, presetLabel) ->
                                        FilterChip(
                                            selected = poseTagDraft == tagId && customPoseLabelDraft.isBlank(),
                                            enabled = !busy,
                                            onClick = { poseTagDraft = tagId; customPoseLabelDraft = "" },
                                            label = { Text(presetLabel) },
                                        )
                                    }
                                }
                                OutlinedTextField(
                                    value = customPoseLabelDraft,
                                    onValueChange = { if (it.length <= 16) customPoseLabelDraft = it.replace("\n", "") },
                                    enabled = !busy,
                                    singleLine = true,
                                    label = { Text("自定义动作名称（可选，留空用上方预设）") },
                                    placeholder = { Text("如：端咖啡、摸头、戴围巾") },
                                    modifier = Modifier.fillMaxWidth().testTag("widget-custom-pose-label"),
                                    shape = RoundedCornerShape(14.dp),
                                )
                            }
                            Text("新素材的情绪标签", style = MaterialTheme.typography.labelLarge)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { emotionLabels.forEach { (id, label) ->
                                FilterChip(selected = emotion == id, onClick = { emotion = id }, label = { Text(label) })
                            } }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { importImage(CharacterAssetKind.POSE) }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("＋ 添加动作") }
                                OutlinedButton(onClick = { importImage(CharacterAssetKind.EXPRESSION) }, enabled = !busy, modifier = Modifier.weight(1f)) { Text("＋ 添加表情") }
                            }
                            Text("表情需先在高级设置完成面部配准，才能换脸而保持姿势。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        onWorkshop?.let { open -> FilledTonalButton(onClick = open, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp)) { Text("✦ AI 生图工坊 · 制作小部件素材") } }
                        WidgetSettingsCard("素材包", "支持本页「导出角色包」或按内置提示词由 AI 生成的标准桌宠 ZIP；工坊原图请在工坊点「一键导入小部件」或用上方逐张添加") {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                FilledTonalButton(
                                    enabled = !busy,
                                    onClick = {
                                        val cleanName = OrbisPetPromptTemplate.normalizeCharacterTitle(
                                            assistantName.takeUnless { it == "伙伴" || it == "未命名角色" }
                                        )
                                        val ok = copyOrbisPetCreationPrompt(
                                            context,
                                            OrbisPetPromptTemplate.buildPrompt(characterName = cleanName),
                                        )
                                        notice = if (ok) {
                                            "已复制 AI 制作专属桌宠提示词（完整 16 动作规范）；生成 ZIP 后可直接导入衣柜或本页素材包。"
                                        } else {
                                            "复制失败，请点右侧「自定义 / 预览」查看。"
                                        }
                                    },
                                    modifier = Modifier.weight(1.35f).testTag("widget-pack-prompt-quick-copy"),
                                ) { Text("✦ 复制制作提示词", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                                OutlinedButton(
                                    enabled = !busy,
                                    onClick = { showPetPromptDialog = true },
                                    modifier = Modifier.weight(0.95f).testTag("widget-pack-prompt-open"),
                                ) { Text("自定义 / 预览", maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            }
                            OutlinedButton(onClick = { packagePicker.launch(arrayOf("application/zip", "application/octet-stream")) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("导入角色包") }
                            OutlinedButton(onClick = { exportChoice = true }, enabled = !busy && p.pack != null, modifier = Modifier.fillMaxWidth()) { Text("导出角色包") }
                        }
                    }
                    else -> {
                        WidgetSettingsCard("互动联动与解锁见面", "本地零消耗联动 · 不会主动消耗对话额度") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("点头 / 点手联动身体层", style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "点击小部件头部或手部时，按 30 秒节流发送 widget_head / widget_hand（10 秒连点 3 次发送 widget_poke_burst）；仅当助手身体层总开关开启、处于运行中且定义了作用于 persistent 持续维度的对应规则时生效。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = p.presentation.widgetTouchBodyEnabled,
                                    enabled = !busy,
                                    onCheckedChange = { checked ->
                                        save(p.copy(presentation = p.presentation.copy(widgetTouchBodyEnabled = checked)))
                                    },
                                    modifier = Modifier.testTag("widget-touch-body-switch"),
                                )
                            }
                            HorizontalDivider()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text("解锁手机自动刷新问候", style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "每次解锁按 15 分钟冷却、每日最多 24 次轮换问候并统计今日见面次数；实时触发需 Orbis 后台保活（如开启本地哨兵）。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Switch(
                                    checked = p.presentation.widgetUnlockRefreshEnabled,
                                    enabled = !busy,
                                    onCheckedChange = { checked ->
                                        save(p.copy(presentation = p.presentation.copy(widgetUnlockRefreshEnabled = checked)))
                                    },
                                    modifier = Modifier.testTag("widget-unlock-refresh-switch"),
                                )
                            }
                            if (p.presentation.widgetUnlockRefreshEnabled) {
                                if (todayUnlockCount > 0) {
                                    Text(
                                        text = "今日已解锁见面 $todayUnlockCount 次（上限 $WIDGET_UNLOCK_DAILY_CAP 次/天）",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Text("夜间免打扰时段", style = MaterialTheme.typography.labelLarge)
                                val quietPresets = listOf(
                                    Triple("23:00", "07:00", "23:00–07:00（默认）"),
                                    Triple("22:00", "08:00", "22:00–08:00"),
                                    Triple(null, null, "不设免打扰"),
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    quietPresets.forEach { (start, end, label) ->
                                        val selected = p.presentation.widgetUnlockQuietStart == start &&
                                            p.presentation.widgetUnlockQuietEnd == end
                                        FilterChip(
                                            selected = selected,
                                            enabled = !busy,
                                            onClick = {
                                                save(
                                                    p.copy(
                                                        presentation = p.presentation.copy(
                                                            widgetUnlockQuietStart = start,
                                                            widgetUnlockQuietEnd = end,
                                                        )
                                                    )
                                                )
                                            },
                                            label = { Text(label) },
                                        )
                                    }
                                }
                                val parsedLines = unlockGreetingsDraft.lines()
                                    .map { it.trim() }
                                    .filter { it.isNotEmpty() }
                                val linesValid = parsedLines.size <= 10 && parsedLines.all { it.length <= 80 }
                                OutlinedTextField(
                                    value = unlockGreetingsDraft,
                                    onValueChange = {
                                        unlockGreetingsDraft = it
                                        unlockGreetingsDirty = true
                                    },
                                    enabled = !busy,
                                    label = { Text("预设解锁问候池（每行 1 句，最多 10 句）") },
                                    placeholder = { Text("早安，今天也在一起\n忙完记得歇一会儿\n又见面啦") },
                                    minLines = 3,
                                    maxLines = 6,
                                    isError = !linesValid,
                                    supportingText = {
                                        Text(
                                            if (linesValid) {
                                                "当前 ${parsedLines.size}/10 句（留空时沿用上方桌面短句）；导出「仅素材」包会自动剔除。"
                                            } else {
                                                "最多 10 句，每句不超过 80 字。"
                                            }
                                        )
                                    },
                                    modifier = Modifier.fillMaxWidth().testTag("widget-unlock-greetings"),
                                    shape = RoundedCornerShape(14.dp),
                                )
                                Button(
                                    enabled = !busy && unlockGreetingsDirty && linesValid,
                                    onClick = {
                                        task {
                                            withContext(Dispatchers.IO) {
                                                store.save(
                                                    p.copy(presentation = p.presentation.copy(widgetUnlockGreetings = parsedLines)),
                                                    p.revision,
                                                )
                                            }
                                            unlockGreetingsDirty = false
                                            reload()
                                            OrbisCharacterWidget.refresh(context)
                                            notice = "解锁问候池已保存。"
                                        }
                                    },
                                ) { Text("保存解锁问候") }
                            }
                        }
                        WidgetSettingsCard("面部配准", "换表情，保持身体姿势") {
                            Text("给动作和表情设置同组面部区域。未配准的素材不会被强行拼脸。", style = MaterialTheme.typography.bodyMedium)
                            OutlinedButton(onClick = { faceSetup = true }, enabled = !busy && p.presentation.assets.isNotEmpty()) { Text("调整面部区域") }
                        }
                        p.presentation.expressionPolicy?.takeIf { System.currentTimeMillis() < it.expiresAt }?.let { policy ->
                            WidgetSettingsCard("临时表情范围", "由伙伴设置的限时状态") {
                                Text(policy.allowed.joinToString(" · ") { emotionLabels[it] ?: it })
                                TextButton(onClick = { save(p.copy(presentation = p.presentation.copy(expressionPolicy = null))) }, enabled = !busy) { Text("解除限制") }
                            }
                        }
                        WidgetSettingsCard("使用说明", "小部件与全屏互动分别管理") {
                            Text("小部件外侧透明，会透出手机壁纸。这里的浅色衬底只用于预览，不会更改系统壁纸。")
                            Text("全屏互动开发中，入口暂未开放；已有房间素材与台词保留。")
                            Text("分享前请检查素材授权。角色包可单独导出，不含模型密钥或聊天记录。")
                        }
                    }
                }
            } else if (!busy) TextButton(onClick = { task { reload() } }) { Text("重新读取设置") }
            Spacer(Modifier.height(8.dp))
        }
    }
    val current = profile
    if (faceSetup && current != null) CharacterFaceSetup(store, current, onDismiss = { faceSetup = false }, onSave = { faceSetup = false; save(it) })
    draft?.let { imported ->
        val offerGallery = !builtinDraft && imported.isWidgetGallery()
        var onlyGallery by remember(imported) { mutableStateOf(offerGallery) }
        AlertDialog(
            onDismissRequest = { if (!busy) draft = null },
            title = { Text("确认导入角色包？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(imported.pack.title, style = MaterialTheme.typography.titleMedium)
                    if (offerGallery) {
                        Row(
                            modifier = Modifier.fillMaxWidth()
                                .testTag("widget-import-gallery-only")
                                .toggleable(onlyGallery, enabled = !busy, role = Role.Checkbox) { onlyGallery = it }
                                .heightIn(min = 48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Checkbox(checked = onlyGallery, onCheckedChange = null, enabled = !busy)
                            Text("只换动作和表情")
                        }
                    }
                    Text(
                        if (builtinDraft || onlyGallery) {
                            "小部件和桌宠会换成新图库并存入形象衣柜（原形象也会自动保留）；已有立绘、背景、台词和桌面短句都不会改变。"
                        } else {
                            "将用整包替换原有立绘、素材和台词。需要留存时，请先导出包含台词的角色包。"
                        },
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = !busy && current != null, onClick = { task {
                    val revision = requireNotNull(current).revision
                    withContext(Dispatchers.IO) {
                        if (offerGallery && onlyGallery) wardrobeStore.importGalleryToWardrobe(store, imported, revision, activate = true)
                        else {
                            store.install(imported, revision)
                            wardrobeStore.clearActiveSelection()
                        }
                    }
                    draft = null
                    if (!onlyGallery) greetingDirty = false
                    reload()
                    OrbisCharacterWidget.refresh(context)
                } }) { Text(if (onlyGallery) "存入衣柜并换装" else "确认替换") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { draft = null }) { Text("取消") } },
        )
    }
    if (exportChoice) AlertDialog(onDismissRequest = { exportChoice = false }, title = { Text("导出角色包") },
        text = { Text("默认仅导出素材。若用于自己的备份，可以同时导出台词与桌面短句。") },
        confirmButton = { TextButton(onClick = { exportChoice = false; exportLines = false; exporter.launch("orbis-character.zip") }) { Text("仅素材") } },
        dismissButton = { TextButton(onClick = { exportChoice = false; exportLines = true; exporter.launch("orbis-character-with-lines.zip") }) { Text("包含台词") } })
    if (showPetPromptDialog) CharacterPetPromptDialog(
        initialCharacterName = assistantName,
        onDismiss = { showPetPromptDialog = false },
        onCopied = { copiedMode ->
            notice = "已复制「${copiedMode.label}」桌宠制作提示词；生成 ZIP 后可在「人物与素材 → 形象衣柜」点「＋ 导入套装到衣柜」一键换装。"
        },
    )
    if (confirmLeave) AlertDialog(onDismissRequest = { confirmLeave = false }, title = { Text("短句尚未保存") }, text = { Text("离开会放弃本次短句编辑，已保存的素材不受影响。") },
        confirmButton = { TextButton(onClick = onClose) { Text("放弃并离开") } }, dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("继续编辑") } })
    if (confirmClearBuiltin && current != null) AlertDialog(
        onDismissRequest = { if (!busy) confirmClearBuiltin = false },
        title = { Text("一键清除内置知序形象？") },
        text = { Text("将移除当前助手的内置知序动作与表情素材，保留你自制或工坊导入的素材、卡片背景、短句与聊天记录，且不会再自动重新装回。\n\n以后若想再用知序，可随时在本页点「选择内置基础形象」恢复。") },
        confirmButton = {
            TextButton(
                enabled = !busy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = {
                    confirmClearBuiltin = false
                    task {
                        withContext(Dispatchers.IO) {
                            store.clearBuiltinAssets(current.revision)
                            wardrobeStore.clearActiveSelection()
                        }
                        reload()
                        OrbisCharacterWidget.refresh(context)
                        notice = "已清除内置知序形象，现有自制素材与设置均已保留。"
                    }
                },
            ) { Text("确认清除") }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { confirmClearBuiltin = false }) { Text("取消") } },
    )
    assetPendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!busy) assetPendingDelete = null },
            title = { Text("删除这张素材？") },
            text = { Text("将从当前助手的小部件中移除「${target.displayLabel()}」，不会影响生图工坊原图、相册文件或聊天记录。") },
            confirmButton = {
                TextButton(
                    enabled = !busy && current != null,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        assetPendingDelete = null
                        if (editingAsset?.id == target.id) editingAsset = null
                        task {
                            withContext(Dispatchers.IO) { store.removeAsset(target.id, requireNotNull(current).revision) }
                            reload()
                            OrbisCharacterWidget.refresh(context)
                            notice = "已删除素材「${target.displayLabel()}」。"
                        }
                    },
                ) { Text("确认删除") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { assetPendingDelete = null }) { Text("取消") } },
        )
    }
    editingAsset?.let { target ->
        val labelClean = editAssetLabel.trim()
        val labelValid = labelClean.isEmpty() || (labelClean.length <= 16 && labelClean.none { it.isISOControl() })
        AlertDialog(
            onDismissRequest = { if (!busy) editingAsset = null },
            title = { Text("编辑素材标签") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (target.kind == CharacterAssetKind.POSE) {
                        Text("预设动作标签", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            characterPosePresets.forEach { (tagId, presetLabel) ->
                                FilterChip(
                                    selected = editAssetTag == tagId && editAssetLabel.isBlank(),
                                    onClick = { editAssetTag = tagId; editAssetLabel = "" },
                                    label = { Text(presetLabel) },
                                )
                            }
                        }
                    }
                    OutlinedTextField(
                        value = editAssetLabel,
                        onValueChange = { if (it.length <= 16) editAssetLabel = it.replace("\n", "") },
                        singleLine = true,
                        isError = !labelValid,
                        label = { Text(if (target.kind == CharacterAssetKind.POSE) "自定义名称（留空则显示预设名）" else "自定义名称（可选，最多 16 字）") },
                        placeholder = { Text(if (target.kind == CharacterAssetKind.POSE) "如：端咖啡、摸头" else "如：偷笑、委屈") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    )
                    if (target.kind in setOf(CharacterAssetKind.POSE, CharacterAssetKind.EXPRESSION)) {
                        Text("情绪标签", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            emotionLabels.forEach { (id, label) ->
                                FilterChip(
                                    selected = editAssetEmotion == id,
                                    onClick = { editAssetEmotion = id },
                                    label = { Text(label) },
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                    TextButton(
                        enabled = !busy,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = {
                            editingAsset = null
                            assetPendingDelete = target
                        },
                    ) { Text("删除这张素材") }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && current != null && labelValid,
                    onClick = {
                        editingAsset = null
                        task {
                            withContext(Dispatchers.IO) {
                                store.updateAssetMeta(
                                    assetId = target.id,
                                    tag = if (target.kind == CharacterAssetKind.POSE) editAssetTag else null,
                                    label = labelClean.takeIf { it.isNotEmpty() },
                                    clearLabel = labelClean.isEmpty(),
                                    emotion = if (target.kind in setOf(CharacterAssetKind.POSE, CharacterAssetKind.EXPRESSION)) editAssetEmotion else null,
                                    expectedRevision = requireNotNull(current).revision,
                                )
                            }
                            reload()
                            OrbisCharacterWidget.refresh(context)
                            notice = "素材标签已更新。"
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { editingAsset = null }) { Text("取消") } },
        )
    }
    if (showSaveOutfitDialog && current != null) {
        val cleanName = saveOutfitNameDraft.trim()
        val valid = cleanName.isNotEmpty() && cleanName.length <= CharacterWardrobeStore.MAX_NAME_CHARS && cleanName.none { it.isISOControl() }
        AlertDialog(
            onDismissRequest = { if (!busy) showSaveOutfitDialog = false },
            title = { Text("保存当前形象到衣柜") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("将当前正在使用的动作、表情与桌宠图库保存为衣柜里的一套，方便以后一键切回来。", style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(
                        value = saveOutfitNameDraft,
                        onValueChange = { if (it.length <= CharacterWardrobeStore.MAX_NAME_CHARS) saveOutfitNameDraft = it.replace("\n", "") },
                        singleLine = true,
                        isError = !valid,
                        label = { Text("套装名称（最多 ${CharacterWardrobeStore.MAX_NAME_CHARS} 字）") },
                        placeholder = { Text("如：原形象、日常毛衣") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && valid,
                    onClick = {
                        showSaveOutfitDialog = false
                        task {
                            withContext(Dispatchers.IO) { wardrobeStore.saveCurrentAsOutfit(store, cleanName) }
                            reload()
                            OrbisCharacterWidget.refresh(context)
                            notice = "已将当前形象保存为「$cleanName」。"
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { showSaveOutfitDialog = false }) { Text("取消") } },
        )
    }
    outfitPendingRename?.let { target ->
        val cleanName = renameOutfitDraft.trim()
        val valid = cleanName.isNotEmpty() && cleanName.length <= CharacterWardrobeStore.MAX_NAME_CHARS && cleanName.none { it.isISOControl() }
        AlertDialog(
            onDismissRequest = { if (!busy) outfitPendingRename = null },
            title = { Text("重命名套装") },
            text = {
                OutlinedTextField(
                    value = renameOutfitDraft,
                    onValueChange = { if (it.length <= CharacterWardrobeStore.MAX_NAME_CHARS) renameOutfitDraft = it.replace("\n", "") },
                    singleLine = true,
                    isError = !valid,
                    label = { Text("套装名称（最多 ${CharacterWardrobeStore.MAX_NAME_CHARS} 字）") },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy && valid,
                    onClick = {
                        outfitPendingRename = null
                        task {
                            withContext(Dispatchers.IO) { wardrobeStore.renameOutfit(target.id, cleanName) }
                            reload()
                            notice = "套装已改名为「$cleanName」。"
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { outfitPendingRename = null }) { Text("取消") } },
        )
    }
    outfitPendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { if (!busy) outfitPendingDelete = null },
            title = { Text("从衣柜移除「${target.name}」？") },
            text = { Text("仅从衣柜列表移除这套缓存图库，不会清空你正在使用的当前形象、立绘、台词或聊天记录。") },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        outfitPendingDelete = null
                        task {
                            withContext(Dispatchers.IO) { wardrobeStore.deleteOutfit(target.id) }
                            reload()
                            OrbisCharacterWidget.refresh(context)
                            notice = "已从衣柜移除「${target.name}」。"
                        }
                    },
                ) { Text("确认移除") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { outfitPendingDelete = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun WardrobeOutfitTile(
    wardrobeStore: CharacterWardrobeStore,
    outfit: CharacterWardrobeOutfit,
    selected: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onActivate: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var bitmap by remember(outfit.id, outfit.updatedAt) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(outfit.id, outfit.updatedAt) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val asset = outfit.preferredPreviewAsset() ?: return@runCatching null
                decodeWidgetImage(wardrobeStore.assetBytes(asset))
            }.getOrNull()
        }
        val old = bitmap
        bitmap = loaded
        if (old !== loaded) old?.recycle()
    }
    DisposableEffect(outfit.id) {
        onDispose {
            bitmap?.recycle()
            bitmap = null
        }
    }
    val borderColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
    Surface(
        onClick = onActivate,
        enabled = enabled,
        shape = RoundedCornerShape(16.dp),
        color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f) else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier
            .border(if (selected) 2.dp else 1.dp, borderColor, RoundedCornerShape(16.dp))
            .testTag("widget-wardrobe-tile-${outfit.id}")
            .semantics { this.selected = selected },
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = bitmap
                if (bmp != null && !bmp.isRecycled) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = outfit.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize().padding(4.dp),
                    )
                } else {
                    Text("加载中", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (selected) {
                    Surface(
                        color = MaterialTheme.colorScheme.primary,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.align(Alignment.TopStart).padding(6.dp),
                    ) {
                        Text(
                            "当前",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
                if (outfit.hasAmbientArt) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp),
                    ) {
                        Text(
                            "含桌宠",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            Text(
                outfit.name,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${outfit.assets.size} 张素材",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = onRename,
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) { Text("改名", style = MaterialTheme.typography.labelSmall) }
                TextButton(
                    onClick = onDelete,
                    enabled = enabled,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier.heightIn(min = 32.dp),
                ) { Text("移除", style = MaterialTheme.typography.labelSmall) }
            }
        }
    }
}

@Composable
private fun WidgetSettingsCard(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    OutlinedCard(shape = RoundedCornerShape(22.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            content()
        }
    }
}

private fun decodeWidgetImage(bytes: ByteArray, maxEdge: Int = WIDGET_TILE_MAX_EDGE) =
    decodeCharacterBounded(bytes, maxEdge)

@Composable
private fun WidgetImageTile(store: CharacterStore, p: CharacterPresentation, label: String, selected: Boolean, enabled: Boolean,
                            modifier: Modifier, onClick: () -> Unit, card: String? = null, asset: CharacterAsset? = null,
                            onDelete: (() -> Unit)? = null, onEdit: (() -> Unit)? = null) {
    val context = LocalContext.current
    val isSelected = selected
    val isSpecialCard = card != null && card in characterSpecialWidgetCards
    val bitmap by produceState<Bitmap?>(null, store, asset, card, p.assets, p.colors) {
        value = if (isSpecialCard) null else withContext(Dispatchers.IO) { runCatching {
            val custom = asset ?: p.assets.firstOrNull { it.kind == CharacterAssetKind.CARD && it.tag == card }
            if (custom != null) decodeWidgetImage(
                store.assetBytes(custom),
                if (card != null) WIDGET_CARD_MAX_EDGE else WIDGET_TILE_MAX_EDGE,
            )?.let { original ->
                val colored = characterColoredSprite(original, custom, p.colors)
                if (colored !== original) original.recycle()
                colored
            } else context.assets.open("orbis-character/cards/${card?.takeIf { it in characterCardNames } ?: "cloud-blue"}.png").use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = 4 }) }
        }.getOrNull() }
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        OutlinedCard(onClick = onClick, enabled = enabled, shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth().testTag("widget-tile-${card ?: asset?.id}").semantics { this.selected = isSelected },
            border = androidx.compose.foundation.BorderStroke(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)) {
            Box(Modifier.fillMaxWidth().aspectRatio(if (card != null) 1.35f else 1f).background(MaterialTheme.colorScheme.surfaceContainer), contentAlignment = Alignment.Center) {
                when (card) {
                    WIDGET_CARD_TRANSPARENT -> {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Brush.linearGradient(listOf(Color(0xFFDCE4EC), Color(0xFFF3F6FA), Color(0xFFDCE4EC)))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .fillMaxSize(0.76f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .border(1.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.65f), RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("透明", style = MaterialTheme.typography.labelSmall, color = Color(0xFF334155))
                            }
                        }
                    }
                    WIDGET_CARD_FROSTED_LIGHT -> {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Brush.linearGradient(listOf(Color(0xFF9FB4C7), Color(0xFFCBD5E1)))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .fillMaxSize(0.78f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color.White.copy(alpha = 0.62f))
                                    .border(1.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("白磨砂", style = MaterialTheme.typography.labelSmall, color = Color(0xFF1E293B))
                            }
                        }
                    }
                    WIDGET_CARD_FROSTED_DARK -> {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Brush.linearGradient(listOf(Color(0xFF475569), Color(0xFF94A3B8)))),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                Modifier
                                    .fillMaxSize(0.78f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(Color(0xFF141923).copy(alpha = 0.60f))
                                    .border(1.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(10.dp)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("黑磨砂", style = MaterialTheme.typography.labelSmall, color = Color.White)
                            }
                        }
                    }
                    else -> {
                        bitmap?.let { Image(it.asImageBitmap(), label, Modifier.fillMaxSize(), contentScale = if (card != null) ContentScale.Crop else ContentScale.Fit) }
                            ?: Text("暂无预览", style = MaterialTheme.typography.labelSmall)
                    }
                }
                if (onDelete != null) {
                    Surface(
                        onClick = onDelete,
                        enabled = enabled,
                        modifier = Modifier.align(Alignment.TopStart).padding(4.dp).testTag("widget-tile-delete-${card ?: asset?.id}"),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                    ) {
                        Text("×", Modifier.padding(horizontal = 6.dp, vertical = 1.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (selected) Surface(Modifier.align(Alignment.TopEnd).padding(4.dp), shape = RoundedCornerShape(50), color = MaterialTheme.colorScheme.primary) { Text("✓", Modifier.padding(horizontal = 5.dp), color = MaterialTheme.colorScheme.onPrimary) }
            }
        }
        if (onEdit != null) {
            Surface(
                onClick = onEdit,
                enabled = enabled,
                shape = RoundedCornerShape(8.dp),
                color = Color.Transparent,
                modifier = Modifier.testTag("widget-tile-edit-${asset?.id}"),
            ) {
                Text("$label ✎", Modifier.padding(horizontal = 4.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium, maxLines = 1)
            }
        } else {
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}

/** Uses the actual widget XML and the same face compositor/framing as the launcher. */
@Composable
private fun CharacterWidgetPreview(store: CharacterStore, p: CharacterPresentation, name: String, onCycle: (CharacterAssetKind) -> Unit) {
    val context = LocalContext.current
    val layers = p.widgetLayers(System.currentTimeMillis())
    val config = context.resources.configuration
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
        val previewWidthDp = maxWidth.value.toInt().coerceIn(220, 420)
        val previewLayout = remember(previewWidthDp, config.fontScale) {
            me.rerere.rikkahub.data.orbis.character.computeWidgetAdaptiveLayout(
                widgetWidthDp = previewWidthDp,
                widgetHeightDp = 180,
                fontScale = config.fontScale,
                canAdjustCardMargins = false,
            )
        }
        var greetingPage by remember(p.greeting) { mutableIntStateOf(0) }
        val effectiveAlpha = resolveEffectiveWidgetCardAlpha(p.card, p.widgetCardAlpha)
        val images by produceState<Triple<String, Bitmap?, Bitmap?>?>(
            null, store, layers, p.card, p.assets, p.colors, effectiveAlpha,
            previewLayout.cardBottomMarginDp, previewLayout.cardWidthDp, previewLayout.cardHeightDp,
        ) {
            value = withContext(Dispatchers.IO) {
                val sprite = runCatching {
                    layers.pose?.let { pose ->
                        var image = decodeWidgetImage(store.assetBytes(pose), WIDGET_SPRITE_MAX_EDGE) ?: return@let null
                        layers.expression?.let { face -> decodeWidgetImage(store.assetBytes(face), WIDGET_SPRITE_MAX_EDGE)?.let { expression ->
                            val combined = characterFaceComposite(image, expression, requireNotNull(pose.faceAnchor), requireNotNull(face.faceAnchor))
                            image.recycle(); expression.recycle(); image = combined
                        } }
                        val colored = characterColoredSprite(image, pose, p.colors, layers.expression?.emotion ?: pose.emotion)
                        if (colored !== image) { image.recycle(); image = colored }
                        val framed = characterWidgetSprite(image, 180, pose.trimBodyAtCardEdge, bottomInsetDp = previewLayout.cardBottomMarginDp)
                        if (framed !== image) image.recycle()
                        framed
                    }
                }.getOrNull()
                val card = runCatching {
                    renderWidgetCardBitmap(
                        context = context,
                        store = store,
                        presentation = p,
                        cardWidthDp = previewLayout.cardWidthDp,
                        cardHeightDp = previewLayout.cardHeightDp,
                    )
                }.getOrNull()
                Triple(p.card, sprite, card)
            }
        }
        val textColors = remember(p.widgetTextColor) { resolveWidgetTextColors(p.widgetTextColor) }
        val pagedGreeting = remember(p.greeting, greetingPage, previewLayout.singlePageMaxUnits, previewLayout.multiPageMaxUnits) {
            if (p.greeting.isBlank()) WidgetGreetingPage("点卡片，进入聊天", 0, 1)
            else paginateWidgetGreeting(
                p.greeting,
                greetingPage,
                singlePageMaxUnits = previewLayout.singlePageMaxUnits,
                multiPageMaxUnits = previewLayout.multiPageMaxUnits,
            )
        }
        val previewReady = images?.first == p.card && (effectiveAlpha <= 0.01f || images?.third != null)
        Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth().testTag("widget-effect-preview")) {
            AndroidView(factory = { LayoutInflater.from(it).inflate(R.layout.orbis_character_widget, null) }, modifier = Modifier.fillMaxWidth().height(200.dp).padding(vertical = 10.dp)
                .testTag(if (previewReady) "widget-preview-ready-${p.card}" else "widget-preview-loading"), update = { view ->
                val container = view.findViewById<FrameLayout>(R.id.character_widget_card_container)
                val useOpaqueFallbackBg = p.card !in characterSpecialWidgetCards && effectiveAlpha >= 0.99f
                container.setBackgroundResource(if (useOpaqueFallbackBg) R.drawable.orbis_character_widget_background else android.R.color.transparent)
                val titleView = view.findViewById<TextView>(R.id.character_widget_title)
                val dateView = view.findViewById<TextClock>(R.id.character_widget_date)
                val clockView = view.findViewById<TextClock>(R.id.character_widget_clock)
                val hintView = view.findViewById<TextView>(R.id.character_widget_hint)
                titleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, previewLayout.titleSizeDp)
                dateView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, previewLayout.dateSizeDp)
                clockView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, previewLayout.clockSizeDp)
                hintView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, previewLayout.hintSizeDp)
                titleView.text = name
                titleView.setTextColor(textColors.primaryArgb)
                dateView.setTextColor(textColors.secondaryArgb)
                clockView.setTextColor(textColors.primaryArgb)
                hintView.text = pagedGreeting.text
                hintView.setTextColor(textColors.secondaryArgb)
                hintView.setOnClickListener(
                    if (pagedGreeting.pageCount > 1) View.OnClickListener { greetingPage = (greetingPage + 1) % pagedGreeting.pageCount }
                    else null
                )
                view.findViewById<ImageView>(R.id.character_widget_image).setImageBitmap(images?.second)
                val cardView = view.findViewById<ImageView>(R.id.character_widget_card)
                val cardBitmap = images?.third
                if (cardBitmap != null) {
                    cardView.visibility = View.VISIBLE
                    cardView.setImageBitmap(cardBitmap)
                } else {
                    cardView.visibility = View.GONE
                    cardView.setImageBitmap(null)
                }
                view.findViewById<TextView>(R.id.character_widget_head).setOnClickListener { onCycle(CharacterAssetKind.EXPRESSION) }
                view.findViewById<TextView>(R.id.character_widget_hand).setOnClickListener { onCycle(CharacterAssetKind.POSE) }
            })
        }
    }
}
