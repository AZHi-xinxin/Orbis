package me.rerere.rikkahub.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation

private const val OBSERVATION_KEY = "orbis_audio_observation_v1"
private const val OBSERVATION_ONLY_KEY = "orbis_audio_observation_only"
private const val CALL_NATIVE_AUDIO_KEY = "orbis_call_native_audio_v1"

/** A narrow enrichment of one accepted human input, not a replacement of its text or history. */
internal class PreparedHumanAudioInput(private val before: UIMessage, private val after: UIMessage) {
    init {
        require(before.role == MessageRole.USER && before.copy(parts = after.parts) == after)
        require(after.parts.size >= before.parts.size)
        before.parts.forEachIndexed { index, original ->
            val prepared = after.parts[index]
            require(if (original is UIMessagePart.Audio && prepared is UIMessagePart.Audio)
                original.copy(metadata = JsonObject(original.metadata.orEmpty() - OBSERVATION_KEY)) ==
                    prepared.copy(metadata = JsonObject(prepared.metadata.orEmpty() - OBSERVATION_KEY))
                else original == prepared)
        }
        require(after.parts.drop(before.parts.size).all {
            it is UIMessagePart.Audio && (
                it.metadata?.get(OBSERVATION_ONLY_KEY) == JsonPrimitive(true) ||
                    it.metadata?.get(CALL_NATIVE_AUDIO_KEY) == JsonPrimitive(true)
                )
        })
    }

    fun applyTo(message: UIMessage): UIMessage {
        if (message.id != before.id || message.role != MessageRole.USER ||
            message.parts.size < before.parts.size) return message
        val parts = message.parts.mapIndexed { index, current ->
            val original = before.parts.getOrNull(index)
            val prepared = after.parts.getOrNull(index)
            if (current is UIMessagePart.Audio && original is UIMessagePart.Audio && prepared is UIMessagePart.Audio &&
                current.url == original.url &&
                current.metadata.orEmpty() - setOf(OBSERVATION_KEY, "voice_note_played") ==
                    original.metadata.orEmpty() - setOf(OBSERVATION_KEY, "voice_note_played")) {
                val observation = prepared.metadata?.get(OBSERVATION_KEY)
                if (observation == null) current else current.copy(metadata = JsonObject(
                    current.metadata.orEmpty() + (OBSERVATION_KEY to observation)))
            } else current
        }
        val additions = after.parts.drop(before.parts.size)
        // A call has text before its optional WAV is persisted. Never append to edited input.
        val updated = if (additions.isNotEmpty() && message.parts == before.parts) parts + additions else parts
        return if (updated == message.parts) message else message.copy(parts = updated)
    }

    fun applyTo(conversation: Conversation): Conversation = conversation.copy(messageNodes =
        conversation.messageNodes.map { node ->
            val messages = node.messages.map(::applyTo)
            if (messages == node.messages) node else node.copy(messages = messages)
        })
}
