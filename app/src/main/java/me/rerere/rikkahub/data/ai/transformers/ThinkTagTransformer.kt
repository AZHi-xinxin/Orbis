package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.LEADING_THINKING_TAG
import kotlin.time.Clock
import kotlin.time.Instant

// Google's Chat Completions endpoint exposes requested summaries in <thought>.
// Only a leading block is projected; literal tags later in an answer stay text.

// 部分供应商不会返回reasoning parts, 所以需要这个transformer
object ThinkTagTransformer : OutputMessageTransformer {
    override suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.transformThinkTags(
            now = Clock.System.now(),
            generationFinished = false,
        )
    }

    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.transformThinkTags(
            now = Clock.System.now(),
            generationFinished = true,
        )
    }
}

internal fun List<UIMessage>.transformThinkTags(
    now: Instant,
    generationFinished: Boolean,
): List<UIMessage> = map { message ->
    if (message.role != MessageRole.ASSISTANT) {
        return@map message
    }
    val responseStartIndex = message.providerResponseStartIndex
    if (responseStartIndex !in 0..message.parts.size) return@map message
    val responseParts = message.parts.drop(responseStartIndex)
    if (responseParts.any { it is UIMessagePart.Reasoning }) {
        return@map if (generationFinished) {
            message.copy(
                parts = message.parts.mapIndexed { index, part ->
                    if (index >= responseStartIndex && part is UIMessagePart.Reasoning && part.finishedAt == null) {
                        part.copy(finishedAt = now)
                    } else {
                        part
                    }
                }
            )
        } else {
            message
        }
    }

    val responseTextIndex = responseParts.indexOfFirst { part ->
        part is UIMessagePart.Text && part.text.isNotBlank()
    }
    if (responseTextIndex < 0) return@map message
    val textPartIndex = responseStartIndex + responseTextIndex
    val textPart = message.parts.getOrNull(textPartIndex) as? UIMessagePart.Text
        ?: return@map message
    val match = LEADING_THINKING_TAG.find(textPart.text) ?: return@map message
    val hasClosingTag = match.groups[3]?.value == "</${match.groupValues[1]}>"
    val reasoning = UIMessagePart.Reasoning(
        reasoning = match.groupValues[2].trim(),
        createdAt = message.taggedReasoningTiming?.createdAt
            ?: message.createdAt.toInstant(timeZone = TimeZone.currentSystemDefault()),
        finishedAt = message.taggedReasoningTiming?.finishedAt
            ?: if (generationFinished || hasClosingTag) now else null,
    )
    val strippedText = textPart.copy(text = textPart.text.removeRange(match.range))

    message.copy(
        parts = buildList {
            addAll(message.parts.subList(0, textPartIndex))
            add(reasoning)
            add(strippedText)
            addAll(message.parts.subList(textPartIndex + 1, message.parts.size))
        }
    )
}
