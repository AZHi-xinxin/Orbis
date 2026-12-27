package me.rerere.rikkahub.ui.pages.orbis

import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.withAppearanceForStyle
import me.rerere.rikkahub.data.model.deepSeekDefaultAppearance

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import com.lover.connect.ui.components.StarSwitch as Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.dokar.sonner.ToastType
import me.rerere.common.android.appTempFolder
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.ChatFontFamily
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.OrbisAppearance
import me.rerere.rikkahub.data.model.OrbisBackgroundStyle
import me.rerere.rikkahub.data.model.OrbisBubbleStyle
import me.rerere.rikkahub.data.model.shouldAnimateOrbisStars
import me.rerere.rikkahub.data.model.copyOrbisImage
import me.rerere.rikkahub.data.model.ORBIS_IMAGE_MAX_BYTES
import me.rerere.rikkahub.data.orbis.market.CreationLocalLibrary
import me.rerere.rikkahub.data.orbis.market.CreationLocalManagement
import me.rerere.rikkahub.data.orbis.theme.ORBIS_BUILTIN_AVATAR_FRAME_PRESETS
import me.rerere.rikkahub.data.orbis.theme.ThemeAvatarFrame
import me.rerere.rikkahub.data.orbis.theme.ThemeState
import me.rerere.rikkahub.data.orbis.theme.openThemes
import me.rerere.rikkahub.ui.components.ai.useCropLauncher
import me.rerere.rikkahub.ui.components.message.LocalAvatarFrames
import me.rerere.rikkahub.ui.components.message.OrbisAvatarWithFrame
import me.rerere.rikkahub.ui.components.message.OrbisMessageBubble
import me.rerere.rikkahub.ui.pages.orbis.market.OrbisMarketPage
import me.rerere.rikkahub.ui.components.ui.UIAvatar
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.rememberColorMode
import me.rerere.rikkahub.ui.theme.ColorMode
import me.rerere.rikkahub.ui.theme.LocalDarkMode
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import org.koin.compose.koinInject
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private val LocalInlineAppearance = staticCompositionLocalOf { false }

/** Drawer-only editor. Updates are transforms so delayed picker results do not replace other preferences. */
@Composable
fun OrbisAppearancePanel(
    displaySetting: DisplaySetting,
    assistant: Assistant?,
    onUpdateDisplay: ((DisplaySetting) -> DisplaySetting) -> Unit,
    onUpdateUserNickname: (String) -> Unit,
    onUpdateHostUserAddress: (String) -> Unit,
    onUpdateAssistantAvatar: (Avatar) -> Unit,
    onNavigate: (Screen) -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    embedded: Boolean = false,
    showDoneButton: Boolean = true,
    initialSection: String? = null,
) {
    if (!BuildConfig.ORBIS_ENABLED) return
    val deepSeek = LocalOrbisDeepSeekStyle.current
    val appearance = displaySetting.appearanceForStyle(deepSeek)
    val colors = OrbisTheme.colors
    var colorMode by rememberColorMode()
    val userName = displaySetting.userNickname.ifBlank { "我" }
    val assistantName = assistant?.name?.ifBlank { "当前 AI" } ?: "当前 AI"
    fun updateAppearance(transform: (OrbisAppearance) -> OrbisAppearance) {
        onUpdateDisplay { old -> old.withAppearanceForStyle(deepSeek, transform) }
    }

    val typography = MaterialTheme.typography
    MaterialTheme(typography = typography.copy(
        bodyMedium = typography.bodyMedium.copy(fontSize = 12.sp, lineHeight = 17.sp),
        bodySmall = typography.bodySmall.copy(fontSize = if (embedded) 9.sp else 11.sp, lineHeight = if (embedded) 13.sp else 15.sp),
        titleSmall = typography.titleSmall.copy(fontSize = 13.sp, lineHeight = 18.sp),
        titleMedium = typography.titleMedium.copy(fontSize = 15.sp, lineHeight = 20.sp),
        labelLarge = typography.labelLarge.copy(fontSize = 12.sp, lineHeight = 17.sp),
    )) {
    CompositionLocalProvider(LocalInlineAppearance provides embedded) {
    val panelScrollState = rememberScrollState()
    val sectionOffsets = remember { androidx.compose.runtime.mutableStateMapOf<String, Int>() }
    var scrolledToInitialSection by remember(initialSection) { mutableStateOf(false) }
    val targetSectionKey = initialSection?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    val targetSectionOffset = targetSectionKey?.let { sectionOffsets[it] }
    LaunchedEffect(targetSectionKey, targetSectionOffset, embedded) {
        if (!embedded && targetSectionKey != null && targetSectionOffset != null && !scrolledToInitialSection) {
            scrolledToInitialSection = true
            panelScrollState.animateScrollTo((targetSectionOffset - 16).coerceAtLeast(0))
        }
    }
    fun sectionAnchor(key: String): Modifier = Modifier.onGloballyPositioned { coords ->
        sectionOffsets[key] = coords.positionInParent().y.roundToInt()
    }
    val panelBody: @Composable () -> Unit = {
    Column(
        modifier = if (embedded) {
            Modifier.padding(12.dp)
        } else {
            Modifier
                .fillMaxSize()
                .verticalScroll(panelScrollState)
                .padding(horizontal = 16.dp, vertical = 14.dp)
        },
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (embedded || showDoneButton) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (!embedded) TextButton(onClick = onBack) { Text("‹ 回到会话") }
                Text(if (embedded) "外观 DIY · 即时预览" else "外观 DIY", style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).semantics { heading() })
            }
        }
        var appearanceQa by remember { mutableStateOf(false) }
        if (!embedded) AppearanceCard("即时预览", trailing = {
            OrbisHelpQuestionButton("查看自定义美化说明", onClick = { appearanceQa = true })
        }) {
            Box(Modifier.fillMaxWidth().heightIn(min = 90.dp).clip(RoundedCornerShape(16.dp)).background(colors.page),
                contentAlignment = Alignment.Center) {
                if (!appearance.backgroundEnabled && !assistant?.background.isNullOrBlank()) {
                    val context = LocalContext.current
                    val request = remember(context, assistant?.background) {
                        ImageRequest.Builder(context).data(assistant?.background).size(800, 960).build()
                    }
                    val opacity = assistant?.backgroundOpacity?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
                    AsyncImage(request, null, Modifier.matchParentSize().alpha(opacity), contentScale = ContentScale.Crop)
                }
                OrbisChatBackdrop(appearance, Modifier.matchParentSize(), isVisible = false,
                    drawBackground = appearance.backgroundEnabled || assistant?.background.isNullOrBlank())
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        PreviewBubble("星光在这里。", appearance, displaySetting, false)
                    }
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        PreviewBubble("仅外观预览", appearance, displaySetting, true)
                    }
                }
            }
        }
        if (appearanceQa) {
            OrbisQaHelpDialog(
                title = "自定义美化 · 常见问题",
                items = listOf(
                    OrbisQaEntry("改完要手动点保存吗？", "颜色、气泡、壁纸、主题这些改完立刻生效保存；只有「昵称」和「系统注入称呼」需要点输入框旁的保存按钮。"),
                    OrbisQaEntry("换皮肤或背景会影响聊天、模型或头像吗？", "完全不会，只改变界面视觉。这里上传的背景图也只存在手机本地，不会发给模型。"),
                    OrbisQaEntry("底下点「恢复默认」会清掉我的头像和主题吗？", "不会！只把气泡、顶栏、输入框底色、壁纸和星光调回默认，头像、字体和已保存的主题都会原封不动留着。"),
                ),
                onDismiss = { appearanceQa = false },
            )
        }

        assistant?.let {
            Box(modifier = sectionAnchor("theme")) {
                ThemePackageManager(it.id.toString())
            }
        }
        assistant?.let {
            Box(modifier = sectionAnchor("frames")) {
                AvatarFrameAppearanceCard(
                    owner = it.id.toString(),
                    assistantName = assistantName,
                    assistantAvatar = it.avatar,
                    userName = userName,
                    userAvatar = it.effectiveUserAvatar(displaySetting.userAvatar),
                )
            }
        }

        AppearanceCard("个人设置 · 昵称与头像") {
            OrbisNicknameSetting(displaySetting.userNickname, onUpdateUserNickname)
            OrbisHostUserAddressSetting(displaySetting.hostUserAddress, onUpdateHostUserAddress)
            if (deepSeek) {
                AppearanceToggle("DS 主题显示头像", displaySetting.deepSeekShowAvatars) { value ->
                    onUpdateDisplay { it.copy(deepSeekShowAvatars = value) }
                }
                AppearanceToggle("DS 主题思考默认收起", displaySetting.deepSeekCollapseThinking) { value ->
                    onUpdateDisplay { it.copy(deepSeekCollapseThinking = value) }
                }
            }
            AvatarChoices(userName, displaySetting.userAvatar, listOf(userName.take(1), "🌸", "☁")) { value ->
                onUpdateDisplay { it.copy(userAvatar = value) }
            }
            AppearanceToggle("显示用户头像", displaySetting.showUserAvatar) { checked ->
                onUpdateDisplay { it.copy(showUserAvatar = checked) }
            }
            HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
            OrbisChatAvatarSizeControl(
                appearance = appearance,
                previewName = assistantName,
                previewAvatar = assistant?.avatar ?: displaySetting.userAvatar,
                onUpdateAppearance = ::updateAppearance,
            )
        }
        Box(modifier = sectionAnchor("avatar")) {
        AppearanceCard("当前 AI 头像") {
            if (assistant != null) {
                val avatarSettingsStore = remember {
                    org.koin.core.context.GlobalContext.getOrNull()
                        ?.getOrNull<me.rerere.rikkahub.data.datastore.SettingsStore>()
                }
                val avatarScope = rememberCoroutineScope()
                fun updateCurrentAssistant(transform: (Assistant) -> Assistant) {
                    val store = avatarSettingsStore ?: return
                    avatarScope.launch {
                        store.update { latest ->
                            latest.copy(
                                assistants = latest.assistants.map { item ->
                                    if (item.id == assistant.id) transform(item) else item
                                },
                            )
                        }
                    }
                }
                Text(assistantName, style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                AvatarChoices(assistantName, assistant.avatar, listOf(assistantName.take(1), "🌙", "✦"),
                    onUpdateAssistantAvatar)
                Text("只修改当前会话所属 AI 的头像；主动选择后用于聊天头像。",
                    style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                if (avatarSettingsStore != null) {
                    HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
                    AppearanceToggle("允许 AI 更换它自己的头像", assistant.allowAiChangeSelfAvatar) { checked ->
                        updateCurrentAssistant { it.copy(allowAiChangeSelfAvatar = checked) }
                    }
                    AppearanceToggle("允许 AI 更换我的头像（仅当前 AI 生效）", assistant.allowAiChangeHumanAvatar) { checked ->
                        updateCurrentAssistant { it.copy(allowAiChangeHumanAvatar = checked) }
                    }
                    Text(
                        "开启后 AI 可从当前照片墙选图、画网格预裁并在你审批后更换头像；换人类头像仅在此 AI 下生效，不影响其他助手。",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.mutedInk,
                    )
                    if (assistant.customUserAvatar != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            UIAvatar(
                                value = assistant.customUserAvatar,
                                name = userName,
                                modifier = Modifier.size(34.dp),
                            )
                            Text(
                                "已启用本助手专属人类头像",
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.ink,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                updateCurrentAssistant {
                                    it.copy(
                                        previousCustomUserAvatar = it.customUserAvatar,
                                        customUserAvatar = null,
                                    )
                                }
                            }) { Text("恢复全局") }
                        }
                    }
                    if (assistant.previousAssistantAvatar != null || assistant.previousCustomUserAvatar != null) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            assistant.previousAssistantAvatar?.let { prevAi ->
                                TextButton(onClick = {
                                    updateCurrentAssistant {
                                        it.copy(
                                            avatar = prevAi,
                                            previousAssistantAvatar = null,
                                        )
                                    }
                                }) { Text("撤回上一个 AI 头像") }
                            }
                            assistant.previousCustomUserAvatar?.let { prevUser ->
                                TextButton(onClick = {
                                    updateCurrentAssistant {
                                        it.copy(
                                            customUserAvatar = prevUser,
                                            previousCustomUserAvatar = null,
                                        )
                                    }
                                }) { Text("恢复上一个专属人类头像") }
                            }
                        }
                    }
                }
            } else {
                Text("此会话尚未关联可编辑的 AI 配置。", style = MaterialTheme.typography.bodySmall)
            }
        }
        }
        Box(modifier = sectionAnchor("background")) {
        AppearanceCard("聊天背景") {
            if (LocalOrbisSeason.current != OrbisSeason.NONE) {
                Text("${LocalOrbisSeason.current.title} · 自带季节壁纸，自选图片仍可覆盖。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                TextButton(onClick = { updateAppearance { it.copy(backgroundEnabled = true, backgroundStyle = OrbisBackgroundStyle.PAPER, backgroundImage = null) } }) {
                    Text("使用当前季节壁纸")
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OrbisBackgroundStyle.entries.forEach { style ->
                    BackgroundSwatch(style, appearance.backgroundEnabled && appearance.backgroundImage == null && appearance.backgroundStyle == style) {
                        updateAppearance { it.copy(backgroundEnabled = true, backgroundStyle = style, backgroundImage = null) }
                    }
                }
            }
            CroppedBackgroundButton { image ->
                updateAppearance { it.copy(backgroundEnabled = true, backgroundImage = image) }
            }
            if (appearance.backgroundImage != null) {
                TextButton(onClick = { updateAppearance { it.copy(backgroundImage = null) } }) { Text("移除自选背景，使用当前底色") }
            }
            TextButton(onClick = { updateAppearance { it.copy(backgroundEnabled = false) } }) {
                Text("沿用当前 AI 原背景")
            }
            Text(if (!appearance.backgroundEnabled) "正沿用原背景；未设置原图时显示纸页底色。" else "正在使用 Orbis 自选背景，原背景仍保留。",
                style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
        }
        Box(modifier = sectionAnchor("bubbles")) {
        AppearanceCard("气泡款式") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OrbisBubbleStyle.entries.forEach { style ->
                    FilterChip(selected = appearance.bubbleStyle == style,
                        onClick = { updateAppearance { it.copy(bubbleStyle = style) } }, label = { Text(style.label()) })
                }
            }
            HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
            AppearanceToggle("将气泡功能改为长按", displaySetting.longPressBubbleActions) { checked ->
                onUpdateDisplay { it.copy(longPressBubbleActions = checked) }
            }
            Text(
                "开启后隐藏气泡下方操作图标与用量栏，改为长按消息气泡弹出横排快捷菜单；需要复制局部文字时可点菜单里的「选择文字」。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedInk,
            )
            HorizontalDivider(color = colors.border.copy(alpha = 0.55f))
            AppearanceToggle("气泡上方单行收起思考与工具", displaySetting.compactThinkingAndTools) { checked ->
                onUpdateDisplay { it.copy(compactThinkingAndTools = checked) }
            }
            Text(
                "开启后将思考与已完成工具（含工作区命令）收起为气泡上方窄条，头像对齐首段正文；点开随时查看完整步骤，待审批或报错时仍自动展开。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedInk,
            )
            if (displaySetting.compactThinkingAndTools) {
                Text("折叠框风格", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        me.rerere.rikkahub.data.model.OrbisProcessCardStyle.MATCH_BUBBLE to "同款气泡框",
                        me.rerere.rikkahub.data.model.OrbisProcessCardStyle.FROSTED to "柔和磨砂",
                        me.rerere.rikkahub.data.model.OrbisProcessCardStyle.MINIMAL to "极简轻透",
                        me.rerere.rikkahub.data.model.OrbisProcessCardStyle.BORDERLESS to "无边框",
                    ).forEach { (style, label) ->
                        FilterChip(
                            selected = appearance.processCardStyle == style,
                            onClick = { updateAppearance { it.copy(processCardStyle = style) } },
                            label = { Text(label) },
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = appearance.processCardOpacity?.let {
                            val pct = (it * 100).roundToInt()
                            if (pct == 0) "折叠框底色透明度 0%（全透明无框）" else "折叠框底色透明度 $pct%"
                        } ?: "折叠框底色透明度 自动随主题",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.ink,
                    )
                    if (appearance.processCardOpacity != null) {
                        TextButton(onClick = { updateAppearance { it.copy(processCardOpacity = null) } }) {
                            Text("恢复自动", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                Slider(
                    value = appearance.processCardOpacity ?: 0.5f,
                    onValueChange = { v -> updateAppearance { it.copy(processCardOpacity = v.coerceIn(0f, 1f)) } },
                    valueRange = 0f..1f,
                    steps = 19,
                    modifier = Modifier.semantics { contentDescription = "思考与工具折叠框底色透明度" },
                )
                Text(
                    "思考与工具文字深浅 ${(appearance.reasoningTextAlpha * 100).roundToInt()}%（支持自动对比度防看不清；独立字色见“外观高级”）",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.mutedInk,
                )
                Slider(
                    value = appearance.reasoningTextAlpha,
                    onValueChange = { v -> updateAppearance { it.copy(reasoningTextAlpha = v.coerceIn(0.35f, 1f)) } },
                    valueRange = 0.35f..1f,
                    steps = 12,
                    modifier = Modifier.semantics { contentDescription = "思考与工具折叠区文字深浅" },
                )
            }
        }
        }
        AppearanceCard("星光与动效") {
            AppearanceToggle(if (LocalOrbisSeason.current == OrbisSeason.NONE) "向上漂浮的星光" else "季节漂浮物", appearance.floatingStars) { checked ->
                updateAppearance { it.copy(floatingStars = checked) }
            }
            AppearanceToggle("减少动效", appearance.reduceMotion) { checked ->
                updateAppearance { it.copy(reduceMotion = checked) }
            }
            Text("省电模式、系统关闭动画或页面不在前台时，星光保持静止。",
                style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
        AppearanceCard("聊天字体") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(ChatFontFamily.DEFAULT, ChatFontFamily.SERIF, ChatFontFamily.MONOSPACE).forEach { family ->
                    FilterChip(selected = displaySetting.chatFontFamily == family,
                        onClick = { onUpdateDisplay { it.copy(chatFontFamily = family) } },
                        label = { Text(when (family) { ChatFontFamily.SERIF -> "宋体"; ChatFontFamily.MONOSPACE -> "等宽"; else -> "系统" }) })
                }
                if (displaySetting.chatCustomFontPath.isNotBlank()) {
                    FilterChip(selected = displaySetting.chatFontFamily == ChatFontFamily.CUSTOM,
                        onClick = { onUpdateDisplay { it.copy(chatFontFamily = ChatFontFamily.CUSTOM) } }, label = { Text("已上传字体") })
                }
            }
            Text("自定义字体上传与字号见下方“外观高级”。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
        AppearanceCard("气泡不透明度") {
            OrbisBubbleOpacityControls(appearance, ::updateAppearance)
            Text("0% 为全透明，气泡底色、边框和阴影都隐藏。文字看不清时，可在“外观高级 → 界面偏好”调整聊天文字颜色与亮度。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
        AppearanceCard("语音条转文字") {
            val normAppearance = appearance.normalized()
            val previewTheme = LocalChatTheme.current
            val previewSpec = me.rerere.rikkahub.ui.components.message.resolveVoiceTranscriptPresentation(
                appearance = normAppearance,
                voiceBubble = previewTheme?.body?.bubbles?.voiceAssistant,
                proseBubble = previewTheme?.body?.bubbles?.assistant,
                panelColor = colors.panel,
                pageColor = colors.page,
                fallbackInk = colors.ink,
                overWallpaper = appearance.backgroundEnabled && !appearance.backgroundImage.isNullOrBlank(),
            )
            val previewType = me.rerere.rikkahub.ui.components.message.computeVoiceTranscriptTypography(
                baseFontSizeSp = 14f,
                ratio = normAppearance.voiceTranscriptFontSizeRatio,
            )
            val previewTextStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = previewType.fontSizeSp.sp,
                lineHeight = previewType.lineHeightSp.sp,
            )
            var voiceColorOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.page)
                    .padding(10.dp),
            ) {
                if (previewSpec.cardBackgroundColor != null) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = previewSpec.cardBackgroundColor,
                        border = previewSpec.cardBorderColor?.let { BorderStroke(0.8.dp, it) },
                    ) {
                        Text(
                            text = "语音转文字示例：路上注意保暖，到家给我发个消息。",
                            color = previewSpec.textColor,
                            style = previewTextStyle,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        )
                    }
                } else {
                    Text(
                        text = "语音转文字示例：路上注意保暖，到家给我发个消息。",
                        color = previewSpec.textColor,
                        style = previewTextStyle,
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val fontPct = (normAppearance.voiceTranscriptFontSizeRatio * 100).roundToInt()
                Text(
                    text = "转文字字号缩放 $fontPct%",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (kotlin.math.abs(normAppearance.voiceTranscriptFontSizeRatio - me.rerere.rikkahub.data.model.DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO) > 0.01f) {
                    TextButton(
                        onClick = {
                            updateAppearance {
                                it.copy(voiceTranscriptFontSizeRatio = me.rerere.rikkahub.data.model.DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO)
                            }
                        },
                    ) { Text("恢复 100%") }
                }
            }
            Slider(
                value = normAppearance.voiceTranscriptFontSizeRatio,
                onValueChange = { v ->
                    val clamped = me.rerere.rikkahub.data.model.normalizeVoiceTranscriptFontSizeRatio(v)
                    updateAppearance { it.copy(voiceTranscriptFontSizeRatio = clamped) }
                },
                valueRange = me.rerere.rikkahub.data.model.MIN_VOICE_TRANSCRIPT_FONT_SIZE_RATIO..me.rerere.rikkahub.data.model.MAX_VOICE_TRANSCRIPT_FONT_SIZE_RATIO,
                steps = 13,
                modifier = Modifier.semantics { contentDescription = "语音条转文字字号缩放" },
            )
            Text(
                text = "长语音转文字觉得占屏时，可把字号调小（最低 70%），不影响普通聊天气泡字号。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedInk,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val cardPct = (normAppearance.voiceTranscriptCardOpacity * 100).roundToInt()
                Text(
                    text = if (cardPct == 0) "转文字轻底卡：关闭（裸字显示）" else "转文字轻底卡不透明度 $cardPct%",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TextButton(
                    onClick = {
                        updateAppearance {
                            val next = if (it.voiceTranscriptCardOpacity > 0.01f) 0f else 0.72f
                            it.copy(voiceTranscriptCardOpacity = next)
                        }
                    },
                ) {
                    Text(if (cardPct > 0) "关闭底卡" else "一键轻底卡")
                }
            }
            Slider(
                value = normAppearance.voiceTranscriptCardOpacity,
                onValueChange = { v -> updateAppearance { it.copy(voiceTranscriptCardOpacity = v.coerceIn(0f, 1f)) } },
                valueRange = 0f..1f,
                steps = 19,
                modifier = Modifier.semantics { contentDescription = "语音条转文字轻底卡不透明度" },
            )
            Text(
                text = "复杂壁纸或深泡配浅壁纸看不清转文字时，可开启轻底卡（自动做对比度保护）或下方单独指定文字颜色。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.mutedInk,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { voiceColorOpen = !voiceColorOpen }) {
                    Text(
                        if (voiceColorOpen) "收起转文字颜色"
                        else if (normAppearance.voiceTranscriptTextColor == null) "单独设置转文字颜色"
                        else "调整转文字颜色",
                    )
                }
                if (normAppearance.voiceTranscriptTextColor != null ||
                    normAppearance.voiceTranscriptCardOpacity > 0.01f ||
                    kotlin.math.abs(normAppearance.voiceTranscriptFontSizeRatio - me.rerere.rikkahub.data.model.DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO) > 0.01f
                ) {
                    TextButton(
                        onClick = {
                            updateAppearance {
                                it.copy(
                                    voiceTranscriptTextColor = null,
                                    voiceTranscriptCardOpacity = 0f,
                                    voiceTranscriptFontSizeRatio = me.rerere.rikkahub.data.model.DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO,
                                )
                            }
                        },
                    ) { Text("恢复自动") }
                }
            }
            if (voiceColorOpen) {
                me.rerere.rikkahub.ui.pages.setting.components.OrbisChatTextColorEditor(
                    color = normAppearance.voiceTranscriptTextColor,
                    defaultColor = colors.ink,
                    onColorChange = { color ->
                        updateAppearance { it.copy(voiceTranscriptTextColor = color) }
                    },
                    defaultLabel = "自动对比度",
                    resetLabel = "恢复自动",
                    tagPrefix = "voice-transcript-color-panel",
                    lightnessDescription = "语音转文字颜色亮度",
                )
            }
        }
        AppearanceCard("聊天输入框底色") {
            Text("背景不透明度 ${(appearance.composerOpacity * 100).roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
            Slider(value = appearance.composerOpacity,
                onValueChange = { value -> updateAppearance { it.copy(composerOpacity = value) } },
                valueRange = .15f..1f, steps = 16,
                modifier = Modifier.semantics { contentDescription = "聊天输入框背景不透明度，百分之十五到百分之一百" })
            Text("向左更通透，向右底色更实。文字与图标保持原有颜色；复杂背景建议提高不透明度。",
                style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
        AppearanceCard("顶部导航底色") {
            Text("背景不透明度 ${(appearance.headerOpacity * 100).roundToInt()}%", style = MaterialTheme.typography.bodyMedium)
            Slider(value = appearance.headerOpacity,
                onValueChange = { value -> updateAppearance { it.copy(headerOpacity = value) } },
                valueRange = 0f..1f, steps = 19,
                modifier = Modifier.semantics { contentDescription = "顶部导航背景不透明度，百分之零到百分之一百" })
            Text("调整名称、用量、列表和菜单的底色；文字、图标与描边保持主题配色。换壁纸不会切换日夜风格。",
                style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
        AppearanceCard("日夜与主题") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ColorMode.entries.forEach { mode ->
                    FilterChip(selected = colorMode == mode, onClick = { colorMode = mode },
                        label = { Text(when (mode) { ColorMode.SYSTEM -> "随系统"; ColorMode.LIGHT -> "白天"; ColorMode.DARK -> "夜晚" }) })
                }
            }
            TextButton(onClick = { onNavigate(Screen.SettingTheme) }) { Text("主题配色与自定义 ›") }
        }
        AppearanceCard("外观高级") {
            TextButton(onClick = { onNavigate(Screen.SettingPreferencesTheme) }) { Text("主题与深色细节 ›") }
            TextButton(onClick = { onNavigate(Screen.SettingPreferencesUI) }) { Text("字号、字体与显示细节 ›") }
        }
        AppearanceCard("重置外观") {
            OutlinedButton(
                colors = orbisTonalButtonColors(),
                border = orbisTonalButtonBorder(enabled = true),
                onClick = {
                    onUpdateDisplay {
                        it.withAppearanceForStyle(deepSeek) {
                            if (deepSeek) deepSeekDefaultAppearance() else OrbisAppearance()
                        }
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("恢复气泡、顶部导航、输入框与背景默认")
            }
            Text("不影响头像、字体和已保存的主题。", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
        }
        if (showDoneButton) Button(onClick = onBack, modifier = Modifier.fillMaxWidth()) { Text(if (embedded) "完成预览" else "完成，回到会话") }
    }
    }
    if (embedded) {
        OrbisInterfaceSurface(
            role = "card",
            modifier = modifier,
            shape = RoundedCornerShape(18.dp),
            radius = 18,
            color = colors.panel,
            contentColor = colors.ink,
            border = BorderStroke(1.dp, colors.border),
            content = panelBody,
        )
    } else if (LocalInterfaceTheme.current != null) {
        Box(modifier = modifier.fillMaxSize()) { panelBody() }
    } else {
        Surface(
            modifier = modifier,
            color = colors.panel,
            contentColor = colors.ink,
            shape = androidx.compose.ui.graphics.RectangleShape,
            content = panelBody,
        )
    }
    }
    }
}

@Composable
private fun AppearanceCard(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = OrbisTheme.colors
    if (LocalInlineAppearance.current) {
        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold,
                    color = colors.mutedInk, modifier = Modifier.weight(1f).semantics { heading() })
                trailing?.invoke()
            }
            content()
            HorizontalDivider(Modifier.padding(top = 5.dp), color = colors.border)
        }
        return
    }
    OrbisInterfaceSurface(
        role = "card",
        color = colors.panel,
        contentColor = colors.ink,
        shape = RoundedCornerShape(20.dp),
        radius = 20,
        border = BorderStroke(1.dp, colors.border),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).semantics { heading() })
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
private fun AppearanceToggle(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked, onCheckedChange, modifier = Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun AvatarChoices(name: String, value: Avatar, presets: List<String>, onUpdate: (Avatar) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            UIAvatar(name, value, Modifier.size(40.dp).semantics { contentDescription = "${name}头像，点击上传并剪裁" }, onUpdate = onUpdate)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            presets.distinct().forEach { text ->
                FilterChip(selected = value == Avatar.Emoji(text), onClick = { onUpdate(Avatar.Emoji(text)) }, label = { Text(text) })
            }
        }
    }
    CroppedBackgroundButton(label = "上传并裁剪", square = true) { onUpdate(Avatar.Image(it)) }
    Text("图片保存在本机；点头像还可以选择更多样式。", style = MaterialTheme.typography.bodySmall, color = OrbisTheme.colors.mutedInk)
}

@Composable
private fun CroppedBackgroundButton(label: String = "上传背景并裁剪", square: Boolean = false, onUpdate: (String) -> Unit) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val filesManager: FilesManager = koinInject()
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val update by rememberUpdatedState(onUpdate)
    var sourceFile by remember { mutableStateOf<File?>(null) }
    var importing by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose { sourceFile?.delete() }
    }
    val (_, launchCrop) = useCropLauncher(
        onCroppedImageReady = { uri ->
            // The shared cropper deletes its result immediately after this callback.
            // Its output is already bounded to 4096 x 4096; preserve that synchronous ownership contract.
            runCatching {
                require(uri.scheme == "file" && File(requireNotNull(uri.path)).length() in 1..ORBIS_IMAGE_MAX_BYTES)
                filesManager.createChatFilesByContents(listOf(uri)).firstOrNull() ?: error("image_save_failed")
            }.onSuccess { update(it.toString()) }.onFailure {
                toaster.show("图片未保存（上限 30 MB），原外观未改动。", type = ToastType.Error)
            }
        },
        onCleanup = { sourceFile?.delete(); sourceFile = null },
        aspectRatio = if (square) 1f to 1f else configuration.screenWidthDp.toFloat().coerceAtLeast(1f) to configuration.screenHeightDp.toFloat().coerceAtLeast(1f),
        freeStyleCropEnabled = !square,
    )
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            importing = true
            scope.launch {
                var temp: File? = null
                var handedToCropper = false
                try {
                    withContext(Dispatchers.IO) {
                        val target = File.createTempFile("orbis_background_", ".image", context.appTempFolder)
                        temp = target
                        context.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { output -> copyOrbisImage(input, output) }
                        } ?: error("image_unavailable")
                    }
                    sourceFile?.delete()
                    sourceFile = temp
                    launchCrop(requireNotNull(temp).toUri())
                    handedToCropper = true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    toaster.show("图片无法打开或超过 30 MB，原外观未改动。", type = ToastType.Error)
                } finally {
                    if (!handedToCropper) {
                        temp?.delete()
                        if (sourceFile == temp) sourceFile = null
                    }
                    importing = false
                }
            }
        }
    }
    Button(onClick = { picker.launch("image/*") }, enabled = !importing, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        shape = RoundedCornerShape(12.dp), colors = ButtonDefaults.buttonColors(containerColor = OrbisTheme.colors.sand, contentColor = OrbisTheme.colors.onSand)) {
        Text(if (importing) "正在读取图片…" else label, fontSize = 11.sp)
    }
}

@Composable
private fun BackgroundSwatch(style: OrbisBackgroundStyle, selected: Boolean, onClick: () -> Unit) {
    val colors = OrbisTheme.colors
    Surface(onClick = onClick, modifier = Modifier.size(width = 64.dp, height = 48.dp),
        shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, if (selected) colors.accent else colors.border)) {
        Box(contentAlignment = Alignment.BottomCenter) {
            OrbisChatBackdrop(OrbisAppearance(backgroundEnabled = true, backgroundStyle = style,
                floatingStars = style == OrbisBackgroundStyle.STARS), Modifier.matchParentSize(), isVisible = false)
            Text(style.label(), fontSize = 9.sp, modifier = Modifier.padding(5.dp),
                color = if (style == OrbisBackgroundStyle.STARS) Color.White else colors.ink)
        }
    }
}

@Composable
private fun PreviewBubble(text: String, appearance: OrbisAppearance, display: DisplaySetting, user: Boolean) {
    OrbisMessageBubble(user = user, appearance = appearance) {
        Text(text, fontFamily = rememberChatFontFamily(display), style = MaterialTheme.typography.bodySmall)
    }
}

private fun OrbisBubbleStyle.label(): String = when (this) {
    OrbisBubbleStyle.SILK -> "云绸"; OrbisBubbleStyle.GLASS -> "星雾"
    OrbisBubbleStyle.STARS -> "星芒"; OrbisBubbleStyle.BOOK -> "书页"
}
private fun OrbisBackgroundStyle.label(): String = when (this) {
    OrbisBackgroundStyle.PAPER -> "纸页"; OrbisBackgroundStyle.BLUSH -> "暖霞"; OrbisBackgroundStyle.STARS -> "星夜"
}

/** Non-interactive chat underlay; caller keeps any existing assistant image above/below as appropriate. */
@Composable
fun OrbisChatBackdrop(
    appearance: OrbisAppearance,
    modifier: Modifier = Modifier,
    isVisible: Boolean = true,
    drawBackground: Boolean = true,
    onImageSettled: (() -> Unit)? = null,
) {
    if (!BuildConfig.ORBIS_ENABLED) return
    Box(modifier.then(me.rerere.rikkahub.ui.components.message.themeVisualTransitionModifier())) {
        OrbisChatBackdropContents(appearance, Modifier.matchParentSize(), isVisible, drawBackground, onImageSettled)
        ThemeEmotionScene("viewport", "back", Modifier.matchParentSize())
    }
}

@Composable private fun OrbisChatBackdropContents(
    appearance: OrbisAppearance, modifier: Modifier, isVisible: Boolean, drawBackground: Boolean,
    onImageSettled: (() -> Unit)?,
) {
    val customTheme = LocalChatTheme.current
    if (customTheme != null) {
        val body = customTheme.body
        Box(modifier.background(Color(me.rerere.rikkahub.data.orbis.theme.themeArgb(body.colors.background)))) {
            if (customTheme.image != null) {
                val context = LocalContext.current
                val request = remember(context, customTheme.image) { ImageRequest.Builder(context).data(customTheme.image).size(1440, 2560).build() }
                val ready = me.rerere.rikkahub.ui.components.message.rememberThemeImageReady(request)
                AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    onSuccess = { ready(); onImageSettled?.invoke() }, onError = { customTheme.onImageError?.invoke(); onImageSettled?.invoke() })
                Box(Modifier.matchParentSize().background(Color.Black.copy(alpha = body.background.dim)))
            }
            ThemeMoodBackdrop(Modifier.matchParentSize())
        }
        return
    }
    val dark = LocalDarkMode.current
    val backgroundStyle = if (appearance.backgroundEnabled) appearance.backgroundStyle else OrbisBackgroundStyle.PAPER
    val deepSeek = LocalOrbisDeepSeekStyle.current
    val hasCustomNativeTheme = LocalOrbisCustomTheme.current != null
    val gradient = if (deepSeek && backgroundStyle == OrbisBackgroundStyle.PAPER) {
        listOf(OrbisTheme.colors.page, OrbisTheme.colors.page)
    } else if (hasCustomNativeTheme && backgroundStyle == OrbisBackgroundStyle.PAPER) {
        listOf(OrbisTheme.colors.pageTop, OrbisTheme.colors.page)
    } else when (backgroundStyle) {
        OrbisBackgroundStyle.PAPER -> if (dark) listOf(Color(0xFF252438), Color(0xFF191C30)) else listOf(Color(0xFFFBF8F0), Color(0xFFF5F2F6))
        OrbisBackgroundStyle.BLUSH -> if (dark) listOf(Color(0xFF392936), Color(0xFF232033)) else listOf(Color(0xFFF4DDD9), Color(0xFFFFF4DE))
        OrbisBackgroundStyle.STARS -> listOf(Color(0xFF4C4166), Color(0xFF15192F))
    }
    val canAnimate = rememberStarAnimationAllowed(appearance, isVisible)
    val season = LocalOrbisSeason.current
    Box(modifier) {
        if (drawBackground) {
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(gradient)))
            if (usesSeasonWallpaper(season, appearance)) OrbisSeasonWallpaper(season, dark, Modifier.fillMaxSize())
            if (appearance.backgroundEnabled && !appearance.backgroundImage.isNullOrBlank()) {
                // Bounded decode; the preset remains visible if a missing/corrupt file cannot load.
                val context = LocalContext.current
                val request = remember(context, appearance.backgroundImage) {
                    ImageRequest.Builder(context).data(appearance.backgroundImage).size(1440, 2560).build()
                }
                AsyncImage(request, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                    onSuccess = { onImageSettled?.invoke() }, onError = { onImageSettled?.invoke() })
            }
        }
        if (appearance.floatingStars) {
            val phase = if (canAnimate) animatedStarPhase() else 0f
            val starColor = if (deepSeek || hasCustomNativeTheme) OrbisTheme.colors.accent else if (dark || backgroundStyle == OrbisBackgroundStyle.STARS) Color(0xFFFFE5AD) else Color(0xFFA78A60)
            val seasonalFloatColor = if (season == OrbisSeason.NONE) starColor else orbisSeasonColors(season, dark).accent
            Canvas(Modifier.fillMaxSize()) {
                if (season != OrbisSeason.NONE) {
                    drawSeasonFloat(season, phase, seasonalFloatColor)
                    return@Canvas
                }
                repeat(23) { index ->
                    val x = (((index * 37 + 11) % 101) / 101f) * size.width
                    val initialY = ((index * 53 + 17) % 103) / 103f
                    val y = ((initialY - phase + 1f) % 1f) * size.height
                    val radius = (if (index % 5 == 0) 1.6f else .9f).dp.toPx()
                    drawCircle(starColor.copy(alpha = if (index % 5 == 0) .48f else .28f), radius, Offset(x, y))
                    if (index % 7 == 0) {
                        drawLine(starColor.copy(alpha = .35f), Offset(x - radius * 2.4f, y), Offset(x + radius * 2.4f, y), .6f.dp.toPx())
                        drawLine(starColor.copy(alpha = .35f), Offset(x, y - radius * 2.4f), Offset(x, y + radius * 2.4f), .6f.dp.toPx())
                    }
                }
            }
        }
    }
}

@Composable
private fun animatedStarPhase(): Float {
    val transition = rememberInfiniteTransition(label = "Orbis upward stars")
    val phase by transition.animateFloat(0f, 1f,
        animationSpec = infiniteRepeatable(tween(70000, easing = LinearEasing), RepeatMode.Restart), label = "upward position")
    return phase
}

@Composable
private fun rememberStarAnimationAllowed(appearance: OrbisAppearance, isVisible: Boolean): Boolean {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val powerManager = remember(context) { context.getSystemService(Context.POWER_SERVICE) as? PowerManager }
    var resumed by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    var powerSave by remember(powerManager) { mutableStateOf(powerManager?.isPowerSaveMode ?: true) }
    fun systemAnimationsEnabled(): Boolean = runCatching {
        AndroidSettings.Global.getFloat(context.contentResolver, AndroidSettings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }.getOrDefault(false)
    var animations by remember(context) { mutableStateOf(systemAnimationsEnabled()) }
    var monitoringReady by remember(context, lifecycle) { mutableStateOf(false) }
    DisposableEffect(context, lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            resumed = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            powerSave = powerManager?.isPowerSaveMode ?: true
            animations = systemAnimationsEnabled()
        }
        lifecycle.addObserver(observer)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { powerSave = powerManager?.isPowerSaveMode ?: true }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }.isSuccess
        val contentObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { animations = systemAnimationsEnabled() }
        }
        val observed = runCatching {
            context.contentResolver.registerContentObserver(AndroidSettings.Global.getUriFor(AndroidSettings.Global.ANIMATOR_DURATION_SCALE), false, contentObserver)
        }.isSuccess
        monitoringReady = registered && observed
        onDispose {
            lifecycle.removeObserver(observer)
            if (registered) context.unregisterReceiver(receiver)
            if (observed) context.contentResolver.unregisterContentObserver(contentObserver)
        }
    }
    return shouldAnimateOrbisStars(appearance, isVisible, resumed, powerSave, animations && monitoringReady)
}

private data class LocalMarketAvatarFrameChoice(
    val id: String,
    val title: String,
    val frame: ThemeAvatarFrame,
    val assets: Map<String, String>,
)

@Composable
private fun AvatarFrameAppearanceCard(
    owner: String,
    assistantName: String,
    assistantAvatar: Avatar,
    userName: String,
    userAvatar: Avatar,
) {
    val context = LocalContext.current
    val colors = OrbisTheme.colors
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val store = remember(context, owner) { openThemes(context, owner) }
    val signal by store.changes.collectAsState()
    val activeResolved = LocalAvatarFrames.current
    var themeState by remember(owner) { mutableStateOf<ThemeState?>(null) }
    var marketChoices by remember(owner) { mutableStateOf<List<LocalMarketAvatarFrameChoice>>(emptyList()) }
    var target by remember(owner) { mutableStateOf("assistant") }
    var showMarket by remember(owner) { mutableStateOf(false) }
    var marketRefreshTick by remember(owner) { mutableIntStateOf(0) }

    LaunchedEffect(owner, signal, marketRefreshTick) {
        val loaded = withContext(Dispatchers.IO) {
            val state = runCatching { store.snapshot() }.getOrNull()
            val installed = runCatching {
                val library = CreationLocalLibrary(context, owner)
                val management = CreationLocalManagement(library)
                management.installed()
                    .filter { it.installation.kind == "avatar_frame" && it.present }
                    .mapNotNull { row ->
                        val frame = runCatching {
                            management.avatarFrameDefinition(row.installation.id, row.expectedSnapshot)
                        }.getOrNull() ?: return@mapNotNull null
                        val assets = frame.asset?.let { name ->
                            store.asset(name).takeIf { it.isFile }?.let { mapOf(name to it.toURI().toString()) }
                        }.orEmpty()
                        LocalMarketAvatarFrameChoice(
                            id = row.installation.id,
                            title = row.installation.metadata.title,
                            frame = frame,
                            assets = assets,
                        )
                    }
            }.getOrDefault(emptyList())
            state to installed
        }
        themeState = loaded.first
        marketChoices = loaded.second
    }

    val standalone = themeState?.standaloneAvatarFrames
    val pending = themeState?.pendingAvatarFrames
    val effectiveAssistantFrame = standalone?.assistant ?: activeResolved.assistant
    val effectiveUserFrame = standalone?.user ?: activeResolved.user
    val resolvedAssetMap = remember(themeState, marketChoices, activeResolved.assets) {
        buildMap {
            putAll(activeResolved.assets)
            marketChoices.forEach { putAll(it.assets) }
            listOfNotNull(
                standalone?.assistant?.asset,
                standalone?.user?.asset,
                pending?.assistant?.asset,
                pending?.user?.asset,
            ).forEach { name ->
                store.asset(name).takeIf { it.isFile }?.let { put(name, it.toURI().toString()) }
            }
        }
    }

    fun applyChoice(frame: ThemeAvatarFrame?, label: String) {
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { store.setStandaloneAvatarFrame(target, frame) }
            }.onSuccess {
                toaster.show("已更新头像框：$label", type = ToastType.Success)
            }.onFailure {
                toaster.show(it.message ?: "未能应用头像框", type = ToastType.Error)
            }
        }
    }

    AppearanceCard("头像框装扮") {
        Text(
            "支持静态与动态头像框，独立佩戴或跟随主题。开启「交给 AI 自由装扮」后，AI 也可帮你定制或从市场挑选头像框。",
            style = MaterialTheme.typography.bodySmall,
            color = colors.mutedInk,
        )
        // Live side-by-side preview of AI & User avatars with active frames
        Surface(
            color = colors.page.copy(alpha = 0.72f),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, colors.border.copy(alpha = 0.7f)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(66.dp), contentAlignment = Alignment.Center) {
                        OrbisAvatarWithFrame(40.dp, effectiveAssistantFrame, resolvedAssetMap) { clipMod ->
                            Box(clipMod) { UIAvatar(name = assistantName, value = assistantAvatar, modifier = Modifier.size(40.dp)) }
                        }
                    }
                    Text(assistantName, style = MaterialTheme.typography.bodySmall, color = colors.ink, maxLines = 1)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(66.dp), contentAlignment = Alignment.Center) {
                        OrbisAvatarWithFrame(40.dp, effectiveUserFrame, resolvedAssetMap) { clipMod ->
                            Box(clipMod) { UIAvatar(name = userName, value = userAvatar, modifier = Modifier.size(40.dp)) }
                        }
                    }
                    Text(userName, style = MaterialTheme.typography.bodySmall, color = colors.ink, maxLines = 1)
                }
            }
        }

        if (pending != null) {
            Surface(
                color = colors.accent.copy(alpha = 0.12f),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
            ) {
                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("AI 建议的新头像框（待你确认）", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = colors.ink)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                        pending.assistant?.let { proposed ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(Modifier.size(58.dp), contentAlignment = Alignment.Center) {
                                    OrbisAvatarWithFrame(36.dp, proposed, resolvedAssetMap) { clipMod ->
                                        Box(clipMod) { UIAvatar(name = assistantName, value = assistantAvatar, modifier = Modifier.size(36.dp)) }
                                    }
                                }
                                Text("AI 预览", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            }
                        }
                        pending.user?.let { proposed ->
                            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(Modifier.size(58.dp), contentAlignment = Alignment.Center) {
                                    OrbisAvatarWithFrame(36.dp, proposed, resolvedAssetMap) { clipMod ->
                                        Box(clipMod) { UIAvatar(name = userName, value = userAvatar, modifier = Modifier.size(36.dp)) }
                                    }
                                }
                                Text("我的预览", style = MaterialTheme.typography.bodySmall, color = colors.mutedInk)
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                scope.launch {
                                    runCatching { withContext(Dispatchers.IO) { store.confirmPendingAvatarFrames() } }
                                        .onSuccess { toaster.show("已确认佩戴 AI 头像框", type = ToastType.Success) }
                                        .onFailure { toaster.show(it.message ?: "确认失败", type = ToastType.Error) }
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                        ) { Text("确认佩戴") }
                        TextButton(onClick = {
                            scope.launch {
                                runCatching { withContext(Dispatchers.IO) { store.dismissPendingAvatarFrames() } }
                            }
                        }) { Text("忽略") }
                    }
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("assistant" to "AI 头像", "user" to "我的头像", "both" to "双方同款").forEach { (id, label) ->
                    FilterChip(selected = target == id, onClick = { target = id }, label = { Text(label) })
                }
            }
        }

        val currentTargetFrame = when (target) {
            "user" -> standalone?.user
            "both" -> standalone?.assistant?.takeIf { it == standalone.user }
            else -> standalone?.assistant
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AvatarFrameChoiceTile(
                label = "无 / 随主题",
                selected = currentTargetFrame == null,
                frame = null,
                assets = resolvedAssetMap,
                previewAvatar = if (target == "user") userAvatar else assistantAvatar,
                previewName = if (target == "user") userName else assistantName,
                onClick = { applyChoice(null, "跟随主题") },
            )
            ORBIS_BUILTIN_AVATAR_FRAME_PRESETS.forEach { preset ->
                AvatarFrameChoiceTile(
                    label = preset.name,
                    selected = currentTargetFrame == preset.frame,
                    frame = preset.frame,
                    assets = resolvedAssetMap,
                    previewAvatar = if (target == "user") userAvatar else assistantAvatar,
                    previewName = if (target == "user") userName else assistantName,
                    onClick = { applyChoice(preset.frame, preset.name) },
                )
            }
            marketChoices.forEach { item ->
                AvatarFrameChoiceTile(
                    label = item.title,
                    selected = currentTargetFrame == item.frame,
                    frame = item.frame,
                    assets = item.assets + resolvedAssetMap,
                    previewAvatar = if (target == "user") userAvatar else assistantAvatar,
                    previewName = if (target == "user") userName else assistantName,
                    onClick = { applyChoice(item.frame, item.title) },
                )
            }
        }

        OutlinedButton(
            onClick = { showMarket = true },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(12.dp),
        ) {
            Text("去 Orbis 市场逛更多头像框 ›")
        }
    }

    if (showMarket) {
        OrbisMarketPage(
            owner = owner,
            conversation = null,
            initialCategory = "avatar_frame",
            close = {
                showMarket = false
                marketRefreshTick++
            },
        )
    }
}

@Composable
private fun AvatarFrameChoiceTile(
    label: String,
    selected: Boolean,
    frame: ThemeAvatarFrame?,
    assets: Map<String, String>,
    previewAvatar: Avatar,
    previewName: String,
    onClick: () -> Unit,
) {
    val colors = OrbisTheme.colors
    Surface(
        modifier = Modifier
            .width(84.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        color = if (selected) colors.accent.copy(alpha = 0.14f) else colors.page.copy(alpha = 0.65f),
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(if (selected) 1.5.dp else 1.dp, if (selected) colors.accent else colors.border),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Box(Modifier.size(54.dp), contentAlignment = Alignment.Center) {
                OrbisAvatarWithFrame(32.dp, frame, assets) { clipMod ->
                    Box(clipMod) { UIAvatar(name = previewName, value = previewAvatar, modifier = Modifier.size(32.dp)) }
                }
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodySmall,
                color = if (selected) colors.accent else colors.ink,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
            )
        }
    }
}
