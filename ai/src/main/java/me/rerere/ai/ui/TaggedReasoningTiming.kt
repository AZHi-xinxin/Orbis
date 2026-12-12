package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole
import kotlin.time.Instant

/** Receive timestamps for leading text-encoded thoughts. Owned by one response stream. */
data class TaggedReasoningTiming(
    val createdAt: Instant,
    val finishedAt: Instant? = null,
    val closedBlocks: Int = 0,
)

val LEADING_THINKING_TAG = Regex("\\A\\s*<(think|thought)>([\\s\\S]*?)(</\\1>|$)")

data class LeadingThinkingExtraction(
    val reasoning: String,
    val remainingText: String,
    val allClosed: Boolean,
    val blockCount: Int,
)

/**
 * Extracts one or more consecutive leading `<think>` / `<thought>` blocks (including
 * same-tag nested blocks) while leaving literal tags after ordinary answer text intact.
 */
fun extractLeadingThinkingBlocks(text: String): LeadingThinkingExtraction? {
    var pos = 0
    val blocks = mutableListOf<String>()
    var allClosed = true
    val len = text.length

    while (pos < len) {
        var scan = pos
        while (scan < len && text[scan].isWhitespace()) scan++
        val tag = when {
            text.startsWith("<thought>", scan) -> "thought"
            text.startsWith("<think>", scan) -> "think"
            else -> break
        }
        val openTag = "<$tag>"
        val closeTag = "</$tag>"
        var cursor = scan + openTag.length
        var depth = 1
        val buf = StringBuilder()

        while (cursor < len && depth > 0) {
            when {
                text.startsWith(openTag, cursor) -> {
                    depth++
                    cursor += openTag.length
                    if (buf.isNotEmpty() && !buf[buf.length - 1].isWhitespace() &&
                        cursor < len && !text[cursor].isWhitespace()
                    ) {
                        buf.append('\n')
                    }
                }
                text.startsWith(closeTag, cursor) -> {
                    depth--
                    cursor += closeTag.length
                    if (depth > 0 && buf.isNotEmpty() && !buf[buf.length - 1].isWhitespace() &&
                        cursor < len && !text[cursor].isWhitespace()
                    ) {
                        buf.append('\n')
                    }
                }
                else -> {
                    buf.append(text[cursor])
                    cursor++
                }
            }
        }

        blocks.add(buf.toString().trim())
        pos = cursor
        if (depth > 0) {
            allClosed = false
            break
        }
    }

    if (blocks.isEmpty()) return null
    val joined = blocks.filter { it.isNotEmpty() }.joinToString("\n\n")
    return LeadingThinkingExtraction(
        reasoning = joined,
        remainingText = text.substring(pos),
        allClosed = allClosed,
        blockCount = blocks.size,
    )
}

internal fun UIMessage.recordTaggedReasoningTime(now: Instant, finished: Boolean): UIMessage {
    if (role != MessageRole.ASSISTANT || providerResponseStartIndex !in 0..parts.size) return this
    val responseParts = parts.drop(providerResponseStartIndex)
    if (responseParts.any { it is UIMessagePart.Reasoning }) return this
    val text = responseParts.filterIsInstance<UIMessagePart.Text>().firstOrNull { it.text.isNotBlank() }
        ?: return this
    val extracted = extractLeadingThinkingBlocks(text.text) ?: return this
    val existing = taggedReasoningTiming
    val started = existing ?: TaggedReasoningTiming(now)
    val ended = finished || extracted.allClosed
    if (!ended) {
        val next = started.copy(finishedAt = null, closedBlocks = extracted.blockCount - 1)
        return if (existing == next) this else copy(taggedReasoningTiming = next)
    }
    if (existing != null && existing.finishedAt != null && existing.closedBlocks >= extracted.blockCount) {
        return this
    }
    return copy(
        taggedReasoningTiming = started.copy(
            finishedAt = now,
            closedBlocks = extracted.blockCount,
        )
    )
}
