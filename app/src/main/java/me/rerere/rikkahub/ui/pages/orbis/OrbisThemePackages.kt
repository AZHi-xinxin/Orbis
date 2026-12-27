package me.rerere.rikkahub.ui.pages.orbis

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.em
import me.rerere.rikkahub.ui.components.message.ThemeMotionProvider
import me.rerere.rikkahub.ui.components.message.LocalBubbleBackdrop
import me.rerere.rikkahub.data.orbis.theme.hasMotion
import dev.chrisbanes.haze.rememberHazeState
import dev.chrisbanes.haze.hazeSource
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.orbis.activities.bounded
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.components.message.OrbisMessageBubble
import me.rerere.rikkahub.ui.theme.LocalChatFontFamily
import me.rerere.rikkahub.ui.theme.withCustomFont

internal data class ChatTheme(val body: ThemePackage, val image: String?, val onImageError: (() -> Unit)? = null, val assets: Map<String, String> = emptyMap(), val followHumanFont: Boolean = true, val followHumanAccent: Boolean = false, val followHumanChrome: Boolean = followHumanAccent)
internal val LocalChatTheme = staticCompositionLocalOf<ChatTheme?> { null }
/** Resolve interface ink at display time; published packages and chosen bubble text stay unchanged. */
internal fun ChatTheme.withInterfaceColors(colors: OrbisColors): ChatTheme {
    if (!followHumanAccent) return this
    fun Color.hex() = "#%06X".format(java.util.Locale.ROOT, toArgb() and 0xFFFFFF)
    return copy(body=body.copy(colors=body.colors.copy(text=colors.ink.hex(),textSecondary=colors.mutedInk.hex()),
        chrome=if(followHumanChrome) body.chrome.copy(onComposer=colors.ink.hex(),onDock=colors.onDock.hex()) else body.chrome))
}
internal fun themeFont(name: String) = when (name) {
    "serif", "NotoSerifSC" -> FontFamily.Serif
    "monospace" -> FontFamily.Monospace
    "sans" -> FontFamily.SansSerif
    else -> FontFamily.Default
}

/** Warm navigation reuses only this owner's last rendered presentation; disk remains authoritative. */
private object ThemePresentationCache {
    private val values = LinkedHashMap<String, ThemePresentation>()
    @Synchronized fun get(key: String) = values[key]
    @Synchronized fun put(key: String, value: ThemePresentation) {
        values.remove(key); values[key] = value
        while(values.size > 8) values.remove(values.keys.first())
    }
}

@Composable internal fun AssistantThemeProvider(owner: String, conversationId: String? = null,
    bodyEnabled: Boolean = false, content: @Composable () -> Unit) {
    key(owner) { AssistantThemeOwnerProvider(owner, conversationId, bodyEnabled, content) }
}
@Composable private fun AssistantThemeOwnerProvider(owner: String, conversationId: String?,
    bodyEnabled: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val store = remember(owner, context) { openThemes(context, owner) }
    val signal by store.changes.collectAsState()
    val scope = rememberCoroutineScope()
    val cacheKey = remember(context, owner) { context.filesDir.absolutePath + "/" + owner }
    val presentation by produceState<ThemePresentation?>(ThemePresentationCache.get(cacheKey), store, signal) {
        value = if (!BuildConfig.ORBIS_ENABLED) ThemePresentation() else withContext(Dispatchers.IO) {
            runCatching {
                val state = store.snapshot()
                val expression = state.expression?.takeIf { state.allowMoodEffects }
                fun resolve(ref: ThemeRef?) = resolveChatTheme(state, ref, store)
                val chat = resolve(expression ?: state.active)
                // Resolve each distinct immutable design once, not once per message.
                val designs = if (state.allowMoodEffects) state.messageExpressions.values.distinct().associateWith(::resolve) else emptyMap()
                val messages = state.messageExpressions.mapNotNull { (id, ref) -> designs[ref]?.let { id to it } }.toMap()
                val customFont = state.customFont?.let { cf ->
                    runCatching { store.fontAsset(cf.asset) }.getOrNull()?.let { fontFile ->
                        me.rerere.rikkahub.ui.theme.loadCustomFontFamilyWithFallback(fontFile)?.let { family ->
                            me.rerere.rikkahub.ui.theme.ActiveCustomFont(cf, family)
                        }
                    }
                }
                val noteFontCache = hashMapOf<String, FontFamily?>()
                val messageNotes = state.messageNotes.mapNotNull { (msgId, note) ->
                    when (note.type) {
                        "image" -> {
                            val path = note.asset?.let { runCatching { store.asset(it) }.getOrNull() }
                                ?.takeIf { it.isFile }?.absolutePath
                            if (path != null) msgId to me.rerere.rikkahub.ui.components.message.ResolvedBubbleNote(note, imagePath = path)
                            else null
                        }
                        "native" -> {
                            val family = note.fontAsset?.let { fa ->
                                noteFontCache.getOrPut(fa) {
                                    runCatching { store.fontAsset(fa) }.getOrNull()?.let {
                                        me.rerere.rikkahub.ui.theme.loadCustomFontFamilyWithFallback(it)
                                    }
                                }
                            }
                            msgId to me.rerere.rikkahub.ui.components.message.ResolvedBubbleNote(note, fontFamily = family)
                        }
                        else -> null
                    }
                }.toMap()
                ThemePresentation(chat, EmotionDisplay(state.allowMoodEffects,
                    expression?.let { state.resolve(it)?.name },
                    if(state.allowMoodEffects) chat?.body?.expression else null), messages, state, customFont, messageNotes)
            }.getOrElse { value ?: ThemePresentation() }
        }
        value?.let { ThemePresentationCache.put(cacheKey, it.copy(emotion = it.emotion.copy(clear = {}))) }
    }
    val loaded = presentation
    if (loaded == null) {
        Box(Modifier.fillMaxSize().background(OrbisTheme.colors.page))
        return
    }
    fun currentCallback(theme: ChatTheme?) = theme?.copy(onImageError = {
        scope.launch(Dispatchers.IO) { theme.onImageError?.invoke() }
    })
    OrbisBodyMoodPresentation(owner, conversationId, bodyEnabled, store, loaded) { resolved, emotion ->
    val theme = currentCallback(resolved)
    val displayedTheme=theme?.withInterfaceColors(OrbisTheme.colors)
    val avatarFrames = remember(loaded.state?.standaloneAvatarFrames, displayedTheme, store) {
        val standalone = loaded.state?.standaloneAvatarFrames
        val themeFrames = displayedTheme?.body?.avatarFrames
        val assistantFrame = standalone?.assistant ?: themeFrames?.assistant
        val userFrame = standalone?.user ?: themeFrames?.user
        val extraAssets = buildMap {
            displayedTheme?.assets?.let(::putAll)
            listOfNotNull(assistantFrame?.asset, userFrame?.asset).forEach { name ->
                if (name !in this) {
                    runCatching { store.asset(name) }.getOrNull()?.takeIf { it.isFile }?.let { put(name, it.absolutePath) }
                }
            }
        }
        me.rerere.rikkahub.ui.components.message.ResolvedAvatarFrames(
            assistant = assistantFrame,
            user = userFrame,
            assets = extraAssets,
        )
    }
    val messageExpressions = remember(loaded.messages, scope) {
        loaded.messages.mapValues { currentCallback(it.value)!! }
    }
    val activeCustomFont = loaded.customFont
    val globalFontFamily = activeCustomFont?.takeIf { it.font.scope == THEME_FONT_SCOPE_GLOBAL }?.fontFamily
    val resolvedChatFontFamily = globalFontFamily
        ?: theme?.takeUnless { it.followHumanFont }?.body?.typography?.fontFamily?.takeUnless { it == "default" }?.let(::themeFont)
        ?: LocalChatFontFamily.current
    val baseTypography = MaterialTheme.typography
    val effectiveTypography = remember(baseTypography, globalFontFamily) {
        if (globalFontFamily != null) baseTypography.withCustomFont(globalFontFamily) else baseTypography
    }
    val provideTheme: @Composable () -> Unit = {
        CompositionLocalProvider(LocalChatTheme provides displayedTheme, LocalEmotionDisplay provides emotion,
            me.rerere.rikkahub.ui.components.message.LocalAvatarFrames provides avatarFrames,
            LocalMessageExpressions provides messageExpressions,
            LocalMessageNotes provides loaded.messageNotes,
            me.rerere.rikkahub.ui.theme.LocalOrbisCustomFont provides activeCustomFont,
            LocalChatFontFamily provides resolvedChatFontFamily) {
            ThemeMotionProvider(emotion.enabled || theme?.body?.hasMotion() == true || avatarFrames.hasMotion(), content)
        }
    }
    if (globalFontFamily != null) {
        MaterialTheme(
            colorScheme = MaterialTheme.colorScheme,
            shapes = MaterialTheme.shapes,
            typography = effectiveTypography,
            content = provideTheme,
        )
    } else {
        provideTheme()
    }
    }
}

/** Immutable display copy; body-driven choices never become the owner's persisted expression. */
internal fun resolveChatTheme(state: ThemeState, ref: ThemeRef?, store: ThemeRepository): ChatTheme? = state.displayBody(ref)?.let {
    it.assets.forEach { asset -> check(store.asset(asset).isFile) }
    ChatTheme(it, it.background.asset?.let { asset -> store.asset(asset).absolutePath },
        followHumanFont = state.followHumanFont,
        followHumanAccent = MaterialThemePreset.fromId(ref?.id) != null,
        followHumanChrome = MaterialThemePreset.fromId(ref?.id) != null && state.materialTextColors[ref?.id]?.chrome == null,
        assets = it.assets.associateWith { asset -> store.asset(asset).absolutePath }, onImageError = {
            runCatching { ref?.let(store::renderFailed) }
        })
}

@Composable internal fun ThemePackageManager(owner: String) {
    val context = LocalContext.current
    val store = remember(context, owner) { openThemes(context, owner) }
    var market by rememberSaveable(owner) { mutableStateOf(false) }
    var localImport by rememberSaveable(owner) { mutableStateOf(false) }
    if (localImport) ThemeLocalImportDialog(owner) { localImport = false }
    if (market) me.rerere.rikkahub.ui.pages.orbis.market.OrbisMarketPage(
        owner = owner, conversation = null, close = { market = false }, initialCategory = "design")
    ThemePackageManagerContent(store, browseMarket = { market = true }, importTheme = {
        OutlinedButton(
            onClick = { localImport = true },
            colors = orbisTonalButtonColors(),
            border = orbisTonalButtonBorder(enabled = true),
            modifier = Modifier.fillMaxWidth().testTag("theme-local-import-entry"),
        ) { Text("导入主题（JSON / ZIP）") }
    }, importImage = { onBytes ->
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onBytes { context.contentResolver.openInputStream(uri)?.use { it.bounded(10 * 1024 * 1024) } ?: error("theme_asset_invalid") }
        }
        OutlinedButton(
            onClick = { picker.launch("image/*") },
            shape = RoundedCornerShape(15.dp),
            colors = orbisTonalButtonColors(),
            border = orbisTonalButtonBorder(enabled = true),
            modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp),
        ) { Text("导入主题素材") }
    })
}

@Composable internal fun ThemePackageManagerContent(store: ThemeRepository,
    browseMarket: (() -> Unit)? = null,
    importTheme: @Composable () -> Unit = {},
    importImage: @Composable (((() -> ByteArray) -> Unit)) -> Unit = {}) {
    val signal by store.changes.collectAsState()
    var state by remember(store) { mutableStateOf(ThemeState()) }
    var error by remember(store) { mutableStateOf<String?>(null) }
    var preview by remember(store) { mutableStateOf<ThemeRef?>(null) }
    var draftPreview by remember(store) { mutableStateOf<ThemeEntry?>(null) }
    var textColorEdit by remember(store) { mutableStateOf<Pair<ThemeRef, MaterialTextTarget>?>(null) }
    var busy by remember { mutableStateOf(false) }
    var page by rememberSaveable(store) { mutableIntStateOf(0) }
    var selectedId by rememberSaveable(store) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(store, signal) {
        try { state = withContext(Dispatchers.IO) { store.snapshot() }; error = null }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { error = "主题文件暂时无法读取，聊天使用原来的外观；原文件保留。" }
    }
    fun task(after: () -> Unit = {}, block: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.IO) { block() }; state = withContext(Dispatchers.IO) { store.snapshot() }; error = null; after() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = if (e is ThemeAssetException) "${e.field} 引用的图片不可用。请重新导入图片，让AI更新这处引用，或改用纯色背景。"
                else when (e.message) {
                    "theme_storage_full" -> "手机可用存储空间不足，请释放空间后再换图。原主题和旧图片仍保留。"
                    "theme_storage_unavailable" -> "主题图片暂时无法保存，请检查本机存储后再试。"
                    "theme_asset_invalid" -> "请选择不超过 10 MiB 的 PNG、JPEG 或 WebP 图片，边长不超过 8192 像素、总像素不超过 3200 万。"
                    else -> "这次更改没有完成，请刷新后检查主题版本或图片。"
                } }
            finally { busy = false }
        }
    }
    val colors = OrbisTheme.colors
    val context = LocalContext.current
    var backgroundTarget by remember { mutableStateOf<ThemeRef?>(null) }
    val wallpaperPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val target = backgroundTarget
        backgroundTarget = null
        if (uri != null && target != null) task {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.bounded(10 * 1024 * 1024) }
                ?: error("theme_asset_invalid")
            val asset = importThemeImage(store, bytes)
            store.setMaterialBackground(target, asset)
        }
    }
    fun defaultWallpaper(preset: MaterialThemePreset): String {
        val resource = if (preset == MaterialThemePreset.ICE) me.rerere.rikkahub.R.drawable.market_cover_rain
            else me.rerere.rikkahub.R.drawable.market_cover_cafe
        return importThemeImage(store, context.resources.openRawResource(resource).use { it.readBytes() })
    }
    var copied by remember { mutableStateOf(false) }
    var activeQa by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OrbisOpaqueSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("主题工作室", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text("导入现成主题、逛市场挑皮肤，或让 AI 亲手布置你们的聊天空间。", color = colors.mutedInk, style = MaterialTheme.typography.bodySmall)
                }
                OrbisHelpQuestionButton("查看主题工作室说明", onClick = { activeQa = "studio" })
            }
            importTheme()
            if (browseMarket != null) {
                OutlinedButton(
                    onClick = browseMarket,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = true),
                    modifier = Modifier.fillMaxWidth().testTag("theme-browse-market"),
                ) { Text("去市场找素材与主题") }
            }
        }
        val active = state.resolve()
        OrbisOpaqueSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("内置材质主题", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("选一款玻璃质感预览，再换上你自己的壁纸。", color = colors.mutedInk, style = MaterialTheme.typography.bodySmall)
                }
                OrbisHelpQuestionButton("查看内置材质说明", onClick = { activeQa = "material" })
            }
            MaterialThemePreset.entries.forEach { preset ->
                OutlinedButton(
                    enabled = !busy,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busy),
                    onClick = {
                        var ref: ThemeRef? = null
                        task(after = { preview = ref }) { ref = store.prepareMaterialPreset(preset, defaultWallpaper(preset)) }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("material-preset-${preset.key}"),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                        Text(preset.title, fontWeight = FontWeight.SemiBold)
                        Text(preset.description, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            val preset = MaterialThemePreset.fromId(state.active?.id)
            Button(
                enabled = !busy && preset != null,
                onClick = {
                    backgroundTarget = state.active
                    wallpaperPicker.launch("image/*")
                },
                modifier = Modifier.fillMaxWidth().testTag("material-wallpaper"),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("选择我的背景图片")
            }
            if (preset == null) {
                Text("先点上面任意一款应用后，就能直接换你自己的壁纸。", color = colors.mutedInk, style = MaterialTheme.typography.bodySmall)
            } else {
                OutlinedButton(
                    enabled = !busy,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busy),
                    onClick = {
                        val ref = state.active ?: return@OutlinedButton
                        task { store.setMaterialBackground(ref, defaultWallpaper(preset)) }
                    },
                    modifier = Modifier.testTag("material-wallpaper-reset"),
                ) { Text("使用自带背景") }
            }
        }
        OrbisOpaqueSectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("当前外观", color = colors.mutedInk, style = MaterialTheme.typography.labelSmall)
                    Text(
                        active?.name ?: "原来的手工外观",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                if (state.active != null) {
                    OutlinedButton(
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = true),
                        onClick = { preview = state.active },
                    ) { Text("查看") }
                }
            }
            val textRef = state.expression?.takeIf { state.allowMoodEffects } ?: state.active
            if (textRef != null) {
                Text("调整当前显示主题的字色", style = MaterialTheme.typography.labelLarge)
                if (textRef != state.active) {
                    Text("当前情绪主题：${state.resolve(textRef)?.name.orEmpty()}", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                }
                MaterialTextTarget.entries.forEach { target ->
                    OutlinedButton(
                        enabled = !busy,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !busy),
                        onClick = { textColorEdit = textRef to target },
                        modifier = Modifier.fillMaxWidth().testTag("material-text-${target.name.lowercase()}"),
                    ) { Text(target.title) }
                }
                if (state.resolve(textRef)?.interfaceTheme != null) {
                    InterfaceBackgroundStrengthControl(
                        ref = textRef,
                        strength = state.interfaceBackgroundStrength[textRef.id],
                        enabled = !busy,
                        onSave = { strength -> task { store.setInterfaceBackgroundStrength(textRef, strength) } },
                    )
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    enabled = !busy && state.previous.isNotEmpty(),
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busy && state.previous.isNotEmpty()),
                    onClick = { task { store.revert() } },
                ) { Text("回到上一套") }
                OutlinedButton(
                    enabled = !busy && state.active != null,
                    colors = orbisTonalButtonColors(),
                    border = orbisTonalButtonBorder(enabled = !busy && state.active != null),
                    onClick = { task { store.useOriginal() } },
                ) { Text("使用手工外观") }
            }
            state.customFont?.let { cf ->
                HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
                Row(
                    Modifier.fillMaxWidth().testTag("theme-ai-custom-font-status"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("AI 当前字体", color = colors.mutedInk, style = MaterialTheme.typography.labelSmall)
                        Text(
                            "${cf.name.ifBlank { cf.asset.take(12) }} · ${if (cf.scope == THEME_FONT_SCOPE_GLOBAL) "全局" else "仅 AI 回复"}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    OutlinedButton(
                        enabled = !busy,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = !busy),
                        onClick = { task { store.setCustomFont(null) } },
                        modifier = Modifier.testTag("theme-ai-custom-font-reset"),
                    ) { Text("恢复默认字体") }
                }
            }
        }
        OrbisOpaqueSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("AI 装扮与显示开关", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                OrbisHelpQuestionButton("查看 AI 装扮与情绪皮肤说明", onClick = { activeQa = "ai_toggles" })
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("交给 AI 自由装扮", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("允许 TA 帮你设计并换上新主题，随时可关。", color = colors.mutedInk, style = MaterialTheme.typography.bodySmall)
                }
                Switch(state.allowAiApply, enabled = !busy, onCheckedChange = { allowed -> task { store.allowAiApply(allowed) } }, modifier = Modifier.testTag("theme-ai-auto-apply"))
            }
            HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("允许情绪皮肤与文字特效", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text("让 TA 随心情换氛围或加光晕轻颤，随时可退回原主题。", color = colors.mutedInk, style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(state.allowMoodEffects, enabled = !busy, onCheckedChange = { task { store.allowMoodEffects(it) } }, modifier = Modifier.testTag("theme-mood-effects"))
                }
                if (state.allowMoodEffects) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (state.expression != null || state.messageExpressions.isNotEmpty() ||
                            (state.bodyFollow.enabled && !state.bodyFollowPaused)
                        ) {
                            OutlinedButton(
                                enabled = !busy,
                                colors = orbisTonalButtonColors(),
                                border = orbisTonalButtonBorder(enabled = !busy),
                                onClick = { task { store.humanReturnToBase() } },
                            ) { Text("恢复原主题") }
                        }
                        if (state.bodyFollow.enabled && state.bodyFollowPaused) {
                            OutlinedButton(
                                enabled = !busy,
                                colors = orbisTonalButtonColors(),
                                border = orbisTonalButtonBorder(enabled = !busy),
                                onClick = { task { store.resumeBodyFollow() } },
                            ) { Text("继续自动跟随") }
                        }
                        if (state.messageExpressions.isNotEmpty()) {
                            OutlinedButton(
                                enabled = !busy,
                                colors = orbisTonalButtonColors(),
                                border = orbisTonalButtonBorder(enabled = !busy),
                                onClick = { task { store.clearMessageExpressions() } },
                            ) { Text("清除逐消息外观") }
                        }
                    }
                }
            }
            HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text("字体跟随我的设置", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("开：两边都用你自己选的字体；关：用主题自带字体。", color = colors.mutedInk, style = MaterialTheme.typography.bodySmall)
                }
                Switch(state.followHumanFont, enabled = !busy, onCheckedChange = { task { store.followHumanFont(it) } }, modifier = Modifier.testTag("theme-follow-human-font"))
            }
        }
        error?.let {
            OrbisOpaqueSectionCard {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (state.pending != null) {
            Surface(color = colors.sand, shape = RoundedCornerShape(16.dp), border = BorderStroke(1.dp, colors.border)) {
                TextButton(onClick = { preview = state.pending }, modifier = Modifier.fillMaxWidth()) { Text("有一份新主题等你预览确认") }
            }
        }
        OrbisOpaqueSectionCard {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("我的主题", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("${state.entries.size} 套", color = colors.mutedInk, style = MaterialTheme.typography.labelMedium)
            }
            if (state.entries.isEmpty()) {
                Text("还没有主题，可以去市场下载，或点下面让 AI 给你设计第一套。", color = colors.mutedInk, style = MaterialTheme.typography.bodySmall)
            }
            val entries = state.entries.sortedByDescending { it.id == state.active?.id }
            val pageCount = ((entries.size + 5) / 6).coerceAtLeast(1)
            val shownPage = page.coerceIn(0, pageCount - 1)
            LaunchedEffect(pageCount) { page = page.coerceIn(0, pageCount - 1) }
            val selected = state.entries.firstOrNull { it.id == selectedId } ?: entries.firstOrNull()
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columns = if (maxWidth >= 280.dp) 3 else 2
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    entries.drop(shownPage * 6).take(6).chunked(columns).forEach { row ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            row.forEach { entry ->
                                val body = entry.draft ?: entry.versions.lastOrNull()?.let { state.displayBody(ThemeRef(entry.id, it.revision)) }
                                Surface(
                                    Modifier.weight(1f).testTag("theme-tile-${entry.id}").clickable {
                                        selectedId = entry.id
                                        if (entry.draft != null) draftPreview = entry
                                    },
                                    color = colors.tintedPanel,
                                    shape = RoundedCornerShape(14.dp),
                                    border = BorderStroke(if (selected?.id == entry.id) 1.5.dp else 0.75.dp, if (selected?.id == entry.id) colors.accent else colors.border),
                                ) {
                                    Column(Modifier.padding(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        if (body != null) ThemeMiniSwatch(body)
                                        Text(
                                            body?.name.orEmpty(),
                                            maxLines = 2,
                                            minLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            style = MaterialTheme.typography.labelMedium,
                                        )
                                        Text(
                                            if (entry.id == state.active?.id) "当前使用" else if (entry.draft != null) "草稿" else "第 ${entry.revision} 版",
                                            color = colors.mutedInk,
                                            style = MaterialTheme.typography.labelSmall,
                                        )
                                    }
                                }
                            }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            if (entries.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    OutlinedButton(
                        enabled = shownPage > 0,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = shownPage > 0),
                        onClick = { page = shownPage - 1; selectedId = entries.getOrNull((shownPage - 1) * 6)?.id },
                        modifier = Modifier.testTag("theme-page-prev"),
                    ) { Text("上一页") }
                    Text("${shownPage + 1} / $pageCount", style = MaterialTheme.typography.labelMedium, modifier = Modifier.testTag("theme-page-number"))
                    OutlinedButton(
                        enabled = shownPage + 1 < pageCount,
                        colors = orbisTonalButtonColors(),
                        border = orbisTonalButtonBorder(enabled = shownPage + 1 < pageCount),
                        onClick = { page = shownPage + 1; selectedId = entries.getOrNull((shownPage + 1) * 6)?.id },
                        modifier = Modifier.testTag("theme-page-next"),
                    ) { Text("下一页") }
                }
            }
            selected?.let { entry ->
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (entry.draft != null) {
                        OutlinedButton(
                            enabled = !busy,
                            colors = orbisTonalButtonColors(),
                            border = orbisTonalButtonBorder(enabled = !busy),
                            onClick = { draftPreview = entry },
                        ) { Text("预览草稿") }
                    }
                    entry.versions.lastOrNull()?.let { version ->
                        OutlinedButton(
                            enabled = !busy,
                            colors = orbisTonalButtonColors(),
                            border = orbisTonalButtonBorder(enabled = !busy),
                            onClick = { preview = ThemeRef(entry.id, version.revision) },
                        ) { Text("预览主题") }
                        if (state.allowMoodEffects && version.body.expression != null) {
                            OutlinedButton(
                                enabled = !busy,
                                colors = orbisTonalButtonColors(),
                                border = orbisTonalButtonBorder(enabled = !busy),
                                onClick = { task { store.setExpression(ThemeRef(entry.id, version.revision)) } },
                            ) { Text("使用此情绪外观") }
                        }
                    }
                    if (entry.authorRole == "ai") {
                        OutlinedButton(
                            enabled = !busy,
                            colors = orbisTonalButtonColors(),
                            border = orbisTonalButtonBorder(enabled = !busy),
                            onClick = { task { store.delete(entry.id, entry.revision) } },
                        ) { Text("删除所选") }
                    }
                }
            }
            OrbisCopyButton(
                label = "✦  让 AI 设计",
                copiedLabel = "设计请求已复制，回聊天粘贴",
                clipLabel = "主题设计请求",
                textProvider = {
                    "先用orbis_theme list/read查看当前主题。微调用patch修改原主题ID；另一套主题用新ID创建。drawing可绘制轮廓、渐变和动画关键帧，分别设计两边气泡与字体。发布并应用：publish→apply。"
                },
                tone = OrbisActionTone.PRIMARY,
                persistSuccess = true,
                onCopied = { copied = true },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            )
            importImage { read -> task { importThemeImage(store, read()) } }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("自由绘制", "动态气泡", "独立字体", "原主题微调").forEach { label ->
                    Surface(
                        color = colors.tintedPanel,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(0.75.dp, colors.border),
                    ) {
                        Text(label, Modifier.padding(horizontal = 12.dp, vertical = 7.dp), style = MaterialTheme.typography.labelSmall, color = colors.mutedInk)
                    }
                }
            }
        }
    }
    when (activeQa) {
        "studio" -> OrbisQaHelpDialog(
            title = "主题工作室 · 常见问题",
            items = listOf(
                OrbisQaEntry("怎么最省事换一套好看的皮肤？", "点「去市场找素材与主题」直接挑现成的下载，或者有别人分享的主题文件时点「导入主题（JSON / ZIP）」一键装上。"),
                OrbisQaEntry("换主题会影响聊天记录或 AI 性格吗？", "完全不会，只换视觉外观，随时能点「回到上一套」或「使用手工外观」退回。"),
            ),
            onDismiss = { activeQa = null },
        )
        "material" -> OrbisQaHelpDialog(
            title = "内置材质主题 · 常见问题",
            items = listOf(
                OrbisQaEntry("内置材质主题怎么玩？", "先选一款喜欢的玻璃/雾面风格点应用，再点「选择我的背景图片」换上你自己的壁纸，按钮和字色会自动适配，想改字色也能在下方「当前外观」里手调。"),
            ),
            onDismiss = { activeQa = null },
        )
        "ai_toggles" -> OrbisQaHelpDialog(
            title = "AI 装扮与情绪皮肤 · 常见问题",
            items = listOf(
                OrbisQaEntry("「交给 AI 自由装扮」打开会怎样？", "打开后，你在聊天里说「帮我做一套森林主题」或「把气泡改成淡粉色」，TA 就能直接帮你做好并切换；关掉后 TA 只能出草稿等你手点确认。"),
                OrbisQaEntry("「情绪皮肤与文字特效」是什么？", "允许伙伴用主题自带的光晕、微微晃动等氛围来表达情绪；特效只影响显示，不改原消息，省电模式或系统关动画时会自动静止。"),
                OrbisQaEntry("「字体跟随我的设置」开还是关？", "推荐开启：这样两边气泡都稳稳用你在 Orbis 里选好的字体；如果你希望某套主题用它自己指定的特色字体，把它关掉就行。"),
            ),
            onDismiss = { activeQa = null },
        )
    }
    draftPreview?.let { entry -> entry.draft?.let { body ->
        AlertDialog(onDismissRequest = { if (!busy) draftPreview = null }, title = { Text("草稿 · ${body.name}") },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ThemeChatPreview(body, body.background.asset?.let { store.asset(it).absolutePath }, assets = body.assets.associateWith { store.asset(it).absolutePath }, animate = true)
                Text("先查看设计。发布后可预览并选择应用。", style = MaterialTheme.typography.bodySmall)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            } }, confirmButton = { Button(enabled = !busy, onClick = {
                var published: ThemeRef? = null
                task(after = { draftPreview = null; preview = published }) {
                    val next = store.publish(entry.id, entry.revision)
                    published = ThemeRef(next.id, next.revision)
                }
            }) { Text("发布并预览") } }, dismissButton = { TextButton(enabled = !busy, onClick = { draftPreview = null }) { Text("返回") } })
    } }
    textColorEdit?.let { (ref, target) -> state.resolve(ref)?.let { body ->
        key(ref, target) {
            MaterialThemeTextColorDialog(body, state.materialTextColors[ref.id] ?: MaterialTextColors(), target,
                body.background.asset?.let { store.asset(it).absolutePath }, body.assets.associateWith { store.asset(it).absolutePath },
                busy, error, onDismiss = { textColorEdit = null }, onSave = { color ->
                    task(after = { textColorEdit = null }) { store.setMaterialTextColor(ref, target, color) }
                }, followHumanAccent = MaterialThemePreset.fromId(ref.id) != null)
        }
    } }
    preview?.let { ref -> state.displayBody(ref)?.let { body ->
        AlertDialog(onDismissRequest = { preview = null }, title = { Text(body.name) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ThemeChatPreview(body, body.background.asset?.let { store.asset(it).absolutePath }, assets = body.assets.associateWith { store.asset(it).absolutePath }, animate = true,
                    followHumanAccent = MaterialThemePreset.fromId(ref.id) != null,
                    followHumanChrome = MaterialThemePreset.fromId(ref.id) != null && state.materialTextColors[ref.id]?.chrome == null)
                Text("这只是示例对话。确认后用于当前助手，随时可回退。", style = MaterialTheme.typography.bodySmall)
            } }, confirmButton = { Button(enabled = !busy, onClick = { task { store.confirm(ref) }; preview = null }) { Text("应用这个主题") } },
            dismissButton = { TextButton(onClick = { preview = null }) { Text("先不更换") } })
    } }
}

/** Uses the same background and bubble renderer as the real conversation, never an HTML mock. */
@Composable internal fun ThemeChatPreview(body: ThemePackage, image: String? = null, compact: Boolean = false, assets: Map<String, String> = emptyMap(), animate: Boolean = false, followHumanAccent: Boolean = false, followHumanChrome: Boolean = followHumanAccent, followHumanFont: Boolean = true, onImageError: (() -> Unit)? = null, fontSizeRatio: Float = 1f) {
    // Offscreen fixed-time capture samples the actual text effects without starting a live timer.
    val sampleMotion = animate || me.rerere.rikkahub.ui.components.message.LocalThemePreviewTime.current != null
    val assistantSample = remember(body.expression) { themePreviewAssistantText(body) }
    val family = if(followHumanFont) LocalChatFontFamily.current ?: FontFamily.Default else themeFont(body.typography.fontFamily)
    fun sampleStyle(user: Boolean): androidx.compose.ui.text.TextStyle {
        val type = (if(user) body.bubbles.user else body.bubbles.assistant).typography ?: body.typography
        return themePreviewTextStyle(type).copy(
            fontFamily = if(followHumanFont) family else themeFont(type.fontFamily),
            fontSize = (14 * type.fontSizeScale * fontSizeRatio).sp,
            lineHeight = (14 * type.fontSizeScale * type.lineHeight * fontSizeRatio).sp)
    }
    val backdrop = rememberHazeState()
    val displayed=ChatTheme(body, image, onImageError = onImageError, assets = assets, followHumanFont = followHumanFont, followHumanAccent = followHumanAccent,followHumanChrome=followHumanChrome).withInterfaceColors(OrbisTheme.colors)
    CompositionLocalProvider(LocalBubbleBackdrop provides backdrop, LocalChatTheme provides displayed, LocalChatFontFamily provides family) {
      CompositionLocalProvider(LocalEmotionDisplay provides EmotionDisplay(true, effects = body.expression),
        LocalEmotionTextEnabled provides true, LocalEmotionAnimate provides sampleMotion) {
      ThemeMotionProvider(sampleMotion && body.hasMotion()) {
        Box(Modifier.fillMaxWidth().heightIn(min = if(compact) 155.dp else 220.dp).clip(RoundedCornerShape(20.dp)).background(Color(themeArgb(body.colors.background)), RoundedCornerShape(20.dp))) {
            OrbisChatBackdrop(OrbisAppearance(backgroundEnabled = true, floatingStars = false), Modifier.matchParentSize().hazeSource(backdrop), isVisible = false)
            Column(Modifier.fillMaxWidth().padding(if(compact) 10.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(if(compact) 10.dp else 18.dp)) {
                if(!compact) Text("我们的小小宇宙", color = Color(themeArgb(body.colors.text)), fontFamily = family)
                if(!compact) OrbisVisualTheme {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        OrbisContextBudgetButton(
                            me.rerere.rikkahub.data.model.OrbisContextBudget(
                                me.rerere.rikkahub.data.model.OrbisBudgetReason.CURRENT_ESTIMATE,
                                null,null,true,100000,.66,100000), "预览合成用量")
                        Text("上下文用量 · 合成读数",fontSize=12.sp,color=Color(themeArgb(body.colors.textSecondary)))
                    }
                }
                OrbisMessageBubble(false, OrbisAppearance(), Modifier.fillMaxWidth()) {
                    me.rerere.rikkahub.ui.components.richtext.EmotionParagraphText(
                        androidx.compose.ui.text.AnnotatedString(assistantSample), emptyMap(),
                        sampleStyle(false), Modifier.testTag("theme-preview-assistant-text"))
                }
                OrbisMessageBubble(true, OrbisAppearance(), Modifier.fillMaxWidth()) {
                    Text("嗯，慢慢说。", style=sampleStyle(true))
                }
                if (!compact && (body.bubbles.voiceAssistant != null || body.bubbles.voiceUser != null)) {
                    me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteSurface(false) { me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteVisual(false,12000,false,true) }
                    me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteSurface(true) { me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteVisual(true,8000,false,true) }
                    me.rerere.rikkahub.ui.components.message.OrbisVoiceNoteTranscript("语音转写也使用文字配色与字体。",false)
                }
                if (!compact) me.rerere.rikkahub.ui.components.ai.OrbisComposerControls {
                    me.rerere.rikkahub.ui.components.ai.OrbisComposerTabs(null, true, {}, {}, {})
                }
                if (!compact && body.interfaceTheme != null) OrbisInterfaceTheme {
                    OrbisInterfaceCanvas(Modifier.fillMaxWidth()) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            OrbisPageHeader("工具与娱乐", subtitle="主题设计预览", avatar={ Text("◇") }, navigationIcon={ Text("‹") })
                            listOf("drawer" to "会话侧栏", "composerPanel" to "能力 · 表情 · 语音", "navigation" to "北斗导航", "card" to "工具入口").forEach { (role, label) ->
                                OrbisInterfaceSurface(role, Modifier.fillMaxWidth()) { Text(label, Modifier.padding(12.dp)) }
                            }
                            OrbisBottomDock("工具",{}, {},windowInsets=WindowInsets(0,0,0,0))
                        }
                    }
                }
                if (!compact && listOf(body.chrome.surface,body.chrome.composerSurface,body.chrome.dockSurface,body.chrome.starSurface).any { it != null }) {
                    me.rerere.rikkahub.ui.components.ai.ChatComposerSurface(Modifier.fillMaxWidth(),RoundedCornerShape(23.dp),
                        Color(themeArgb(body.chrome.composer ?: body.colors.surface)),
                        Color(themeArgb(displayed.body.chrome.onComposer ?: displayed.body.colors.text)),
                        BorderStroke(1.dp,Color(themeArgb(body.colors.primary)).copy(alpha=.25f)),true) {
                        Text("＋  输入消息…                 ↑",Modifier.padding(14.dp),fontSize=14.sp)
                    }
                    OrbisVisualTheme {
                        OrbisBottomDock("预览",{}, {},windowInsets=WindowInsets(0,0,0,0))
                    }
                }
            }
            // Back scenes come from OrbisChatBackdrop; message scenes come from the real bubble.
            ThemeEmotionScene("viewport", "front", Modifier.matchParentSize())
        }
    }
  }
}
}

internal fun themePreviewTextStyle(type: ThemeTypography) = androidx.compose.ui.text.TextStyle(
    fontFamily=themeFont(type.fontFamily),fontSize=(14*type.fontSizeScale).sp,
    lineHeight=(14*type.fontSizeScale*type.lineHeight).sp,fontWeight=FontWeight(type.weight),
    fontStyle=if(type.italic) FontStyle.Italic else FontStyle.Normal,letterSpacing=type.letterSpacing.em)

@Composable private fun ThemeMiniSwatch(body: ThemePackage) {
    CompositionLocalProvider(LocalChatTheme provides ChatTheme(body,null)) {
        ThemeMotionProvider(false) {
            Box(Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(10.dp))
                .background(Color(themeArgb(body.colors.background))).padding(4.dp),contentAlignment=Alignment.Center) {
                OrbisMessageBubble(false,OrbisAppearance(),Modifier.fillMaxWidth()) {
                    Text("Aa",maxLines=1,style=me.rerere.rikkahub.ui.components.message.rememberChatMessageTextStyle(false).copy(fontSize=12.sp,lineHeight=14.sp))
                }
            }
        }
    }
}
