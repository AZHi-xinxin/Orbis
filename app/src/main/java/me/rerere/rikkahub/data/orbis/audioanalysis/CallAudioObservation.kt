package me.rerere.rikkahub.data.orbis.audioanalysis

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

internal const val CALL_OBSERVATION_MAX_CHARS = 60
internal const val CALL_AUDIO_ANALYSIS_BUDGET_MS = 10_000L
internal const val CALL_AUDIO_PROMPT_VERSION = "call-audio-observation-1-short"

// Typed host ownership survives time/template projections that may prefix the text part.
internal fun UIMessage.isOwnedCallAudioTurn(): Boolean = role == MessageRole.USER &&
    orbisVoiceCallKind == "turn" && orbisVoiceCallId?.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")) == true

internal fun UIMessagePart.Audio.isCallObservationAudio(): Boolean =
    metadata?.get("orbis_audio_observation_only") == JsonPrimitive(true)

/** Old records stay intact. Project only a whole short sentence, never cut off a qualification. */
internal fun compactCallObservation(value: String): String? {
    val text = value.trim()
    if (text.isEmpty()) return null
    if (text.length <= CALL_OBSERVATION_MAX_CHARS) return text
    val end = text.take(CALL_OBSERVATION_MAX_CHARS).indexOfLast { it in "。！？!?" }
    return if (end >= 0) text.substring(0, end + 1).trim().takeIf { it.isNotEmpty() } else null
}

internal fun UIMessagePart.Audio.callObservationNote(): String? {
    if (!isCallObservationAudio()) return null
    val observation = metadata?.get(AUDIO_OBSERVATION_KEY) as? JsonObject ?: return null
    if (observation["schema"] != JsonPrimitive(1) || observation["status"] != JsonPrimitive("completed")) return null
    val text = (observation["observation"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
    return compactCallObservation(text)
}

internal fun UIMessage.hasUsableCallObservation(): Boolean = isOwnedCallAudioTurn() &&
    parts.filterIsInstance<UIMessagePart.Audio>().any { it.callObservationNote() != null }
