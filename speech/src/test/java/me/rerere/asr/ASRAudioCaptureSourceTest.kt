package me.rerere.asr

import android.media.MediaRecorder
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class ASRAudioCaptureSourceTest {
    @Test
    fun audioSourceMappingPreservesVoiceCommunicationAsAutoDefault() {
        assertEquals(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            ASRAudioCaptureSource.AUTO.toMediaRecorderAudioSource(),
        )
        assertEquals(
            MediaRecorder.AudioSource.MIC,
            ASRAudioCaptureSource.MIC.toMediaRecorderAudioSource(),
        )
        assertEquals(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            ASRAudioCaptureSource.VOICE_RECOGNITION.toMediaRecorderAudioSource(),
        )
    }

    @Test
    fun audioSourceSerializesWithStableWireNames() {
        val json = Json
        assertEquals("\"auto\"", json.encodeToString(ASRAudioCaptureSource.AUTO))
        assertEquals("\"mic\"", json.encodeToString(ASRAudioCaptureSource.MIC))
        assertEquals("\"voice_recognition\"", json.encodeToString(ASRAudioCaptureSource.VOICE_RECOGNITION))
        assertEquals(ASRAudioCaptureSource.VOICE_RECOGNITION, json.decodeFromString<ASRAudioCaptureSource>("\"voice_recognition\""))
    }

    @Test
    fun inputLevelHelpersClampSanitizeAndClassifySignalStatus() {
        assertEquals(0f, latestInputLevel(emptyList()), 0f)
        assertEquals(0f, latestInputLevel(listOf(Float.NaN)), 0f)
        assertEquals(1f, latestInputLevel(listOf(1.8f)), 0f)
        assertEquals(0f, latestInputLevel(listOf(-0.5f)), 0f)
        assertEquals(0.42f, peakInputLevel(listOf(0.95f, 0.01f, 0.42f, 0.10f), window = 3), 0.0001f)

        assertEquals(ASRInputSignalStatus.INACTIVE, classifyInputSignal(active = false, amplitudes = listOf(0.8f)))
        assertEquals(ASRInputSignalStatus.SILENT, classifyInputSignal(active = true, amplitudes = emptyList()))
        assertEquals(ASRInputSignalStatus.SILENT, classifyInputSignal(active = true, amplitudes = listOf(0.0f, 0.01f, 0.02f)))
        assertEquals(ASRInputSignalStatus.LOW, classifyInputSignal(active = true, amplitudes = listOf(0.05f, 0.09f)))
        assertEquals(ASRInputSignalStatus.ACTIVE, classifyInputSignal(active = true, amplitudes = listOf(0.02f, 0.35f, 0.01f)))
    }
}
