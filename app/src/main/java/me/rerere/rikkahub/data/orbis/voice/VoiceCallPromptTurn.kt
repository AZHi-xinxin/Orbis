package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary

private const val CALL_RULES_COPY = "orbis_call_rules_request_copy_v2"
private const val FAST_CALL_HINT_COPY = "orbis_fast_call_hint_request_copy_v1"

/** One admitted call wake. The state is captured once; retries/tools never reread the microphone. */
internal class VoiceCallPromptTurn(
    internal val callId: String,
    internal val video: Boolean,
    private val address: HostUserAddress = HostUserAddress(),
    private val fastMode: Boolean = false,
) {
    private val rules = OrbisVoiceCallProtocol.openingRules(video, address)
    private val addressedBegin = OrbisVoiceCallProtocol.begin(callId, video).substringBefore('\n') + "\n" + rules
    private val restored = UIMessage.system(rules).copy(isSynthetic = true, parts = listOf(
        UIMessagePart.Text(rules, buildJsonObject { put(CALL_RULES_COPY, callId) })))
    private val fastHintText = address.template(FAST_VOICE_CALL_PROMPT_HINT)
    private val fastHint = UIMessage.system(fastHintText).copy(isSynthetic = true, parts = listOf(
        UIMessagePart.Text(fastHintText, buildJsonObject { put(FAST_CALL_HINT_COPY, callId) })))

    /** Only after context selection/transforms, and again after in-turn compaction. Never persisted. */
    fun project(messages: List<UIMessage>): List<UIMessage> {
        val addressed = messages.map { message ->
            if (message.role != MessageRole.USER || message.orbisVoiceCallId != callId ||
                (address.value.isEmpty() && message.orbisVoiceCallKind != "begin")) message else {
                val first = message.parts.firstOrNull() as? UIMessagePart.Text
                val text = first?.let { addressedVoiceCallText(callId, video, message.orbisVoiceCallKind, it.text, address) }
                if (first == null || text == null || text == first.text) message
                else message.copy(parts = listOf(first.copy(text = text)) + message.parts.drop(1))
            }
        }
        val present = addressed.any { message ->
            val begin = message.role == MessageRole.USER && message.orbisVoiceCallId == callId &&
                message.orbisVoiceCallKind == "begin"
            message.parts.filterIsInstance<UIMessagePart.Text>().any { part ->
                (begin && part.text == addressedBegin) ||
                    (message.role == MessageRole.SYSTEM && message.isSynthetic && part.text == rules &&
                        part.metadata?.get(CALL_RULES_COPY) == JsonPrimitive(callId))
            }
        }
        val withRules = if (present) {
            if (addressed == messages) messages else addressed
        } else {
            // Keep the original USER and every assistant/tool unit unchanged. A SYSTEM before
            // history cannot become ST's human recall query or split an assistant/tool tail.
            val index = addressed.indexOfFirst { it.role != MessageRole.SYSTEM }.let { if (it < 0) addressed.size else it }
            addressed.take(index) + restored + addressed.drop(index)
        }
        if (!fastMode) return withRules
        val fastPresent = withRules.any { message ->
            message.role == MessageRole.SYSTEM && message.isSynthetic &&
                message.parts.filterIsInstance<UIMessagePart.Text>().any { part ->
                    part.metadata?.get(FAST_CALL_HINT_COPY) == JsonPrimitive(callId)
                }
        }
        if (fastPresent) return withRules
        val index = withRules.indexOfFirst { it.role != MessageRole.SYSTEM }.let { if (it < 0) withRules.size else it }
        return withRules.take(index) + fastHint + withRules.drop(index)
    }
}

internal suspend fun captureVoiceCallPromptTurn(messages: List<UIMessage>, assistantId: String,
    conversationId: String, address: HostUserAddress = HostUserAddress(),
    fastMode: Boolean = false,
    readRecord: suspend (String) -> OrbisVoiceCallRecord?): VoiceCallPromptTurn? {
    val current = messages.lastOrNull { it.role == MessageRole.USER && !it.isCompactionSummary() } ?: return null
    if (current.orbisEvent != null) return null
    val callId = current.orbisVoiceCallId ?: return null
    if (!runCatching { validateVoiceCallId(callId) }.isSuccess) return null
    val first = current.parts.firstOrNull() as? UIMessagePart.Text ?: return null
    val kind = current.orbisVoiceCallKind
    val formatValid = when (kind) {
        "turn" -> OrbisVoiceCallProtocol.humanTurnText(callId, first.text) != null
        "begin" -> listOf(false, true).any { video ->
            OrbisVoiceCallProtocol.isStoredBegin(callId, video, first.text)
        }
        "opening" -> first.text.startsWith("【宿主事件：你主动发起的语音来电已接通】\n")
        "visual" -> isPeriodicVisualFrameMarker(first.text)
        else -> false
    }
    if (!formatValid) return null
    return try {
        val record = readRecord(callId) ?: return null
        if (record.id != callId || record.assistantId != assistantId || record.conversationId != conversationId ||
            record.status != OrbisVoiceCallStatus.ACTIVE || record.isVoiceWake) {
            return null
        }
        val recordOwned = when (kind) {
            "opening" -> record.openingRequestId == current.id.toString() &&
                record.openingReason?.let { isStoredIncomingOpening(callId, it, first.text) } == true
            "visual" -> record.video
            else -> true
        }
        if (recordOwned) VoiceCallPromptTurn(callId, record.video, address, fastMode = fastMode) else null
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
}

private fun isPeriodicVisualFrameMarker(text: String): Boolean {
    val prefix = "[视频画面已更新，frame_id="
    val suffix = "。这是周期画面，不是人类口述；仅有必要时用短句回应。]"
    if (!text.startsWith(prefix) || !text.endsWith(suffix)) return false
    val frameId = text.removePrefix(prefix).removeSuffix(suffix)
    return runCatching { java.util.UUID.fromString(frameId).toString() == frameId.lowercase() }.getOrDefault(false)
}
