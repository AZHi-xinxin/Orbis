package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.extractLeadingThinkingBlocks
import kotlin.time.Clock
import kotlin.time.Instant

// Google's Chat Completions endpoint exposes requested summaries in <thought>,
// and may emit multiple consecutive or nested leading <thought> blocks per step.
// Only consecutive leading blocks are projected; literal tags later in an answer stay text.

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
    val extracted = extractLeadingThinkingBlocks(textPart.text) ?: return@map message

    val reasoningBlocks = mutableListOf<String>()
    if (extracted.reasoning.isNotEmpty()) reasoningBlocks.add(extracted.reasoning)
    var allClosed = extracted.allClosed
    var consumedEndExclusive = textPartIndex + 1
    var trailingTextPart = textPart.copy(text = extracted.remainingText)

    // If a provider emitted another consecutive Text part right after a thought-only part
    // within the same response step, merge any further leading thinking blocks too.
    while (allClosed && trailingTextPart.text.isBlank() && consumedEndExclusive < message.parts.size) {
        val nextPart = message.parts[consumedEndExclusive] as? UIMessagePart.Text ?: break
        if (nextPart.text.isBlank()) {
            consumedEndExclusive++
            continue
        }
        val nextExtracted = extractLeadingThinkingBlocks(nextPart.text) ?: break
        if (nextExtracted.reasoning.isNotEmpty()) reasoningBlocks.add(nextExtracted.reasoning)
        allClosed = nextExtracted.allClosed
        trailingTextPart = nextPart.copy(text = nextExtracted.remainingText)
        consumedEndExclusive++
    }

    val reasoning = UIMessagePart.Reasoning(
        reasoning = reasoningBlocks.joinToString("\n\n"),
        createdAt = message.taggedReasoningTiming?.createdAt
            ?: message.createdAt.toInstant(timeZone = TimeZone.currentSystemDefault()),
        finishedAt = if (!allClosed && !generationFinished) {
            null
        } else {
            message.taggedReasoningTiming?.finishedAt
                ?: if (generationFinished || allClosed) now else null
        },
    )

    message.copy(
        parts = buildList {
            addAll(message.parts.subList(0, textPartIndex))
            add(reasoning)
            add(trailingTextPart)
            addAll(message.parts.subList(consumedEndExclusive, message.parts.size))
        }
    )
}
