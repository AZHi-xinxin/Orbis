package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.model.withAssistantAudioAnalysis
import me.rerere.rikkahub.data.model.withAssistantCallAudioAnalysis
import me.rerere.rikkahub.data.model.withAssistantAudioSpeakerName
import me.rerere.rikkahub.data.model.withAssistantAudioSpeakerNameEnabled
import me.rerere.rikkahub.data.orbis.audioanalysis.effectiveAudioSpeakerName
import me.rerere.rikkahub.data.orbis.audioanalysis.hasSupportedAudioAnalysisModel
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.theme.CustomColors
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

@Composable
internal fun OrbisAudioAnalysisAssistantSetting(ownerId: Uuid, settings: Settings) {
    val store = koinInject<SettingsStore>()
    val navigator = LocalNavController.current
    val scope = rememberCoroutineScope()
    var saving by remember(ownerId) { mutableStateOf(false) }
    var error by remember(ownerId) { mutableStateOf<String?>(null) }
    val assistant = settings.assistants.firstOrNull { it.id == ownerId }
    var nameDraft by remember(ownerId, assistant?.orbisAudioSpeakerName) {
        mutableStateOf(assistant?.orbisAudioSpeakerName.orEmpty())
    }
    fun save(transform: (Settings) -> Settings) {
        saving = true
        scope.launch {
            try {
                withContext(NonCancellable) { check(store.update(transform)) }
                error = null
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { error = "尚未确认保存成功，请重试；其他 AI 配置未改动。" }
            finally { saving = false }
        }
    }
    OrbisAudioAnalysisSettingContent(
        enabled = assistant?.orbisAudioAnalysisEnabled == true,
        available = hasSupportedAudioAnalysisModel(settings),
        modelName = settings.findModelById(settings.orbisAudioAnalysisModelId)?.displayName,
        editable = !settings.init && assistant != null && !saving,
        error = error,
        onChange = { enabled ->
            val capturedOwner = ownerId
            save { it.withAssistantAudioAnalysis(capturedOwner, enabled) }
        },
        speakerNameEnabled = assistant?.orbisAudioSpeakerNameEnabled == true,
        speakerName = nameDraft,
        savedSpeakerName = assistant?.orbisAudioSpeakerName.orEmpty(),
        effectiveSpeakerName = assistant?.let(::effectiveAudioSpeakerName) ?: "说话者",
        onSpeakerNameEnabled = { enabled ->
            val capturedOwner = ownerId
            save { it.withAssistantAudioSpeakerNameEnabled(capturedOwner, enabled) }
        },
        onSpeakerNameChange = { nameDraft = it },
        onSaveSpeakerName = {
            val capturedOwner = ownerId
            val capturedName = nameDraft
            save { it.withAssistantAudioSpeakerName(capturedOwner, capturedName) }
        },
        onChooseModel = { navigator.navigate(Screen.SettingModels) },
        callEnabled = assistant?.orbisCallAudioAnalysisEnabled == true,
        onCallChange = { enabled ->
            val capturedOwner = ownerId
            save { it.withAssistantCallAudioAnalysis(capturedOwner, enabled) }
        },
    )
}

@Composable
internal fun OrbisAudioAnalysisSettingContent(enabled: Boolean, available: Boolean, modelName: String?,
    editable: Boolean, error: String?, onChange: (Boolean) -> Unit,
    speakerNameEnabled: Boolean, speakerName: String, savedSpeakerName: String,
    effectiveSpeakerName: String, onSpeakerNameEnabled: (Boolean) -> Unit,
    onSpeakerNameChange: (String) -> Unit, onSaveSpeakerName: () -> Unit,
    onChooseModel: () -> Unit, callEnabled: Boolean = true, onCallChange: (Boolean) -> Unit = {}) {
    Card(colors = CustomColors.cardColorsOnSurfaceContainer, modifier = Modifier.testTag("audio-analysis-settings")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("原声分析", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(checked = enabled, onCheckedChange = onChange, enabled = editable,
                    modifier = Modifier.testTag("audio-analysis-switch").semantics { contentDescription = "原声分析" })
            }
            Text("仅此 AI · 新发送的语音条和音频附件自动分析一次，通话可在下方单独关闭。原音频交给所选模型，补充声音观察；不带聊天或 ST 人格。失败仍保留原文。",
                style = MaterialTheme.typography.bodySmall)
            Text(if (available) "分析模型：${modelName ?: "已配置"}"
                else "未配置可用的原声模型，暂不分析。", style = MaterialTheme.typography.bodyMedium)
            Text("更换模型或开关不重跑旧音频；不会改变聊天、识别和朗读模型。",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onChooseModel) { Text("选择原声分析模型") }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("通话原声分析", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(checked = callEnabled, onCheckedChange = onCallChange,
                    enabled = editable && enabled, modifier = Modifier.testTag("call-audio-analysis-switch")
                        .semantics { contentDescription = "通话原声分析" })
            }
            Text("原声总开关开启时，使用同一模型为通话补充简短声音线索。关闭这一项不影响语音条和音频附件；已有观察不重跑。",
                style = MaterialTheme.typography.bodySmall)
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("自定义说话者称呼", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(checked = speakerNameEnabled, onCheckedChange = onSpeakerNameEnabled,
                    enabled = editable, modifier = Modifier.testTag("audio-speaker-name-switch")
                        .semantics { contentDescription = "自定义说话者称呼" })
            }
            Text("仅此 AI。关闭或留空时使用“说话者”；称呼只是标签，不识别身份，也不改转写。",
                style = MaterialTheme.typography.bodySmall)
            if (speakerNameEnabled) {
                val tooLong = speakerName.trim().length > 40
                OutlinedTextField(value = speakerName, onValueChange = onSpeakerNameChange,
                    enabled = editable, singleLine = true, label = { Text("称呼，例如：昕昕") },
                    isError = tooLong,
                    supportingText = { Text(if (tooLong) "称呼最多 40 个字符" else "保存后用于之后的新音频") },
                    modifier = Modifier.fillMaxWidth().testTag("audio-speaker-name-input"))
                TextButton(onClick = onSaveSpeakerName,
                    enabled = editable && !tooLong && speakerName.trim() != savedSpeakerName,
                    modifier = Modifier.testTag("audio-speaker-name-save")) { Text("保存称呼") }
            }
            Text("当前使用：$effectiveSpeakerName", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
