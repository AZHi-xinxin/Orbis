package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart

/** Hide only the host-added call audio in disposable human views, never in stored/model messages. */
internal fun UIMessagePart.isHiddenAudioObservation(): Boolean =
    this is UIMessagePart.Audio && metadata?.get("orbis_audio_observation_only") == JsonPrimitive(true)

internal fun List<UIMessagePart>.humanVisibleAudioParts(): List<UIMessagePart> =
    filterNot { it.isHiddenAudioObservation() }
