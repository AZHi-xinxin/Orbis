package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_REMINDER_MARKER
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.ai.compaction.isCompactionReminder
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import java.time.Instant
import kotlin.uuid.Uuid

internal data class ConversationMergePlan(
    val mergedNodes: List<MessageNode>,
    val addedNodeCount: Int,
    val insertedBeforePrimarySummaryCount: Int,
    val insertedAfterPrimarySummaryCount: Int,
    val mergedUpdateAt: Instant,
    val skippedSharedPrefixCount: Int = 0,
)

data class ConversationMergeResult(
    val primaryConversation: Conversation,
    val secondaryConversationId: Uuid,
    val addedNodeCount: Int,
    val insertedBeforePrimarySummaryCount: Int,
    val insertedAfterPrimarySummaryCount: Int,
    val stoppedSentinelCount: Int,
    val backupConversationId: Uuid?,
    val backupConversationTitle: String?,
    val rollbackAvailable: Boolean,
    val skippedSharedPrefixCount: Int = 0,
)

data class ConversationMergeUndoResult(
    val restoredConversation: Conversation,
    val restoredSentinelCount: Int,
    val secondaryTitle: String,
)

internal data class MergeAtomicTurn(
    val timestamp: LocalDateTime,
    val nodes: List<MessageNode>,
)

/**
 * Validates that two conversations under the same assistant can be merged.
 * Supports windows moved from other assistants and windows previously merged.
 */
internal fun validateConversationMergeEligibility(
    primary: Conversation,
    secondary: Conversation,
) {
    require(primary.id != secondary.id) { "不能将同一个窗口与自己合并。" }
    require(primary.assistantId == secondary.assistantId) {
        "只能合并同一个助手下的两个窗口，请先将窗口移至同一助手后再合并。"
    }
    require(!primary.isConsultation && !secondary.isConsultation) {
        "咨询室窗口不支持合并，请选择普通聊天窗口。"
    }
    require(secondary.messageNodes.isNotEmpty()) {
        "被合并窗口没有聊天记录，无需合并。"
    }
}

/**
 * Pure, deterministic conversation merge engine.
 *
 * - Keeps primary's original MessageNode/UIMessage identities and settings untouched.
 * - Deep-clones secondary's MessageNodes with fresh UUIDs and strips host event/voice/compaction markers
 *   so secondary's summaries remain readable without hijacking primary's compaction boundary.
 * - Groups each window's nodes into atomic dialogue turns (User + Assistant/Tool flow) and interleaves
 *   them via two-pointer chronological merge so neither window's internal order flips and no API turn pair splits.
 * - When primary has a compaction summary node, any secondary turn earlier than the summary's effective
 *   timeline anchor is merged strictly BEFORE primary's compaction summary; newer turns interleave AFTER it.
 */
/**
 * Counts leading nodes in [secondary] belonging to a shared fork prefix with [primary].
 * Forking preserves original [UIMessage.id]s across the copied prefix, so finding the last node
 * in [secondary] sharing any message ID with [primary] identifies the exact fork boundary even
 * when earlier nodes in [primary] were later edited, deleted, or compacted.
 */
internal fun countSharedForkPrefixNodes(
    primary: Conversation,
    secondary: Conversation,
): Int {
    if (primary.messageNodes.isEmpty() || secondary.messageNodes.isEmpty()) return 0
    val primaryMessageIds = primary.messageNodes
        .flatMap { it.messages }
        .mapTo(HashSet()) { it.id }
    val lastSharedIndex = secondary.messageNodes.indexOfLast { node ->
        node.messages.any { it.id in primaryMessageIds }
    }
    return if (lastSharedIndex >= 0) lastSharedIndex + 1 else 0
}

internal fun buildMergedConversationNodes(
    primary: Conversation,
    secondary: Conversation,
    now: Instant = Instant.now(),
    onlyNewBranchMessages: Boolean = false,
): ConversationMergePlan {
    validateConversationMergeEligibility(primary, secondary)

    val skippedSharedPrefixCount = if (onlyNewBranchMessages) {
        countSharedForkPrefixNodes(primary, secondary)
    } else 0
    val sourceSecondaryNodes = if (skippedSharedPrefixCount > 0) {
        secondary.messageNodes.drop(skippedSharedPrefixCount)
    } else {
        secondary.messageNodes
    }
    require(sourceSecondaryNodes.isNotEmpty()) {
        "被合并窗口在分叉后没有新增消息，无需合并。"
    }

    val existingNodeIds = primary.messageNodes.mapTo(HashSet()) { it.id }
    val existingMessageIds = primary.messageNodes
        .flatMap { it.messages }
        .mapTo(HashSet()) { it.id }

    val clonedSecondary = cloneSecondaryNodesForMerge(
        nodes = sourceSecondaryNodes,
        forbiddenNodeIds = existingNodeIds,
        forbiddenMessageIds = existingMessageIds,
    )

    val primarySummaryIndex = primary.messageNodes.indexOfLast { it.currentMessage.isCompactionSummary() }
    val mergedNodes: List<MessageNode>
    val beforeSummaryCount: Int
    val afterSummaryCount: Int

    if (primarySummaryIndex >= 0) {
        val primaryBefore = primary.messageNodes.subList(0, primarySummaryIndex)
        val primarySummaryNode = primary.messageNodes[primarySummaryIndex]
        val primaryAfter = primary.messageNodes.subList(primarySummaryIndex + 1, primary.messageNodes.size)

        val primaryBeforeTurns = groupNodesIntoMergeTurns(primaryBefore)
        val primaryAfterTurns = groupNodesIntoMergeTurns(primaryAfter)
        val secondaryTurns = groupNodesIntoMergeTurns(clonedSecondary)

        val summaryTime = primarySummaryNode.currentMessage.createdAt
        val firstAfterTime = primaryAfterTurns.firstOrNull()?.timestamp
        val summaryAnchorTime = if (firstAfterTime != null && firstAfterTime < summaryTime) {
            firstAfterTime
        } else {
            summaryTime
        }

        val (secondaryBeforeTurns, secondaryAfterTurns) = secondaryTurns.partition { turn ->
            turn.timestamp < summaryAnchorTime
        }

        val mergedBefore = twoPointerMergeTurns(primaryBeforeTurns, secondaryBeforeTurns)
        val mergedAfter = twoPointerMergeTurns(primaryAfterTurns, secondaryAfterTurns)

        mergedNodes = mergedBefore + listOf(primarySummaryNode) + mergedAfter
        beforeSummaryCount = secondaryBeforeTurns.sumOf { it.nodes.size }
        afterSummaryCount = secondaryAfterTurns.sumOf { it.nodes.size }
    } else {
        val primaryTurns = groupNodesIntoMergeTurns(primary.messageNodes)
        val secondaryTurns = groupNodesIntoMergeTurns(clonedSecondary)
        mergedNodes = twoPointerMergeTurns(primaryTurns, secondaryTurns)
        beforeSummaryCount = 0
        afterSummaryCount = clonedSecondary.size
    }

    require(mergedNodes.map { it.id }.distinct().size == mergedNodes.size) {
        "merge_duplicate_node_ids"
    }
    require(mergedNodes.all { it.messages.isNotEmpty() && it.selectIndex in it.messages.indices }) {
        "merge_invalid_branch_selection"
    }

    val mergedUpdateAt = maxOf(primary.updateAt, secondary.updateAt, now)
    return ConversationMergePlan(
        mergedNodes = mergedNodes,
        addedNodeCount = clonedSecondary.size,
        insertedBeforePrimarySummaryCount = beforeSummaryCount,
        insertedAfterPrimarySummaryCount = afterSummaryCount,
        mergedUpdateAt = mergedUpdateAt,
        skippedSharedPrefixCount = skippedSharedPrefixCount,
    )
}

/**
 * Pure chat-history-only backup of the primary window prior to merge.
 * Explicitly omits per-window settings (customSystemPrompt, orbisPrompt, modeInjectionIds,
 * lorebookIds, workspaceCwd, folderId, isPinned, consultation, and any sentinel bindings).
 */
internal fun createMergePrimaryBackup(
    primary: Conversation,
    at: Instant = Instant.now(),
): Conversation {
    val baseTitle = primary.title.ifBlank { "未命名窗口" }
    val clonedNodes = primary.messageNodes.map { node ->
        node.copy(
            id = Uuid.random(),
            messages = node.messages.map { message ->
                message.copy(
                    id = Uuid.random(),
                    orbisEvent = null,
                    orbisVoiceCallId = null,
                    orbisVoiceCallKind = null,
                )
            },
            isFavorite = false,
        )
    }
    return Conversation(
        id = Uuid.random(),
        assistantId = primary.assistantId,
        title = "$baseTitle · 合并前备份",
        messageNodes = clonedNodes,
        chatSuggestions = emptyList(),
        isPinned = false,
        createAt = at,
        updateAt = at,
        customSystemPrompt = null,
        orbisPrompt = OrbisConversationPrompt(),
        modeInjectionIds = emptySet(),
        lorebookIds = emptySet(),
        workspaceCwd = null,
        folderId = null,
        compactionEpoch = 0,
        consultation = null,
        newConversation = false,
    )
}

/**
 * Groups consecutive MessageNodes into atomic dialogue turns so merging never splits
 * a User prompt from its Assistant/Tool response chain, while allowing standalone
 * Assistant messages (e.g. proactive sentinel messages) to stay at their own timestamps.
 */
internal fun groupNodesIntoMergeTurns(nodes: List<MessageNode>): List<MergeAtomicTurn> {
    if (nodes.isEmpty()) return emptyList()
    val turns = mutableListOf<MergeAtomicTurn>()
    var currentNodes = mutableListOf<MessageNode>()

    fun flush() {
        if (currentNodes.isNotEmpty()) {
            val timestamp = currentNodes.first().currentMessage.createdAt
            turns += MergeAtomicTurn(timestamp = timestamp, nodes = currentNodes.toList())
            currentNodes = mutableListOf()
        }
    }

    for (node in nodes) {
        val role = node.currentMessage.role
        if (currentNodes.isEmpty()) {
            currentNodes += node
            continue
        }
        val prevRole = currentNodes.last().currentMessage.role
        val shouldStartNewTurn = when (role) {
            MessageRole.USER -> true
            MessageRole.SYSTEM -> true
            MessageRole.TOOL -> false
            MessageRole.ASSISTANT -> prevRole == MessageRole.ASSISTANT
        }
        if (shouldStartNewTurn) {
            flush()
        }
        currentNodes += node
    }
    flush()
    return turns
}

/**
 * Stable two-pointer chronological merge: preserves exact internal order of both primary
 * and secondary turns, placing primary first on timestamp ties.
 */
internal fun twoPointerMergeTurns(
    primaryTurns: List<MergeAtomicTurn>,
    secondaryTurns: List<MergeAtomicTurn>,
): List<MessageNode> {
    val result = ArrayList<MessageNode>(
        primaryTurns.sumOf { it.nodes.size } + secondaryTurns.sumOf { it.nodes.size }
    )
    var i = 0
    var j = 0
    while (i < primaryTurns.size && j < secondaryTurns.size) {
        if (secondaryTurns[j].timestamp < primaryTurns[i].timestamp) {
            result.addAll(secondaryTurns[j].nodes)
            j++
        } else {
            result.addAll(primaryTurns[i].nodes)
            i++
        }
    }
    while (i < primaryTurns.size) {
        result.addAll(primaryTurns[i].nodes)
        i++
    }
    while (j < secondaryTurns.size) {
        result.addAll(secondaryTurns[j].nodes)
        j++
    }
    return result
}

private fun cloneSecondaryNodesForMerge(
    nodes: List<MessageNode>,
    forbiddenNodeIds: MutableSet<Uuid>,
    forbiddenMessageIds: MutableSet<Uuid>,
): List<MessageNode> {
    fun freshUuid(forbidden: MutableSet<Uuid>): Uuid {
        while (true) {
            val candidate = Uuid.random()
            if (forbidden.add(candidate)) return candidate
        }
    }

    return nodes.map { node ->
        val clonedMessages = node.messages.map { message ->
            val sanitizedParts = if (message.isCompactionSummary() || message.isCompactionReminder()) {
                message.parts.map(::stripCompactionBoundaryMetadata)
            } else {
                message.parts
            }
            message.copy(
                id = freshUuid(forbiddenMessageIds),
                parts = sanitizedParts,
                orbisEvent = null,
                orbisVoiceCallId = null,
                orbisVoiceCallKind = null,
                usageContextInvalidated = true,
                orbisPreparedContextUsage = null,
            )
        }
        node.copy(
            id = freshUuid(forbiddenNodeIds),
            messages = clonedMessages,
            isFavorite = false,
        )
    }
}

@Suppress("DEPRECATION")
private fun stripCompactionBoundaryMetadata(part: UIMessagePart): UIMessagePart {
    val meta = part.metadata ?: return part
    if (COMPACTION_SUMMARY_MARKER !in meta && COMPACTION_REMINDER_MARKER !in meta) return part
    val filtered = meta.filterKeys { it != COMPACTION_SUMMARY_MARKER && it != COMPACTION_REMINDER_MARKER }
    val nextMeta: JsonObject? = if (filtered.isEmpty()) null else JsonObject(filtered)
    return when (part) {
        is UIMessagePart.Text -> part.copy(metadata = nextMeta)
        is UIMessagePart.Reasoning -> part.copy(metadata = nextMeta)
        is UIMessagePart.Image -> part.copy(metadata = nextMeta)
        is UIMessagePart.Video -> part.copy(metadata = nextMeta)
        is UIMessagePart.Audio -> part.copy(metadata = nextMeta)
        is UIMessagePart.Document -> part.copy(metadata = nextMeta)
        is UIMessagePart.Tool -> part.copy(metadata = nextMeta)
        is UIMessagePart.ServerTool -> part.copy(metadata = nextMeta)
        is UIMessagePart.ToolCall -> part.copy(metadata = nextMeta)
        is UIMessagePart.ToolResult -> part.copy(metadata = nextMeta)
        UIMessagePart.Search -> part
    }
}
