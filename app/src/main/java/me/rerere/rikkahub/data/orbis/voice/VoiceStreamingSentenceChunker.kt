package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.orbis.privateroom.hasPrivateRoomToolContent
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomPublicParts
import me.rerere.rikkahub.ui.pages.chat.prepareVoiceCallSpokenText
import me.rerere.rikkahub.utils.extractQuotedContentAsText
import me.rerere.rikkahub.utils.removeBracketedContent
import me.rerere.rikkahub.utils.stripMarkdown
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight per-turn streaming channel bridging `GenerationLoop` incremental assistant text
 * (including spoken filler emitted right before a tool call) into live TTS sentence playback.
 */
class VoiceStreamingReplyChannel {
    val sentences: Channel<String> = Channel(Channel.UNLIMITED)
    val firstSentenceReady: CompletableDeferred<Boolean> = CompletableDeferred()
    private val mutableLiveText = MutableStateFlow("")
    val liveText: StateFlow<String> = mutableLiveText.asStateFlow()
    private val emitted = AtomicInteger(0)
    private val abortedFlag = AtomicBoolean(false)
    private val closedFlag = AtomicBoolean(false)

    val emittedCount: Int get() = emitted.get()
    val isAborted: Boolean get() = abortedFlag.get()

    fun updateLiveText(text: String) {
        if (!abortedFlag.get() && text.isNotBlank()) {
            mutableLiveText.value = text
        }
    }

    fun emitSentence(sentence: String): Boolean {
        val trimmed = sentence.trim()
        if (trimmed.isEmpty() || abortedFlag.get() || closedFlag.get()) return false
        val sent = sentences.trySend(trimmed).isSuccess
        if (sent) {
            emitted.incrementAndGet()
            firstSentenceReady.complete(true)
        }
        return sent
    }

    fun finish() {
        if (closedFlag.compareAndSet(false, true)) {
            firstSentenceReady.complete(emitted.get() > 0 && !abortedFlag.get())
            sentences.close()
        }
    }

    fun abort() {
        abortedFlag.set(true)
        firstSentenceReady.complete(false)
        if (closedFlag.compareAndSet(false, true)) {
            sentences.close()
        }
        // Drain any unconsumed queued sentences so a cancelled/interrupted turn never leaks audio.
        while (sentences.tryReceive().isSuccess) {
            // drain
        }
    }
}

internal data class VoiceAssistantTextSegment(
    val text: String,
    val finalized: Boolean,
)

/**
 * Extracts ordered public assistant text segments from the newly generated messages in a voice turn.
 * A text segment immediately followed by a [UIMessagePart.Tool] (or by a later assistant message)
 * is marked [VoiceAssistantTextSegment.finalized] = true so spoken filler like "我想一下，我查一下"
 * flushes immediately and plays in parallel while the lookup tool executes.
 */
internal fun extractVoiceAssistantSegments(
    assistantMessages: List<UIMessage>,
): List<VoiceAssistantTextSegment> {
    val segments = mutableListOf<VoiceAssistantTextSegment>()
    assistantMessages.forEachIndexed { msgIdx, message ->
        if (message.role != MessageRole.ASSISTANT || message.orbisRecalled || message.isCompactionSummary()) {
            return@forEachIndexed
        }
        val isLastMessage = msgIdx == assistantMessages.lastIndex
        val visibleParts = if (message.hasPrivateRoomToolContent()) {
            privateRoomPublicParts(message.parts, includePlaceholder = false)
        } else {
            message.parts
        }
        val currentText = StringBuilder()
        fun flushSegment(finalized: Boolean) {
            val content = currentText.toString()
            currentText.setLength(0)
            if (content.isNotBlank()) {
                segments += VoiceAssistantTextSegment(content, finalized)
            }
        }
        for (part in visibleParts) {
            when (part) {
                is UIMessagePart.Text -> {
                    if (part.text.isNotEmpty()) {
                        if (currentText.isNotEmpty()) currentText.append('\n')
                        currentText.append(part.text)
                    }
                }
                is UIMessagePart.Tool -> {
                    // Model transitioned into a tool call: flush any spoken filler immediately!
                    flushSegment(finalized = true)
                }
                else -> Unit
            }
        }
        flushSegment(finalized = !isLastMessage)
    }
    return segments
}

/**
 * Pure-JVM stateful streaming sentence chunker for live voice call turns:
 * - Emits the first short clause eagerly (on sentence enders or soft pause after >= 8 chars)
 *   so time-to-first-audio drops sharply without waiting for the entire reply.
 * - Flushes pre-tool spoken filler immediately when a [UIMessagePart.Tool] appears so TTS plays
 *   in parallel while the lookup tool runs.
 * - Respects `onlyReadQuoted` and `onlyReadOutsideBrackets` without leaking half-open brackets
 *   or unquoted stage directions during streaming.
 * - Idempotent cursor tracking guarantees zero duplicate playback when the turn finishes.
 */
internal class VoiceStreamingSentenceChunker(
    private val onlyReadQuoted: Boolean = false,
    private val onlyReadOutsideBrackets: Boolean = false,
    private val firstClauseSoftChars: Int = 6,
    private val longSentenceSoftChars: Int = 48,
) {
    private val segmentCursors = mutableListOf<Int>()
    private var emittedFirstClause = false
    private var emittedAny = false
    private var aborted = false

    fun abort() {
        aborted = true
    }

    fun hasEmittedAny(): Boolean = emittedAny

    fun onMessages(assistantMessages: List<UIMessage>): List<String> {
        if (aborted) return emptyList()
        val segments = extractVoiceAssistantSegments(assistantMessages)
        return drainSegments(segments, forceFinal = false)
    }

    fun finish(assistantMessages: List<UIMessage>, fullReplyFallback: String? = null): List<String> {
        if (aborted) return emptyList()
        val segments = extractVoiceAssistantSegments(assistantMessages)
        val out = drainSegments(segments, forceFinal = true).toMutableList()
        if (!emittedAny && out.isEmpty()) {
            val raw = fullReplyFallback?.takeIf { it.isNotBlank() }
                ?: segments.joinToString("\n") { it.text }
            val fallback = prepareVoiceCallSpokenText(raw, onlyReadQuoted, onlyReadOutsideBrackets)
            if (fallback.isNotBlank()) {
                emittedAny = true
                emittedFirstClause = true
                out += fallback
            }
        }
        return out
    }

    private fun drainSegments(
        segments: List<VoiceAssistantTextSegment>,
        forceFinal: Boolean,
    ): List<String> {
        val out = mutableListOf<String>()
        while (segmentCursors.size < segments.size) {
            segmentCursors.add(0)
        }
        for (i in segments.indices) {
            val seg = segments[i]
            val cursor = segmentCursors[i].coerceAtMost(seg.text.length)
            if (cursor >= seg.text.length) continue
            val isSegmentDone = forceFinal || seg.finalized
            val remaining = seg.text.substring(cursor)
            val extracted = extractReadyChunks(remaining, isSegmentDone)
            if (extracted.consumed > 0) {
                segmentCursors[i] = cursor + extracted.consumed
            }
            for (chunk in extracted.chunks) {
                if (chunk.isNotBlank()) {
                    emittedFirstClause = true
                    emittedAny = true
                    out += chunk
                }
            }
        }
        return out
    }

    private data class Extraction(val chunks: List<String>, val consumed: Int)

    private fun extractReadyChunks(remaining: String, isSegmentDone: Boolean): Extraction {
        if (remaining.isBlank()) {
            return Extraction(emptyList(), if (isSegmentDone) remaining.length else 0)
        }
        if (onlyReadQuoted) {
            return extractQuotedChunks(remaining, isSegmentDone)
        }
        val safeEnd = if (isSegmentDone) remaining.length else computeSafeStreamingEnd(remaining)
        if (safeEnd <= 0) return Extraction(emptyList(), 0)

        val chunks = mutableListOf<String>()
        var localPos = 0
        while (localPos < safeEnd) {
            val slice = remaining.substring(localPos, safeEnd)
            val breakOffset = findSentenceBreak(slice, eagerFirstClause = !emittedFirstClause)
            if (breakOffset > 0) {
                val rawPiece = remaining.substring(localPos, localPos + breakOffset)
                localPos += breakOffset
                cleanSpokenChunk(rawPiece)?.let { chunks += it }
            } else if (isSegmentDone) {
                val rawTail = remaining.substring(localPos, safeEnd)
                localPos = safeEnd
                cleanSpokenChunk(rawTail)?.let { chunks += it }
            } else {
                break
            }
        }
        return Extraction(chunks, localPos)
    }

    private fun extractQuotedChunks(remaining: String, isSegmentDone: Boolean): Extraction {
        val chunks = mutableListOf<String>()
        var consumed = 0
        var i = 0
        while (i < remaining.length) {
            val ch = remaining[i]
            val closeChar = QUOTE_PAIRS[ch]
            if (closeChar != null) {
                val closeIdx = remaining.indexOf(closeChar, startIndex = i + 1)
                if (closeIdx > i) {
                    val inner = remaining.substring(i + 1, closeIdx)
                    cleanSpokenChunk(inner)?.let { chunks += it }
                    consumed = closeIdx + 1
                    i = closeIdx + 1
                    continue
                } else {
                    // Unclosed quote while still streaming: wait for closing quote.
                    break
                }
            }
            i++
        }
        if (isSegmentDone && consumed < remaining.length) {
            val tail = remaining.substring(consumed)
            val extracted = tail.extractQuotedContentAsText()
            if (!extracted.isNullOrBlank()) {
                cleanSpokenChunk(extracted)?.let { chunks += it }
            }
            consumed = remaining.length
        }
        return Extraction(chunks, consumed)
    }

    /**
     * Prevents slicing inside an unclosed bracket `( ...` / `（ ...` when `onlyReadOutsideBrackets`
     * is enabled, or inside an unclosed markdown bold/code span `**...` / `` `... ``.
     */
    private fun computeSafeStreamingEnd(text: String): Int {
        var limit = text.length
        if (onlyReadOutsideBrackets) {
            var depthAscii = 0
            var depthFull = 0
            var firstUnclosedStart = -1
            for (idx in text.indices) {
                when (text[idx]) {
                    '(' -> {
                        if (depthAscii == 0 && depthFull == 0) firstUnclosedStart = idx
                        depthAscii++
                    }
                    ')' -> {
                        if (depthAscii > 0) depthAscii--
                        if (depthAscii == 0 && depthFull == 0) firstUnclosedStart = -1
                    }
                    '（' -> {
                        if (depthAscii == 0 && depthFull == 0) firstUnclosedStart = idx
                        depthFull++
                    }
                    '）' -> {
                        if (depthFull > 0) depthFull--
                        if (depthAscii == 0 && depthFull == 0) firstUnclosedStart = -1
                    }
                }
            }
            if ((depthAscii > 0 || depthFull > 0) && firstUnclosedStart >= 0) {
                limit = minOf(limit, firstUnclosedStart)
            }
        }
        // Hold back trailing unclosed markdown fence ``` if present.
        val fenceIdx = text.lastIndexOf("```")
        if (fenceIdx in 0 until limit) {
            val fenceCount = Regex("```").findAll(text.substring(0, limit)).count()
            if (fenceCount % 2 == 1) {
                limit = minOf(limit, fenceIdx)
            }
        }
        return limit
    }

    private fun findSentenceBreak(slice: String, eagerFirstClause: Boolean): Int {
        var visibleChars = 0
        var insideBracket = 0
        for (idx in slice.indices) {
            val ch = slice[idx]
            if (onlyReadOutsideBrackets) {
                if (ch == '(' || ch == '（') {
                    insideBracket++
                    continue
                }
                if (ch == ')' || ch == '）') {
                    if (insideBracket > 0) insideBracket--
                    continue
                }
                if (insideBracket > 0) continue
            }
            if (ch.isLetterOrDigit()) visibleChars++

            val isHardEnd = ch in HARD_SENTENCE_ENDERS ||
                (ch == '.' && isEnglishSentenceDot(slice, idx))
            if (isHardEnd && visibleChars >= 1) {
                var end = idx + 1
                while (end < slice.length && slice[end] in TRAILING_CLOSERS) end++
                return end
            }

            val isSoftPause = ch in SOFT_CLAUSE_PAUSES
            if (isSoftPause) {
                val threshold = if (eagerFirstClause) firstClauseSoftChars else longSentenceSoftChars
                if (visibleChars >= threshold) {
                    return idx + 1
                }
            }
        }
        return -1
    }

    private fun isEnglishSentenceDot(text: String, idx: Int): Boolean {
        val prev = text.getOrNull(idx - 1) ?: return false
        val next = text.getOrNull(idx + 1)
        // Avoid splitting decimals like "3.5" or version numbers "3.0.11".
        if (prev.isDigit() && next?.isDigit() == true) return false
        // Require trailing whitespace or end-of-slice for ASCII period to avoid splitting domains/paths.
        return next == null || next.isWhitespace() || next in TRAILING_CLOSERS
    }

    private fun cleanSpokenChunk(raw: String): String? {
        val afterBrackets = if (onlyReadOutsideBrackets) {
            raw.removeBracketedContent() ?: ""
        } else {
            raw
        }
        val cleaned = afterBrackets.stripMarkdown().trim()
        return cleaned.takeIf { it.isNotBlank() && it.any { ch -> ch.isLetterOrDigit() } }
    }

    private companion object {
        val HARD_SENTENCE_ENDERS = setOf('。', '！', '？', '!', '?', '\n', '…')
        val SOFT_CLAUSE_PAUSES = setOf('，', '、', '；', '：', ',', ';', '—')
        val TRAILING_CLOSERS = setOf('”', '’', '"', '\'', '」', '』', ')', '）', '】', ']')
        val QUOTE_PAIRS = mapOf(
            '“' to '”',
            '「' to '」',
            '『' to '』',
            '"' to '"',
        )
    }
}
