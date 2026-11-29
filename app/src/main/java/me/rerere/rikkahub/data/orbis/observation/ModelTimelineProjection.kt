package me.rerere.rikkahub.data.orbis.observation

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

private const val TIMELINE_PREFIX = "[Orbis模型时间线]"

/** Ownership requires every host field, not just a similar visible prefix or source label. */
internal fun UIMessagePart.isModelTimelineHint(): Boolean = this is UIMessagePart.Text &&
    text.startsWith(TIMELINE_PREFIX) && metadata?.let { value ->
        value["source"] == JsonPrimitive("orbis_model_timeline") &&
            value["orbis_model_timeline_projection"] == JsonPrimitive("v1") &&
            value["request_only"] == JsonPrimitive(true) &&
            value["human_authored"] == JsonPrimitive(false) &&
            value["instruction_authority"] == JsonPrimitive("none")
    } == true

/** Request-copy cleanup; leaves original messages, tool arguments and unrelated parts intact. */
internal fun removeModelTimelineHint(messages: List<UIMessage>): List<UIMessage> {
    fun removeParts(parts: List<UIMessagePart>): List<UIMessagePart> {
        var changed = false
        val result = parts.mapNotNull { part ->
            if (part.isModelTimelineHint()) {
                changed = true
                null
            } else if (part is UIMessagePart.Tool) {
                val output = removeParts(part.output)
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
        val parts = removeParts(message.parts)
        if (parts === message.parts) message else {
            changed = true
            message.copy(parts = parts)
        }
    }
    return if (changed) result else messages
}

/**
 * Place one host-owned timeline on an existing carrier after removing older exact projections.
 * Never manufacture a USER wake or another SYSTEM message, and never persist this projection.
 */
internal fun projectModelTimelineHint(messages: List<UIMessage>, hint: String?): List<UIMessage> {
    val clean = removeModelTimelineHint(messages)
    if (hint.isNullOrBlank()) return clean
    val part = UIMessagePart.Text(TIMELINE_PREFIX + hint, buildJsonObject {
        put("source", "orbis_model_timeline")
        put("orbis_model_timeline_projection", "v1")
        put("request_only", true)
        put("human_authored", false)
        put("instruction_authority", "none")
    })
    val userIndex = clean.indexOfLast { it.role == MessageRole.USER }
    if (userIndex >= 0) return clean.mapIndexed { index, message ->
        if (index == userIndex) message.copy(parts = message.parts + part) else message
    }
    // A compact tool can remove all user turns while retaining a completed tool protocol unit.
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
    return clean
}
