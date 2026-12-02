package me.rerere.rikkahub.data.orbis.audioanalysis

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import org.junit.Assert.*
import org.junit.Test

class AudioAnalysisProjectionTest {
    private fun observed(status: String = "completed", only: Boolean = false, voice: Boolean = true) = UIMessagePart.Audio("file:///unused.wav",
        JsonObject((if (voice) orbisVoiceNoteMetadata("用户已改文字", "原ASR") else emptyMap()) + buildJsonObject {
            put("orbis_audio_observation_only", only)
            put(AUDIO_OBSERVATION_KEY, buildJsonObject { put("schema", 1); put("status", status)
                put("observation", "一处停顿，原因不明。"); put("transcript", "我、我……") })
        }))

    @Test fun requestCopyKeepsEditedTextAndLabelsIndependentTranscriptionWithoutChangingOriginal() {
        val audio = observed(); val original = UIMessage(role = MessageRole.USER, parts = listOf(audio))
        val projected = original.withVoiceNoteTranscripts()
        val text = (projected.parts.single() as UIMessagePart.Text).text
        assertTrue(text.contains("[语音条转写] 用户已改文字")); assertTrue(text.contains("原声模型独立转写")); assertTrue(text.contains("我、我……"))
        assertEquals(audio, original.parts.single()); assertSame(original.parts.single(), audio)
        assertEquals(projected, projected.withVoiceNoteTranscripts())
    }

    @Test fun callObservationOnlyDoesNotDuplicateAsrOrIndependentTranscription() {
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("原句文字"), observed(only = true)))
        val text = (message.withVoiceNoteTranscripts().parts[1] as UIMessagePart.Text).text
        assertTrue(text.contains("一处停顿")); assertFalse(text.contains("用户已改文字")); assertFalse(text.contains("我、我……"))
        assertEquals(message.parts[0], message.withVoiceNoteTranscripts().parts[0])
    }

    @Test fun plainAttachmentFailureIsExplicitWhileDisabledAndAiAudioKeepOldBehavior() {
        val failed = UIMessage(role = MessageRole.USER, parts = listOf(observed(status = "unconfirmed", voice = false)))
        assertTrue((failed.withVoiceNoteTranscripts().parts.single() as UIMessagePart.Text).text.contains("尚未解析"))
        val raw = UIMessagePart.Audio("file:///old.wav")
        val old = UIMessage(role = MessageRole.USER, parts = listOf(raw))
        assertEquals(old, old.withVoiceNoteTranscripts())
        val ai = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(observed(voice = false)))
        assertEquals(ai, ai.withVoiceNoteTranscripts())
    }
}
