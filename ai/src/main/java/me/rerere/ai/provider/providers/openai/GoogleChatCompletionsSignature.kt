package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import me.rerere.ai.ui.GoogleChatCompletionsThoughtMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata

/** Only preserve the documented opaque signature, not arbitrary provider response fields. */
internal fun JsonObject.googleChatCompletionsSignatureMetadata(): JsonObject? {
    val extra = this["extra_content"] as? JsonObject ?: return null
    val google = extra["google"] as? JsonObject ?: return null
    val signature = google["thought_signature"] as? JsonPrimitive ?: return null
    if (!signature.isString || signature.content.isEmpty()) return null
    return GoogleChatCompletionsThoughtMetadata(signature.content).toMetadata()
}

/**
 * True when Google Vertex AI's OpenAI-compatible Chat Completions endpoint marks `delta.content`
 * or `message.content` as a thought summary via `extra_content.google.thought == true`.
 */
internal fun JsonObject.isGoogleChatCompletionsThought(): Boolean {
    val extra = this["extra_content"] as? JsonObject ?: return false
    val google = extra["google"] as? JsonObject ?: return false
    return (google["thought"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == true
}

private const val THOUGHT_OPEN_TAG = "<thought>"
private const val THOUGHT_CLOSE_TAG = "</thought>"

/**
 * Strips wrapper `<thought>` / `</thought>` tags when Google AI Studio (or a gateway normalizing
 * its chunks into `reasoning_content`) sends BOTH structured reasoning flags AND literal
 * `<thought>...</thought>` tags, leaving orphan closing `</thought>` (or `</thought></thought>`)
 * chunks in `delta.content` after thinking ends.
 */
internal class PairedThoughtTagStreamFilter {
    private var reasoningHeaderDone = false
    private val reasoningPrefix = StringBuilder()
    private var sawTaggedReasoning = false
    private var strippingLeadingCloseTags = false
    private var strippedAnyCloseTag = false
    private val closeTagPrefix = StringBuilder()

    fun filterReasoning(chunk: String): String {
        if (chunk.isEmpty()) return ""
        if (strippingLeadingCloseTags) {
            // A second reasoning burst in the same step before real body text started.
            reasoningHeaderDone = false
            reasoningPrefix.clear()
        }
        if (reasoningHeaderDone) {
            return if (sawTaggedReasoning && chunk.trim() == THOUGHT_CLOSE_TAG) "" else chunk
        }
        reasoningPrefix.append(chunk)
        return drainReasoningPrefix(eof = false)
    }

    fun filterContent(chunk: String): String {
        if (chunk.isEmpty()) return ""
        if (!strippingLeadingCloseTags) {
            if (!sawTaggedReasoning) return chunk
            strippingLeadingCloseTags = true
            strippedAnyCloseTag = false
            closeTagPrefix.clear()
        }
        closeTagPrefix.append(chunk)
        return drainCloseTagPrefix(eof = false)
    }

    fun flushPendingReasoning(): String {
        if (reasoningPrefix.isEmpty()) return ""
        return drainReasoningPrefix(eof = true)
    }

    fun flushPendingContent(): String {
        if (closeTagPrefix.isEmpty()) return ""
        return drainCloseTagPrefix(eof = true)
    }

    private fun drainReasoningPrefix(eof: Boolean): String {
        val out = StringBuilder()
        while (reasoningPrefix.isNotEmpty()) {
            val s = reasoningPrefix.toString()
            val trimmedStart = s.trimStart()
            if (trimmedStart.isEmpty()) {
                if (eof) {
                    if (!sawTaggedReasoning) out.append(s)
                    reasoningPrefix.clear()
                    reasoningHeaderDone = true
                }
                break
            }
            if (trimmedStart.startsWith(THOUGHT_OPEN_TAG)) {
                sawTaggedReasoning = true
                val leadingWsLen = s.length - trimmedStart.length
                reasoningPrefix.delete(0, leadingWsLen + THOUGHT_OPEN_TAG.length)
                // Keep looping in case Google emitted consecutive/nested leading `<thought>`.
                continue
            }
            if (!eof && THOUGHT_OPEN_TAG.startsWith(trimmedStart)) {
                // Wait for more bytes to decide if this is `<thought>`.
                break
            }
            // Non-tag real reasoning text reached.
            out.append(if (sawTaggedReasoning) trimmedStart else s)
            reasoningPrefix.clear()
            reasoningHeaderDone = true
            break
        }
        return out.toString()
    }

    private fun drainCloseTagPrefix(eof: Boolean): String {
        val out = StringBuilder()
        while (closeTagPrefix.isNotEmpty()) {
            val s = closeTagPrefix.toString()
            val trimmedStart = s.trimStart()
            if (trimmedStart.isEmpty()) {
                if (eof) {
                    if (!strippedAnyCloseTag) out.append(s)
                    closeTagPrefix.clear()
                    strippingLeadingCloseTags = false
                }
                break
            }
            if (trimmedStart.startsWith(THOUGHT_CLOSE_TAG)) {
                strippedAnyCloseTag = true
                val leadingWsLen = s.length - trimmedStart.length
                closeTagPrefix.delete(0, leadingWsLen + THOUGHT_CLOSE_TAG.length)
                // Keep looping to consume repeated `</thought></thought>` wrappers.
                continue
            }
            if (!eof && THOUGHT_CLOSE_TAG.startsWith(trimmedStart)) {
                // Wait for more bytes to decide if this is `</thought>`.
                break
            }
            // Real body text reached.
            out.append(s)
            closeTagPrefix.clear()
            strippingLeadingCloseTags = false
            sawTaggedReasoning = false
            break
        }
        return out.toString()
    }
}

internal fun stripPairedThoughtWrapperTags(
    reasoning: String?,
    content: String,
): Pair<String?, String> {
    if (reasoning.isNullOrEmpty()) return reasoning to content
    val filter = PairedThoughtTagStreamFilter()
    var cleanReasoning = filter.filterReasoning(reasoning) + filter.flushPendingReasoning()
    if (cleanReasoning.trimEnd().endsWith(THOUGHT_CLOSE_TAG) && reasoning.trimStart().startsWith(THOUGHT_OPEN_TAG)) {
        var r = cleanReasoning
        while (r.trimEnd().endsWith(THOUGHT_CLOSE_TAG)) {
            r = r.trimEnd().removeSuffix(THOUGHT_CLOSE_TAG)
        }
        cleanReasoning = r
    }
    val cleanContent = if (content.isNotEmpty()) {
        filter.filterContent(content) + filter.flushPendingContent()
    } else {
        content
    }
    return cleanReasoning to cleanContent
}

/** Outgoing copy only. Retain other metadata and the stored signature for a later Gemini turn. */
internal fun UIMessage.withoutGoogleChatCompletionsToolSignatures(): UIMessage = copy(parts = parts.map { part ->
    val metadata = part.metadata
    if (part is UIMessagePart.Tool && metadata?.containsKey("google_chat_completions_thought_signature") == true) {
        part.copy(metadata = JsonObject(metadata - "google_chat_completions_thought_signature").takeIf { it.isNotEmpty() })
    } else part
})
