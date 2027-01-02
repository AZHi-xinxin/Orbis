package me.rerere.rikkahub.data.orbis

import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage

/** Only inspect the selected turn owned by this event, never another turn's reply. */
internal fun orbisEventCompletionState(messages: List<UIMessage>, recordId: String, hasError: Boolean): String {
    if (hasError) return "unknown"
    val index = messages.indexOfFirst { it.orbisEvent?.recordId == recordId }
    if (index < 0) return "unknown"
    val turn = messages.drop(index + 1).takeWhile { it.role != MessageRole.USER }
    if (turn.any { it.parts.any { part -> part is UIMessagePart.Tool && part.isPending } }) return "pending_tool"
    return if (turn.any { it.role == MessageRole.ASSISTANT && it.finishedAt != null && !it.parts.isEmptyInputMessage() }) "replied" else "unknown"
}

/** Resolve the inbox recordId of the USER turn that directly owns [messageId], even if newer turns follow. */
internal fun owningOrbisEventRecordId(messages: List<UIMessage>, messageId: Uuid): String? {
    val index = messages.indexOfFirst { it.id == messageId }
    if (index <= 0) return null
    return messages.subList(0, index).lastOrNull { it.role == MessageRole.USER }?.orbisEvent?.recordId
}

/**
 * Reconcile inbox entries stuck in `pending_tool` against the actual conversation messages when no
 * generation job is running. Genuine live pending tools stay `pending_tool`; resolved turns converge
 * to `replied`, and cleared/interrupted/compacted orphaned turns converge to `unknown`.
 */
internal fun reconcileStalePendingToolInboxEvents(
    inbox: OrbisEventInbox,
    conversationId: String,
    messages: List<UIMessage>,
    hasActiveJob: Boolean,
    reason: String = "stale_pending_tool_reconciled",
    nowMs: Long = System.currentTimeMillis(),
): List<OrbisInboxEvent> {
    if (hasActiveJob) return emptyList()
    val stuck = inbox.state.value.events.filter {
        it.conversationId == conversationId && it.state == "pending_tool"
    }
    if (stuck.isEmpty()) return emptyList()
    val settled = mutableListOf<OrbisInboxEvent>()
    for (event in stuck) {
        val nextState = orbisEventCompletionState(messages, event.id, hasError = false)
        if (nextState == "pending_tool") continue
        val error = if (nextState == "replied") null else reason
        inbox.mark(event.id, nextState, error = error, now = nowMs)
        inbox.get(event.id)?.let { settled.add(it) }
    }
    return settled
}
