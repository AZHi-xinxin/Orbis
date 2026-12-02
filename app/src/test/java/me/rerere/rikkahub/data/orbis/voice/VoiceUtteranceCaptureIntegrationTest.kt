package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import me.rerere.asr.*
import me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.withAssistantCallAudioAnalysis
import me.rerere.rikkahub.data.model.callAudioAnalysisEnabled
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionController
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceUtteranceCaptureIntegrationTest {
    private fun config() = AudioAnalysisConfig("synthetic-owner", "synthetic-model", "合成模型", null)
    private class Recorder : ASRController {
        override val state = MutableStateFlow(ASRState())
        var observer: ((ByteArray, Int) -> Unit)? = null
        var disposed = false
        override fun setPcmObserver(observer: ((ByteArray, Int) -> Unit)?) { this.observer = observer }
        override fun start(onTranscriptChange: (String) -> Unit) { state.value = ASRState(status = ASRStatus.Listening) }
        override fun pauseCapture() { observer = null }
        override fun dispose() { disposed = true; observer = null; state.value = ASRState() }
        override fun stop() { observer = null }
        fun frame(value: Byte) { observer?.invoke(ByteArray(320) { value }, 16000) }
        fun end(text: String) { state.value = state.value.copy(voiceTurn = ASRVoiceTurn("one", true, text)) }
    }

    @Test fun realVoiceControllerDisposesBeforeSubmittingButOriginalAudioSurvivesAndPendingReplyDoesNotBlockNextSentence() = runTest {
        val raw = mutableListOf<Recorder>()
        val results = mutableListOf<VoiceUtteranceAudio>()
        var wrapped: ObservedVoiceUtteranceAsr? = null
        val legacyFrames = mutableListOf<ByteArray>()
        val voice = VoiceSessionController(backgroundScope, { it.toString() }) { error("use the recognised callback") }
        try {
            voice.start(createAsr = {
                val recorder = Recorder().also { raw += it }
                ObservedVoiceUtteranceAsr(recorder, "call", raw.size.toString(), config(), allowed = {
                    val state = voice.state.value
                    state.microphoneEnabled && !state.audioFocusSuspended && state.playbackToken == null && state.phase != VoicePhase.Speaking
                }).also { wrapped = it; it.setPcmObserver { bytes, _ -> legacyFrames += bytes.copyOf() } }
            }, speak = null, stopSpeaking = {}, freshHumanReplies = true,
                enqueueRecognizedMessage = { transcript ->
                    assertTrue(raw.last().disposed)
                    assertNull(voice.state.value.playbackToken)
                    assertEquals(VoicePhase.Transcribing, voice.state.value.phase)
                    results += checkNotNull(wrapped!!.take(transcript.original))
                    assertNull(wrapped!!.take(transcript.original))
                    CompletableDeferred<String?>()
                })
            advanceTimeBy(201); runCurrent()
            raw.single().frame(1); raw.single().end("我、我…先等等。")
            runCurrent()
            assertEquals(1, results.size)
            assertEquals(1, voice.state.value.pendingReplies)
            assertEquals(2, raw.size)
            raw.last().frame(2); raw.last().end("第二句")
            runCurrent()
            assertEquals(2, results.size)
            assertArrayEquals(ByteArray(320) { 1 }, results[0].wavBytes.drop(44).toByteArray())
            assertArrayEquals(ByteArray(320) { 2 }, results[1].wavBytes.drop(44).toByteArray())
            assertEquals(listOf(1.toByte(), 2.toByte()), legacyFrames.map { it.first() })
            assertEquals("VoiceUtteranceAudio(redacted)", results.first().toString())
        } finally { voice.stopAndJoin() }
    }

    @Test fun mutedAndCancelledCaptureNeverInvokesSubmissionAndCanStartNewCleanCapture() = runTest {
        val raw = mutableListOf<Recorder>()
        val wrappers = mutableListOf<ObservedVoiceUtteranceAsr>()
        var submitted = 0
        val voice = VoiceSessionController(backgroundScope, { it.toString() }) { error("unexpected") }
        try {
            voice.start(createAsr = {
                val recorder = Recorder().also { raw += it }
                ObservedVoiceUtteranceAsr(recorder, "call", raw.size.toString(), config(), allowed = {
                    voice.state.value.microphoneEnabled && !voice.state.value.audioFocusSuspended
                }).also { wrappers += it }
            }, speak = null, stopSpeaking = {}, enqueueRecognizedMessage = {
                submitted++; CompletableDeferred<String?>()
            })
            advanceTimeBy(201); runCurrent()
            raw.single().frame(1)
            voice.setMicrophoneEnabled(false); runCurrent()
            assertTrue(raw.first().disposed)
            assertNull(wrappers.first().take("late"))
            raw.first().end("late"); runCurrent()
            assertEquals(0, submitted)
            voice.setMicrophoneEnabled(true); runCurrent()
            assertEquals(2, raw.size)
            raw.last().frame(2)
            voice.stopAndJoin()
            raw.last().end("late after stop"); runCurrent()
            assertEquals(0, submitted)
            assertNull(wrappers.last().take("late after stop"))
        } finally { voice.stopAndJoin() }
    }

    @Test fun callSwitchOffDiscardsCurrentCaptureWithoutLosingTranscriptAndNextCaptureIsIndependent() {
        val assistant = Assistant(orbisAudioAnalysisEnabled = true)
        var settings = Settings(assistants = listOf(assistant))
        val first = Recorder()
        val wrapper = ObservedVoiceUtteranceAsr(first, "call", "first", config(),
            { settings.callAudioAnalysisEnabled(assistant.id.toString()) })
        wrapper.start {}; first.frame(1)
        settings = settings.withAssistantCallAudioAnalysis(assistant.id, false)
        first.frame(2); first.end("原话仍在")
        assertEquals("原话仍在", first.state.value.voiceTurn.finalText)
        wrapper.pauseCapture(); wrapper.dispose()
        assertNull(wrapper.take("原话仍在"))
        settings = settings.withAssistantCallAudioAnalysis(assistant.id, true)
        assertNull(wrapper.take("原话仍在"))
        val next = Recorder()
        val clean = ObservedVoiceUtteranceAsr(next, "call", "second", config(),
            { settings.callAudioAnalysisEnabled(assistant.id.toString()) })
        clean.start {}; next.frame(3); next.end("下一句")
        clean.pauseCapture(); clean.dispose()
        assertArrayEquals(ByteArray(320) { 3 }, clean.take("下一句")!!.wavBytes.drop(44).toByteArray())
    }

    @Test fun wrapperPlaybackFenceAndChangedFinalTextCannotPublishOldFrames() {
        val raw = Recorder(); var allowed = true
        val wrapper = ObservedVoiceUtteranceAsr(raw, "call", "one", config(), { allowed })
        wrapper.start {}; raw.frame(1)
        allowed = false; raw.frame(2); allowed = true
        raw.end("合成"); wrapper.pauseCapture(); wrapper.dispose()
        assertNull(wrapper.take("合成"))
    }
}
