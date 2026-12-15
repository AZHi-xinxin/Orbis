package me.rerere.ai.ui

import me.rerere.ai.core.MessageRole

const val CONTENT_FILTER_NOTICE_TEXT = "模型服务触发了内容过滤，回复未能完整显示"
const val CONTENT_FILTER_EXECUTED_TOOLS_HINT = "本轮已有工具执行，请先检查工具结果，不要盲目重发。"

private val EXPLICIT_CONTENT_FILTER_REASONS = setOf(
    "content_filter",
    "incomplete:content_filter",
    "refusal",
    "safety",
    "prohibited_content",
    "blocklist",
    "spii",
    "recitation",
    "image_safety",
    "image_prohibited_content",
    "image_recitation",
    "blocked_by_safety",
)

/**
 * Matches only explicit provider content-filter terminal reasons.
 * Normal stop, tool_calls, length/max_tokens, unknown strings, and abrupt stream close (null)
 * never trigger a false positive.
 */
fun normalizedContentFilterFinishReason(finishReason: String?): String? {
    val normalized = finishReason?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return normalized.takeIf { it in EXPLICIT_CONTENT_FILTER_REASONS }
}

fun isContentFilterFinishReason(finishReason: String?): Boolean =
    normalizedContentFilterFinishReason(finishReason) != null

fun UIMessage.hasContentFilterNotice(): Boolean =
    role == MessageRole.ASSISTANT && !orbisRecalled && isContentFilterFinishReason(orbisContentFilterReason)

fun UIMessage.hasExecutedToolsForContentFilterNotice(): Boolean =
    parts.any { it is UIMessagePart.Tool && it.isExecuted } || deletedToolRecords.isNotEmpty()

internal fun UIMessage.resolveNextContentFilterReason(finishReason: String?): String? {
    val trimmed = finishReason?.trim()?.takeIf { it.isNotEmpty() } ?: return orbisContentFilterReason
    return normalizedContentFilterFinishReason(trimmed)
}
