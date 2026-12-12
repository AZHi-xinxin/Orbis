package me.rerere.rikkahub.data.orbis.activities

import kotlinx.coroutines.CancellationException
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.workshop.WorkshopJob
import me.rerere.rikkahub.data.orbis.workshop.WorkshopStatus
import me.rerere.rikkahub.data.orbis.workshop.visibleToAi
import me.rerere.rikkahub.data.orbis.workshop.canNotifyConversation
import me.rerere.rikkahub.data.orbis.workshop.workshopResultNotification
import java.util.UUID
import kotlin.uuid.Uuid

private data class ActivityResultAddressEdit(val original: UIMessage, val part: UIMessagePart.Text, val text: String)

/** Frozen request edits survive prepended provenance parts, never changes to their original payload. */
internal class ActivityResultAddressProjection private constructor(
    private val edits: Map<Uuid, ActivityResultAddressEdit>,
) {
    fun project(messages: List<UIMessage>): List<UIMessage> = messages.map { message ->
        val edit = edits[message.id] ?: return@map message
        if (message.role != edit.original.role || message.orbisEvent != edit.original.orbisEvent) return@map message
        val index = message.parts.withIndex().filter { it.value == edit.part }.singleOrNull()?.index ?: return@map message
        message.copy(parts = message.parts.mapIndexed { i, part ->
            if (i == index) edit.part.copy(text = edit.text) else part
        })
    }.let { if (it == messages) messages else it }

    companion object {
        /** No directory scan: at most one existing job read for each valid result source. */
        suspend fun capture(messages: List<UIMessage>, assistantId: String, conversationId: String,
            address: HostUserAddress, readJob: suspend (String) -> WorkshopJob?): ActivityResultAddressProjection? {
            if (address.value.isEmpty()) return null
            val jobs = mutableMapOf<String, WorkshopJob?>()
            val edits = mutableMapOf<Uuid, ActivityResultAddressEdit>()
            for (message in messages) {
                if (message.role != MessageRole.USER) continue
                val event = message.orbisEvent ?: continue
                if (event.recordId != message.id.toString()) continue
                val first = message.parts.firstOrNull() as? UIMessagePart.Text ?: continue
                val replacement = when {
                    event.source == "pet_room.$assistantId" && canonicalUuid(assistantId) &&
                        canonicalUuid(event.eventId) && first.text.startsWith(PET_NOTICE_PREFIX) ->
                        petNoticeText(first.text.removePrefix(PET_NOTICE_PREFIX), address)
                    event.source.startsWith("image_workshop.") -> {
                        val id = event.source.removePrefix("image_workshop.")
                        if (!canonicalUuid(id) || event.eventId != "result-$id") continue
                        if (id !in jobs) jobs[id] = try { readJob(id) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { null }
                        val job = jobs[id] ?: continue
                        if (job.id != id || !job.visibleToAi(assistantId, conversationId) || !job.canNotifyConversation() ||
                            job.status in setOf(WorkshopStatus.QUEUED, WorkshopStatus.RUNNING) ||
                            first.text != workshopResultNotification(job)) continue
                        workshopResultNotification(job, address)
                    }
                    else -> null
                }
                if (replacement != null && replacement != first.text)
                    edits[message.id] = ActivityResultAddressEdit(message, first, replacement)
            }
            return edits.takeIf { it.isNotEmpty() }?.let(::ActivityResultAddressProjection)
        }
    }
}

private fun canonicalUuid(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

internal suspend fun captureActivityResultAddressProjection(messages: List<UIMessage>, assistantId: String,
    conversationId: String, address: HostUserAddress,
    readJob: suspend (String) -> WorkshopJob?): ActivityResultAddressProjection? =
    ActivityResultAddressProjection.capture(messages, assistantId, conversationId, address, readJob)
