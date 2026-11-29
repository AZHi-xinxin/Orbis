package me.rerere.rikkahub.data.orbis.wake

import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.orbis.voice.*

/** Caller serializes this with microphone ingress. Never performs a model request. */
internal suspend fun closeSavedVoiceWakeBatches(
    repository: OrbisVoiceCallRepository, conversation: Conversation, manual: UIMessage,
    autoSummarize: Boolean, now: Long,
): List<OrbisVoiceCallRecord> {
    if (!isManualWakeBoundary(manual)) return emptyList()
    val messages = conversation.currentMessages
    val boundaryIndex = messages.indexOfFirst { it.id == manual.id && it.parts == manual.parts }
    if (boundaryIndex < 0) return emptyList()
    return repository.openWakeBatches(conversation.id.toString(), conversation.assistantId.toString())
        .filter { record ->
            // An asynchronous save receipt can arrive after the next microphone exchange.
            // Close only exchanges present before this human message, never a later wake.
            val wakeIndex = messages.indexOfFirst { it.orbisVoiceCallId == record.id && it.orbisVoiceCallKind == "wake" }
            if (wakeIndex >= 0) wakeIndex < boundaryIndex
            // A removed/compacted chat copy does not remove the separate raw transcript.
            else record.startedAtMs <= (manual.orbisUserMessageTime?.epochMillis
                ?: manual.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds())
        }.map { record ->
            repository.update(record.id) { live ->
                captureVoiceCallSource(live, conversation, true, now).copy(
                    wakeBoundaryMessageId = manual.id.toString(),
                    wakeAutoSummarize = live.wakeAutoSummarize && autoSummarize,
                    status = if (live.status == OrbisVoiceCallStatus.ACTIVE) OrbisVoiceCallStatus.ENDED else live.status,
                    endedAtMs = live.endedAtMs ?: now,
                    durationMs = live.durationMs ?: (now - live.startedAtMs).coerceAtLeast(0))
            }
        }
}
