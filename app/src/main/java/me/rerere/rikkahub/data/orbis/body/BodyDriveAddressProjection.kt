package me.rerere.rikkahub.data.orbis.body

import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal data class BodyDriveAddressEdit(val original: UIMessage, val part: UIMessagePart.Text, val text: String)

/** Presentation only. It cannot grant a permit, resume an event, or modify its durable identity. */
internal class BodyDriveAddressProjection(private val edits: Map<kotlin.uuid.Uuid, BodyDriveAddressEdit>) {
    fun project(messages: List<UIMessage>): List<UIMessage> = messages.map { message ->
        val edit = edits[message.id] ?: return@map message
        if (message.role != edit.original.role || message.orbisEvent != edit.original.orbisEvent ||
            message.orbisVoiceCallId != edit.original.orbisVoiceCallId ||
            message.orbisVoiceCallKind != edit.original.orbisVoiceCallKind) return@map message
        val index = message.parts.indexOfFirst { it == edit.part }
        if (index < 0) message else message.copy(parts = message.parts.mapIndexed { i, part ->
            if (i == index) edit.part.copy(text = edit.text) else part
        })
    }.let { if (it == messages) messages else it }
}

/** A terminal private receipt proves the precise host envelope; authored reminders remain exact. */
internal suspend fun captureBodyDriveAddressProjection(messages: List<UIMessage>, assistantId: String,
    conversationId: String, address: HostUserAddress,
    readRecord: suspend (String, Long) -> BodyDriveDecisionMemory?): BodyDriveAddressProjection? {
    if (address.value.isEmpty()) return null
    val records = mutableMapOf<Pair<String, Long>, BodyDriveDecisionMemory?>()
    val edits = mutableMapOf<kotlin.uuid.Uuid, BodyDriveAddressEdit>()
    for (message in messages) {
        if (message.role != MessageRole.USER || message.orbisVoiceCallId != null || message.orbisVoiceCallKind != null) continue
        val event = message.orbisEvent ?: continue
        if (!event.source.startsWith("body_drive.")) continue
        if (!runCatching { java.util.UUID.fromString(event.eventId).toString() == event.eventId }.getOrDefault(false)) continue
        val occurredAt = event.occurredAt?.takeIf { it > 0 } ?: continue
        val first = message.parts.firstOrNull() as? UIMessagePart.Text ?: continue
        val key = event.eventId to occurredAt
        if (key !in records) records[key] = try { readRecord(event.eventId, occurredAt) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { null }
        val record = records[key] ?: continue
        if (record.eventId != event.eventId || record.assistantId != assistantId || record.conversationId != conversationId ||
            record.decision != "CONTINUE" || event.source != "body_drive.${record.reminders.first().ruleId}" ||
            event.occurredAt != record.at) continue
        val reminders = if (record.reminders.size == 1) record.reminders.single().prompt else
            "以下 ${record.reminders.size} 条私人驱动同轮触发，合并提醒一次；请综合决定是否行动。\n\n" +
                record.reminders.joinToString("\n\n") { "[驱动 ${it.ruleId}]\n${it.prompt}" }
        if (first.text != bodyDriveActionPrompt(reminders)) continue
        val addressed = bodyDriveActionPrompt(reminders, address)
        if (addressed != first.text) edits[message.id] = BodyDriveAddressEdit(message, first, addressed)
    }
    return edits.takeIf { it.isNotEmpty() }?.let(::BodyDriveAddressProjection)
}
