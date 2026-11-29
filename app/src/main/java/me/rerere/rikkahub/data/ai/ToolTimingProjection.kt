package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/** A visible prefix alone never owns model/tool-authored content. */
internal fun UIMessagePart.isToolTimingNotice(): Boolean = this is UIMessagePart.Text &&
    text.startsWith("[Orbis工具计时]") && metadata?.let {
        it["source"] == JsonPrimitive("orbis_tool_timing") &&
            it["orbis_tool_timing_projection"] == JsonPrimitive("v1") &&
            it["request_only"] == JsonPrimitive(true) &&
            it["human_authored"] == JsonPrimitive(false) &&
            it["instruction_authority"] == JsonPrimitive("none")
    } == true

/** Project only onto this completed response's matching tools; never alter durable results. */
internal fun projectToolTimingNotices(
    response: UIMessage,
    notices: Map<String, UIMessagePart.Text>,
): UIMessage {
    if (response.role != MessageRole.ASSISTANT || notices.isEmpty()) return response
    var changed = false
    val parts = response.parts.map { part ->
        if (part !is UIMessagePart.Tool || !part.isExecuted) return@map part
        val notice = notices[part.toolCallId]?.takeIf { it.isToolTimingNotice() } ?: return@map part
        val output = part.output.filterNot { it.isToolTimingNotice() } + notice
        if (output == part.output) return@map part
        changed = true
        part.copy(output = output)
    }
    return if (changed) response.copy(parts = parts) else response
}
