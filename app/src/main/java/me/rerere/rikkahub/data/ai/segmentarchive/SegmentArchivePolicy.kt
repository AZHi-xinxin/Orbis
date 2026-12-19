package me.rerere.rikkahub.data.ai.segmentarchive

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isHumanThought
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.model.isOrbisLocationCard
import me.rerere.rikkahub.data.orbis.privateroom.isPrivateRoomToolPart
import me.rerere.rikkahub.utils.JsonInstant
import java.security.MessageDigest
import java.util.UUID
import kotlin.uuid.Uuid

internal fun segmentSha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

internal fun segmentMessageDigest(message: UIMessage): String =
    segmentSha256("${message.role.name}\n${JsonInstant.encodeToString(message.parts)}")

internal fun computeSegmentSourceDigest(
    orderedIds: List<String>,
    digestsById: Map<String, String>,
): String = segmentSha256(
    orderedIds.joinToString("\n") { id -> "$id:${digestsById.getValue(id)}" }
)

private fun estimateMessageCharacters(message: UIMessage): Long {
    var total = 0L
    for (part in message.parts) {
        when (part) {
            is UIMessagePart.Text -> total += part.text.length
            is UIMessagePart.Reasoning -> total += part.reasoning.length
            is UIMessagePart.Tool -> {
                total += part.toolName.length + part.input.length
                for (out in part.output) {
                    if (out is UIMessagePart.Text) total += out.text.length
                }
            }
            is UIMessagePart.Image -> total += 1200L
            is UIMessagePart.Video -> total += 2400L
            is UIMessagePart.Audio -> total += 600L
            is UIMessagePart.Document -> total += part.fileName.length + 256L
            else -> total += 64L
        }
    }
    return total
}

private fun collectMediaWarnings(messages: List<UIMessage>): List<String> {
    val warnings = linkedSetOf<String>()
    for (msg in messages) {
        for (part in msg.parts) {
            when (part) {
                is UIMessagePart.Image -> if (msg.role == MessageRole.USER) warnings += "包含人类发送的图片"
                is UIMessagePart.Video -> if (msg.role == MessageRole.USER) warnings += "包含人类发送的视频"
                is UIMessagePart.Audio -> if (msg.role == MessageRole.USER) warnings += "包含人类发送的语音"
                is UIMessagePart.Text -> if (part.isOrbisLocationCard()) warnings += "包含位置卡片"
                is UIMessagePart.Tool -> {
                    if (part.toolName in setOf("orbis_body", "orbis_desire", "orbis_photo_wall", "orbis_memory")) {
                        warnings += "包含身体/记忆/照片墙等陪伴工具记录"
                    }
                }
                else -> Unit
            }
        }
    }
    return warnings.toList()
}

private fun shortSnippet(message: UIMessage, maxChars: Int = 56): String {
    val text = message.parts
        .filterIsInstance<UIMessagePart.Text>()
        .filterNot { it.isHumanThought() }
        .joinToString(" ") { it.text.trim() }
        .replace(Regex("\\s+"), " ")
        .trim()
    if (text.isNotEmpty()) {
        return if (text.length <= maxChars) text else text.take(maxChars) + "…"
    }
    val toolNames = message.parts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName }.distinct()
    if (toolNames.isNotEmpty()) return "[工具: ${toolNames.take(3).joinToString(",")}]"
    return "[${message.role.name.lowercase()}]"
}

/**
 * Computes the exclusive upper bound index of archivable messages.
 * Always protects the most recent 2 USER turns so the live conversation tail is never archived.
 */
internal fun archivableUpperBoundExclusive(messages: List<UIMessage>): Int {
    val userIndices = messages.indices.filter { messages[it].role == MessageRole.USER }
    if (userIndices.size < 3) return 0
    return userIndices[userIndices.size - 2]
}

@Suppress("DEPRECATION")
private fun checkSliceEligible(
    messages: List<UIMessage>,
    start: Int,
    end: Int,
    activeArchivedIds: Set<String>,
): String? {
    if (messages.map { it.id }.distinct().size != messages.size) return "ambiguous_message_ids"
    if (start < 0 || end < start || end >= messages.size) return "position_out_of_range"
    val upperExclusive = archivableUpperBoundExclusive(messages)
    if (upperExclusive <= 0 || end >= upperExclusive) return "protected_recent_turns"
    if (messages[start].role != MessageRole.USER) return "start_must_be_user_turn"

    // End must be a complete finished assistant reply right before the next USER boundary.
    val nextIndex = end + 1
    if (nextIndex >= messages.size || messages[nextIndex].role != MessageRole.USER) {
        return "end_must_complete_turn_before_next_user"
    }
    val endMsg = messages[end]
    if (endMsg.role != MessageRole.ASSISTANT) {
        return "end_must_be_finished_assistant_reply"
    }

    val slice = messages.subList(start, end + 1)
    if (slice.size < 2) return "segment_too_short"
    if (slice.none { it.role == MessageRole.ASSISTANT }) return "segment_missing_assistant_reply"

    // `end < upperExclusive` and `messages[end + 1].role == USER` already guarantee every message
    // in `slice` belongs to a closed historical turn strictly older than the protected recent 2
    // user turns. Imported/legacy/network-interrupted historical assistant messages may legitimately
    // lack `finishedAt` while having no pending/unexecuted tools; allow them instead of blocking.
    for (msg in slice) {
        if (msg.id.toString() in activeArchivedIds) return "overlaps_existing_segment_archive"
        if (msg.role !in setOf(MessageRole.USER, MessageRole.ASSISTANT)) return "unsupported_message_role_in_segment"
        if (msg.orbisVoiceCallKind == "summary") return "contains_voice_archive_summary"
        for (part in msg.parts) {
            if (part.isPrivateRoomToolPart()) return "contains_private_room_content"
            if (part is UIMessagePart.Text && part.metadata?.get(COMPACTION_SUMMARY_MARKER) == JsonPrimitive(true)) {
                return "contains_compaction_summary"
            }
            if (part is UIMessagePart.Text && (
                    part.metadata?.get(SEGMENT_ARCHIVE_SUMMARY_MARKER) == JsonPrimitive(true) ||
                        part.metadata?.get(SEGMENT_ARCHIVE_HEADER_MARKER) == JsonPrimitive(true)
                    )
            ) {
                return "contains_segment_archive_summary"
            }
            when (part) {
                is UIMessagePart.Tool -> {
                    if (part.isPending || !part.isExecuted || part.toolCallId.isBlank()) {
                        return "contains_unexecuted_or_pending_tool"
                    }
                }
                is UIMessagePart.ToolCall, is UIMessagePart.ToolResult -> {
                    return "contains_legacy_split_tool_parts"
                }
                else -> Unit
            }
        }
    }
    return null
}

/** Lists individual archivable USER->ASSISTANT turns so the AI can choose exact start/end positions cleanly. */
fun listArchivableTurns(
    messages: List<UIMessage>,
    state: SegmentArchiveState,
): List<SegmentTurnSummary> {
    val activeIds = activeArchivedMessageIds(messages, state)
    val upperExclusive = archivableUpperBoundExclusive(messages)
    if (upperExclusive <= 0) return emptyList()
    val userIndices = messages.indices.filter { messages[it].role == MessageRole.USER && it <= upperExclusive }
    val turns = mutableListOf<SegmentTurnSummary>()
    var turnIdx = 0
    for (pair in userIndices.zipWithNext()) {
        val start = pair.first
        val end = pair.second - 1
        if (end < start || end >= upperExclusive) continue
        if (checkSliceEligible(messages, start, end, activeIds) != null) continue
        val slice = messages.subList(start, end + 1)
        val toolCount = slice.sumOf { it.getTools().size }
        val chars = slice.sumOf(::estimateMessageCharacters)
        turns += SegmentTurnSummary(
            turnIndex = turnIdx++,
            startPosition = start,
            endPosition = end,
            messageCount = slice.size,
            toolCallCount = toolCount,
            approximateCharacters = chars,
            userPreview = shortSnippet(messages[start]),
            assistantPreview = shortSnippet(messages[end]),
            mediaWarnings = collectMediaWarnings(slice),
        )
    }
    return turns
}

/** Previews a specific `[startPosition..endPosition]` range (inclusive) and computes its `source_digest`. */
fun previewSegmentArchiveRange(
    messages: List<UIMessage>,
    state: SegmentArchiveState,
    startPosition: Int,
    endPosition: Int,
): SegmentArchivePreview {
    val activeIds = activeArchivedMessageIds(messages, state)
    val rejection = checkSliceEligible(messages, startPosition, endPosition, activeIds)
    if (rejection != null) {
        return SegmentArchivePreview(
            eligible = false,
            reason = rejection,
            startPosition = startPosition,
            endPosition = endPosition,
        )
    }
    val slice = messages.subList(startPosition, endPosition + 1)
    val ids = slice.map { it.id.toString() }
    val digests = slice.associate { it.id.toString() to segmentMessageDigest(it) }
    val digest = computeSegmentSourceDigest(ids, digests)
    return SegmentArchivePreview(
        eligible = true,
        startPosition = startPosition,
        endPosition = endPosition,
        messageCount = slice.size,
        toolCallCount = slice.sumOf { it.getTools().size },
        approximateCharacters = slice.sumOf(::estimateMessageCharacters),
        mediaWarnings = collectMediaWarnings(slice),
        sourceDigest = digest,
        sourceMessageIds = ids,
        sourceMessageDigests = digests,
    )
}

/**
 * Checks whether an archived segment still matches the current conversation branch verbatim
 * (same IDs, contiguous order, unchanged roles & parts). Fail-closed on any edit/deletion/branch switch.
 */
fun segmentArchiveMatchRange(
    messages: List<UIMessage>,
    record: SegmentArchiveRecord,
): IntRange? {
    if (record.restored || record.sourceMessageIds.isEmpty()) return null
    val firstId = record.sourceMessageIds.first()
    val startIdx = messages.indexOfFirst { it.id.toString() == firstId }
    if (startIdx < 0) return null
    val endIdx = startIdx + record.sourceMessageIds.size - 1
    if (endIdx >= messages.size) return null
    for (offset in record.sourceMessageIds.indices) {
        val msg = messages[startIdx + offset]
        val expectedId = record.sourceMessageIds[offset]
        if (msg.id.toString() != expectedId) return null
        val expectedDigest = record.sourceMessageDigests[expectedId] ?: return null
        if (segmentMessageDigest(msg) != expectedDigest) return null
    }
    return startIdx..endIdx
}

fun segmentArchiveProjectionStatus(
    messages: List<UIMessage>,
    record: SegmentArchiveRecord,
): String = when {
    record.restored -> "restored"
    segmentArchiveMatchRange(messages, record) != null -> if (record.coldArchived) "cold_archived" else "active"
    record.sourceMessageIds.none { id -> messages.any { it.id.toString() == id } } -> "source_not_in_branch"
    else -> "source_changed"
}

private fun activeArchivedMessageIds(
    messages: List<UIMessage>,
    state: SegmentArchiveState,
): Set<String> {
    val result = mutableSetOf<String>()
    for (archive in state.archives) {
        if (!archive.restored && segmentArchiveMatchRange(messages, archive) != null) {
            result.addAll(archive.sourceMessageIds)
        }
    }
    return result
}

/**
 * Projects active, digest-verified segment archives into the outbound model input list without
 * mutating stored conversation messages.
 *
 * Each archived `[USER .. finished ASSISTANT]` span is replaced by a balanced `[USER header, ASSISTANT summary]`
 * pair so strict role alternation (`USER -> ASSISTANT -> USER`) is preserved across Claude, Gemini,
 * OpenAI, DeepSeek, and StillerBrain (ST).
 */
fun projectSegmentArchivesForRequest(
    messages: List<UIMessage>,
    state: SegmentArchiveState,
): List<UIMessage> {
    if (state.archives.none { !it.restored } || messages.isEmpty()) return messages
    var projected = messages
    for (record in state.archives) {
        if (record.restored) continue
        val range = segmentArchiveMatchRange(projected, record) ?: continue
        // Double check we never replace into an un-anchored live tail if messages shrank.
        val upperExclusive = archivableUpperBoundExclusive(projected)
        if (upperExclusive <= 0 || range.last >= upperExclusive) continue

        if (record.coldArchived) {
            // Cold-archived balanced [USER..ASSISTANT] span sends 0 tokens while staying 100% readable/restorable locally.
            projected = buildList(projected.size - (range.last - range.first + 1)) {
                addAll(projected.subList(0, range.first))
                if (range.last + 1 < projected.size) {
                    addAll(projected.subList(range.last + 1, projected.size))
                }
            }
            continue
        }

        val headerMsg = UIMessage.user(
            "【局部归档区间：${record.title}（原含 ${record.sourceMessageIds.size} 条对话，归档 ID：${record.id}）】"
        ).copy(
            id = Uuid.parse(UUID.nameUUIDFromBytes("segment-header:${record.id}".toByteArray()).toString()),
            parts = listOf(
                UIMessagePart.Text(
                    text = "【局部归档区间：${record.title}（原含 ${record.sourceMessageIds.size} 条对话，归档 ID：${record.id}）】",
                    metadata = buildJsonObject {
                        put(SEGMENT_ARCHIVE_HEADER_MARKER, true)
                        put("archive_id", record.id)
                    },
                )
            ),
        )
        val summaryMsg = UIMessage.assistant(record.summary).copy(
            id = Uuid.parse(UUID.nameUUIDFromBytes("segment-summary:${record.id}".toByteArray()).toString()),
            parts = listOf(
                UIMessagePart.Text(
                    text = record.summary,
                    metadata = buildJsonObject {
                        put(SEGMENT_ARCHIVE_SUMMARY_MARKER, true)
                        put("archive_id", record.id)
                        put("archive_author", record.archiveAuthor)
                    },
                ),
                UIMessagePart.Text(
                    text = "【局部归档摘要 · ${record.authorLabel}；归档 ID：${record.id}。" +
                        "原区间共 ${record.sourceMessageIds.size} 条消息已移出当前上下文（聊天原文完整保留），" +
                        "需要细节时可用 $SEGMENT_ARCHIVE_TOOL_NAME(action=\"read\", archive_id=\"${record.id}\") 分页回查。】",
                    metadata = buildJsonObject {
                        put(SEGMENT_ARCHIVE_SUMMARY_MARKER, true)
                        put("archive_id", record.id)
                    },
                ),
            ),
        )
        projected = buildList(projected.size - (range.last - range.first + 1) + 2) {
            addAll(projected.subList(0, range.first))
            add(headerMsg)
            add(summaryMsg)
            if (range.last + 1 < projected.size) {
                addAll(projected.subList(range.last + 1, projected.size))
            }
        }
    }
    return projected
}
