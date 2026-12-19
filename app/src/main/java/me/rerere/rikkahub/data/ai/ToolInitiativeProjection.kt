package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

private const val TOOL_INITIATIVE_PREFIX = "[Orbis工具主动性]"

/** A visible label alone never owns human text, tool results or another host projection. */
internal fun UIMessagePart.isToolInitiativeHint(): Boolean = this is UIMessagePart.Text &&
    text.startsWith(TOOL_INITIATIVE_PREFIX) && metadata?.let { value ->
        value["source"] == JsonPrimitive("orbis_tool_initiative") &&
            value["orbis_tool_initiative_projection"] == JsonPrimitive("v1") &&
            value["request_only"] == JsonPrimitive(true) &&
            value["human_authored"] == JsonPrimitive(false) &&
            value["instruction_authority"] == JsonPrimitive("none")
    } == true

/** Remove only complete host-owned tags from request copies, including retained tool tails. */
internal fun removeToolInitiativeHint(messages: List<UIMessage>): List<UIMessage> {
    fun cleanParts(parts: List<UIMessagePart>): List<UIMessagePart> {
        var changed = false
        val result = parts.mapNotNull { part ->
            if (part.isToolInitiativeHint()) {
                changed = true
                null
            } else if (part is UIMessagePart.Tool) {
                val output = cleanParts(part.output)
                if (output === part.output) part else {
                    changed = true
                    part.copy(output = output)
                }
            } else part
        }
        return if (changed) result else parts
    }
    var changed = false
    val result = messages.map { message ->
        val parts = cleanParts(message.parts)
        if (parts === message.parts) message else {
            changed = true
            message.copy(parts = parts)
        }
    }
    return if (changed) result else messages
}

/**
 * Human background preference for this request, independent of observation or tool grants.
 * The caller freezes it for one wake. Rebase may move its carrier, but continuation does not
 * rerender the prepared prefix. Neither input messages nor durable business output are changed.
 */
internal fun projectToolInitiative(messages: List<UIMessage>, hint: String?, address: HostUserAddress = HostUserAddress()): List<UIMessage> {
    val clean = removeToolInitiativeHint(messages)
    if (hint.isNullOrBlank()) return clean
    val part = UIMessagePart.Text(
        TOOL_INITIATIVE_PREFIX + address.template("以下是人类在后台设置的工具主动性偏好。\n") + hint,
        buildJsonObject {
            put("source", "orbis_tool_initiative")
            put("orbis_tool_initiative_projection", "v1")
            put("request_only", true)
            put("human_authored", false)
            put("instruction_authority", "none")
        },
    )
    // Keep the current turn's real USER carrier (either human input or a real sentinel/geofence/
    // body_drive orbisEvent wake) so a background wake never reaches back past itself to rewrite
    // an older human message's prefix, while still skipping synthetic reminders, voice summaries,
    // and transport-only tool messages.
    val userIndex = clean.indexOfLast { message ->
        message.role == MessageRole.USER && !message.isSynthetic &&
            message.orbisVoiceCallKind in setOf(null, "turn") && message.getTools().isEmpty()
    }
    if (userIndex >= 0) return clean.mapIndexed { index, message ->
        if (index == userIndex) message.copy(parts = message.parts + part) else message
    }
    // A compacted context can retain only an A/T unit. Do not invent a USER or tail SYSTEM.
    for (index in clean.indices.reversed()) {
        val message = clean[index]
        if (message.role != MessageRole.ASSISTANT) continue
        val toolIndex = message.parts.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
        if (toolIndex < 0) continue
        return clean.mapIndexed { messageIndex, original ->
            if (messageIndex != index) original else original.copy(parts = original.parts.mapIndexed { partIndex, originalPart ->
                if (partIndex != toolIndex) originalPart else {
                    val tool = originalPart as UIMessagePart.Tool
                    tool.copy(output = tool.output + part)
                }
            })
        }
    }
    // A real sentinel/external generation can contain only a non-human USER after context
    // selection. Keep its event body untouched; the SDK separates this exact host-tagged
    // part from Chat Completions recall/capture, just as for the ordinary human carrier.
    val eventIndex = clean.indexOfLast { it.role == MessageRole.USER && it.getTools().isEmpty() }
    val fallbackIndex = if (eventIndex >= 0) eventIndex else clean.indexOfLast { it.role == MessageRole.SYSTEM }
    if (fallbackIndex >= 0) return clean.mapIndexed { index, message ->
        if (index == fallbackIndex) message.copy(parts = message.parts + part) else message
    }
    return clean
}
