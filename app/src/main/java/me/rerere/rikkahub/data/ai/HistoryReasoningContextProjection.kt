package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.REASONING_SCRUB_EXCLUDED_KEY
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.hasCompactionPairMarker

internal const val ORBIS_HISTORICAL_REASONING_OPEN_TAG = "[历史思考]"
internal const val ORBIS_HISTORICAL_REASONING_CLOSE_TAG = "[/历史思考]"

/**
 * Optional, default-OFF request-copy projection that injects completed historical assistant
 * reasoning into regular assistant text content (`[历史思考]...[/历史思考]`) for upstream models
 * and relays that ignore cross-turn `reasoning_content` (e.g., DeepSeek / OpenAI-compatible relays).
 *
 * Guarantees:
 * - Pure in-memory request copy: never mutates Room history.
 * - Strictly no-op when [enabled] is false.
 * - Protects the active current turn (`index >= lastUserIndex`) so in-turn tool loops preserve
 *   native `reasoning_content` / `thinking` / `thoughtSignature` payloads untouched.
 * - Skips synthetic messages, recalled messages, pat records, compaction summary pairs, and
 *   per-part manually excluded reasoning (`hasManualReasoningScrubExclusion`).
 * - Deterministic & prefix-cache stable once a turn completes.
 */
internal fun projectHistoryReasoningIntoContext(
    messages: List<UIMessage>,
    enabled: Boolean,
): List<UIMessage> {
    if (!enabled || messages.isEmpty()) return messages
    val lastUserIndex = messages.indexOfLast {
        it.role == MessageRole.USER && !it.isSynthetic && it.orbisEvent == null && it.orbisPat == null
    }.takeIf { it >= 0 } ?: messages.indexOfLast { it.role == MessageRole.USER }
    if (lastUserIndex <= 0) return messages

    var anyChanged = false
    val projected = messages.mapIndexed { index, message ->
        if (index >= lastUserIndex ||
            message.role != MessageRole.ASSISTANT ||
            message.isSynthetic ||
            message.orbisRecalled ||
            message.orbisPat != null ||
            message.hasCompactionPairMarker() ||
            message.parts.none { it is UIMessagePart.Reasoning }
        ) {
            return@mapIndexed message
        }

        val pendingReasoning = mutableListOf<String>()
        val nextParts = mutableListOf<UIMessagePart>()
        var injectedAny = false

        fun formatPendingBlock(): String {
            val body = pendingReasoning.joinToString("\n\n")
            pendingReasoning.clear()
            return "$ORBIS_HISTORICAL_REASONING_OPEN_TAG\n$body\n$ORBIS_HISTORICAL_REASONING_CLOSE_TAG"
        }

        for (part in message.parts) {
            when (part) {
                is UIMessagePart.Reasoning -> {
                    val trimmed = part.reasoning.trim()
                    val manuallyExcluded = part.metadata?.get(REASONING_SCRUB_EXCLUDED_KEY) == JsonPrimitive(true)
                    if (trimmed.isNotEmpty() && !manuallyExcluded) {
                        pendingReasoning.add(trimmed)
                        injectedAny = true
                    }
                    // Drop the historical Reasoning wire part to avoid double-sending or
                    // provider signature rejections on historical turns.
                }

                is UIMessagePart.Text -> {
                    if (pendingReasoning.isNotEmpty()) {
                        val block = formatPendingBlock()
                        val merged = if (part.text.isBlank()) block else "$block\n\n${part.text}"
                        nextParts.add(part.copy(text = merged))
                    } else {
                        nextParts.add(part)
                    }
                }

                else -> {
                    if (pendingReasoning.isNotEmpty()) {
                        nextParts.add(UIMessagePart.Text(formatPendingBlock()))
                    }
                    nextParts.add(part)
                }
            }
        }

        if (pendingReasoning.isNotEmpty()) {
            nextParts.add(UIMessagePart.Text(formatPendingBlock()))
        }

        if (!injectedAny || nextParts.isEmpty()) {
            message
        } else {
            anyChanged = true
            message.copy(parts = nextParts)
        }
    }
    return if (anyChanged) projected else messages
}
