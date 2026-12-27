package me.rerere.asr

enum class ASRStatus {
    Idle,
    Connecting,
    Listening,
    Stopping,
    Error
}

data class ASRState(
    val status: ASRStatus = ASRStatus.Idle,
    val isAvailable: Boolean = false,
    val transcript: String = "",
    val errorMessage: String? = null,
    val amplitudes: List<Float> = emptyList(),
    val voiceTurn: ASRVoiceTurn = ASRVoiceTurn(),
    val echoCancellationAvailable: Boolean = false,
    val echoCancellationActive: Boolean = false,
    val errorKind: ASRFailureKind? = null,
    /** False after a captured frame was not sent; provider offsets no longer index the local PCM. */
    val pcmTimelineAligned: Boolean = true,
    /** Actual microphone reported by AudioRecord.routedDevice while actively recording; null if inactive or unreported. */
    val routedInputDevice: ASRInputDeviceInfo? = null,
) {
    val isRecording: Boolean
        get() = status == ASRStatus.Connecting || status == ASRStatus.Listening || status == ASRStatus.Stopping
}
