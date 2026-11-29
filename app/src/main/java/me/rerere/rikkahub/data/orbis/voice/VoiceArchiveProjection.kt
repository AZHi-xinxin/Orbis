package me.rerere.rikkahub.data.orbis.voice

import android.content.Context
import kotlinx.coroutines.CancellationException
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import kotlin.uuid.Uuid

/** Shared by the card and request projection; a late reply cannot look successfully archived. */
internal fun voiceArchiveMatchesMessages(record: OrbisVoiceCallRecord, messages: List<UIMessage>): Boolean = try {
    val originals = JsonInstant.decodeFromString<List<MessageNode>>(record.sourceNodesJson ?: "[]")
        .map { it.currentMessage }.associateBy { it.id }
    val owned = messages.filter { it.orbisVoiceCallId == record.id }
    owned.isNotEmpty() && owned.all { m -> originals[m.id]?.let { it.role == m.role && it.parts == m.parts &&
        it.orbisVoiceCallId == m.orbisVoiceCallId && it.orbisVoiceCallKind == m.orbisVoiceCallKind } == true }
} catch (_: Exception) { false }

/** Exact-source request projection. Storage/export keep every original message and tool result. */
internal fun projectVoiceArchives(messages: List<UIMessage>, assistant: String, conversation: String,
    records: List<OrbisVoiceCallRecord>): List<UIMessage> {
    var projected = messages
    for (record in records) {
        if (record.isVoiceWake && !record.wakeAutoSummarize) continue
        if (record.assistantId != assistant || record.conversationId != conversation ||
            record.status !in setOf(OrbisVoiceCallStatus.ENDED, OrbisVoiceCallStatus.INTERRUPTED) ||
            record.archiveStatus != OrbisVoiceArchiveStatus.READY || record.summary.isNullOrBlank()) continue
        try {
            if (record.archiveAttemptSourceDigest != null && voiceArchiveSourceDigest(record) != record.archiveAttemptSourceDigest) continue
            val owned = projected.filter { it.orbisVoiceCallId == record.id }
            if (owned.isEmpty() || owned.any { it.orbisVoiceCallKind == "summary" }) continue
            // Branch edits and incomplete capture cannot be hidden by an older summary.
            if (!voiceArchiveMatchesMessages(record, owned)) continue
            val ids = owned.map { it.id }.toSet()
            val last = projected.indexOfLast { it.id in ids }
            val summary = UIMessage.assistant(record.summary).copy(
                id = Uuid.parse(java.util.UUID.nameUUIDFromBytes("voice-summary:${record.id}".toByteArray()).toString()),
                orbisVoiceCallId = record.id, orbisVoiceCallKind = "summary",
                parts = listOf(UIMessagePart.Text(record.summary), UIMessagePart.Text(
                    "【${record.interactionLabel}摘要 · ${record.archiveAuthorLabel()}；记录 ${record.id}。本次原文与工具记录已归档，可用 orbis_call_read 查询。】")),
            )
            projected = buildList { projected.forEachIndexed { index, message ->
                if (message.id !in ids) add(message)
                if (index == last) add(summary)
            } }
        } catch (_: Exception) { /* Missing/corrupt evidence leaves this call intact. */ }
    }
    return projected
}

internal suspend fun voiceArchiveProjection(context: Context, assistant: String, conversation: String,
    messages: List<UIMessage>): List<UIMessage> {
    val repository = OrbisVoiceCallRepository(context)
    val records = messages.mapNotNull { it.orbisVoiceCallId }.distinct().mapNotNull { id ->
        try { repository.get(id) } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
    }
    return projectVoiceArchives(messages, assistant, conversation, records)
}
