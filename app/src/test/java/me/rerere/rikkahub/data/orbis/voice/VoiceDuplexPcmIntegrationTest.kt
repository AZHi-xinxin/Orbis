package me.rerere.rikkahub.data.orbis.voice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.asr.*
import me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig
import me.rerere.rikkahub.ui.pages.chat.VoicePhase
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionController
import org.junit.Assert.*
import org.junit.Test

/** Synthetic PCM and real call controller. No microphone, provider, or model request. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceDuplexPcmIntegrationTest {
    private class Recorder(private val aec: Boolean) : ASRController {
        override val supportsConcurrentPlayback = true
        override val state = MutableStateFlow(ASRState())
        var observer: ((ByteArray, Int) -> Unit)? = null
        override fun setPcmObserver(observer: ((ByteArray, Int) -> Unit)?) { this.observer = observer }
        override fun start(onTranscriptChange: (String) -> Unit) {
            state.value = ASRState(status = ASRStatus.Listening, echoCancellationActive = aec)
        }
        override fun pauseCapture() { observer = null }
        override fun dispose() { observer = null; state.value = ASRState() }
        override fun stop() { observer = null }
        fun frame(value: Byte, ms: Int = 100) { observer?.invoke(ByteArray(ms * 32) { value }, 16000) }
        fun startHuman(atMs: Long) { state.value = state.value.copy(voiceTurn = ASRVoiceTurn().started("one", atMs)) }
        fun finish(text: String, startMs: Long, endMs: Long) {
            state.value = state.value.copy(voiceTurn = ASRVoiceTurn().started("one", startMs).stopped("one", endMs).completed("one", text))
        }
    }

    @Test fun aecAndHeadsetOpeningKeepSameRecorderAndLaterSentenceContainsOnlyHumanPcm() {
        for (headset in listOf(false, true)) runTest {
            val recorders = mutableListOf<Recorder>()
            val results = mutableListOf<VoiceUtteranceAudio?>()
            var wrapped: ObservedVoiceUtteranceAsr? = null
            var legacyFrameCount = 0
            val playing = CompletableDeferred<Unit>()
            val voice = VoiceSessionController(backgroundScope, { it.toString() }) { error("recognized callback only") }
            try {
                voice.start(createAsr = {
                    val raw = Recorder(aec = !headset).also { recorders += it }
                    ObservedVoiceUtteranceAsr(raw, "call", "capture", AudioAnalysisConfig("owner", "model", "synthetic", null),
                        allowed = { voice.state.value.microphoneEnabled && !voice.state.value.audioFocusSuspended },
                        possiblePlayback = { voice.state.value.playbackToken != null }).also {
                        wrapped = it; it.setPcmObserver { _, _ -> legacyFrameCount++ }
                    }
                }, speak = {
                    val owner = wrapped
                    owner?.playbackStarted()
                    try { playing.await() } finally { owner?.playbackEnded() }
                }, stopSpeaking = {}, isHeadsetConnected = { headset }, initialAssistantText = "合成开场",
                    freshHumanReplies = true, enqueueRecognizedMessage = {
                        results += wrapped?.take(it.original)
                        CompletableDeferred<String?>()
                    })
                advanceTimeBy(201); runCurrent()
                assertEquals(VoicePhase.Speaking, voice.state.value.phase)
                repeat(10) { recorders.single().frame(9) }
                playing.complete(Unit); runCurrent()
                assertEquals(1, recorders.size) // The regression used this same live ASR.
                repeat(5) { recorders.single().frame(0) }
                recorders.single().frame(7, 200)
                recorders.single().finish("开场后的完整原话", 1500, 1700); runCurrent()
                assertEquals(1, results.size)
                assertArrayEquals(ByteArray(6400) { 7 }, results.single()!!.wavBytes.drop(44).toByteArray())
                assertEquals(16, legacyFrameCount)
                assertEquals(2, recorders.size) // Next utterance gets a new owner normally.
            } finally { voice.stopAndJoin() }
        }
    }

    @Test fun humanBargeInStillStopsPlaybackAndSubmitsTextWhenMixedAudioIsOmitted() = runTest {
        var raw: Recorder? = null
        var wrapped: ObservedVoiceUtteranceAsr? = null
        val submitted = mutableListOf<String>()
        val audio = mutableListOf<VoiceUtteranceAudio?>()
        var stopCount = 0
        val voice = VoiceSessionController(backgroundScope, { it.toString() }) { error("recognized callback only") }
        try {
            voice.start(createAsr = {
                Recorder(true).also { raw = it }.let { recorder ->
                    ObservedVoiceUtteranceAsr(recorder, "call", "capture", AudioAnalysisConfig("owner", "model", "synthetic", null),
                        allowed = { true }, possiblePlayback = { voice.state.value.playbackToken != null }).also { wrapped = it }
                }
            }, speak = {
                val owner = wrapped
                owner?.playbackStarted()
                try { CompletableDeferred<Unit>().await() } finally { owner?.playbackEnded() }
            }, stopSpeaking = { stopCount++ }, initialAssistantText = "尚未说完的合成开场", freshHumanReplies = true,
                enqueueRecognizedMessage = {
                    submitted += it.original; audio += wrapped?.take(it.original); CompletableDeferred<String?>()
                })
            advanceTimeBy(201); runCurrent()
            val speakingRecorder = raw!!
            repeat(10) { speakingRecorder.frame(9) }
            val previousStops = stopCount
            speakingRecorder.startHuman(800); runCurrent()
            assertTrue(stopCount > previousStops)
            assertNull(voice.state.value.playbackToken)
            repeat(8) { speakingRecorder.frame(1) }
            speakingRecorder.finish("先等等，我还有话说", 800, 1800); runCurrent()
            assertEquals(listOf("先等等，我还有话说"), submitted)
            assertEquals(1, audio.size)
            assertNull(audio.single()) // No cropped suffix, no fake clean voice.
        } finally { voice.stopAndJoin() }
    }
}
