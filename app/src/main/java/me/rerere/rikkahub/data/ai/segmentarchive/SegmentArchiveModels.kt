package me.rerere.rikkahub.data.ai.segmentarchive

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

const val SEGMENT_ARCHIVE_TOOL_NAME = "orbis_segment_archive"
const val SEGMENT_ARCHIVE_SUMMARY_MARKER = "orbis_segment_archive_summary"
const val SEGMENT_ARCHIVE_HEADER_MARKER = "orbis_segment_archive_header"
internal const val MAX_SEGMENT_ARCHIVES_PER_CONVERSATION = 64
internal const val MAX_SEGMENT_TITLE_CHARS = 120
internal const val MAX_SEGMENT_SUMMARY_CHARS = 16_000
internal const val MIN_SEGMENT_SUMMARY_CHARS = 10

internal val segmentArchiveJson = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

@Serializable
data class SegmentArchiveRecord(
    val id: String,
    val requestId: String,
    val assistantId: String,
    val conversationId: String,
    val title: String,
    val summary: String,
    val archiveAuthor: String = "ASSISTANT",
    val sourceMessageIds: List<String>,
    val sourceMessageDigests: Map<String, String>,
    val sourceDigest: String,
    val sourceMessagesJson: String,
    val approximateCharacters: Long,
    val toolCallCount: Int,
    val createdAtMs: Long,
    val restored: Boolean = false,
    val restoredAtMs: Long? = null,
    /** Cold-archived segments remain fully visible & restorable locally while sending 0 tokens to API prefix. */
    val coldArchived: Boolean = false,
    val coldArchivedAtMs: Long? = null,
) {
    val authorLabel: String
        get() = if (archiveAuthor == "ASSISTANT") "本助手整理" else archiveAuthor
}

@Serializable
data class SegmentArchiveState(
    val version: Int = 1,
    val assistantId: String,
    val conversationId: String,
    val archives: List<SegmentArchiveRecord> = emptyList(),
    // Keep old tool retries from re-archiving a deleted card without retaining its contents.
    val deletedRequestDigests: Set<String> = emptySet(),
)

data class SegmentTurnSummary(
    val turnIndex: Int,
    val startPosition: Int,
    val endPosition: Int,
    val messageCount: Int,
    val toolCallCount: Int,
    val approximateCharacters: Long,
    val userPreview: String,
    val assistantPreview: String,
    val mediaWarnings: List<String>,
)

data class SegmentArchivePreview(
    val eligible: Boolean,
    val reason: String? = null,
    val startPosition: Int,
    val endPosition: Int,
    val messageCount: Int = 0,
    val toolCallCount: Int = 0,
    val approximateCharacters: Long = 0L,
    val mediaWarnings: List<String> = emptyList(),
    val sourceDigest: String? = null,
    val sourceMessageIds: List<String> = emptyList(),
    val sourceMessageDigests: Map<String, String> = emptyMap(),
)

data class SegmentArchiveTokenEstimate(
    val sourceTokens: Long,
    val replacementTokens: Long,
    val savedTokens: Long,
)

/**
 * Local pre-send estimate of how many context tokens a segment archive saves.
 * Uses the same text-token estimator as context compaction; never a billing receipt.
 */
fun SegmentArchiveRecord.estimateTokenSavings(): SegmentArchiveTokenEstimate {
    val parsedMessages = runCatching {
        if (sourceMessagesJson.isBlank()) null
        else segmentArchiveJson.decodeFromString<List<me.rerere.ai.ui.UIMessage>>(sourceMessagesJson)
    }.getOrNull()
    val sourceTokens = if (!parsedMessages.isNullOrEmpty()) {
        me.rerere.rikkahub.data.ai.compaction.estimateCompactionTokens(parsedMessages)
    } else {
        (approximateCharacters / 2L).coerceAtLeast(if (approximateCharacters > 0L) 1L else 0L)
    }
    val replacementTokens = if (coldArchived) {
        0L
    } else {
        me.rerere.rikkahub.data.ai.compaction.estimateCompactionTextTokens(summary) +
            me.rerere.rikkahub.data.ai.compaction.estimateCompactionTextTokens(title) + 24L
    }
    return SegmentArchiveTokenEstimate(
        sourceTokens = sourceTokens,
        replacementTokens = replacementTokens,
        savedTokens = (sourceTokens - replacementTokens).coerceAtLeast(0L),
    )
}

fun SegmentArchivePreview.estimateSourceTokens(): Long =
    (approximateCharacters / 2L).coerceAtLeast(if (approximateCharacters > 0L) 1L else 0L)
