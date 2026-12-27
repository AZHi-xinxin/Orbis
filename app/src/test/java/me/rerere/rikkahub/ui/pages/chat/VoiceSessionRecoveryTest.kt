package me.rerere.rikkahub.ui.pages.chat

import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import me.rerere.asr.ASRController
import me.rerere.asr.ASRInputDeviceInfo
import me.rerere.asr.ASRInputDeviceKind
import me.rerere.asr.ASRState
import me.rerere.asr.ASRStatus
import me.rerere.asr.ASRVoiceTurn
import org.junit.Assert.*
import org.junit.Test

/** Virtual time and fake recorders only. No device audio, sockets, model or tool execution. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceSessionRecoveryTest {
    private class Recorder(override val finalTranscriptTimeoutMs: Long = 15_000L) : ASRController {
        override val state = MutableStateFlow(ASRState())
        var paused = false
        var disposed = false
        override fun start(onTranscriptChange: (String) -> Unit) { state.value = ASRState(status = ASRStatus.Listening) }
        override fun pauseCapture() { paused = true }
        override fun stop() { pauseCapture() }
        override fun dispose() { disposed = true; pauseCapture() }
        fun reset() { state.value = state.value.copy(status = ASRStatus.Error, errorMessage = "Connection reset") }
        fun final(text: String) { state.value = state.value.copy(transcript = text, voiceTurn = ASRVoiceTurn("synthetic-turn", true, text)) }
    }
    private class Rig(scope: CoroutineScope, clock: () -> Long = { System.nanoTime() / 1_000_000L }) {
        val recorders = mutableListOf<Recorder>()
        val inputs = mutableListOf<String>()
        val replies = mutableListOf<CompletableDeferred<String?>>()
        val spoken = mutableListOf<String>()
        val playback = CompletableDeferred<Unit>()
        val ended = mutableListOf<String?>()
        val outputMuted = mutableListOf<Boolean>()
        var connected = 0
        var opening = 0
        var ttsFailure: Exception? = null
        var finalTimeoutMs = 15_000L
        var factoryFailureAfter: Int? = null
        val voice = VoiceSessionController(scope, { it.toString() }, monotonicTimeMs = clock) {
            inputs += it
            CompletableDeferred<String?>().also { reply -> replies += reply }
        }
        fun start(muted: Boolean = false, checkReady: (suspend () -> Boolean)? = null, fresh: Boolean = false) = voice.start(
            freshHumanReplies = fresh,
            createAsr = {
                check(factoryFailureAfter?.let { recorders.size < it } != false) { "synthetic factory unavailable" }
                Recorder(finalTimeoutMs).also { recorders += it }
            },
            speak = { spoken += it; ttsFailure?.let { failure -> throw failure }; playback.await() },
            stopSpeaking = {}, setOutputMuted = { outputMuted += it },
            onConnected = { connected++ }, onEnded = { ended += it },
            initialMicrophoneEnabled = !muted, requestOpening = { opening++; null },
            checkReplyResume = checkReady,
        )
    }

    @Test fun freshSpeechDoesNotNeedQueueRecoveryAfterModelFailure() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(fresh = true); advanceTimeBy(201); runCurrent()
            r.recorders.last().final("first input"); runCurrent()
            val listening = r.recorders.last()
            r.replies.single().completeExceptionally(me.rerere.rikkahub.service.MessageQueuePausedException()); runCurrent()
            assertFalse(r.voice.state.value.replyBlocked)
            assertFalse(listening.disposed)
            assertTrue(r.voice.state.value.microphoneEnabled)
            listening.final("new human correction"); runCurrent()
            assertEquals(listOf("first input", "new human correction"), r.inputs)
            r.replies.last().complete("new response"); runCurrent()
            assertEquals(listOf("new response"), r.spoken)
            advanceTimeBy(4_001); runCurrent()
            assertNull(r.voice.state.value.recoveryNotice)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun freshRecoveryDoesNotReopenMutedOrFocusSuspendedMicrophone() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(fresh = true); advanceTimeBy(201); runCurrent()
            r.recorders.last().final("input"); runCurrent()
            r.voice.setMicrophoneEnabled(false); r.voice.setSpeakerEnabled(false)
            r.voice.setAudioFocusSuspended(true); runCurrent()
            val count = r.recorders.size
            r.replies.single().completeExceptionally(IllegalStateException("save failed")); runCurrent()
            advanceTimeBy(60_000); runCurrent()
            assertFalse(r.voice.state.value.replyBlocked)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertFalse(r.voice.state.value.speakerEnabled)
            assertTrue(r.voice.state.value.audioFocusSuspended)
            assertEquals(count, r.recorders.size)
            assertTrue(r.spoken.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun oldReplyFailureDoesNotDiscardAnOngoingLongUtterance() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(fresh = true); advanceTimeBy(201); runCurrent()
            r.recorders.last().final("earlier request"); runCurrent()
            val recorder = r.recorders.last()
            val longText = "这是一段用于回归测试的长发言。".repeat(300)
            recorder.state.value = recorder.state.value.copy(transcript = longText,
                voiceTurn = ASRVoiceTurn("long-human-speech"))
            runCurrent()
            r.replies.first().completeExceptionally(IllegalStateException("old save failed")); runCurrent()
            assertFalse(recorder.disposed)
            assertFalse(r.voice.state.value.replyBlocked)
            recorder.final(longText); runCurrent()
            assertEquals(listOf("earlier request", longText), r.inputs)
            assertTrue(r.spoken.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun silentCallHasNoThirtyMinuteOrOvernightLocalDeadline() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            advanceTimeBy(8 * 60 * 60 * 1000L); runCurrent()
            assertTrue(r.voice.state.value.isActive)
            assertEquals(1, r.recorders.size)
            assertFalse(r.recorders.single().disposed)
            assertTrue(r.inputs.isEmpty()); assertTrue(r.ended.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun typedIdleEofRetriesButTypedAuthenticationDoesNot() = runTest {
        for (kind in listOf(me.rerere.asr.ASRFailureKind.NETWORK, me.rerere.asr.ASRFailureKind.AUTHORIZATION)) {
            val r = Rig(backgroundScope) { testScheduler.currentTime }
            try {
                r.start(); advanceTimeBy(201); runCurrent()
                r.recorders.last().state.value = ASRState(status = ASRStatus.Error,
                    errorMessage = "unexpected end of stream", errorKind = kind)
                runCurrent(); advanceTimeBy(1_001); runCurrent()
                assertEquals(if (kind == me.rerere.asr.ASRFailureKind.NETWORK) 2 else 1, r.recorders.size)
                assertTrue(r.inputs.isEmpty())
            } finally { r.voice.stopAndJoin() }
        }
    }

    @Test fun typedNetworkFailureWithPartialSpeechStillNeedsManualResume() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            r.recorders.last().state.value = ASRState(status = ASRStatus.Error,
                transcript = "partial", errorMessage = "network", errorKind = me.rerere.asr.ASRFailureKind.NETWORK)
            runCurrent(); advanceTimeBy(60_000); runCurrent()
            assertEquals(1, r.recorders.size)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(r.inputs.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun safeReadinessAfterTwentySecondsResumesOnlyFutureInputAndPreservesMute() = runTest {
        val r = Rig(backgroundScope)
        var ready = false
        try {
            r.start(checkReady = { ready }); advanceTimeBy(201); runCurrent()
            r.recorders.last().final("accepted input"); runCurrent()
            r.replies.single().completeExceptionally(IllegalStateException("slow cleanup")); runCurrent()
            val recordersBeforeMute = r.recorders.size
            r.voice.setMicrophoneEnabled(false); r.voice.setSpeakerEnabled(false); runCurrent()
            advanceTimeBy(20_000); runCurrent()
            assertTrue(r.voice.state.value.replyBlocked)
            // An early manual check must not cancel subsequent automatic safe checks.
            assertTrue(r.voice.requestReplyResume { ready }); runCurrent()
            ready = true; advanceTimeBy(6_000); runCurrent()
            assertFalse(r.voice.state.value.replyBlocked)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertFalse(r.voice.state.value.speakerEnabled)
            assertEquals(listOf("accepted input"), r.inputs)
            assertEquals(recordersBeforeMute, r.recorders.size)
            assertTrue(r.spoken.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun stoppedCallCannotBeRevivedByLateReadyCheck() = runTest {
        val r = Rig(backgroundScope)
        var ready = false
        r.start(checkReady = { ready }); advanceTimeBy(201); runCurrent()
        r.recorders.last().final("input"); runCurrent()
        r.replies.single().completeExceptionally(IllegalStateException("pending")); runCurrent()
        advanceTimeBy(20_000); runCurrent()
        r.voice.stopAndJoin()
        val before = r.recorders.size
        ready = true; advanceTimeBy(60_000); runCurrent()
        assertFalse(r.voice.state.value.isActive)
        assertEquals(before, r.recorders.size)
        assertEquals(listOf("input"), r.inputs)
    }

    @Test fun transientPauseDiscardsOldPartialAndNeverDuplicatesOpening() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            val old = r.recorders.single()
            old.state.value = old.state.value.copy(transcript = "unsubmitted partial", voiceTurn = ASRVoiceTurn("partial"))
            runCurrent()
            r.voice.setAudioFocusSuspended(true)
            assertTrue(old.paused); assertTrue(r.outputMuted.last())
            old.final("must never send")
            runCurrent(); advanceTimeBy(60 * 60 * 1000L); runCurrent()
            assertTrue(old.disposed); assertTrue(r.inputs.isEmpty())
            assertEquals(1, r.recorders.size); assertTrue(r.voice.state.value.isActive)
            r.voice.setAudioFocusSuspended(false); runCurrent()
            assertEquals(2, r.recorders.size)
            assertEquals(1, r.connected); assertEquals(1, r.opening)
            assertTrue(r.inputs.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun quickLossAndGainStillFenceQueuedOldFinalBeforeStartingFreshRecorder() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            val old = r.recorders.single()
            r.voice.setAudioFocusSuspended(true)
            old.final("stale final")
            r.voice.setAudioFocusSuspended(false)
            runCurrent(); advanceTimeBy(301); runCurrent()
            assertTrue(old.disposed); assertTrue(r.inputs.isEmpty())
            assertEquals(2, r.recorders.size)
            assertTrue(r.voice.state.value.isActive)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun lossDoesNotReplayInterruptedTtsOrResubmitAcceptedReply() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            r.recorders.single().final("hello"); runCurrent()
            r.replies.single().complete("saved answer"); runCurrent()
            assertEquals(listOf("saved answer"), r.spoken)
            r.voice.setAudioFocusSuspended(true); runCurrent()
            r.voice.setAudioFocusSuspended(false); runCurrent(); advanceTimeBy(301); runCurrent()
            assertEquals(listOf("hello"), r.inputs)
            assertEquals(listOf("saved answer"), r.spoken)
            assertEquals("saved answer", r.voice.state.value.lastReplyText)
            assertTrue(r.voice.state.value.isActive)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun confirmingAnUninterruptedRouteDoesNotAnnounceFocusRecovery() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(muted = true); advanceTimeBy(201); runCurrent()
            val originalNotice = r.voice.state.value.recoveryNotice
            r.voice.setAudioFocusSuspended(false); runCurrent()
            assertEquals(originalNotice, r.voice.state.value.recoveryNotice)
            r.voice.setAudioFocusSuspended(true); runCurrent()
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("AUDIO_FOCUS_PAUSED"))
            r.voice.setAudioFocusSuspended(false); runCurrent()
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("AUDIO_FOCUS_RESUMED"))
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(r.recorders.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun mutedMicAndSpeakerChoicesSurviveFocusResume() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(muted = true); advanceTimeBy(201); runCurrent()
            r.voice.setSpeakerEnabled(false)
            r.voice.setAudioFocusSuspended(true); runCurrent()
            r.voice.setAudioFocusSuspended(false); runCurrent(); advanceTimeBy(301); runCurrent()
            assertTrue(r.recorders.isEmpty())
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertFalse(r.voice.state.value.speakerEnabled)
            assertTrue(r.outputMuted.last())
            assertEquals(1, r.connected)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun idleResetUsesExactlyOneThreeEightSecondReconnectsThenWaitsForManualUnmute() = runTest {
        val r = Rig(backgroundScope) { testScheduler.currentTime }
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            for ((index, delay) in listOf(1000L, 3000L, 8000L).withIndex()) {
                r.recorders.last().reset(); runCurrent()
                assertTrue(r.voice.state.value.reconnecting)
                assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("本轮 ${index + 1}/3"))
                advanceTimeBy(delay - 1); runCurrent()
                assertEquals(index + 1, r.recorders.size)
                advanceTimeBy(1); runCurrent()
                assertEquals(index + 2, r.recorders.size)
            }
            assertEquals(1, r.connected); assertEquals(1, r.opening)
            assertTrue(r.inputs.isEmpty()); assertTrue(r.spoken.isEmpty())
            r.recorders.last().reset(); runCurrent()
            assertTrue(r.voice.state.value.isActive)
            assertTrue(r.ended.isEmpty())
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("ASR_LISTEN_NETWORK_RESET"))
            advanceTimeBy(100_000); runCurrent(); assertEquals(4, r.recorders.size)
            r.voice.setMicrophoneEnabled(true); runCurrent()
            assertEquals(5, r.recorders.size)
            assertEquals(1, r.connected); assertEquals(1, r.opening)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun eightHourCallRecoversFromHalfHourlyIdleResetsWithoutExhaustingLifetimeBudget() = runTest {
        val r = Rig(backgroundScope) { testScheduler.currentTime }
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            repeat(16) { index ->
                advanceTimeBy(30 * 60 * 1000L); runCurrent()
                r.recorders.last().reset(); runCurrent()
                assertTrue(r.voice.state.value.isActive)
                assertTrue(r.voice.state.value.reconnecting)
                assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("本轮 1/3"))
                advanceTimeBy(1_000); runCurrent()
                assertEquals(index + 2, r.recorders.size)
                assertTrue(r.voice.state.value.isActive)
                assertFalse(r.voice.state.value.reconnecting)
            }
            assertEquals(1, r.connected); assertEquals(1, r.opening)
            assertTrue(r.inputs.isEmpty()); assertTrue(r.spoken.isEmpty()); assertTrue(r.ended.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun resetDuringAnUnsubmittedUtteranceDoesNotAutomaticallyReconnectOrSubmitPartial() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            val old = r.recorders.single()
            old.state.value = old.state.value.copy(transcript = "partial private words", voiceTurn = ASRVoiceTurn("partial"))
            runCurrent(); old.reset(); runCurrent(); advanceTimeBy(60_000); runCurrent()
            assertTrue(r.voice.state.value.isActive)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("本句未提交"))
            assertFalse(r.voice.state.value.recoveryNotice.orEmpty().contains("private words"))
            assertTrue(r.ended.isEmpty())
            assertEquals("", r.voice.state.value.transcript)
            assertEquals(1, r.recorders.size); assertTrue(r.inputs.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun stoppingDuringRetryAndLateFocusGainCannotReviveMicrophone() = runTest {
        val r = Rig(backgroundScope)
        r.start(); advanceTimeBy(201); runCurrent()
        r.recorders.single().reset(); runCurrent()
        r.voice.stopAndJoin()
        r.voice.setAudioFocusSuspended(false)
        advanceTimeBy(100_000); runCurrent()
        assertEquals(VoicePhase.Off, r.voice.state.value.phase)
        assertEquals(1, r.recorders.size)
        assertTrue(r.recorders.all { it.disposed })
        assertEquals(1, r.ended.size)
    }

    @Test fun finalTranscriptTimeoutIsSpecificAndDoesNotResubmitOrReconnect() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            val old = r.recorders.single()
            old.state.value = old.state.value.copy(transcript = "unconfirmed partial", voiceTurn = ASRVoiceTurn("partial", true))
            runCurrent(); advanceTimeBy(15_001); runCurrent()
            assertTrue(r.voice.state.value.isActive)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("ASR_FINAL_TIMEOUT"))
            assertEquals(1, r.recorders.size); assertTrue(r.inputs.isEmpty())
            assertTrue(old.disposed)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun batchFinalFailureRetainsCallAndOnlyManualUnmuteStartsFreshCapture() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.finalTimeoutMs = 60_000L
            r.start(); advanceTimeBy(201); runCurrent()
            val old = r.recorders.single()
            old.state.value = old.state.value.copy(transcript = "partial", voiceTurn = ASRVoiceTurn("old", true))
            runCurrent()
            old.state.value = old.state.value.copy(errorMessage = "ASR batch HTTP 503 private payload")
            runCurrent()
            assertTrue(r.voice.state.value.isActive)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertFalse(r.voice.state.value.replyBlocked)
            assertTrue(old.disposed)
            assertTrue(r.ended.isEmpty()); assertTrue(r.inputs.isEmpty())
            assertEquals("", r.voice.state.value.transcript)
            assertFalse(r.voice.state.value.recoveryNotice.orEmpty().contains("private"))
            old.final("late old result"); runCurrent()
            r.voice.setAudioFocusSuspended(true); runCurrent()
            r.voice.setAudioFocusSuspended(false); runCurrent(); advanceTimeBy(301); runCurrent()
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertEquals(1, r.recorders.size)
            assertTrue(r.inputs.isEmpty())
            r.voice.setMicrophoneEnabled(true); runCurrent()
            assertEquals(2, r.recorders.size)
            r.recorders.last().final("human repeated new sentence"); runCurrent()
            assertEquals(listOf("human repeated new sentence"), r.inputs)
            assertEquals(1, r.connected); assertEquals(1, r.opening)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun batchFinalWaitUsesItsOwnSixtySecondBudgetNotRealtimeFifteenSeconds() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.finalTimeoutMs = 60_000L
            r.start(); advanceTimeBy(201); runCurrent()
            val old = r.recorders.single()
            old.state.value = old.state.value.copy(voiceTurn = ASRVoiceTurn("old", true))
            runCurrent(); advanceTimeBy(15_001); runCurrent()
            assertTrue(r.voice.state.value.microphoneEnabled)
            assertEquals(VoicePhase.Transcribing, r.voice.state.value.phase)
            assertFalse(old.disposed)
            advanceTimeBy(45_000); runCurrent()
            assertTrue(r.voice.state.value.isActive)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(old.disposed)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("ASR_FINAL_TIMEOUT"))
            assertTrue(r.inputs.isEmpty()); assertTrue(r.ended.isEmpty())
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun recorderRecreationFailurePausesConnectedCallAndManualResumeKeepsAcceptedInput() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.factoryFailureAfter = 1
            r.start(); advanceTimeBy(201); runCurrent()
            r.recorders.single().final("accepted before recorder failed"); runCurrent()
            assertEquals(listOf("accepted before recorder failed"), r.inputs)
            assertTrue(r.voice.state.value.isActive)
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("ASR_START_FAILED"))
            assertTrue(r.ended.isEmpty())
            assertEquals(1, r.replies.size)
            r.voice.setAudioFocusSuspended(true); runCurrent()
            r.voice.setAudioFocusSuspended(false); runCurrent(); advanceTimeBy(301); runCurrent()
            assertFalse(r.voice.state.value.microphoneEnabled)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("ASR_MANUAL_RESUME_REQUIRED"))
            r.factoryFailureAfter = null
            r.voice.setMicrophoneEnabled(true); runCurrent()
            assertEquals(2, r.recorders.size)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("ASR_MANUAL_RESUMED"))
            assertFalse(r.voice.state.value.recoveryNotice.orEmpty().contains("ASR_MANUAL_RESUME_REQUIRED"))
            assertEquals(listOf("accepted before recorder failed"), r.inputs)
            assertEquals(1, r.connected)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun newSessionCannotReceiveOldRetryOrOldFocusFence() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            r.recorders.single().reset(); runCurrent()
            r.voice.stopAndJoin()
            r.start(); advanceTimeBy(201); runCurrent()
            advanceTimeBy(20_000); runCurrent()
            assertEquals(2, r.recorders.size)
            assertTrue(r.voice.state.value.isActive)
            assertFalse(r.recorders.last().disposed)
            assertEquals(2, r.connected); assertEquals(2, r.opening)
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun ttsNetworkFailurePreservesCallAndTextWithoutPlaybackRetry() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.ttsFailure = IOException("Connection reset secret-provider-body")
            r.start(); advanceTimeBy(201); runCurrent()
            r.recorders.single().final("hello"); runCurrent()
            r.replies.single().complete("answer remains visible"); runCurrent(); advanceTimeBy(301); runCurrent()
            assertTrue(r.voice.state.value.isActive); assertTrue(r.ended.isEmpty())
            assertEquals("answer remains visible", r.voice.state.value.lastReplyText)
            assertEquals(listOf("answer remains visible"), r.spoken)
            assertTrue(r.voice.state.value.recoveryNotice.orEmpty().contains("TTS_NETWORK_RESET"))
            assertFalse(r.voice.state.value.recoveryNotice.orEmpty().contains("secret"))
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun modelFailurePausesWithoutEndingCallAndIsNeverResubmitted() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            r.recorders.single().final("hello"); runCurrent()
            r.replies.single().completeExceptionally(IOException("Connection reset private-tool-result"))
            runCurrent(); advanceTimeBy(100_000); runCurrent()
            assertEquals(listOf("hello"), r.inputs); assertEquals(1, r.replies.size)
            assertTrue(r.voice.state.value.isActive)
            assertTrue(r.voice.state.value.replyBlocked)
            assertTrue(r.voice.state.value.replyNotice.orEmpty().contains("MODEL_NETWORK_RESET"))
            assertFalse(r.voice.state.value.replyNotice.orEmpty().contains("private-tool-result"))
            assertTrue(r.ended.isEmpty())
            assertTrue(r.recorders.all { it.disposed })
        } finally { r.voice.stopAndJoin() }
    }

    @Test fun routedInputDeviceReflectsActiveRecorderReadbackAndClearsWhenMutedOrSuspended() = runTest {
        val r = Rig(backgroundScope)
        try {
            r.start(); advanceTimeBy(201); runCurrent()
            // Unreported initially -> null (UI must show unknown, never guess from output)
            assertNull(r.voice.state.value.routedInputDevice)

            val btMic = ASRInputDeviceInfo(7, ASRInputDeviceKind.BLUETOOTH_SCO, "WH-1000XM5")
            r.recorders.last().state.value = r.recorders.last().state.value.copy(routedInputDevice = btMic)
            runCurrent()
            assertEquals(btMic, r.voice.state.value.routedInputDevice)

            // Muting mic clears routedInputDevice immediately.
            r.voice.setMicrophoneEnabled(false); runCurrent()
            assertNull(r.voice.state.value.routedInputDevice)

            // Re-enabling starts fresh recorder; reporting phone mic updates state.
            r.voice.setMicrophoneEnabled(true); runCurrent()
            val phoneMic = ASRInputDeviceInfo(1, ASRInputDeviceKind.BUILTIN_MIC, "Phone")
            r.recorders.last().state.value = r.recorders.last().state.value.copy(routedInputDevice = phoneMic)
            runCurrent()
            assertEquals(phoneMic, r.voice.state.value.routedInputDevice)

            // Focus suspension clears routedInputDevice.
            r.voice.setAudioFocusSuspended(true); runCurrent()
            assertNull(r.voice.state.value.routedInputDevice)
        } finally { r.voice.stopAndJoin() }
        assertNull(r.voice.state.value.routedInputDevice)
    }
}
