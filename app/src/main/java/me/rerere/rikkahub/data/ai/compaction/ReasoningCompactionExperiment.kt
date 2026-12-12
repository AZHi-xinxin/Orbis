package me.rerere.rikkahub.data.ai.compaction

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.OrbisReasoningCompactionAudit
import me.rerere.rikkahub.data.model.OrbisReasoningExperimentRequest
import me.rerere.rikkahub.data.model.orbisCompactionSummaryHash
import kotlin.uuid.Uuid

internal const val REASONING_EXPERIMENT_MARKER = "orbis_reasoning_compaction_experiment"
internal const val REASONING_EXPERIMENT_TAIL_IDS = "reasoning_experiment_protocol_tail_ids"

/** The conversation switch includes this exact text in every advertised compact definition. */
internal const val REASONING_EXPERIMENT_COMPACT_HINT =
    "本次整理写成多组“我想：＋正文：”，组数按内容需要安排，各组正文合起来组成完整摘要。\n" +
        "每组先用单独一行“我想：”，随手记下此刻想到的。可以短、乱、没头没尾，也可以中途改主意；" +
        "吐槽、伤感、回忆过去、打算未来……等等自然想法都可以，但不在这里预演下一段。" +
        "没什么可写时，可以留空，也可以写一句“没什么想到的”。\n" +
        "再用单独一行“正文：”，写这一组的摘要。全部组写完后调用 compact。"

internal data class ReasoningCompactionSections(
    val status: String,
    val reasoning: String? = null,
    val summary: String? = null,
)

/** Parse authored visible text, never provider reasoning or tool output. No fuzzy matching. */
internal fun parseReasoningCompactionSections(text: String): ReasoningCompactionSections {
    data class Marker(val name: String, val start: Int, val contentStart: Int)
    val markers = mutableListOf<Marker>()
    val markerPattern = Regex("^(我想|正文)[：:]")
    val fencePattern = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
    var fenceChar: Char? = null
    var fenceLength = 0
    var quotedParagraph = false
    val listPattern = Regex("^ {0,3}(?:[-+*]|[0-9]{1,9}[.)])\\s+.*")
    var offset = 0
    text.splitToSequence('\n').forEach { lineWithCr ->
        val line = lineWithCr.removeSuffix("\r")
        val trimmed = line.trimStart()
        // A blockquote's lazy continuation stays quoted until a blank line. Four-space/tab
        // indented code and list items cannot act as top-level section delimiters either.
        if (fenceChar != null) {
            val candidate = fencePattern.matchEntire(line)
            if (candidate != null && candidate.groupValues[1].first() == fenceChar &&
                candidate.groupValues[1].length >= fenceLength && candidate.groupValues[2].isBlank()) {
                fenceChar = null
            }
        } else if (line.isBlank()) {
            quotedParagraph = false
        } else if (trimmed.startsWith('>') || listPattern.matches(line)) {
            quotedParagraph = true
        } else if (!quotedParagraph && !line.startsWith("    ") && !line.startsWith('\t')) {
            val fence = fencePattern.matchEntire(line)
            if (fence != null) {
                fenceChar = fence.groupValues[1].first()
                fenceLength = fence.groupValues[1].length
            } else {
                markerPattern.find(line)?.let {
                    markers += Marker(it.groupValues[1], offset, offset + it.range.last + 1)
                }
            }
        }
        offset += lineWithCr.length + 1
    }
    if (markers.groupingBy { it.name }.eachCount().values.any { it > 1 }) {
        return ReasoningCompactionSections("ambiguous_markers")
    }
    if (markers.isEmpty() || markers.map { it.name }.toSet().size < 2) {
        return ReasoningCompactionSections("missing_markers")
    }
    if (fenceChar != null || markers.size != 2 || markers[0].name != "我想" ||
        markers[1].name != "正文" || text.substring(0, markers[0].start).isNotBlank()) {
        return ReasoningCompactionSections("ambiguous_markers")
    }
    val reasoning = text.substring(markers[0].contentStart, markers[1].start).trim()
    val summary = text.substring(markers[1].contentStart).trim()
    if (summary.isEmpty()) return ReasoningCompactionSections("empty_section")
    return ReasoningCompactionSections("applied", reasoning, summary)
}

internal data class PreparedReasoningCompaction(
    val summary: UIMessage,
    val audit: OrbisReasoningCompactionAudit,
)

internal fun prepareReasoningCompaction(
    ordinarySummary: UIMessage,
    authoredText: String,
    request: OrbisReasoningExperimentRequest,
): PreparedReasoningCompaction {
    val parsed = parseReasoningCompactionSections(authoredText)
    val applied = parsed.status == "applied"
    val summaryText = if (applied) requireNotNull(parsed.summary) else authoredText
    val originalMetadata = ordinarySummary.parts.filterIsInstance<UIMessagePart.Text>().single().metadata
    fun metadata(section: String, value: String): JsonObject = buildJsonObject {
        originalMetadata?.forEach { (key, content) -> put(key, content) }
        put(REASONING_EXPERIMENT_MARKER, true)
        put("reasoning_experiment_request_id", request.id)
        put("reasoning_experiment_ordinal", request.ordinal)
        put("reasoning_experiment_parse_status", parsed.status)
        put("reasoning_experiment_source", "assistant_authored_visible_summary")
        put("reasoning_experiment_source_sha256", orbisCompactionSummaryHash(authoredText))
        put("reasoning_experiment_section", section)
        put("reasoning_experiment_section_sha256", orbisCompactionSummaryHash(value))
        // Match the legacy UIMessage.toText() hash (its non-Text part contributes one newline).
        // The exact Text and authored example each have independent section hashes above.
        put("summary_sha256", orbisCompactionSummaryHash(if (applied) "\n$summaryText" else summaryText))
    }
    val parts = buildList {
        if (applied) {
            val reasoning = requireNotNull(parsed.reasoning)
            val createdAt = ordinarySummary.createdAt.toInstant(TimeZone.currentSystemDefault())
            add(UIMessagePart.Reasoning(reasoning, createdAt = createdAt,
                finishedAt = createdAt, metadata = metadata("authored_example", reasoning)))
        }
        add(UIMessagePart.Text(summaryText, metadata("summary", summaryText)))
    }
    return PreparedReasoningCompaction(
        ordinarySummary.copy(parts = parts),
        OrbisReasoningCompactionAudit(
            requestId = request.id, requestOrdinal = request.ordinal, isTemplate = applied,
            summaryCharCount = summaryText.length, reasoningCharCount = parsed.reasoning?.length ?: 0,
            parseStatus = parsed.status, keepRecent = 0, protocolTailCount = 0,
            conversationId = request.conversationId, assistantId = request.assistantId,
        ),
    )
}

internal fun recordReasoningCompactionTail(summary: UIMessage, tail: List<UIMessage>): UIMessage =
    summary.copy(parts = summary.parts.map { part ->
        if (part is UIMessagePart.Text && part.metadata?.get(REASONING_EXPERIMENT_MARKER) == JsonPrimitive(true)) {
            part.copy(metadata = JsonObject(part.metadata.orEmpty() + (REASONING_EXPERIMENT_TAIL_IDS to
                JsonArray(tail.map { JsonPrimitive(it.id.toString()) }))))
        } else part
    })

/** Request-only projection. The durable messages, tool receipts and original archive stay intact.
 * The current tool continuation must keep every call/result. A later real USER opens the boundary.
 */
@Suppress("DEPRECATION")
fun projectReasoningExperimentSummaryOnly(messages: List<UIMessage>): List<UIMessage> {
    val summary = messages.firstOrNull()?.takeIf { it.isCompactionSummary() } ?: return messages
    val metadata = summary.parts.filterIsInstance<UIMessagePart.Text>().singleOrNull()?.metadata ?: return messages
    if (metadata[REASONING_EXPERIMENT_MARKER] != JsonPrimitive(true)) return messages
    val encoded = metadata[REASONING_EXPERIMENT_TAIL_IDS] as? JsonArray ?: return messages
    val ids = encoded.map { element ->
        val value = (element as? JsonPrimitive)?.contentOrNull ?: return messages
        runCatching { Uuid.parse(value) }.getOrNull() ?: return messages
    }
    if (ids.isEmpty() || ids.distinct().size != ids.size || summary.id in ids) return messages
    // The exact persisted protocol prefix must still be present in its original order.
    val tail = messages.drop(1).take(ids.size)
    if (tail.map { it.id } != ids) return messages
    val later = messages.drop(1 + ids.size)
    if (later.none { it.role == MessageRole.USER && !it.isSynthetic && it.orbisEvent == null }) return messages
    val parts = tail.flatMap { it.parts }
    if (parts.filterIsInstance<UIMessagePart.Tool>().any { !it.isExecuted } ||
        parts.filterIsInstance<UIMessagePart.ServerTool>().any { !it.isFinished }) return messages
    val calls = parts.filterIsInstance<UIMessagePart.ToolCall>().map { it.toolCallId }.toSet()
    val results = parts.filterIsInstance<UIMessagePart.ToolResult>().map { it.toolCallId }.toSet()
    val modernCalls = parts.filterIsInstance<UIMessagePart.Tool>().map { it.toolCallId }.toSet()
    if (!results.containsAll(calls) || !((calls + modernCalls).containsAll(results))) return messages
    fun toolId(part: UIMessagePart): String? = when (part) {
        is UIMessagePart.Tool -> part.toolCallId
        is UIMessagePart.ToolCall -> part.toolCallId
        is UIMessagePart.ToolResult -> part.toolCallId
        is UIMessagePart.ServerTool -> part.toolCallId
        else -> null
    }
    val tailToolIds = parts.mapNotNull(::toolId).toSet()
    // A retained external half of a tool pair must never lose its partner.
    if (later.any { it.parts.any { part -> toolId(part) in tailToolIds } }) return messages
    return listOf(summary) + later
}
