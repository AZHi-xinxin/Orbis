package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** Advisory only: no IO, locks, timers, tool calls, queue or user-facing errors. */
internal object ModelContinuity {
    private const val SAFE_MODEL_ID_EXTRA_CHARS = "._:/@+-[]()【】（）#~,·— "
    private val SENSITIVE_SEGMENT_REGEX = Regex(
        pattern = """(^|[^A-Za-z0-9_])(sk-|AIza|ghp_|gho_|xox[bpas]-|bearer\s)""",
        option = RegexOption.IGNORE_CASE,
    )

    fun rejectionReason(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return "empty"
        if (trimmed.length > 128) return "too_long"
        if (trimmed.any { it.isISOControl() || it == '\u2028' || it == '\u2029' }) return "control_character"
        if (trimmed.contains("://") || trimmed.contains('?') || trimmed.contains('&') || trimmed.contains('=') ||
            SENSITIVE_SEGMENT_REGEX.containsMatchIn(trimmed) ||
            trimmed.contains("token", true) ||
            trimmed.contains("api_key", true) ||
            trimmed.contains("api-key", true)
        ) return "sensitive_or_url"
        if (trimmed.any { ch -> !Character.isLetterOrDigit(ch) && ch !in SAFE_MODEL_ID_EXTRA_CHARS }) {
            return "unsupported_characters"
        }
        return null
    }

    fun safeModelId(value: String): String? {
        val trimmed = value.trim()
        return trimmed.takeIf { rejectionReason(it) == null }
    }
    fun previous(messages: List<UIMessage>, current: ConfiguredModelReceipt): ConfiguredModelReceipt? =
        messages.asReversed().firstNotNullOfOrNull { message -> message.configuredModelReceipt?.takeIf {
            message.role == MessageRole.ASSISTANT && it.assistantId == current.assistantId && it.conversationId == current.conversationId
        } }
    fun notice(current: ConfiguredModelReceipt?, previous: ConfiguredModelReceipt?, address: HostUserAddress = HostUserAddress()): String? {
        if(current == null || safeModelId(current.modelId) == null) return null
        val comparable = previous?.takeIf { it.assistantId == current.assistantId && it.conversationId == current.conversationId }
        val change = when {
            comparable == null -> "unknown"
            comparable.providerId == current.providerId && comparable.modelId == current.modelId -> "same"
            else -> "changed"
        }
        return "[Orbis 客户端模型信息]" + buildJsonObject {
            put("configured_model", current.modelId); put("interface", current.providerLabel)
            put("compared_with_last_successful_reply", change)
        }.toString()
    }
    /** Append only to the fresh request copy, never change saved user text or historical prefix. */
    fun project(messages: List<UIMessage>, notice: String?): List<UIMessage> {
        if(notice == null) return messages
        val index = messages.indexOfLast { it.role == MessageRole.USER }
        if(index < 0) return messages
        val part = UIMessagePart.Text(notice, buildJsonObject {
            put("orbis_model_continuity_projection", "v1"); put("source", "orbis_model_continuity")
            put("request_only", true); put("human_authored", false); put("instruction_authority", "none")
        })
        return messages.mapIndexed { i, message -> if(i != index) message else message.copy(parts = message.parts + part) }
    }
    fun attachSuccess(messages: List<UIMessage>, receipt: ConfiguredModelReceipt?, terminal: Boolean): List<UIMessage> {
        if(receipt == null || !terminal || messages.lastOrNull()?.role != MessageRole.ASSISTANT) return messages
        return messages.dropLast(1) + messages.last().copy(configuredModelReceipt = receipt)
    }
}
