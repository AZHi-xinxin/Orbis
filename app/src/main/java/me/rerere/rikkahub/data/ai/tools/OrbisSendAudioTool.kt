package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.core.HostToolApproval
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.withVoiceNoteFinishTurn
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes
import me.rerere.rikkahub.data.repository.WorkspaceRepository

internal fun existingAudioExtension(path: String, bytes: ByteArray): String {
    require(bytes.size in 12..32 * 1024 * 1024)
    val extension = path.substringAfterLast('.').lowercase()
    fun magic(offset: Int, value: String) = bytes.size >= offset + value.length &&
        bytes.copyOfRange(offset, offset + value.length).toString(Charsets.US_ASCII) == value
    require(when(extension) {
        "wav" -> magic(0, "RIFF") && magic(8, "WAVE")
        "ogg" -> magic(0, "OggS")
        "mp3" -> magic(0, "ID3") || (bytes[0].toInt() and 255 == 255 && bytes[1].toInt() and 0xe0 == 0xe0)
        else -> false
    }) { "unsupported_audio" }
    return extension
}

internal fun createOrbisSendAudioTool(notes: OrbisVoiceNotes, workspaceId: String,
    repository: WorkspaceRepository, stillBound: () -> Boolean) = Tool(
    name = "orbis_send_audio",
    description = "把当前工作区的WAV/MP3/OGG文件发送为可点播的原生语音气泡。path使用/workspace/下的文件，最大32MiB；transcript可填对应转写；可选 finish_turn（布尔，默认 false）：设为 true 时发送成功后直接结束本轮，不再额外输出文字。可保存此助手与工作区的发送授权。",
    parameters = { InputSchema.Obj(properties = buildJsonObject {
        put("path", buildJsonObject { put("type", "string") })
        put("transcript", buildJsonObject { put("type", "string"); put("maxLength", 32000) })
        put("finish_turn", buildJsonObject {
            put("type", "boolean")
            put("default", false)
            put("description", "可选，默认 false。设为 true 时，发送成功后直接结束本轮，不再额外输出文字。")
        })
    }, required = listOf("path")) },
    needsApproval = { true },
    hostApproval = HostToolApproval("orbis:send_audio:$workspaceId", "local-audio-v1", "发送工作区音频 · 不调用语音服务"),
    isApprovalCurrent = stillBound,
    execute = { args ->
        try {
            check(stillBound())
            val fields = args.jsonObject
            require(fields.keys.all { it in setOf("path", "transcript", "finish_turn") })
            val path = (fields["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: error("path_required")
            require(path.startsWith("/workspace/") && path.length <= 4096)
            val transcript = fields["transcript"]?.let {
                (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content ?: error("invalid_transcript")
            }.orEmpty()
            require(transcript.length <= 32000)
            val finishTurn = fields["finish_turn"]?.let {
                (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.booleanOrNull ?: error("invalid_finish_turn")
            } ?: false
            val bytes = repository.readNativeAudio(workspaceId, path)
            val extension = existingAudioExtension(path, bytes)
            check(stillBound())
            listOf(notes.save(bytes, extension, transcript).withVoiceNoteFinishTurn(finishTurn))
        } catch(cancelled: CancellationException) { throw cancelled }
        catch(_: Exception) { listOf(UIMessagePart.Text("音频未发送，原文件保留。请使用当前工作区/workspace/下的完整WAV、MP3或OGG文件，最大32MiB。")) }
    },
)
