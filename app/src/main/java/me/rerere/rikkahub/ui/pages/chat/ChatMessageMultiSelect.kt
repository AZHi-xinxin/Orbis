package me.rerere.rikkahub.ui.pages.chat

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.canToggleManualReasoningScrub
import me.rerere.ai.provider.providers.openai.hasManualReasoningScrubExclusion
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.reasoning.canOptimizeHistoricalReasoning
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.isOrbisStickerCaption
import me.rerere.rikkahub.data.orbis.privateroom.hasPrivateRoomToolContent
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import kotlin.uuid.Uuid

internal enum class SelectHereDirection {
    /** Anchor is below (newer); pill floats near top-left as "↓ 选择到这里". */
    DOWN,
    /** Anchor is above (older); pill floats near bottom-left as "↑ 选择到这里". */
    UP,
}

internal data class SelectHereCandidate(
    val targetNodeId: Uuid,
    val direction: SelectHereDirection,
    val additionalCount: Int,
)

data class ChatMessageSelectionState(
    val active: Boolean = false,
    val selectedNodeIds: Set<Uuid> = emptySet(),
    val anchorNodeId: Uuid? = null,
) {
    fun enter(initialNodeId: Uuid): ChatMessageSelectionState = ChatMessageSelectionState(
        active = true,
        selectedNodeIds = setOf(initialNodeId),
        anchorNodeId = initialNodeId,
    )

    fun enterWithMultiple(
        nodeIds: Collection<Uuid>,
        anchor: Uuid? = nodeIds.lastOrNull(),
    ): ChatMessageSelectionState {
        val next = nodeIds.toSet()
        return ChatMessageSelectionState(
            active = true,
            selectedNodeIds = next,
            anchorNodeId = anchor?.takeIf { it in next } ?: next.lastOrNull(),
        )
    }

    fun exit(): ChatMessageSelectionState = ChatMessageSelectionState()

    fun toggle(nodeId: Uuid): ChatMessageSelectionState {
        if (!active) return enter(nodeId)
        return if (nodeId in selectedNodeIds) {
            val remaining = selectedNodeIds - nodeId
            val nextAnchor = if (anchorNodeId == nodeId) remaining.lastOrNull() else anchorNodeId
            copy(selectedNodeIds = remaining, anchorNodeId = nextAnchor)
        } else {
            copy(selectedNodeIds = selectedNodeIds + nodeId, anchorNodeId = nodeId)
        }
    }

    fun selectAll(orderedNodeIds: List<Uuid>): ChatMessageSelectionState =
        copy(
            active = true,
            selectedNodeIds = orderedNodeIds.toSet(),
            anchorNodeId = anchorNodeId?.takeIf { it in orderedNodeIds } ?: orderedNodeIds.lastOrNull(),
        )

    fun clearSelection(): ChatMessageSelectionState =
        copy(selectedNodeIds = emptySet(), anchorNodeId = null)

    fun pruneMissing(validNodeIds: Set<Uuid>): ChatMessageSelectionState {
        if (!active) return this
        val retained = selectedNodeIds.filterTo(LinkedHashSet()) { it in validNodeIds }
        val nextAnchor = anchorNodeId?.takeIf { it in retained } ?: retained.lastOrNull()
        return if (retained == selectedNodeIds && nextAnchor == anchorNodeId) this
        else copy(selectedNodeIds = retained, anchorNodeId = nextAnchor)
    }

    /**
     * Selects every message node inclusively between [anchorNodeId] and [targetNodeId]
     * along [orderedNodeIds], matching WeChat's "选择到这里" range-selection gesture.
     */
    fun selectRangeTo(
        orderedNodeIds: List<Uuid>,
        targetNodeId: Uuid,
    ): ChatMessageSelectionState {
        if (!active) return enter(targetNodeId)
        val anchorIdx = anchorNodeId?.let { orderedNodeIds.indexOf(it) } ?: -1
        val targetIdx = orderedNodeIds.indexOf(targetNodeId)
        if (anchorIdx < 0 || targetIdx < 0) {
            return copy(
                selectedNodeIds = selectedNodeIds + targetNodeId,
                anchorNodeId = targetNodeId,
            )
        }
        val start = minOf(anchorIdx, targetIdx)
        val end = maxOf(anchorIdx, targetIdx)
        val next = LinkedHashSet<Uuid>(selectedNodeIds.size + (end - start + 1))
        next.addAll(selectedNodeIds)
        for (i in start..end) {
            next.add(orderedNodeIds[i])
        }
        return copy(
            selectedNodeIds = next,
            anchorNodeId = targetNodeId,
        )
    }
}

/**
 * Determines whether a floating "↓ 选择到这里" or "↑ 选择到这里" pill should appear for the
 * currently visible message slice.
 *
 * - When the anchor is below the viewport (user scrolled up), offers `DOWN` targeting the top-most
 *   visible message if there is at least one unselected item between top-visible and anchor.
 * - When the anchor is above the viewport (user scrolled down), offers `UP` targeting the
 *   bottom-most visible message if there is at least one unselected item between anchor and bottom.
 * - When the anchor is still on screen (e.g. checked near the bottom while older unchecked messages
 *   sit above it), offers whichever side has more distance (at least [minOnScreenDistance]) and
 *   unselected items, preferring `DOWN` (top-left) on ties.
 */
internal fun computeSelectHereCandidate(
    orderedNodeIds: List<Uuid>,
    visibleNodeIds: List<Uuid>,
    state: ChatMessageSelectionState,
    minOnScreenDistance: Int = 1,
): SelectHereCandidate? {
    if (!state.active || state.anchorNodeId == null) return null
    if (orderedNodeIds.size < 2 || visibleNodeIds.isEmpty()) return null
    val anchorIdx = orderedNodeIds.indexOf(state.anchorNodeId)
    if (anchorIdx < 0) return null

    val firstVisId = visibleNodeIds.first()
    val lastVisId = visibleNodeIds.last()
    val firstVisIdx = orderedNodeIds.indexOf(firstVisId)
    val lastVisIdx = orderedNodeIds.indexOf(lastVisId)
    if (firstVisIdx < 0 || lastVisIdx < 0) return null

    fun missingIn(from: Int, to: Int): Int {
        var count = 0
        for (i in from..to) {
            if (orderedNodeIds[i] !in state.selectedNodeIds) count++
        }
        return count
    }

    // Case 1: Anchor is off-screen below viewport -> user scrolled upward.
    if (anchorIdx > lastVisIdx) {
        val missing = missingIn(firstVisIdx, anchorIdx)
        return if (missing > 0) SelectHereCandidate(firstVisId, SelectHereDirection.DOWN, missing) else null
    }
    // Case 2: Anchor is off-screen above viewport -> user scrolled downward.
    if (anchorIdx < firstVisIdx) {
        val missing = missingIn(anchorIdx, lastVisIdx)
        return if (missing > 0) SelectHereCandidate(lastVisId, SelectHereDirection.UP, missing) else null
    }

    // Case 3: Anchor is currently inside the visible range.
    val upSpan = anchorIdx - firstVisIdx
    val downSpan = lastVisIdx - anchorIdx
    val upMissing = if (upSpan >= minOnScreenDistance) missingIn(firstVisIdx, anchorIdx) else 0
    val downMissing = if (downSpan >= minOnScreenDistance) missingIn(anchorIdx, lastVisIdx) else 0

    return when {
        upMissing > 0 && downMissing > 0 -> {
            if (upSpan >= downSpan) SelectHereCandidate(firstVisId, SelectHereDirection.DOWN, upMissing)
            else SelectHereCandidate(lastVisId, SelectHereDirection.UP, downMissing)
        }
        upMissing > 0 -> SelectHereCandidate(firstVisId, SelectHereDirection.DOWN, upMissing)
        downMissing > 0 -> SelectHereCandidate(lastVisId, SelectHereDirection.UP, downMissing)
        else -> null
    }
}

internal data class ChatMessageSelectionSummary(
    val selectedNodes: List<MessageNode>,
    val selectedCount: Int,
    val optimizableMessageIds: List<Uuid>,
    val scrubToggleableMessageIds: List<Uuid>,
    val allScrubExcluded: Boolean,
    val allFavorited: Boolean,
    val hasCopyableText: Boolean,
)

internal fun summarizeSelectedMessages(
    allNodes: List<MessageNode>,
    selectedNodeIds: Set<Uuid>,
): ChatMessageSelectionSummary {
    if (selectedNodeIds.isEmpty()) {
        return ChatMessageSelectionSummary(
            selectedNodes = emptyList(),
            selectedCount = 0,
            optimizableMessageIds = emptyList(),
            scrubToggleableMessageIds = emptyList(),
            allScrubExcluded = false,
            allFavorited = false,
            hasCopyableText = false,
        )
    }
    val selected = allNodes.filter { it.id in selectedNodeIds }
    val optimizableIds = mutableListOf<Uuid>()
    val scrubIds = mutableListOf<Uuid>()
    var scrubExcludedCount = 0
    var hasCopyable = false

    for (node in selected) {
        val raw = node.currentMessage
        val isPrivate = raw.hasPrivateRoomToolContent()
        if (!isPrivate && raw.canOptimizeHistoricalReasoning()) {
            optimizableIds.add(raw.id)
        }
        if (!isPrivate && raw.canToggleManualReasoningScrub()) {
            scrubIds.add(raw.id)
            if (raw.hasManualReasoningScrubExclusion()) {
                scrubExcludedCount++
            }
        }
        if (!hasCopyable) {
            val safe = raw.privateRoomSafePresentation()
            if (safe.parts.filterIsInstance<UIMessagePart.Text>()
                    .any { !it.isOrbisStickerCaption() && it.text.isNotBlank() }
            ) {
                hasCopyable = true
            }
        }
    }

    return ChatMessageSelectionSummary(
        selectedNodes = selected,
        selectedCount = selected.size,
        optimizableMessageIds = optimizableIds,
        scrubToggleableMessageIds = scrubIds,
        allScrubExcluded = scrubIds.isNotEmpty() && scrubExcludedCount == scrubIds.size,
        allFavorited = selected.isNotEmpty() && selected.all { it.isFavorite },
        hasCopyableText = hasCopyable,
    )
}

internal fun formatSelectedMessagesForCopy(
    nodes: List<MessageNode>,
    assistantName: String,
    humanName: String,
): String {
    val cleanAssistant = assistantName.trim().ifBlank { "AI" }
    val cleanHuman = humanName.trim().ifBlank { "我" }
    return nodes.mapNotNull { node ->
        val safe = node.currentMessage.privateRoomSafePresentation()
        val text = safe.parts
            .filterIsInstance<UIMessagePart.Text>()
            .filterNot { it.isOrbisStickerCaption() }
            .joinToString("\n") { it.text.trim() }
            .trim()
        val body = text.ifBlank {
            when {
                safe.parts.any { it is UIMessagePart.Image } -> "[图片]"
                safe.parts.any { it is UIMessagePart.Audio } -> "[语音]"
                safe.parts.any { it is UIMessagePart.Video } -> "[视频]"
                safe.parts.any { it is UIMessagePart.Document } -> "[文件]"
                else -> ""
            }
        }
        if (body.isBlank()) null
        else {
            val speaker = when (safe.role) {
                MessageRole.USER -> cleanHuman
                MessageRole.ASSISTANT -> cleanAssistant
                else -> "系统"
            }
            if (nodes.size == 1) body else "$speaker：\n$body"
        }
    }.joinToString("\n\n")
}
