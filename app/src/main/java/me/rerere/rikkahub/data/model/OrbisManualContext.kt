package me.rerere.rikkahub.data.model

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.ai.compaction.estimateCompactionTokens
import me.rerere.rikkahub.data.ai.compaction.wholeCompactionToolTailStart
import me.rerere.rikkahub.data.db.MessageNodeBudget
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant
import java.util.Locale
import kotlin.uuid.Uuid

const val ORBIS_MANUAL_CONTEXT_MARKER = "orbis_manual_context"
const val ORBIS_MANUAL_CONTEXT_SUMMARY_MAX_CHARS = 20_000
private const val MANUAL_CAPACITY_DIAGNOSTIC_PROBE_BYTES = 4 * 1024 * 1024

enum class OrbisManualContextCapacityKind {
    SUMMARY_EXCEEDS_NODE_LIMIT,
    ORIGINAL_NODE_EXCEEDS_NODE_LIMIT,
    BOTH_EXCEED_NODE_LIMIT,
}

data class OrbisOversizedOriginalNode(
    val messageNumber: Int,
    val inArchivedPrefix: Boolean,
    val branchCount: Int,
    val encodedBytes: Int?,
)

class OrbisManualContextCapacityException(
    val kind: OrbisManualContextCapacityKind,
    override val message: String,
    val limitBytes: Int,
    val summaryEncodedBytes: Int? = null,
    val oversizedOriginals: List<OrbisOversizedOriginalNode> = emptyList(),
    val longestSummarySegments: List<Int> = emptyList(),
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/** An immutable local preview. Constructing it does not save, send, or execute anything. */
data class OrbisManualContextPreview(
    val conversationId: Uuid,
    val compactionEpoch: Long,
    val expectedFingerprint: String,
    val requestedArchiveCount: Int,
    val requestedSummary: String,
    val archivedCount: Int,
    val keptCount: Int,
    val beforeTokens: Long,
    val afterTokens: Long,
    val summaryText: String,
    val replacementNodes: List<MessageNode>,
    val metadata: OrbisCompactionMetadata,
    val summaryNodeBytes: Int = 0,
) {
    val additionalProtocolMessages: Int get() = requestedArchiveCount - archivedCount
}

private fun validateGeneratedManualSummaryParts(summaries: List<String>) {
    require(summaries.size in 1..me.rerere.rikkahub.data.ai.compaction.MANUAL_SUMMARY_MAX_PARTS && summaries.all { it.isNotBlank() })
    require(summaries.sumOf { it.length } <= me.rerere.rikkahub.data.ai.compaction.MANUAL_SUMMARY_MAX_TOTAL) {
        "摘要总量超过一百万字符，请先精简；草稿和原文保留。"
    }
    val oversizedMemoryIndex = summaries.indices.firstOrNull {
        me.rerere.rikkahub.data.orbis.memory.OrbisMemoryBudget.compactionCapacityError(generatedManualSummaryPart(summaries, it)) != null
    }
    require(oversizedMemoryIndex == null) {
        "第 ${oversizedMemoryIndex!! + 1} 段摘要超过记忆保存容量（单段上限 512 KiB），请先精简；草稿和原文保留。"
    }
}

private fun formatCapacityKiB(bytes: Int): String =
    String.format(Locale.US, "%.1f KiB", bytes / 1024.0)

private fun formatCapacityLimit(limitBytes: Int): String =
    "${limitBytes / 1024} KiB（$limitBytes 字节）"

private fun archiveProjectedMessages(messages: List<UIMessage>): List<UIMessage>? =
    if (messages.any { it.orbisEvent != null || it.orbisVoiceCallId != null || it.orbisVoiceCallKind != null }) {
        messages.map { it.copy(orbisEvent = null, orbisVoiceCallId = null, orbisVoiceCallKind = null) }
    } else null

private fun maxEncodedNodeBytes(
    messages: List<UIMessage>,
    archiveProjection: List<UIMessage>?,
    retainedProjection: List<UIMessage>?,
    limit: Int,
): Int? {
    var maxBytes = MessageNodeBudget.measureNodeOrNull(messages, limit) ?: return null
    if (archiveProjection != null) {
        val archivedBytes = MessageNodeBudget.measureNodeOrNull(archiveProjection, limit) ?: return null
        if (archivedBytes > maxBytes) maxBytes = archivedBytes
    }
    if (retainedProjection != null) {
        val retainedBytes = MessageNodeBudget.measureNodeOrNull(retainedProjection, limit) ?: return null
        if (retainedBytes > maxBytes) maxBytes = retainedBytes
    }
    return maxBytes
}

/**
 * Checks every node that `commitManual` will persist via `encodeMessageNodeMessages`
 * (the new summary node, every original node written to independent archive & rollback backup,
 * and every retained suffix node) using the exact same streaming UTF-8 JSON codec and
 * `MessageNodeBudget.MAX_NODE_BYTES` limit.
 */
internal fun requireManualContextStorageCapacity(
    originalNodes: List<MessageNode>,
    archivedCount: Int,
    summaryMessages: List<UIMessage>,
    retainedNodes: List<MessageNode>,
    generatedSummaries: List<String> = emptyList(),
): Int {
    val limit = MessageNodeBudget.MAX_NODE_BYTES
    val summaryBytes = MessageNodeBudget.measureNodeOrNull(summaryMessages, limit)
    val oversizedOriginals = mutableListOf<OrbisOversizedOriginalNode>()
    val canCompareRetained = retainedNodes.size == (originalNodes.size - archivedCount).coerceAtLeast(0)

    originalNodes.forEachIndexed { index, node ->
        val archiveProjection = archiveProjectedMessages(node.messages)
        val retainedProjection = if (canCompareRetained && index >= archivedCount) {
            retainedNodes[index - archivedCount].messages
        } else null
        val fits = maxEncodedNodeBytes(node.messages, archiveProjection, retainedProjection, limit) != null
        if (!fits) {
            val probedBytes = if (oversizedOriginals.size < 3) {
                maxEncodedNodeBytes(node.messages, archiveProjection, retainedProjection, MANUAL_CAPACITY_DIAGNOSTIC_PROBE_BYTES)
            } else null
            oversizedOriginals += OrbisOversizedOriginalNode(
                messageNumber = index + 1,
                inArchivedPrefix = index < archivedCount,
                branchCount = node.messages.size,
                encodedBytes = probedBytes,
            )
        }
    }

    if (summaryBytes != null && oversizedOriginals.isEmpty()) return summaryBytes

    val hasGeneratedDraft = generatedSummaries.isNotEmpty()
    val probedSummaryBytes = if (summaryBytes == null) {
        MessageNodeBudget.measureNodeOrNull(summaryMessages, MANUAL_CAPACITY_DIAGNOSTIC_PROBE_BYTES)
    } else summaryBytes
    val longestSegments = if (summaryBytes == null && hasGeneratedDraft) {
        generatedSummaries.indices
            .sortedByDescending { generatedSummaries[it].toByteArray(Charsets.UTF_8).size }
            .take(3)
            .map { it + 1 }
    } else emptyList()

    fun summarySizePhrase(): String = if (probedSummaryBytes != null) {
        val excess = (probedSummaryBytes - limit).coerceAtLeast(1)
        "编码后为 ${formatCapacityKiB(probedSummaryBytes)}（$probedSummaryBytes 字节），超出单条消息 ${formatCapacityLimit(limit)} 保存上限约 ${formatCapacityKiB(excess)}"
    } else {
        "编码后超过 4 MiB，远超单条消息 ${formatCapacityLimit(limit)} 保存上限"
    }

    fun longestSegmentsPhrase(): String = if (longestSegments.isEmpty()) "" else {
        val items = longestSegments.joinToString("、") { seg ->
            val segBytes = generatedSummaries[seg - 1].toByteArray(Charsets.UTF_8).size
            "第 $seg 段（约 ${formatCapacityKiB(segBytes)}）"
        }
        "最长段落：$items"
    }

    fun originalsSummaryPhrase(): String {
        val listed = oversizedOriginals.take(3).joinToString("、") { item ->
            val scope = if (item.inArchivedPrefix) "归档范围内" else "保留原文内"
            val branchNote = if (item.branchCount > 1) "，含 ${item.branchCount} 个分支" else ""
            val sizeNote = item.encodedBytes?.let { "，约 ${formatCapacityKiB(it)}" } ?: "，超过 4 MiB"
            "第 ${item.messageNumber} 条（$scope$branchNote$sizeNote）"
        }
        val tail = if (oversizedOriginals.size > 3) " 等共 ${oversizedOriginals.size} 条" else ""
        return "$listed$tail"
    }

    if (summaryBytes == null && oversizedOriginals.isNotEmpty()) {
        val segHint = longestSegmentsPhrase().let { if (it.isEmpty()) "" else "，$it" }
        val message = if (hasGeneratedDraft) {
            "合并后的分段摘要与原窗口旧原文同时超出单条 ${formatCapacityLimit(limit)} 本地保存上限：1) 摘要${summarySizePhrase()}$segHint；2) 原窗口有 ${oversizedOriginals.size} 条旧原文记录超限（${originalsSummaryPhrase()}），无法写入原文存档和回滚备份。请先保留原窗口和已付费草稿、另存已生成的摘要文本，暂不要在原草稿里白改摘要；因原窗口指纹校验保护，修改或拆分旧原文后，当前这份旧草稿将无法直接套用。"
        } else {
            "人工整理说明与原窗口旧原文同时超出单条 ${formatCapacityLimit(limit)} 本地保存上限：1) 整理说明${summarySizePhrase()}；2) 原窗口有 ${oversizedOriginals.size} 条旧原文记录超限（${originalsSummaryPhrase()}），无法写入原文存档和回滚备份。原聊天记录均已保留，未作任何修改。请先保留原文并处理超大旧记录，再缩短人工说明后重新整理。"
        }
        throw OrbisManualContextCapacityException(
            kind = OrbisManualContextCapacityKind.BOTH_EXCEED_NODE_LIMIT,
            message = message,
            limitBytes = limit,
            summaryEncodedBytes = probedSummaryBytes,
            oversizedOriginals = oversizedOriginals,
            longestSummarySegments = longestSegments,
        )
    }

    if (summaryBytes == null) {
        val message = if (hasGeneratedDraft) {
            val segHint = longestSegmentsPhrase().let { if (it.isEmpty()) "" else "（$it）" }
            "合并后的分段摘要${summarySizePhrase()}，暂无法作为单条消息保存。原聊天记录与已付费生成的分段草稿均已保留，无需重跑。请先另存要改的段落，再精简最长的几段摘要$segHint，点「保存本段修改」后重新预览。"
        } else {
            "人工整理说明${summarySizePhrase()}，暂无法保存；原聊天记录均已保留。请缩短人工说明后重新预览。"
        }
        throw OrbisManualContextCapacityException(
            kind = OrbisManualContextCapacityKind.SUMMARY_EXCEEDS_NODE_LIMIT,
            message = message,
            limitBytes = limit,
            summaryEncodedBytes = probedSummaryBytes,
            longestSummarySegments = longestSegments,
        )
    }

    val message = if (hasGeneratedDraft) {
        "原窗口中有 ${oversizedOriginals.size} 条旧原文记录本身超过单条 ${formatCapacityLimit(limit)} 本地保存上限（${originalsSummaryPhrase()}），因此无法写入原文存档和回滚备份。本次分段摘要本身未超限，原窗口与已付费草稿均已保留，未作任何修改。仅精简摘要无法解决该问题；请先保留原窗口和草稿并另存已生成的摘要文本——由于原窗口指纹保护，修改或拆分旧原文后，当前这份旧草稿将无法直接套用。"
    } else {
        "原窗口中有 ${oversizedOriginals.size} 条旧原文记录本身超过单条 ${formatCapacityLimit(limit)} 本地保存上限（${originalsSummaryPhrase()}），因此无法写入原文存档和回滚备份。原聊天记录未作任何修改，也未消耗模型额度（尚未创建付费草稿）。请先保留原窗口内容，处理超大旧记录后再重新规划或整理。"
    }
    throw OrbisManualContextCapacityException(
        kind = OrbisManualContextCapacityKind.ORIGINAL_NODE_EXCEEDS_NODE_LIMIT,
        message = message,
        limitBytes = limit,
        summaryEncodedBytes = summaryBytes,
        oversizedOriginals = oversizedOriginals,
    )
}

/** Generated through explicit per-segment requests, then reviewed by the human. */
fun prepareOrbisGeneratedContext(conversation: Conversation, archiveThroughCount: Int, summaries: List<String>): OrbisManualContextPreview {
    validateGeneratedManualSummaryParts(summaries)
    val base = prepareOrbisManualContextUnchecked(conversation, archiveThroughCount, "")
    val text = generatedManualSummaryText(summaries)
    val message = UIMessage.assistant(text).copy(parts = listOf(UIMessagePart.Text(text, buildJsonObject {
        put(COMPACTION_SUMMARY_MARKER, true); put(ORBIS_MANUAL_CONTEXT_MARKER, true)
        put("human_authored", false); put("generated_summary", true); put("human_reviewed", true)
    })))
    val retainedNodes = base.replacementNodes.drop(1)
    val summaryNodeBytes = requireManualContextStorageCapacity(
        originalNodes = conversation.messageNodes,
        archivedCount = base.archivedCount,
        summaryMessages = listOf(message),
        retainedNodes = retainedNodes,
        generatedSummaries = summaries,
    )
    val replacement = listOf(message.toMessageNode()) + retainedNodes
    val after = estimateCompactionTokens(replacement.map { it.currentMessage })
    return base.copy(
        summaryText = text,
        replacementNodes = replacement,
        afterTokens = after,
        summaryNodeBytes = summaryNodeBytes,
        metadata = base.metadata.copy(
            summaryMessageId = message.id,
            summaryText = text,
            afterTokens = after,
            manualSummaryParts = summaries,
        ),
    )
}

fun generatedManualSummaryText(summaries: List<String>): String =
    "[Orbis 人类请求分段生成并确认的历史摘要；可能经人类编辑]\n" +
        summaries.indices.joinToString("\n\n") { generatedManualSummaryPart(summaries, it) }

fun generatedManualSummaryPart(summaries: List<String>, index: Int): String =
    "【第 ${index + 1} / ${summaries.size} 段摘要】\n${summaries[index]}"

data class OrbisManualContextCommit(val archiveId: Uuid, val commit: OrbisCompactionCommit)

/** Persisted timestamps are milliseconds; ignore only sub-millisecond precision and transient UI fields. */
fun manualContextFingerprint(conversation: Conversation): String = orbisCompactionSummaryHash(
    JsonInstant.encodeToString(conversation.copy(
        createAt = Instant.ofEpochMilli(conversation.createAt.toEpochMilli()),
        updateAt = Instant.ofEpochMilli(conversation.updateAt.toEpochMilli()),
        customSystemPrompt = conversation.customSystemPrompt?.takeUnless { it.isEmpty() },
        workspaceCwd = conversation.workspaceCwd?.takeUnless { it.isEmpty() },
    )),
)

/** Select the prefix [1, archiveThroughCount], expanding the retained suffix for tool dependencies. */
fun prepareOrbisManualContext(
    conversation: Conversation,
    archiveThroughCount: Int,
    summary: String = "",
): OrbisManualContextPreview {
    val base = prepareOrbisManualContextUnchecked(conversation, archiveThroughCount, summary)
    val summaryNodeBytes = requireManualContextStorageCapacity(
        originalNodes = conversation.messageNodes,
        archivedCount = base.archivedCount,
        summaryMessages = base.replacementNodes.first().messages,
        retainedNodes = base.replacementNodes.drop(1),
    )
    return base.copy(summaryNodeBytes = summaryNodeBytes)
}

private fun prepareOrbisManualContextUnchecked(
    conversation: Conversation,
    archiveThroughCount: Int,
    summary: String = "",
): OrbisManualContextPreview {
    require(summary.length <= ORBIS_MANUAL_CONTEXT_SUMMARY_MAX_CHARS) { "人工整理说明最多 20000 个字符。" }
    require(archiveThroughCount in 1..conversation.messageNodes.size) { "请选择从第 1 条开始的有效归档范围。" }
    requireCompleteManualContextTools(conversation.currentMessages)
    val start = wholeCompactionToolTailStart(conversation.currentMessages, archiveThroughCount)
    require(start > 0) { "完整工具组需要保留全部记录；请选择更靠后的归档终点。" }
    val kept = conversation.messageNodes.drop(start).map { node ->
        node.copy(messages = node.messages.map { it.copy(usage = null) })
    }
    val text = if (summary.isBlank()) {
        "[Orbis 人工上下文整理说明]\n" +
            "人类已将本窗口开头的 $start 条记录移出活动上下文，完整原文另存于独立的“原文存档”窗口。" +
            "本段仅说明整理操作，没有生成或补写历史摘要；被归档的细节未包含在当前上下文中。"
    } else {
        "[Orbis 人工上下文整理说明；由人类提供]\n" + summary
    }
    val summaryMessage = UIMessage.assistant(text).copy(parts = listOf(UIMessagePart.Text(text, buildJsonObject {
        put(COMPACTION_SUMMARY_MARKER, true)
        put(ORBIS_MANUAL_CONTEXT_MARKER, true)
        put("human_authored", true)
        put("generated_summary", false)
    })))
    val replacement = listOf(summaryMessage.toMessageNode()) + kept
    val before = estimateCompactionTokens(conversation.currentMessages)
    val after = estimateCompactionTokens(replacement.map { it.currentMessage })
    return OrbisManualContextPreview(
        conversation.id, conversation.compactionEpoch, manualContextFingerprint(conversation),
        archiveThroughCount, summary.trim(), start, kept.size, before, after, text, replacement,
        OrbisCompactionMetadata(summaryMessage.id, text, kept.size, before, after,
            "manual_prefix_original_text_estimate", "manual_prefix_projected_text_estimate"),
    )
}

/** Recheck the exact source and suffix rather than trusting caller-supplied replacement nodes. */
internal fun validateManualContextReplacement(
    expected: Conversation,
    replacementNodes: List<MessageNode>,
    metadata: OrbisCompactionMetadata,
) {
    val start = expected.messageNodes.size - metadata.keepRecent
    require(start in 1..expected.messageNodes.size &&
        wholeCompactionToolTailStart(expected.currentMessages, start) == start) { "人工整理范围或工具边界已变化。" }
    requireCompleteManualContextTools(expected.currentMessages)
    val first = replacementNodes.firstOrNull() ?: error("缺少人工整理说明。")
    require(first.messages.size == 1 && first.selectIndex == 0) { "人工整理说明格式无效。" }
    val message = first.currentMessage
    val part = message.parts.singleOrNull() as? UIMessagePart.Text ?: error("人工整理说明必须为纯文本。")
    val generated = metadata.manualSummaryParts.isNotEmpty()
    if (generated) {
        validateGeneratedManualSummaryParts(metadata.manualSummaryParts)
        val expectedText = generatedManualSummaryText(metadata.manualSummaryParts)
        require(expectedText == part.text && metadata.summaryText == part.text) { "分段摘要与预览不一致。" }
        require(!metadata.captureLocalMemory && !metadata.preserveBranch && !metadata.retainOriginals)
    }
    require(message.role == MessageRole.ASSISTANT && message.id == metadata.summaryMessageId && message.usage == null &&
        part.metadata?.get(COMPACTION_SUMMARY_MARKER) == JsonPrimitive(true) &&
        part.metadata?.get(ORBIS_MANUAL_CONTEXT_MARKER) == JsonPrimitive(true) &&
        part.metadata?.get("human_authored") == JsonPrimitive(!generated) &&
        part.metadata?.get("generated_summary") == JsonPrimitive(generated) &&
        (!generated || part.metadata?.get("human_reviewed") == JsonPrimitive(true)) &&
        part.text == metadata.summaryText && (generated || part.text.length <= ORBIS_MANUAL_CONTEXT_SUMMARY_MAX_CHARS + 256)) {
        "人工整理说明或来源标记无效。"
    }
    require(expected.messageNodes.none { it.id == first.id || it.messages.any { old -> old.id == message.id } }) {
        "人工整理说明不得复用原文身份。"
    }
    val tail = expected.messageNodes.drop(start).map { node -> node.copy(messages = node.messages.map { it.copy(usage = null) }) }
    require(replacementNodes.drop(1) == tail) { "保留原文或分支已变化，未整理。" }
    require(metadata.beforeTokens == estimateCompactionTokens(expected.currentMessages) &&
        metadata.afterTokens == estimateCompactionTokens(replacementNodes.map { it.currentMessage })) { "人工整理预览已变化。" }
    // Verify the exact summary node and every original/retained node against the exact SQLite storage
    // codec & MAX_NODE_BYTES limit (using first.messages directly avoids timestamp-length drift).
    requireManualContextStorageCapacity(
        originalNodes = expected.messageNodes,
        archivedCount = start,
        summaryMessages = first.messages,
        retainedNodes = replacementNodes.drop(1),
        generatedSummaries = metadata.manualSummaryParts,
    )
}

@Suppress("DEPRECATION")
private fun requireCompleteManualContextTools(messages: List<UIMessage>) {
    val parts = messages.flatMap { it.parts }
    val tools = parts.filterIsInstance<UIMessagePart.Tool>()
    val calls = parts.filterIsInstance<UIMessagePart.ToolCall>().map { it.toolCallId }.toSet()
    val results = parts.filterIsInstance<UIMessagePart.ToolResult>().map { it.toolCallId }.toSet()
    require(tools.all { it.isExecuted } && calls.all { it in results || tools.any { tool -> tool.toolCallId == it } } &&
        results.all { it in calls || tools.any { tool -> tool.toolCallId == it } }) {
        "仍有未完成、待批准或不完整的工具组，请先处理工具，再整理上下文。"
    }
}

/** Independent identities and removed host bindings prevent archival use from updating old receipts
 * or voice records. Message parts, tool call IDs, original timestamps, usage and branches stay intact.
 */
internal fun createManualContextArchive(original: Conversation, at: Instant): Conversation = original.copy(
    id = Uuid.random(),
    title = original.title.ifBlank { "未命名窗口" } + " · 原文存档",
    messageNodes = original.messageNodes.map { node -> node.copy(
        id = Uuid.random(), messages = node.messages.map { it.copy(id = Uuid.random(),
            orbisEvent = null, orbisVoiceCallId = null, orbisVoiceCallKind = null) }, isFavorite = false,
    ) },
    chatSuggestions = emptyList(), isPinned = false, createAt = at, updateAt = at,
    compactionEpoch = 0, newConversation = false,
)

/** Reuse manual archival identities, attachments and routing without creating a model request.
 * Consultation windows are not ordinary chats and keep their existing archival policy.
 */
internal fun createAiCompactionBranch(original: Conversation, at: Instant): Conversation {
    require(!original.isConsultation) { "consultation_is_not_a_resumable_chat_branch" }
    return createManualContextArchive(original, at).copy(
        title = original.title.ifBlank { "未命名窗口" } + " · AI 压缩前原文",
    )
}
