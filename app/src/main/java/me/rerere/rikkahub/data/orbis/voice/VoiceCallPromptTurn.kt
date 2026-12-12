package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.HostUserAddress

private const val CALL_RULES_COPY = "orbis_call_rules_request_copy_v2"

/** One admitted call wake. The state is captured once; retries/tools never reread the microphone. */
internal class VoiceCallPromptTurn(private val callId: String, private val video: Boolean,
    private val address: HostUserAddress = HostUserAddress()) {
    private val rules = OrbisVoiceCallProtocol.openingRules(video, address)
    private val addressedBegin = OrbisVoiceCallProtocol.begin(callId, video).substringBefore('\n') + "\n" + rules
    private val restored = UIMessage.system(rules).copy(isSynthetic = true, parts = listOf(
        UIMessagePart.Text(rules, buildJsonObject { put(CALL_RULES_COPY, callId) })))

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
        if (present) return if (addressed == messages) messages else addressed
        // Keep the original USER and every assistant/tool unit unchanged. A SYSTEM before
        // history cannot become ST's human recall query or split an assistant/tool tail.
        val index = addressed.indexOfFirst { it.role != MessageRole.SYSTEM }.let { if (it < 0) addressed.size else it }
        return addressed.take(index) + restored + addressed.drop(index)
    }
}

internal suspend fun captureVoiceCallPromptTurn(messages: List<UIMessage>, assistantId: String,
    conversationId: String, address: HostUserAddress = HostUserAddress(),
    readRecord: suspend (String) -> OrbisVoiceCallRecord?): VoiceCallPromptTurn? {
    val current = messages.lastOrNull { it.role == MessageRole.USER } ?: return null
    val callId = current.orbisVoiceCallId ?: return null
    if (!runCatching { validateVoiceCallId(callId) }.isSuccess) return null
    val first = current.parts.firstOrNull() as? UIMessagePart.Text ?: return null
    val owned = when (current.orbisVoiceCallKind) {
        "turn" -> OrbisVoiceCallProtocol.humanTurnText(callId, first.text) != null
        "begin" -> listOf(false, true).any { video ->
            OrbisVoiceCallProtocol.isStoredBegin(callId, video, first.text)
        }
        else -> false
    }
    if (!owned) return null
    return try {
        val record = readRecord(callId) ?: return null
        if (record.id == callId && record.assistantId == assistantId && record.conversationId == conversationId &&
            record.status == OrbisVoiceCallStatus.ACTIVE && !record.isVoiceWake)
            VoiceCallPromptTurn(callId, record.video, address) else null
    } catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Exception) { null }
}
