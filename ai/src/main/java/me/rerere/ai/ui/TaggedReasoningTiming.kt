package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import kotlin.time.Instant

/** Receive timestamps for a leading text-encoded thought. Owned by one response stream. */
data class TaggedReasoningTiming(val createdAt: Instant, val finishedAt: Instant? = null)

val LEADING_THINKING_TAG = Regex("\\A\\s*<(think|thought)>([\\s\\S]*?)(</\\1>|$)")

internal fun UIMessage.recordTaggedReasoningTime(now: Instant, finished: Boolean): UIMessage {
    if (role != MessageRole.ASSISTANT || providerResponseStartIndex !in 0..parts.size ||
        taggedReasoningTiming?.finishedAt != null) return this
    val responseParts = parts.drop(providerResponseStartIndex)
    if (responseParts.any { it is UIMessagePart.Reasoning }) return this
    val text = responseParts.filterIsInstance<UIMessagePart.Text>().firstOrNull { it.text.isNotBlank() }
        ?: return this
    val match = LEADING_THINKING_TAG.find(text.text) ?: return this
    val started = taggedReasoningTiming ?: TaggedReasoningTiming(now)
    val ended = finished || match.groups[3]?.value == "</${match.groupValues[1]}>"
    return copy(taggedReasoningTiming = if (ended) started.copy(finishedAt = now) else started)
}
