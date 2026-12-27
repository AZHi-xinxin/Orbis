package me.rerere.rikkahub.ui.pages.setting

import me.rerere.rikkahub.data.model.appearanceForStyle
import me.rerere.rikkahub.data.model.withAppearanceForStyle
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle

import android.content.Context
import android.graphics.Typeface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsTopBar as LargeFlexibleTopAppBar
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkahub.ui.pages.setting.OrbisSettingsScaffold as Scaffold
import androidx.compose.material3.Slider
import com.lover.connect.ui.components.StarSwitch as Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.rikkahub.R
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.data.datastore.ChatFontFamily
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FileUtils
import me.rerere.rikkahub.ui.components.message.DEFAULT_REASONING_FONT_SIZE_RATIO
import me.rerere.rikkahub.ui.components.message.MAX_REASONING_FONT_SIZE_RATIO
import me.rerere.rikkahub.ui.components.message.MIN_REASONING_FONT_SIZE_RATIO
import me.rerere.rikkahub.ui.components.message.computeReasoningTypography
import me.rerere.rikkahub.ui.components.message.normalizeReasoningFontSizeRatio
import me.rerere.rikkahub.ui.components.message.resolveReasoningInk
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.ui.components.richtext.MarkdownBlock
import me.rerere.rikkahub.ui.components.ui.CardGroup
import me.rerere.rikkahub.ui.components.ui.Select
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme
import me.rerere.rikkahub.ui.pages.setting.components.OrbisChatTextColorEditor
import me.rerere.rikkahub.ui.pages.setting.components.OrbisChatFlowSettingsEditor
import me.rerere.rikkahub.ui.theme.CustomColors
import me.rerere.rikkahub.ui.theme.rememberChatFontFamily
import me.rerere.rikkahub.utils.plus
import org.koin.androidx.compose.koinViewModel
import java.io.File
import kotlin.math.roundToInt

@Composable
fun SettingPreferencesUIPage(vm: SettingVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val deepSeek = LocalOrbisDeepSeekStyle.current
    var displaySetting by remember(settings) { mutableStateOf(settings.displaySetting) }
    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val chatFontFamily = rememberChatFontFamily(displaySetting)
    var reasoningTranslationSettings by remember { mutableStateOf(false) }
    var showHumanPatSuffixDialog by remember { mutableStateOf(false) }

    if (reasoningTranslationSettings) {
        me.rerere.rikkahub.ui.components.message.ReasoningTranslationSettingsDialog(
            settings = settings,
            onDismiss = { reasoningTranslationSettings = false },
            onSave = { enabled, auto, tag ->
                vm.updateSettings(settings.copy(displaySetting = settings.displaySetting.copy(
                    reasoningTranslationEnabled = enabled, autoTranslateReasoning = auto, reasoningTranslationLanguage = tag)))
                reasoningTranslationSettings = false
            },
            onModel = { vm.updateSettings(settings.copy(translateModeId = it)) },
        )
    }

    fun updateDisplaySetting(setting: DisplaySetting) {
        displaySetting = setting
        vm.updateSettings(settings.copy(displaySetting = setting))
    }

    val importSuccessMsg = stringResource(R.string.setting_display_page_custom_font_import_success)
    val importFailedMsg = stringResource(R.string.setting_display_page_custom_font_import_failed)
    val fontPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    importCustomChatFontInternal(context, uri)
                }
            }.onSuccess { importedFont ->
                updateDisplaySetting(
                    displaySetting.copy(
                        chatFontFamily = ChatFontFamily.CUSTOM,
                        chatCustomFontPath = importedFont.relativePath,
                        chatCustomFontName = importedFont.displayName,
                    )
                )
                toaster.show(importSuccessMsg, type = ToastType.Success)
            }.onFailure { error ->
                toaster.show(importFailedMsg.format(error.message.orEmpty()), type = ToastType.Error)
            }
        }
    }

    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    Scaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                title = {
                    Text(stringResource(R.string.setting_page_preferences_ui))
                },
                navigationIcon = {
                    BackButton()
                },
                scrollBehavior = scrollBehavior,
                colors = CustomColors.topBarColors
            )
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = CustomColors.topBarColors.containerColor
    ) { contentPadding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding + PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text(stringResource(R.string.setting_page_message_display_settings)) },
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_user_avatar_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_user_avatar_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showUserAvatar,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showUserAvatar = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_assistant_bubble_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_assistant_bubble_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showAssistantBubble,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showAssistantBubble = it))
                                }
                            )
                        },
                    )
                    if (BuildConfig.ORBIS_ENABLED) item(
                        headlineContent = { Text("聊天文字颜色与亮度") },
                        supportingContent = {
                            OrbisChatTextColorEditor(
                                color = displaySetting.appearanceForStyle(deepSeek).chatTextColor,
                                defaultColor = OrbisTheme.colors.ink,
                                onColorChange = { color ->
                                    displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                        it.copy(chatTextColor = color)
                                    }
                                    vm.setChatTextColor(color, deepSeek) {
                                        toaster.show("文字颜色保存失败，请重新设置。", type = ToastType.Error)
                                    }
                                },
                            )
                        },
                    )
                    if (BuildConfig.ORBIS_ENABLED) item(
                        headlineContent = { Text("思考链文字颜色与深浅") },
                        supportingContent = {
                            val currentAppearance = displaySetting.appearanceForStyle(deepSeek).normalized()
                            val proseColor = currentAppearance.chatTextColor?.let { Color(it) } ?: OrbisTheme.colors.ink
                            val effectiveReasoningColor = resolveReasoningInk(
                                customReasoningColor = currentAppearance.reasoningTextColor,
                                bodyInk = proseColor,
                                alpha = currentAppearance.reasoningTextAlpha,
                            )
                            var colorEditorOpen by rememberSaveable { mutableStateOf(false) }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = "深浅（不透明度）",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Slider(
                                        value = currentAppearance.reasoningTextAlpha,
                                        onValueChange = { alpha ->
                                            val clamped = alpha.coerceIn(0.35f, 1f)
                                            displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                                it.copy(reasoningTextAlpha = clamped)
                                            }
                                            vm.setReasoningTextAlpha(clamped, deepSeek) {
                                                toaster.show("思考链深浅保存失败，请重新设置。", type = ToastType.Error)
                                            }
                                        },
                                        valueRange = 0.35f..1.0f,
                                        steps = 12,
                                        modifier = Modifier.weight(1f).testTag("reasoning-text-alpha-slider"),
                                    )
                                    Text(text = "${(currentAppearance.reasoningTextAlpha * 100).roundToInt()}%")
                                }
                                Text(
                                    text = "默认随正文同色并柔和减淡至 72%，可调深浅或下方单独设色以区分正文与思考链。",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "正文示例：这是普通回复正文的颜色。",
                                        color = proseColor,
                                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = chatFontFamily),
                                    )
                                    Text(
                                        text = "思考链示例：这是思考过程文字的颜色与深浅。",
                                        color = effectiveReasoningColor,
                                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = chatFontFamily),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(onClick = { colorEditorOpen = !colorEditorOpen }) {
                                        Text(
                                            if (colorEditorOpen) "收起思考链独立颜色"
                                            else if (currentAppearance.reasoningTextColor == null) "单独设置思考链颜色"
                                            else "调整思考链独立颜色"
                                        )
                                    }
                                    if (currentAppearance.reasoningTextColor != null ||
                                        kotlin.math.abs(currentAppearance.reasoningTextAlpha - 0.72f) > 0.01f
                                    ) {
                                        TextButton(onClick = {
                                            displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                                it.copy(reasoningTextColor = null, reasoningTextAlpha = 0.72f)
                                            }
                                            vm.resetReasoningTextStyle(deepSeek) {
                                                toaster.show("思考链文字样式重置失败，请重试。", type = ToastType.Error)
                                            }
                                        }) { Text("恢复默认") }
                                    }
                                }
                                if (colorEditorOpen) {
                                    OrbisChatTextColorEditor(
                                        color = currentAppearance.reasoningTextColor,
                                        defaultColor = proseColor,
                                        onColorChange = { color ->
                                            displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                                it.copy(reasoningTextColor = color)
                                            }
                                            vm.setReasoningTextColor(color, deepSeek) {
                                                toaster.show("思考链颜色保存失败，请重新设置。", type = ToastType.Error)
                                            }
                                        },
                                        defaultLabel = "随正文同色",
                                        resetLabel = "恢复随正文",
                                        tagPrefix = "reasoning-text-color",
                                        lightnessDescription = "思考链字体亮度",
                                        previewAlpha = currentAppearance.reasoningTextAlpha,
                                    )
                                }
                            }
                        },
                    )
                    if (BuildConfig.ORBIS_ENABLED) item(
                        headlineContent = { Text("语音条转文字字号、颜色与轻底卡") },
                        supportingContent = {
                            val currentAppearance = displaySetting.appearanceForStyle(deepSeek).normalized()
                            val colors = OrbisTheme.colors
                            val spec = me.rerere.rikkahub.ui.components.message.resolveVoiceTranscriptPresentation(
                                appearance = currentAppearance,
                                voiceBubble = null,
                                proseBubble = null,
                                panelColor = colors.panel,
                                pageColor = colors.page,
                                fallbackInk = colors.ink,
                                overWallpaper = false,
                            )
                            var voiceColorEditorOpen by rememberSaveable { mutableStateOf(false) }
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = "转文字字号",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Slider(
                                        value = currentAppearance.voiceTranscriptFontSizeRatio,
                                        onValueChange = { ratio ->
                                            val clamped = me.rerere.rikkahub.data.model.normalizeVoiceTranscriptFontSizeRatio(ratio)
                                            displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                                it.copy(voiceTranscriptFontSizeRatio = clamped)
                                            }
                                            vm.setVoiceTranscriptFontSizeRatio(clamped, deepSeek) {
                                                toaster.show("语音转文字字号保存失败，请重新设置。", type = ToastType.Error)
                                            }
                                        },
                                        valueRange = me.rerere.rikkahub.data.model.MIN_VOICE_TRANSCRIPT_FONT_SIZE_RATIO..me.rerere.rikkahub.data.model.MAX_VOICE_TRANSCRIPT_FONT_SIZE_RATIO,
                                        steps = 13,
                                        modifier = Modifier.weight(1f).testTag("voice-transcript-font-size-slider"),
                                    )
                                    Text(text = "${(currentAppearance.voiceTranscriptFontSizeRatio * 100).roundToInt()}%")
                                }
                                Text(
                                    text = "单独调节语音条转文字大小（70%–140%），长语音不占屏且不影响普通聊天正文。",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = "轻底卡不透明度",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    Slider(
                                        value = currentAppearance.voiceTranscriptCardOpacity,
                                        onValueChange = { opacity ->
                                            val clamped = opacity.coerceIn(0f, 1f)
                                            displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                                it.copy(voiceTranscriptCardOpacity = clamped)
                                            }
                                            vm.setVoiceTranscriptCardOpacity(clamped, deepSeek) {
                                                toaster.show("语音转文字底卡保存失败，请重新设置。", type = ToastType.Error)
                                            }
                                        },
                                        valueRange = 0f..1f,
                                        steps = 19,
                                        modifier = Modifier.weight(1f).testTag("voice-transcript-card-opacity-slider"),
                                    )
                                    Text(text = "${(currentAppearance.voiceTranscriptCardOpacity * 100).roundToInt()}%")
                                }
                                Text(
                                    text = "0% 为裸字显示；调高后给语音转文字加一层柔和轻底卡并自动校验对比度，防止撞壁纸看不清。",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    TextButton(onClick = { voiceColorEditorOpen = !voiceColorEditorOpen }) {
                                        Text(
                                            if (voiceColorEditorOpen) "收起转文字独立颜色"
                                            else if (currentAppearance.voiceTranscriptTextColor == null) "单独设置转文字颜色"
                                            else "调整转文字独立颜色",
                                        )
                                    }
                                    if (currentAppearance.voiceTranscriptTextColor != null ||
                                        currentAppearance.voiceTranscriptCardOpacity > 0.01f ||
                                        kotlin.math.abs(currentAppearance.voiceTranscriptFontSizeRatio - me.rerere.rikkahub.data.model.DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO) > 0.01f
                                    ) {
                                        TextButton(onClick = {
                                            displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                                it.copy(
                                                    voiceTranscriptTextColor = null,
                                                    voiceTranscriptCardOpacity = 0f,
                                                    voiceTranscriptFontSizeRatio = me.rerere.rikkahub.data.model.DEFAULT_VOICE_TRANSCRIPT_FONT_SIZE_RATIO,
                                                )
                                            }
                                            vm.resetVoiceTranscriptStyle(deepSeek) {
                                                toaster.show("语音转文字样式重置失败，请重试。", type = ToastType.Error)
                                            }
                                        }) { Text("恢复默认") }
                                    }
                                }
                                if (voiceColorEditorOpen) {
                                    OrbisChatTextColorEditor(
                                        color = currentAppearance.voiceTranscriptTextColor,
                                        defaultColor = spec.textColor,
                                        onColorChange = { color ->
                                            displaySetting = displaySetting.withAppearanceForStyle(deepSeek) {
                                                it.copy(voiceTranscriptTextColor = color)
                                            }
                                            vm.setVoiceTranscriptTextColor(color, deepSeek) {
                                                toaster.show("语音转文字颜色保存失败，请重新设置。", type = ToastType.Error)
                                            }
                                        },
                                        defaultLabel = "自动对比度",
                                        resetLabel = "恢复自动",
                                        tagPrefix = "voice-transcript-color",
                                        lightnessDescription = "语音转文字颜色亮度",
                                    )
                                }
                            }
                        },
                    )
                    if (!BuildConfig.ORBIS_ENABLED) item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_bubble_opacity_title)) },
                        supportingContent = {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Slider(
                                    value = displaySetting.bubbleOpacity,
                                    onValueChange = {
                                        updateDisplaySetting(displaySetting.copy(bubbleOpacity = it))
                                    },
                                    valueRange = 0.1f..1.0f,
                                    steps = 8,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(text = "${(displaySetting.bubbleOpacity * 100).roundToInt()}%")
                            }
                        }
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chat_list_model_icon_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_chat_list_model_icon_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showModelIcon,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showModelIcon = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_model_name_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_model_name_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showModelName,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showModelName = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("拍一拍与聊天全屏特效") },
                        supportingContent = { Text("控制拍一拍及普通聊天消息触发的全屏动画特效；点击屏幕任意处可提前结束。系统开启减少动画时自动降级为静态图标。") },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.orbisPatEffectsEnabled,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(orbisPatEffectsEnabled = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("我的被拍后缀") },
                        supportingContent = {
                            Text(
                                displaySetting.orbisHumanPatSuffix.trim().ifEmpty { "未设置 · 双击头像可拍一拍，长按可附带一句话" }
                            )
                        },
                        trailingContent = {
                            androidx.compose.material3.TextButton(onClick = { showHumanPatSuffixDialog = true }) { Text("设置") }
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_datetime_in_message_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_datetime_in_message_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showDateTimeInMessage,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showDateTimeInMessage = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("消息用量记录") },
                        supportingContent = { Text("显示中文用量摘要，点开可看解释。关闭只隐藏摘要与用时，不删记录、不改变模型请求；可随时重新开启。") },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showTokenUsage,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showTokenUsage = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_thinking_content_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_thinking_content_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showThinkingContent,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showThinkingContent = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_auto_collapse_thinking_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_auto_collapse_thinking_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.autoCloseThinking,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(autoCloseThinking = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text("思考翻译") },
                        supportingContent = { Text(if (!displaySetting.reasoningTranslationEnabled)
                            "已关闭 · 隐藏翻译图标并停止自动翻译"
                            else if (displaySetting.autoTranslateReasoning)
                            "展开时自动翻译为${me.rerere.rikkahub.ui.components.message.reasoningLanguageName(displaySetting.reasoningTranslationLanguage)}"
                            else "一键翻译思考摘要，也可设置默认语言和自动翻译。") },
                        trailingContent = {
                            androidx.compose.material3.TextButton(onClick = { reasoningTranslationSettings = true }) { Text("设置") }
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_enable_latex_rendering_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_enable_latex_rendering_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.enableLatexRendering,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(enableLatexRendering = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_chat_font_family_title)) },
                        supportingContent = {
                            Select(
                                options = ChatFontFamily.entries,
                                selectedOption = displaySetting.chatFontFamily,
                                onOptionSelected = { family ->
                                    if (family == ChatFontFamily.CUSTOM && displaySetting.chatCustomFontPath.isBlank()) {
                                        fontPickerLauncher.launch(CustomFontMimeTypesUI)
                                    } else {
                                        updateDisplaySetting(displaySetting.copy(chatFontFamily = family))
                                    }
                                },
                                modifier = Modifier
                                    .padding(top = 4.dp)
                                    .fillMaxWidth(),
                                optionToString = { it.labelUI() },
                                optionLeading = { family ->
                                    Text(
                                        text = "Aa",
                                        fontFamily = family.toFontFamilyUI(chatFontFamily),
                                    )
                                }
                            )
                        }
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_custom_font_title)) },
                        supportingContent = {
                            Text(
                                if (displaySetting.chatCustomFontName.isNotBlank()) {
                                    displaySetting.chatCustomFontName
                                } else {
                                    stringResource(R.string.setting_display_page_custom_font_not_imported)
                                }
                            )
                        },
                        trailingContent = {
                            Row {
                                IconButton(
                                    onClick = { fontPickerLauncher.launch(CustomFontMimeTypesUI) }
                                ) {
                                    Icon(
                                        HugeIcons.FileImport,
                                        contentDescription = stringResource(
                                            R.string.setting_display_page_custom_font_import
                                        )
                                    )
                                }
                                if (displaySetting.chatCustomFontPath.isNotBlank()) {
                                    IconButton(
                                        onClick = {
                                            deleteCustomChatFontInternal(context, displaySetting.chatCustomFontPath)
                                            updateDisplaySetting(
                                                displaySetting.copy(
                                                    chatFontFamily = ChatFontFamily.DEFAULT,
                                                    chatCustomFontPath = "",
                                                    chatCustomFontName = "",
                                                )
                                            )
                                        }
                                    ) {
                                        Icon(
                                            HugeIcons.Delete02,
                                            contentDescription = stringResource(
                                                R.string.setting_display_page_custom_font_remove
                                            )
                                        )
                                    }
                                }
                            }
                        }
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_font_size_title)) },
                        supportingContent = {
                            Column {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Slider(
                                        value = displaySetting.fontSizeRatio,
                                        onValueChange = {
                                            updateDisplaySetting(displaySetting.copy(fontSizeRatio = it))
                                        },
                                        valueRange = 0.5f..2f,
                                        steps = 11,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(text = "${(displaySetting.fontSizeRatio * 100).toInt()}%")
                                }
                                MarkdownBlock(
                                    content = stringResource(R.string.setting_display_page_font_size_preview),
                                    style = LocalTextStyle.current.copy(
                                        fontSize = LocalTextStyle.current.fontSize * displaySetting.fontSizeRatio,
                                        lineHeight = LocalTextStyle.current.lineHeight * displaySetting.fontSizeRatio,
                                        fontFamily = chatFontFamily
                                    )
                                )
                            }
                        }
                    )
                    if (BuildConfig.ORBIS_ENABLED) item(
                        headlineContent = { Text("思考链字号比例（相对正文）") },
                        supportingContent = {
                            val reasoningRatio = normalizeReasoningFontSizeRatio(displaySetting.reasoningFontSizeRatio)
                            val bodyPreviewSp = 14f * displaySetting.fontSizeRatio
                            val reasoningSpec = computeReasoningTypography(bodyPreviewSp, reasoningRatio)
                            val currentAppearance = displaySetting.appearanceForStyle(deepSeek).normalized()
                            val proseColor = currentAppearance.chatTextColor?.let { Color(it) } ?: OrbisTheme.colors.ink
                            val reasoningColor = resolveReasoningInk(
                                customReasoningColor = currentAppearance.reasoningTextColor,
                                bodyInk = proseColor,
                                alpha = currentAppearance.reasoningTextAlpha,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Slider(
                                        value = reasoningRatio,
                                        onValueChange = {
                                            updateDisplaySetting(
                                                displaySetting.copy(
                                                    reasoningFontSizeRatio = normalizeReasoningFontSizeRatio(it)
                                                )
                                            )
                                        },
                                        valueRange = MIN_REASONING_FONT_SIZE_RATIO..MAX_REASONING_FONT_SIZE_RATIO,
                                        steps = 11,
                                        modifier = Modifier.weight(1f).testTag("reasoning-font-size-slider"),
                                    )
                                    Text(text = "${(reasoningRatio * 100).roundToInt()}%")
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "按正文字号等比缩放（默认 85%），调小正文时思考链同步缩小，不再反超正文。",
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (kotlin.math.abs(reasoningRatio - DEFAULT_REASONING_FONT_SIZE_RATIO) > 0.01f) {
                                        TextButton(onClick = {
                                            updateDisplaySetting(
                                                displaySetting.copy(reasoningFontSizeRatio = DEFAULT_REASONING_FONT_SIZE_RATIO)
                                            )
                                        }) { Text("恢复85%") }
                                    }
                                }
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "正文预览：今天天气不错，我们继续聊吧。",
                                        color = proseColor,
                                        style = LocalTextStyle.current.copy(
                                            fontSize = bodyPreviewSp.sp,
                                            lineHeight = (bodyPreviewSp * 1.6f).sp,
                                            fontFamily = chatFontFamily,
                                        ),
                                    )
                                    Text(
                                        text = "思考链预览：先整理一下上下文再组织回复……",
                                        color = reasoningColor,
                                        style = LocalTextStyle.current.copy(
                                            fontSize = reasoningSpec.bodySp.sp,
                                            lineHeight = reasoningSpec.bodyLineHeightSp.sp,
                                            fontFamily = chatFontFamily,
                                        ),
                                    )
                                }
                            }
                        }
                    )
                }
            }

            if (BuildConfig.ORBIS_ENABLED) item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text("对话流与动作显示") },
                ) {
                    item(
                        headlineContent = { Text("聊天布局") },
                        supportingContent = {
                            OrbisChatFlowSettingsEditor(
                                value = displaySetting.orbisAppearance.chatFlow,
                                onChange = { chatFlow ->
                                    displaySetting = displaySetting.copy(
                                        orbisAppearance = displaySetting.orbisAppearance.copy(chatFlow = chatFlow),
                                    )
                                    vm.setChatFlow(chatFlow) {
                                        toaster.show("聊天布局保存失败，请重新设置。", type = ToastType.Error)
                                    }
                                },
                            )
                        },
                    )
                }
            }

            item {
                CardGroup(
                    modifier = Modifier.padding(horizontal = 8.dp),
                    title = { Text(stringResource(R.string.setting_page_code_display_settings)) },
                ) {
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_wrap_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_wrap_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.codeBlockAutoWrap,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(codeBlockAutoWrap = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_collapse_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_code_block_auto_collapse_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.codeBlockAutoCollapse,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(codeBlockAutoCollapse = it))
                                }
                            )
                        },
                    )
                    item(
                        headlineContent = { Text(stringResource(R.string.setting_display_page_show_line_numbers_title)) },
                        supportingContent = { Text(stringResource(R.string.setting_display_page_show_line_numbers_desc)) },
                        trailingContent = {
                            Switch(
                                checked = displaySetting.showLineNumbers,
                                onCheckedChange = {
                                    updateDisplaySetting(displaySetting.copy(showLineNumbers = it))
                                }
                            )
                        },
                    )
                }
            }
        }
    }

    if (showHumanPatSuffixDialog) {
        var suffixDraft by remember(displaySetting.orbisHumanPatSuffix) {
            mutableStateOf(displaySetting.orbisHumanPatSuffix)
        }
        var suffixError by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { showHumanPatSuffixDialog = false },
            title = { Text("设置我的被拍后缀") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "当对方或你自己拍一拍你时，会自动接在后面，例如填写「的头」会显示为「拍了拍你的头」。留空表示清除，最多 30 字。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = suffixDraft,
                        onValueChange = {
                            suffixDraft = it.replace("\n", "").replace("\r", "").take(30)
                            suffixError = null
                        },
                        singleLine = true,
                        placeholder = { Text("例如：的头") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    suffixError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                androidx.compose.material3.TextButton(
                    onClick = {
                        val cleaned = suffixDraft.trim()
                        if (cleaned.length > 30) {
                            suffixError = "最多 30 个字符。"
                        } else {
                            updateDisplaySetting(displaySetting.copy(orbisHumanPatSuffix = cleaned))
                            showHumanPatSuffixDialog = false
                        }
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { showHumanPatSuffixDialog = false }) { Text("取消") }
            },
        )
    }
}

private val CustomFontMimeTypesUI = arrayOf(
    "font/*",
    "application/x-font-ttf",
    "application/x-font-otf",
    "application/vnd.ms-opentype",
    "application/octet-stream",
    "*/*",
)

private val CustomFontExtensionsUI = setOf("ttf", "otf", "ttc")

private data class ImportedChatFontUI(
    val relativePath: String,
    val displayName: String,
)

@Composable
private fun ChatFontFamily.labelUI(): String = when (this) {
    ChatFontFamily.DEFAULT -> stringResource(R.string.setting_display_page_chat_font_family_default)
    ChatFontFamily.SERIF -> stringResource(R.string.setting_display_page_chat_font_family_serif)
    ChatFontFamily.MONOSPACE -> stringResource(R.string.setting_display_page_chat_font_family_monospace)
    ChatFontFamily.CUSTOM -> stringResource(R.string.setting_display_page_chat_font_family_custom)
}

private fun ChatFontFamily.toFontFamilyUI(customFontFamily: FontFamily): FontFamily = when (this) {
    ChatFontFamily.DEFAULT -> FontFamily.Default
    ChatFontFamily.SERIF -> FontFamily.Serif
    ChatFontFamily.MONOSPACE -> FontFamily.Monospace
    ChatFontFamily.CUSTOM -> customFontFamily
}

private fun importCustomChatFontInternal(context: Context, uri: Uri): ImportedChatFontUI {
    val displayName = FileUtils.getFileNameFromUri(context, uri)?.takeIf { it.isNotBlank() } ?: "custom_font"
    val extension = displayName.substringAfterLast('.', "")
        .lowercase()
        .takeIf { it in CustomFontExtensionsUI }
        ?: "ttf"
    val fontDir = File(context.filesDir, FileFolders.FONTS).apply { mkdirs() }
    val targetFile = File(fontDir, "chat_font.${System.currentTimeMillis()}.$extension")
    val tempFile = File(fontDir, "chat_font_import.tmp")

    try {
        tempFile.delete()
        context.contentResolver.openInputStream(uri)?.use { input ->
            tempFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: error("Unable to open selected font")

        runCatching {
            Typeface.createFromFile(tempFile)
        }.onFailure { error ->
            throw IllegalArgumentException(error.message ?: "Invalid font file", error)
        }

        replaceCustomChatFontInternal(fontDir, tempFile, targetFile)
    } catch (error: Throwable) {
        tempFile.delete()
        throw error
    }

    val relativePath = FileUtils.getRelativePathInFilesDir(context.filesDir, targetFile)
        ?: "${FileFolders.FONTS}/${targetFile.name}"
    return ImportedChatFontUI(relativePath = relativePath, displayName = displayName)
}

private fun replaceCustomChatFontInternal(fontDir: File, tempFile: File, targetFile: File) {
    val existingFiles = fontDir.listFiles { file ->
        file.isFile && file.name.startsWith("chat_font.") && file != tempFile
    }?.toList().orEmpty()
    val backups = existingFiles.map { file ->
        file to File(fontDir, "previous_${file.name}").also { it.delete() }
    }

    try {
        backups.forEach { (file, backup) ->
            check(file.renameTo(backup)) { "Unable to prepare existing font for replacement" }
        }
        check(tempFile.renameTo(targetFile)) { "Unable to save selected font" }
        backups.forEach { (_, backup) -> backup.delete() }
    } catch (error: Throwable) {
        tempFile.delete()
        backups.forEach { (file, backup) ->
            if (!file.exists() && backup.exists()) {
                backup.renameTo(file)
            }
        }
        throw error
    }
}

private fun deleteCustomChatFontInternal(context: Context, relativePath: String) {
    val filesDir = runCatching { context.filesDir.canonicalFile }.getOrNull() ?: return
    val fontFile = runCatching { File(filesDir, relativePath).canonicalFile }.getOrNull() ?: return
    if (fontFile.path.startsWith("${filesDir.path}${File.separator}")) {
        fontFile.delete()
    }
}
