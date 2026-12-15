package me.rerere.rikkahub.ui.components.ai

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ChatAudioRoute
import me.rerere.rikkahub.data.model.chatAudioRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OrbisQuickVoiceNoteTest {

    @Test
    fun `bottom center stays in review zone while left and right upper zones resolve to cancel and direct send`() {
        val w = 1080f
        val h = 2400f
        // Resting on bottom hold bar -> REVIEW (default)
        assertEquals(QuickVoiceZone.REVIEW, resolveQuickVoiceZone(540f, 2240f, w, h))
        assertEquals(QuickVoiceZone.REVIEW, resolveQuickVoiceZone(260f, 2060f, w, h))
        // Sliding up-left onto cancel pill -> CANCEL
        assertEquals(QuickVoiceZone.CANCEL, resolveQuickVoiceZone(220f, 1820f, w, h))
        assertEquals(QuickVoiceZone.CANCEL, resolveQuickVoiceZone(100f, 1200f, w, h))
        // Sliding up-right onto direct-send pill -> DIRECT_SEND
        assertEquals(QuickVoiceZone.DIRECT_SEND, resolveQuickVoiceZone(860f, 1820f, w, h))
        assertEquals(QuickVoiceZone.DIRECT_SEND, resolveQuickVoiceZone(980f, 1300f, w, h))
        // Narrow center corridor remains REVIEW to prevent accidental flicks
        assertEquals(QuickVoiceZone.REVIEW, resolveQuickVoiceZone(540f, 1750f, w, h))
        // Guard invalid dimensions
        assertEquals(QuickVoiceZone.REVIEW, resolveQuickVoiceZone(100f, 100f, 0f, h))
    }

    @Test
    fun `release action protects against auto-send on limit timeout and empty captures`() {
        assertEquals(
            QuickVoiceReleaseAction.CANCELLED,
            decideQuickVoiceReleaseAction(QuickVoiceZone.CANCEL, autoStoppedByLimit = false, hasAudio = true),
        )
        assertEquals(
            QuickVoiceReleaseAction.CANCELLED,
            decideQuickVoiceReleaseAction(QuickVoiceZone.DIRECT_SEND, autoStoppedByLimit = false, hasAudio = false),
        )
        // Auto-stop at 2 minutes forces review instead of silently sending mid-sentence.
        assertEquals(
            QuickVoiceReleaseAction.OPEN_REVIEW,
            decideQuickVoiceReleaseAction(QuickVoiceZone.DIRECT_SEND, autoStoppedByLimit = true, hasAudio = true),
        )
        assertEquals(
            QuickVoiceReleaseAction.SEND_DIRECTLY,
            decideQuickVoiceReleaseAction(QuickVoiceZone.DIRECT_SEND, autoStoppedByLimit = false, hasAudio = true),
        )
        assertEquals(
            QuickVoiceReleaseAction.OPEN_REVIEW,
            decideQuickVoiceReleaseAction(QuickVoiceZone.REVIEW, autoStoppedByLimit = false, hasAudio = true),
        )
    }

    @Test
    fun `audio capability gates allow direct audio models without ASR while keeping text-only strict`() {
        assertFalse(canQuickRecordVoiceNote(asrAvailable = false, nativeAudioCapable = false, audioAnalysisCapable = false))
        assertTrue(canQuickRecordVoiceNote(asrAvailable = true, nativeAudioCapable = false, audioAnalysisCapable = false))
        assertTrue(canQuickRecordVoiceNote(asrAvailable = false, nativeAudioCapable = true, audioAnalysisCapable = false))
        assertTrue(canQuickRecordVoiceNote(asrAvailable = false, nativeAudioCapable = false, audioAnalysisCapable = true))

        assertFalse(canDirectSendVoiceNoteWithoutTranscript(nativeAudioCapable = false, audioAnalysisCapable = false))
        assertTrue(canDirectSendVoiceNoteWithoutTranscript(nativeAudioCapable = true, audioAnalysisCapable = false))
        assertTrue(canDirectSendVoiceNoteWithoutTranscript(nativeAudioCapable = false, audioAnalysisCapable = true))
    }

    @Test
    fun `pcm normalized level returns zero for silence and bounded level for loud audio`() {
        assertEquals(0f, computePcmNormalizedLevel(ByteArray(0)))
        assertEquals(0f, computePcmNormalizedLevel(ByteArray(160)))
        val loud = ByteBuffer.allocate(320).order(ByteOrder.LITTLE_ENDIAN)
        repeat(160) { loud.putShort(12000) }
        val level = computePcmNormalizedLevel(loud.array())
        assertTrue("Expected audible level > 0.5, got $level", level > 0.5f && level <= 1.0f)
    }

    @Test
    fun `quick voice capability aligns with chatAudioRoute auto two-way routing`() {
        val assistant = Assistant(
            name = "route-test",
            orbisNativeAudioInputEnabled = true,
            orbisAudioAnalysisEnabled = true,
        )
        val audioModel = Model(
            modelId = "gpt-6.3-astra",
            displayName = "Astra",
            type = ModelType.CHAT,
            supportsAudioInput = true,
        )
        val chatCompletionsProvider = ProviderSetting.OpenAI(
            name = "ST",
            apiKey = "k",
            baseUrl = "http://127.0.0.1:18905/v1",
            useResponseApi = false,
            models = listOf(audioModel),
        )
        val responsesOnlyProvider = chatCompletionsProvider.copy(useResponseApi = true)

        // Eligible native audio route -> NATIVE takes precedence over independent analysis
        val nativeRoute = assistant.chatAudioRoute(audioModel, chatCompletionsProvider)
        assertEquals(ChatAudioRoute.NATIVE, nativeRoute)
        assertTrue(canDirectSendVoiceNoteWithoutTranscript(nativeRoute == ChatAudioRoute.NATIVE, false))
        assertTrue(canQuickRecordVoiceNote(asrAvailable = false, nativeAudioCapable = true, audioAnalysisCapable = false))

        // Unsupported native wire (Responses API) -> automatically falls back to ANALYSIS
        val analysisRoute = assistant.chatAudioRoute(audioModel, responsesOnlyProvider)
        assertEquals(ChatAudioRoute.ANALYSIS, analysisRoute)
        assertTrue(canDirectSendVoiceNoteWithoutTranscript(false, analysisRoute == ChatAudioRoute.ANALYSIS))
        assertFalse(canDirectSendVoiceNoteWithoutTranscript(false, false))
    }
}
