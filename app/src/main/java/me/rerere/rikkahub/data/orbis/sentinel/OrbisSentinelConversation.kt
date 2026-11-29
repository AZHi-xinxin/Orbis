package me.rerere.rikkahub.data.orbis.sentinel

import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

/**
 * Polling clocks/device facts must not deserialize the entire chat just to validate its owner.
 * Activity conditions and location report checks still need the actual selected messages.
 * No cache: edits, compaction, deletion and ownership changes are observed on the next read.
 * A returned summary is a read-only target check; never persist it as conversation history.
 */
internal suspend fun readSentinelConversation(
    rule: OrbisSentinelRule,
    readSummary: suspend (Uuid, Uuid) -> Conversation?,
    readHistory: suspend (Uuid) -> Conversation?,
    needsHistory: Boolean = rule.type == OrbisSentinelType.CHAT_IDLE || rule.type == OrbisSentinelType.AGREEMENT,
): Conversation? {
    val conversationId = Uuid.parse(rule.conversationId)
    val assistantId = Uuid.parse(rule.assistantId)
    val conversation = if (needsHistory) readHistory(conversationId)
        else readSummary(conversationId, assistantId)
    return conversation?.takeIf {
        it.id == conversationId && it.assistantId == assistantId && !it.isConsultation
    }
}
