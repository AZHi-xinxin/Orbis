package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes
import me.rerere.rikkahub.data.model.ORBIS_VOICE_NOTE_MAX_TEXT_CHARS
import me.rerere.rikkahub.data.model.withVoiceNoteFinishTurn

internal fun createOrbisVoiceNoteTool(notes: OrbisVoiceNotes, address: HostUserAddress = HostUserAddress(), settings: () -> Settings) = Tool(
    name = "orbis_voice_note",
    description = "发送一条独立、可点击播放的原生语音气泡。text 为你要说的正文，1–$ORBIS_VOICE_NOTE_MAX_TEXT_CHARS 字符；可选 finish_turn（布尔，默认 false）：如果这条语音已经说完了你想说的话、不需要再额外打字，设为 true，发送成功后直接结束本轮，不必再输出文字。沿用人类设置的TTS/音色，可能消耗其语音额度。用户可长按转文字和查看生成详情。",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("text", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", ORBIS_VOICE_NOTE_MAX_TEXT_CHARS) })
        put("finish_turn", buildJsonObject {
            put("type", "boolean")
            put("default", false)
            put("description", "可选，默认 false。设为 true 时，只要本条语音成功发出且本批无其他失败/待批工具，即直接结束本轮，不再额外输出文字。")
        })
    }, required = listOf("text")) },
    needsApproval = { true },
    hostApproval = HostToolApproval("orbis:voice_note", "voice-note-v1", "发送语音条 · 使用当前语音服务"),
    execute = { arguments ->
        val obj = arguments as? JsonObject
        val text = obj?.get("text")?.let { it as? JsonPrimitive }?.takeIf { it.isString }?.content
        val rawFinishTurn = obj?.get("finish_turn")
        val finishTurn: Boolean? = when {
            rawFinishTurn == null -> false
            rawFinishTurn is JsonPrimitive && !rawFinishTurn.isString -> rawFinishTurn.booleanOrNull
            else -> null
        }
        if (text.isNullOrBlank() || text.length > ORBIS_VOICE_NOTE_MAX_TEXT_CHARS) {
            listOf(UIMessagePart.Text("语音条参数错误：text 需为 1–$ORBIS_VOICE_NOTE_MAX_TEXT_CHARS 字符"))
        } else if (finishTurn == null) {
            listOf(UIMessagePart.Text("语音条参数错误：finish_turn 须为布尔值 true 或 false"))
        } else {
            val provider = settings().getSelectedTTSProvider()
            if (provider == null) listOf(UIMessagePart.Text(voiceNoteMissingProviderHint(address)))
            else try {
                listOf(notes.synthesize(provider, text).withVoiceNoteFinishTurn(finishTurn))
            } catch (_: TimeoutCancellationException) {
                listOf(UIMessagePart.Text("语音条生成超时，未发送语音条，语音服务可能已计费。"))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { listOf(UIMessagePart.Text("语音条生成失败；请核对语音服务、音色、额度和联网。")) }
        }
    },
)

internal fun voiceNoteMissingProviderHint(address: HostUserAddress = HostUserAddress()): String =
    address.template("未配置语音服务。请指导人类到系统设置→语音与朗读配置，未发送语音条。")
