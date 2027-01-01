package me.rerere.asr

import android.media.MediaRecorder
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Optional microphone capture source override for voice-call Bluetooth troubleshooting.
 * [AUTO] keeps the existing [MediaRecorder.AudioSource.VOICE_COMMUNICATION] default.
 */
@Serializable
enum class ASRAudioCaptureSource {
    @SerialName("auto")
    AUTO,

    @SerialName("mic")
    MIC,

    @SerialName("voice_recognition")
    VOICE_RECOGNITION,
}

fun ASRAudioCaptureSource.toMediaRecorderAudioSource(): Int = when (this) {
    ASRAudioCaptureSource.AUTO -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
    ASRAudioCaptureSource.MIC -> MediaRecorder.AudioSource.MIC
    ASRAudioCaptureSource.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION
}

enum class ASRInputSignalStatus {
    INACTIVE,
    SILENT,
    LOW,
    ACTIVE,
}

fun latestInputLevel(amplitudes: List<Float>): Float =
    amplitudes.lastOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f

fun peakInputLevel(amplitudes: List<Float>, window: Int = 8): Float {
    if (amplitudes.isEmpty() || window <= 0) return 0f
    var peak = 0f
    val start = (amplitudes.size - window).coerceAtLeast(0)
    for (i in start until amplitudes.size) {
        val sample = amplitudes[i]
        if (sample.isFinite()) {
            val clamped = sample.coerceIn(0f, 1f)
            if (clamped > peak) peak = clamped
        }
    }
    return peak
}

fun classifyInputSignal(active: Boolean, amplitudes: List<Float>): ASRInputSignalStatus {
    if (!active) return ASRInputSignalStatus.INACTIVE
    val latest = latestInputLevel(amplitudes)
    val peak = peakInputLevel(amplitudes, window = 8)
    val effective = maxOf(latest, peak)
    return when {
        effective < 0.03f -> ASRInputSignalStatus.SILENT
        effective < 0.14f -> ASRInputSignalStatus.LOW
        else -> ASRInputSignalStatus.ACTIVE
    }
}
