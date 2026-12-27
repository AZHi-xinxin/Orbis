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
import me.rerere.rikkahub.data.model.canUseCallNativeAudio
import me.rerere.rikkahub.data.model.canUseVideoCallBurstFrames
import me.rerere.rikkahub.data.model.withAssistantAudioAnalysis
import me.rerere.rikkahub.data.model.withAssistantCallAudioAnalysis
import me.rerere.rikkahub.data.model.withAssistantCallNativeAudio
import me.rerere.rikkahub.data.model.withAssistantAudioSpeakerName
import me.rerere.rikkahub.data.model.withAssistantAudioSpeakerNameEnabled
import me.rerere.rikkahub.data.model.withAssistantNativeAudioInput
import me.rerere.rikkahub.data.model.withAssistantVideoCallBurstFrames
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
    val chatModel = settings.findModelById(assistant?.chatModelId ?: settings.chatModelId)
    val chatModelProvider = chatModel?.let { cm ->
        settings.providers.firstOrNull { provider -> provider.models.any { it.id == cm.id } }
    }
    val effectiveChatProvider = chatModel?.providerOverwrite ?: chatModelProvider
    val canCallNative = assistant?.canUseCallNativeAudio(chatModel, effectiveChatProvider) == true
    val canVideoBurst = assistant?.canUseVideoCallBurstFrames(chatModel, effectiveChatProvider) == true
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OrbisNativeAudioInputSettingCard(
            enabled = assistant?.orbisNativeAudioInputEnabled == true,
            modelSupportsAudio = chatModel?.supportsAudioInput == true,
            chatModelName = chatModel?.displayName,
            editable = !settings.init && assistant != null && !saving,
            onChange = { enabled ->
                val capturedOwner = ownerId
                save { it.withAssistantNativeAudioInput(capturedOwner, enabled) }
            },
            onOpenModelSetting = {
                val targetProvider = chatModelProvider
                if (targetProvider != null) {
                    navigator.navigate(Screen.SettingProviderDetail(targetProvider.id.toString(), showModels = true))
                } else {
                    navigator.navigate(Screen.SettingProvider)
                }
            },
            showCallNativeAudioToggle = canCallNative || assistant?.orbisCallNativeAudioEnabled == true,
            callNativeAudioEnabled = assistant?.orbisCallNativeAudioEnabled == true,
            onCallNativeAudioChange = { enabled ->
                val capturedOwner = ownerId
                save { it.withAssistantCallNativeAudio(capturedOwner, enabled) }
            },
            showVideoBurstToggle = canVideoBurst || assistant?.orbisVideoCallBurstFramesEnabled == true,
            videoBurstEnabled = assistant?.orbisVideoCallBurstFramesEnabled == true,
            onVideoBurstChange = { enabled ->
                val capturedOwner = ownerId
                save { it.withAssistantVideoCallBurstFrames(capturedOwner, enabled) }
            },
        )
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
}

@Composable
internal fun OrbisNativeAudioInputSettingCard(
    enabled: Boolean,
    modelSupportsAudio: Boolean,
    chatModelName: String?,
    editable: Boolean,
    onChange: (Boolean) -> Unit,
    onOpenModelSetting: () -> Unit,
    showCallNativeAudioToggle: Boolean = false,
    callNativeAudioEnabled: Boolean = false,
    onCallNativeAudioChange: (Boolean) -> Unit = {},
    showVideoBurstToggle: Boolean = false,
    videoBurstEnabled: Boolean = false,
    onVideoBurstChange: (Boolean) -> Unit = {},
) {
    Card(
        colors = CustomColors.cardColorsOnSurfaceContainer,
        modifier = Modifier.testTag("native-audio-input-settings"),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("主模型原生听觉直传", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Switch(
                    checked = enabled,
                    onCheckedChange = onChange,
                    enabled = editable,
                    modifier = Modifier
                        .testTag("native-audio-input-switch")
                        .semantics { contentDescription = "主模型原生听觉直传" },
                )
            }
            Text(
                "可与下方「原声分析」同时开启，切换模型时自动二选一。开启本项后，若当前连接支持直传且主模型已开启「原生音频输入」，优先直传。其他情况按「原声分析」设置处理。",
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                text = if (modelSupportsAudio) {
                    "当前主模型 ${chatModelName ?: "已选择"}（已开启原生音频输入）"
                } else {
                    "当前主模型 ${chatModelName ?: "未选择"}（未开启原生音频输入）"
                },
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "带转写的语音条同样直传原声（保留转写供记忆召回）。单轮最多直传 4 段短语音（总计 ≤ 60 秒，自动按顺序合成为一段 ≤ 1.2 MiB 的合规 MP3/WAV）。同轮工具调用可复用原声；下一轮与历史语音自动退回文字占位，超限或转换失败也按文字发送。",
                style = MaterialTheme.typography.bodySmall,
            )
            if (showCallNativeAudioToggle) {
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("通话原声直传", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(
                        checked = callNativeAudioEnabled,
                        onCheckedChange = onCallNativeAudioChange,
                        enabled = editable,
                        modifier = Modifier
                            .testTag("call-native-audio-switch")
                            .semantics { contentDescription = "通话原声直传" },
                    )
                }
                Text(
                    "语音/视频通话当轮将原声与 ASR 转写一同直传给当前听觉模型，次轮自动退回纯文字不滚雪球；通过 ST 时仅在网关确认支持原声时直传。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (showVideoBurstToggle) {
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("视频通话说话多帧连拍", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                    Switch(
                        checked = videoBurstEnabled,
                        onCheckedChange = onVideoBurstChange,
                        enabled = editable,
                        modifier = Modifier
                            .testTag("video-call-burst-switch")
                            .semantics { contentDescription = "视频通话说话多帧连拍" },
                    )
                }
                Text(
                    "说话期间轻采样并按时间顺序随当轮附带最多 4 帧画面（可与通话原声同时工作，仅当轮生效不存聊天记录）。",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            if (!modelSupportsAudio) {
                TextButton(onClick = onOpenModelSetting) {
                    Text("查看模型设置")
                }
            }
        }
    }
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
            Text("仅此 AI。聊天未使用直传时，所选模型会单独分析新发的语音条、音频附件与非直传视频的原声音轨，把声音线索补充给主模型。分析时不附聊天记录或 ST 人格。",
                style = MaterialTheme.typography.bodySmall)
            Text(if (available) "分析模型：${modelName ?: "已配置"}"
                else "未配置可用的原声模型，暂不分析。", style = MaterialTheme.typography.bodyMedium)
            Text("每段分析一次。更改设置只对新音频生效。分析失败时保留原文。",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = onChooseModel) { Text("选择原声分析模型") }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("通话原声分析", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Switch(checked = callEnabled, onCheckedChange = onCallChange,
                    enabled = editable && enabled, modifier = Modifier.testTag("call-audio-analysis-switch")
                        .semantics { contentDescription = "通话原声分析" })
            }
            Text("通话单独设置。同时开启「原声分析」和「通话原声分析」后，所选分析模型会为通话补充简短的声音线索。",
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
