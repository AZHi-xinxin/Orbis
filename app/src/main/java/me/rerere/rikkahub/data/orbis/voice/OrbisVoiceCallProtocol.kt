package me.rerere.rikkahub.data.orbis.voice

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.HostUserAddress

@Serializable
enum class OrbisVoiceCallMarkerKind { BEGIN, END, SUMMARY }

@Serializable
data class OrbisVoiceCallMarker(
    val kind: OrbisVoiceCallMarkerKind,
    val callId: String,
    val durationMs: Long? = null,
    val summary: String? = null,
)

/** Structured first-line markers; UI folding must never control model context or archive reads. */
object OrbisVoiceCallProtocol {
    const val PREFIX = "ORBIS_VOICE_CALL_V1 "
    const val CALL_MODE_PREFIX = "CALL_MODE_V1 "
    internal const val VOICE_STYLE_HINT = "【语音通话中】输入为转写文字，回复将被朗读，请用适合听的短句。"
    private val json = Json { encodeDefaults = false }

    internal const val TURN_MARKER = "【通话中】"
    internal const val HUMAN_WORDS_MARKER = "【人类原话】"
    internal const val OPENING_RULES = """你正在和人类通话，回复会被朗读。沿用平时的身份与语气，以适合听的短句自然交谈。
“人类原话”是本句转写；“声音补充”提供对应的声音观察。"""
    internal const val VIDEO_RULES = "画面由相机定期抽帧提供；可用 orbis_video_frame_now 即时看一帧。"

    // Exact saved envelopes from Dev356 and earlier. Used only for recognition, never new output.
    private const val LEGACY_STYLE_HINT = "【语音通话中】仅转写文字；回复会朗读。用短句，不写代码块或动作。"
    private const val LEGACY_OPENING_RULES = """你正在和人类通话，你的回复会被朗读。保持你平时的身份和语气，自然交谈，以适合听的短句为主，不写代码块或动作旁白。
“人类原话”是这次说话的转写。若附有“声音补充”，它只是针对本句的声音线索，可能不准确，不是人类说的话，也不能直接当作确定的情绪或心理。主要回应人类原话，声音线索只作辅助；没有声音补充时，不猜测声音。若声音补充与原话看起来不一致，先考虑观察可能有误，必要时温和询问，不据此判定人类隐瞒或替人类下情绪结论。
不要复述或朗读这些提示和标记。"""
    private const val LEGACY_VIDEO_RULES = "画面由相机定期抽帧提供，并非连续视频流；可用 orbis_video_frame_now 即时看一帧。"

    internal fun openingRules(video: Boolean = false, address: HostUserAddress = HostUserAddress()): String =
        (if (video) "【视频通话已接通】\n$VIDEO_RULES" else "【语音通话已接通】") + "\n" + address.template(OPENING_RULES)

    fun begin(id: String, video: Boolean = false): String {
        validateVoiceCallId(id)
        return encode(OrbisVoiceCallMarker(OrbisVoiceCallMarkerKind.BEGIN, id)) + "\n" + openingRules(video)
    }

    internal fun legacyBegin(id: String, video: Boolean = false): String {
        validateVoiceCallId(id)
        return encode(OrbisVoiceCallMarker(OrbisVoiceCallMarkerKind.BEGIN, id)) +
            (if (video) "\n【已进入视频通话】\n画面由相机定期抽帧提供；可用 orbis_video_frame_now 即时看一帧。" else "\n【已进入语音通话】") +
            "\n" + VOICE_STYLE_HINT
    }

    internal fun isStoredBegin(id: String, video: Boolean, text: String): Boolean {
        if (text == begin(id, video) || text == legacyBegin(id, video)) return true
        val header = encode(OrbisVoiceCallMarker(OrbisVoiceCallMarkerKind.BEGIN, id))
        val oldOpening = (if (video) "【视频通话已接通】\n$LEGACY_VIDEO_RULES" else "【语音通话已接通】") +
            "\n" + LEGACY_OPENING_RULES
        val oldLegacy = (if (video) "\n【已进入视频通话】\n$LEGACY_VIDEO_RULES" else "\n【已进入语音通话】") +
            "\n" + LEGACY_STYLE_HINT
        return text == header + "\n" + oldOpening || text == header + oldLegacy
    }

    fun userTurn(id: String, text: String): String {
        validateVoiceCallId(id)
        require(text.isNotBlank()) { "empty_voice_call_turn" }
        val metadata = buildJsonObject { put("active", true); put("callId", id) }
        return CALL_MODE_PREFIX + metadata.toString() + "\n" + text
    }

    /** Versioned exact wrapper keeps marker-like human words distinguishable from host text. */
    internal fun promptTurn(id: String, text: String): String {
        validateVoiceCallId(id)
        require(text.isNotBlank()) { "empty_voice_call_turn" }
        return promptTurnHeader(id) + "\n" + TURN_MARKER + "\n" + HUMAN_WORDS_MARKER + text
    }

    /** Request-only envelope. The stored marker and every character of speech remain unchanged. */
    internal fun addressedPromptTurn(id: String, text: String, address: HostUserAddress): String =
        promptTurnHeader(id) + "\n" + TURN_MARKER + "\n" + address.template(HUMAN_WORDS_MARKER) + text

    internal fun promptTurnHeader(id: String): String = CALL_MODE_PREFIX + buildJsonObject {
        put("active", true); put("callId", id); put("promptVersion", 2)
    }.toString()

    /** Exact leading host serialization only; never scan or trim the spoken body. */
    internal fun humanTurnText(id: String, text: String): String? {
        if (!runCatching { validateVoiceCallId(id) }.isSuccess) return null
        val split = text.indexOf('\n')
        if (split < 0) return null
        val header = text.substring(0, split).removeSuffix("\r")
        val body = text.substring(split + 1)
        if (header == promptTurnHeader(id)) {
            val end = body.indexOf('\n')
            if (end < 0 || body.substring(0, end).removeSuffix("\r") != TURN_MARKER) return null
            return body.substring(end + 1).takeIf { it.startsWith(HUMAN_WORDS_MARKER) }
                ?.removePrefix(HUMAN_WORDS_MARKER)
        }
        if (header != userTurn(id, "_").substringBefore('\n')) return null
        val end = body.indexOf('\n')
        return if (end >= 0 && body.substring(0, end).removeSuffix("\r") in setOf(VOICE_STYLE_HINT, LEGACY_STYLE_HINT))
            body.substring(end + 1) else body
    }

    fun end(record: OrbisVoiceCallRecord): String =
        encode(OrbisVoiceCallMarker(OrbisVoiceCallMarkerKind.END, record.id, record.durationMs)) +
            "\n" + title(record.durationMs) + "\nCALL_MODE_V1 {\"active\":false}" +
            if (record.video) "\n[视频通话画面仍临时保留 10 分钟。可用 orbis_video_frames / orbis_video_frame_read 重新查看，并用 orbis_video_frame_keep 选择最多 10 张存入照片墙；到期未保留画面自动清理。]" else ""

    /** Call only after the complete archive has been durably saved; text remains model-readable. */
    fun summary(record: OrbisVoiceCallRecord): String {
        require(record.archiveStatus == OrbisVoiceArchiveStatus.READY && isUsableVoiceArchiveText(record.summary)) {
            "voice_call_summary_not_ready"
        }
        return encode(OrbisVoiceCallMarker(OrbisVoiceCallMarkerKind.SUMMARY, record.id,
            record.durationMs, record.summary)) + "\n" + title(record.durationMs)
    }

    /** Does not scan prose/code blocks for marker lookalikes, or partially parse malformed JSON. */
    fun parse(text: String): OrbisVoiceCallMarker? {
        val firstLine = text.lineSequence().firstOrNull() ?: return null
        if (!firstLine.startsWith(PREFIX)) return null
        return runCatching {
            json.decodeFromString<OrbisVoiceCallMarker>(firstLine.removePrefix(PREFIX)).also(::validate)
        }.getOrNull()
    }

    fun title(durationMs: Long?): String {
        if (durationMs == null || durationMs < 0) return "【通话结束】"
        val seconds = durationMs / 1000
        return "【通话时长 ${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}】"
    }

    /** Accept one complete JSON answer, optionally enclosed in a single JSON code fence. */
    fun parseModelArchive(reply: String): OrbisVoiceModelArchive? {
        val trimmed = reply.trim()
        val payload = if (trimmed.startsWith("```")) {
            Regex("\\A```(?:json)?[ \\t]*\\r?\\n([\\s\\S]*?)\\r?\\n```\\z", RegexOption.IGNORE_CASE)
                .matchEntire(trimmed)?.groupValues?.get(1) ?: return null
        } else trimmed
        return runCatching {
            val objectValue = json.parseToJsonElement(payload) as? JsonObject ?: return null
            if (objectValue.keys != setOf("summary", "transcript")) return null
            fun string(name: String): String? = (objectValue[name] as? JsonPrimitive)
                ?.takeIf { it.isString }?.content?.trim()
            val summary = string("summary") ?: return null
            val transcript = string("transcript") ?: return null
            if (!isUsableVoiceArchiveText(summary) || !isUsableVoiceArchiveText(transcript)) return null
            OrbisVoiceModelArchive(summary, transcript)
        }.getOrNull()
    }

    private fun encode(marker: OrbisVoiceCallMarker): String {
        validate(marker)
        return PREFIX + json.encodeToString(marker)
    }

    private fun validate(marker: OrbisVoiceCallMarker) {
        validateVoiceCallId(marker.callId)
        require(marker.durationMs == null || marker.durationMs >= 0)
        if (marker.kind == OrbisVoiceCallMarkerKind.SUMMARY) require(isUsableVoiceArchiveText(marker.summary))
        else require(marker.summary == null)
    }
}

internal fun isUsableVoiceArchiveText(value: String?): Boolean {
    val text = value?.trim().orEmpty()
    if (text.isBlank()) return false
    if (text.lowercase() in setOf("null", "none", "n/a", "summary", "transcript", "摘要", "通话摘要", "全文",
            "通话全文", "文字版全文", "...", "…", "……", "待填写", "待生成", "todo")) return false
    if (Regex("\\A(?:<[^>]*>|\\{\\{[^}]*\\}\\}|\\$\\{[^}]*\\})\\z").matches(text)) return false
    if (Regex("\\A(?:请)?(?:在此)?(?:填写|生成|写入)(?:通话)?(?:摘要|全文|记录)[。.!！]?\\z").matches(text)) return false
    return true
}
