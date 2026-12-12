package me.rerere.rikkahub.data.ai.tools.local

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.tts.provider.TTSManager

internal fun buildTextToSpeechTool(
    eventBus: AppEventBus,
    ttsManager: TTSManager,
    settingsStore: SettingsStore,
    speakDirectly: (suspend (String) -> Unit)? = null,
): Tool = Tool(
    name = "text_to_speech",
    description = (if (speakDirectly != null) "本次语音唤醒的朗读工具，播放完成后返回回执。提供自然可读的文字。" else """
        使用设备文字转语音引擎朗读文本，适用于朗读或语音回复。
        工具立即返回，音频在设备后台播放。
        text 填自然可读的纯文本。
    """.trimIndent().replace("\n", " ")),
    systemPrompt = { _, _ ->
        // 当前选中的 TTS provider 若硬编码了语气标记引导，则注入 system prompt（否则为空）
        settingsStore.settingsFlow.value.getSelectedTTSProvider()
            ?.let { ttsManager.getPromptGuidance(it) }
            .orEmpty()
    },
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("text", buildJsonObject {
                    put("type", "string")
                    put("description", "要朗读的文本")
                })
            },
            required = listOf("text")
        )
    },
    execute = {
        val text = it.jsonObject["text"]?.jsonPrimitive?.contentOrNull
            ?: error("请提供 text。")
        if (speakDirectly != null) speakDirectly(text) else eventBus.emit(AppEvent.Speak(text))
        val payload = buildJsonObject {
            put("success", true)
            if (speakDirectly != null) put("playback_completed", true)
        }
        listOf(UIMessagePart.Text(payload.toString()))
    }
)
