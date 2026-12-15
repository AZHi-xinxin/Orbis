package me.rerere.rikkahub.data.model

import me.rerere.ai.ui.UIMessage
import kotlin.uuid.Uuid

/**
 * Preserves silent pat messages appended into live state (e.g., via `orbis_pat` mid-turn or
 * human avatar double-tap while streaming) when an older in-flight snapshot is published on the
 * same compaction epoch. Deduplicates strictly by `patId` and message ID.
 */
fun withCommittedSilentPats(snapshot: Conversation, current: Conversation): Conversation {
    if (snapshot === current) return snapshot
    if (snapshot.id != current.id || snapshot.compactionEpoch != current.compactionEpoch) return snapshot
    val existingIds = snapshot.messageNodes.mapTo(HashSet()) { it.currentMessage.id }
    val existingPatIds = snapshot.messageNodes.mapNotNullTo(HashSet()) { it.currentMessage.orbisPat?.patId }
    val missingPats = current.messageNodes.filter { node ->
        val msg = node.currentMessage
        val pat = msg.orbisPat ?: return@filter false
        msg.id !in existingIds && pat.patId !in existingPatIds
    }
    if (missingPats.isEmpty()) return snapshot
    return snapshot.copy(messageNodes = snapshot.messageNodes + missingPats)
}

/**
 * Projects incoming generation messages onto [current] without allowing new assistant turns
 * to collide with, hide as an alternate branch, or displace silent pat nodes appended mid-turn.
 *
 * When [suffixCount] > 0 (earlier-message regeneration), mid-turn pat nodes are preserved inside
 * the editable tail right before the untouched protected suffix so `takeLast(suffixCount)` and
 * journal checkpoints stay aligned with the real suffix.
 */
fun projectMessagesPreservingMidTurnSilentPats(
    current: Conversation,
    messages: List<UIMessage>,
    initialMessageIds: Set<Uuid>,
    suffixCount: Int = 0,
    transformMessage: (UIMessage) -> UIMessage = { it },
): Conversation {
    val incomingIds = messages.mapTo(HashSet()) { it.id }
    val incomingPatIds = messages.mapNotNullTo(HashSet()) { it.orbisPat?.patId }
    val baseNodes = ArrayList<MessageNode>(current.messageNodes.size)
    val midTurnPats = ArrayList<MessageNode>()
    for (node in current.messageNodes) {
        val msg = node.currentMessage
        val pat = msg.orbisPat
        if (pat != null &&
            msg.id !in initialMessageIds &&
            msg.id !in incomingIds &&
            pat.patId !in incomingPatIds
        ) {
            midTurnPats.add(node)
        } else {
            baseNodes.add(node)
        }
    }
    val protectedSuffix = if (suffixCount > 0) baseNodes.takeLast(suffixCount) else emptyList()
    val editableNodes = if (suffixCount > 0) baseNodes.dropLast(suffixCount) else baseNodes
    val editable = current.copy(messageNodes = editableNodes)
    val projectedEditable = editable.updateCurrentMessages(messages.map(transformMessage))
    if (midTurnPats.isEmpty() && protectedSuffix.isEmpty()) return projectedEditable
    return projectedEditable.copy(
        messageNodes = projectedEditable.messageNodes + midTurnPats + protectedSuffix,
    )
}
