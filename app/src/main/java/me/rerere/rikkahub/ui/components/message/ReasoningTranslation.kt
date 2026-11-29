package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.ModelType
import me.rerere.rikkahub.data.ai.ReasoningTranslationStore
import me.rerere.rikkahub.data.ai.reasoningTranslationFailureMessage
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.ui.components.ai.ModelSelector
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Translate
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalOrbisChatTextColor
import org.koin.core.context.GlobalContext
import java.util.Locale

internal fun reasoningLanguageName(tag: String): String =
    Locale.forLanguageTag(tag).getDisplayName(Locale.SIMPLIFIED_CHINESE).ifBlank { tag }

internal data class ReasoningTranslationState(
    val visible: Boolean,
    val ready: Boolean,
    val busy: Boolean,
    val translated: Boolean,
    val label: String,
    val text: String,
    val error: String?,
    val onClick: () -> Unit,
)

/** Only an expanded, finished card can start a request. Disabling cancels pending work. */
@Composable
internal fun rememberReasoningTranslationState(
    source: String,
    complete: Boolean,
    expanded: Boolean,
    owner: String? = null,
): ReasoningTranslationState {
    val settings = LocalSettings.current
    val language = settings.displaySetting.reasoningTranslationLanguage
    val enabled = settings.displaySetting.reasoningTranslationEnabled
    val modelReady = settings.providers.findModelById(settings.translateModeId) != null
    var translated by remember(source, language, settings.translateModeId, settings.translatePrompt,
        settings.translateThinkingBudget, enabled) { mutableStateOf<String?>(null) }
    var showOriginal by remember(source, language, enabled) { mutableStateOf(false) }
    var busy by remember(source, language, enabled) { mutableStateOf(false) }
    var error by remember(source, language, enabled) { mutableStateOf<String?>(null) }
    var request by remember(source, language, enabled) { mutableIntStateOf(0) }

    LaunchedEffect(source, complete, expanded, enabled, language, settings.translateModeId, settings.translatePrompt,
        settings.translateThinkingBudget, settings.displaySetting.autoTranslateReasoning, request) {
        if (!enabled || !expanded || !complete || source.isBlank() || translated != null ||
            (!settings.displaySetting.autoTranslateReasoning && request == 0)) return@LaunchedEffect
        if (!modelReady) {
            error = "请到系统设置 → 聊天偏好 → 思考翻译，选择翻译模型。"
            return@LaunchedEffect
        }
        busy = true
        error = null
        try {
            val store = GlobalContext.get().get<ReasoningTranslationStore>()
            val boundary = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.getIfInitialized()
            translated = kotlinx.coroutines.withContext(
                owner?.let { boundary?.requestContext(it) } ?: kotlin.coroutines.EmptyCoroutineContext
            ) { store.get(settings, source, language) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = reasoningTranslationFailureMessage(failure)
        } finally { busy = false }
    }

    return ReasoningTranslationState(
        visible = enabled && source.isNotBlank(), ready = complete && !busy, busy = busy,
        translated = enabled && translated != null && !showOriginal,
        label = when {
            busy -> "翻译中"
            !complete -> "思考结束后可翻译"
            translated != null && !showOriginal -> "查看原文"
            translated != null -> "查看译文"
            error != null -> "重试翻译"
            else -> "翻译为${reasoningLanguageName(language)}"
        },
        text = if (!enabled || showOriginal) source else translated ?: source,
        error = error.takeIf { enabled },
        onClick = {
            if (enabled && complete && !busy) {
                if (translated != null) showOriginal = !showOriginal
                else { showOriginal = false; request++ }
            }
        },
    )
}

/** Small visible glyph, with a full touch target and a descriptive accessibility label. */
@Composable
internal fun ReasoningTranslationAction(state: ReasoningTranslationState, onExpand: () -> Unit = {}) {
    if (!state.visible) return
    val ink = LocalOrbisChatTextColor.current ?: MaterialTheme.colorScheme.primary
    IconButton(onClick = { onExpand(); state.onClick() }, enabled = state.ready,
        modifier = Modifier.size(40.dp)) {
        if (state.busy) CircularProgressIndicator(Modifier.size(16.dp).semantics { contentDescription = state.label }, color = ink, strokeWidth = 1.5.dp)
        else Icon(HugeIcons.Translate, contentDescription = state.label, modifier = Modifier.size(18.dp),
            tint = ink.copy(alpha = if (!state.ready) .38f else if (state.translated) 1f else .7f))
    }
}

@Composable
internal fun ReasoningTranslationContent(state: ReasoningTranslationState, render: @Composable (String) -> Unit) {
    Column {
        state.error?.let { Text(it, style = MaterialTheme.typography.bodySmall,
            color = LocalOrbisChatTextColor.current ?: MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(bottom = 8.dp)) }
        render(state.text)
    }
}

@Composable
fun ReasoningTranslationSettingsDialog(
    settings: Settings,
    onDismiss: () -> Unit,
    onSave: (Boolean, Boolean, String) -> Unit,
    onModel: (kotlin.uuid.Uuid) -> Unit,
) {
    var enabled by remember { mutableStateOf(settings.displaySetting.reasoningTranslationEnabled) }
    var automatic by remember { mutableStateOf(settings.displaySetting.autoTranslateReasoning) }
    var language by remember { mutableStateOf(settings.displaySetting.reasoningTranslationLanguage) }
    var chooseLanguage by remember { mutableStateOf(false) }
    val languages = remember {
        (listOf("zh-CN", "zh-TW", "en", "ja", "ko", "fr", "de", "es", "it", "ru", "pt", "ar") +
            Locale.getAvailableLocales().map { it.language }.filter { it.isNotBlank() }.sorted())
            .distinct()
    }
    AlertDialog(onDismissRequest = onDismiss,
        title = { Text("思考翻译") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用思考翻译", Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                Text("关闭后隐藏翻译图标并停止自动翻译，只显示原文。开启后，点击思考标题旁的小图标翻译，再点可切换原文。",
                    style = MaterialTheme.typography.bodySmall)
                Text("只翻译已完成的思考文本。使用下方翻译模型，会产生该模型的用量。")
                Box {
                    OutlinedButton(enabled = enabled, onClick = { chooseLanguage = true }) { Text("目标语言：${reasoningLanguageName(language)}") }
                    DropdownMenu(expanded = chooseLanguage, onDismissRequest = { chooseLanguage = false },
                        modifier = Modifier.heightIn(max = 320.dp)) {
                        languages.forEach { tag ->
                            DropdownMenuItem(text = { Text(reasoningLanguageName(tag)) }, onClick = {
                                language = tag; chooseLanguage = false
                            })
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("展开时自动翻译", Modifier.weight(1f))
                    Switch(checked = automatic, enabled = enabled, onCheckedChange = { automatic = it })
                }
                Text("开启后，展开思考摘要就默认显示所选语言。已完成的译文会在本机缓存。",
                    style = MaterialTheme.typography.bodySmall)
                Text("翻译模型（与正文翻译共用）", style = MaterialTheme.typography.labelLarge)
                ModelSelector(modelId = settings.translateModeId, providers = settings.providers,
                    type = ModelType.CHAT, onSelect = { onModel(it.id) })
            }
        },
        confirmButton = { TextButton(onClick = { onSave(enabled, automatic, language) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
