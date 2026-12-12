package me.rerere.asr

/** One server-VAD utterance. A stopped event alone does not contain the final transcript. */
data class ASRVoiceTurn(
    val itemId: String? = null,
    val speechEnded: Boolean = false,
    val finalText: String? = null,
    /** Offsets in the PCM sent on this recognizer connection, never callback wall-clock times. */
    val audioStartMs: Long? = null,
    val audioEndMs: Long? = null,
) {
    val isComplete: Boolean get() = speechEnded && finalText != null

    fun started(id: String, audioStartMs: Long? = null): ASRVoiceTurn {
        if (id.isBlank() || (itemId != null && itemId != id)) return this
        return copy(itemId = id, audioStartMs = audioStartMs?.takeIf { it >= 0 } ?: this.audioStartMs)
    }

    fun stopped(id: String, audioEndMs: Long? = null): ASRVoiceTurn = started(id).let {
        if (id.isNotBlank() && it.itemId == id) it.copy(speechEnded = true,
            audioEndMs = audioEndMs?.takeIf { ms -> ms >= 0 } ?: it.audioEndMs) else it
    }

    fun completed(id: String, text: String): ASRVoiceTurn = started(id).let {
        if (id.isNotBlank() && it.itemId == id) it.copy(finalText = text.trim()) else it
    }
}
