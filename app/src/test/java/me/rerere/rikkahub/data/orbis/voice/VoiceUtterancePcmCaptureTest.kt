package me.rerere.rikkahub.data.orbis.voice

import org.junit.Assert.*
import org.junit.Test

class VoiceUtterancePcmCaptureTest {
    @Test fun completeCaptureCopiesFramesAndIsConsumedOnceWithExactTranscript() {
        val capture = VoiceUtterancePcmCapture()
        val frame = byteArrayOf(1, 2, 3, 4)
        capture.append(frame, 16000, true); frame.fill(9)
        capture.append(byteArrayOf(5, 6), 16000, true)
        capture.pause(true); capture.complete("我、我想…不，先等等。", true)
        assertNull(capture.take("我想先等等。"))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6), capture.take("我、我想…不，先等等。")!!.pcm)
        assertNull(capture.take("我、我想…不，先等等。"))
    }

    @Test fun manualPauseAndCancellationNeverPublishAPartialUtterance() {
        for (pause in listOf(true, false)) {
            val capture = VoiceUtterancePcmCapture()
            capture.append(ByteArray(320), 16000, true)
            if (pause) capture.pause(false) else capture.invalidate()
            capture.append(ByteArray(320), 16000, true)
            capture.complete("合成", true)
            assertNull(capture.take("合成"))
        }
    }

    @Test fun anyPlaybackOrPermissionGapDiscardsEntireCaptureInsteadOfJoiningSeparatedParts() {
        val capture = VoiceUtterancePcmCapture()
        capture.append(ByteArray(320), 16000, true)
        capture.append(ByteArray(320), 16000, false)
        capture.append(ByteArray(320), 16000, true)
        capture.complete("合成", true)
        assertNull(capture.take("合成"))
    }

    @Test fun overLimitReturnsNoTruncatedAudio() {
        val capture = VoiceUtterancePcmCapture(maxDurationMs = 10)
        capture.append(ByteArray(320), 16000, true)
        capture.append(byteArrayOf(1, 2), 16000, true)
        capture.complete("合成", true)
        assertNull(capture.take("合成"))
    }

    @Test fun changedRateOrMalformedFrameCannotProduceMislabelledWav() {
        for (next in listOf(byteArrayOf(1) to 16000, byteArrayOf(1, 2) to 48000, byteArrayOf(1, 2) to 1)) {
            val capture = VoiceUtterancePcmCapture()
            capture.append(ByteArray(320), 16000, true)
            capture.append(next.first, next.second, true)
            capture.complete("合成", true)
            assertNull(capture.take("合成"))
        }
    }

    @Test fun missingFinalOrNoFramesDoesNotInventAudio() {
        val missingFinal = VoiceUtterancePcmCapture()
        missingFinal.append(ByteArray(320), 16000, true)
        missingFinal.complete("合成", false)
        assertNull(missingFinal.take("合成"))
        val empty = VoiceUtterancePcmCapture()
        empty.complete("合成", true)
        assertNull(empty.take("合成"))
    }

    @Test fun framesAfterEndpointAreNotAddedAndNextCaptureIsIndependent() {
        val first = VoiceUtterancePcmCapture()
        first.append(ByteArray(320) { 1 }, 16000, true)
        first.pause(true)
        first.append(ByteArray(320) { 9 }, 16000, true)
        first.complete("第一句", true)
        assertArrayEquals(ByteArray(320) { 1 }, first.take("第一句")!!.pcm)
        val second = VoiceUtterancePcmCapture()
        second.append(ByteArray(160) { 2 }, 8000, true)
        second.complete("第二句", true)
        val next = second.take("第二句")!!
        assertArrayEquals(ByteArray(160) { 2 }, next.pcm)
        assertEquals(10L, next.durationMs)
    }

    @Test fun boundedTimelineRetainsTheNextFullSentenceAfterLongIdle() {
        val capture = VoiceUtterancePcmCapture(maxDurationMs = 1_000)
        repeat(1_300) { capture.append(ByteArray(320) { 1 }, 16000, true) }
        repeat(20) { capture.append(ByteArray(320) { 7 }, 16000, true) }
        capture.complete("等了一会儿再说", true, 13_000, 13_200)
        assertArrayEquals(ByteArray(6400) { 7 }, capture.take("等了一会儿再说")!!.pcm)
    }

    @Test fun openingPlaybackDoesNotPermanentlyInvalidateLaterSentence() {
        val capture = VoiceUtterancePcmCapture()
        capture.append(ByteArray(3200) { 0 }, 16000, true) // 0..100 ms
        capture.playbackStarted()
        repeat(10) { capture.append(ByteArray(3200) { 9 }, 16000, true) } // 100..1100
        capture.playbackEnded()
        repeat(5) { capture.append(ByteArray(3200), 16000, true) } // tail plus silence
        capture.append(ByteArray(6400) { 7 }, 16000, true) // 1600..1800
        capture.complete("开场之后的人声", true, 1600, 1800)
        assertArrayEquals(ByteArray(6400) { 7 }, capture.take("开场之后的人声")!!.pcm)
    }

    @Test fun overlappingPlaybackNeverReturnsASplicedOrMixedUtterance() {
        val capture = VoiceUtterancePcmCapture()
        capture.playbackStarted()
        capture.append(ByteArray(32000) { 9 }, 16000, true)
        capture.playbackEnded()
        capture.append(ByteArray(32000) { 1 }, 16000, true)
        capture.complete("打断时完整原话仍可转写", true, 800, 1800)
        assertNull(capture.take("打断时完整原话仍可转写"))
    }

    @Test fun possiblePlaybackPredicateAlsoMarksNewRecorderStartedDuringOutput() {
        val capture = VoiceUtterancePcmCapture()
        capture.append(ByteArray(32000), 16000, true, possiblePlayback = true)
        capture.append(ByteArray(32000), 16000, true)
        capture.complete("重叠", true, 0, 1000)
        assertNull(capture.take("重叠"))
    }

    @Test fun unknownBoundariesCannotReturnAWholePlaybackRecording() {
        val capture = VoiceUtterancePcmCapture()
        capture.append(ByteArray(32000), 16000, true, possiblePlayback = true)
        capture.append(ByteArray(32000), 16000, true)
        capture.complete("没有句界的代理", true)
        assertNull(capture.take("没有句界的代理"))
    }

    @Test fun invalidMissingAndEvictedBoundsCannotBeClampedToPartialAudio() {
        for ((from, until) in listOf(-1L to 50L, 0L to 200L, 80L to 60L, 20L to 20L,
            Long.MAX_VALUE to Long.MAX_VALUE, null to 50L, 20L to null)) {
            val capture = VoiceUtterancePcmCapture(maxDurationMs = 100)
            capture.append(ByteArray(3200), 16000, true)
            capture.complete("边界", true, from, until)
            assertNull(capture.take("边界"))
        }
        val evicted = VoiceUtterancePcmCapture(maxDurationMs = 100)
        repeat(20) { evicted.append(ByteArray(320), 16000, true) }
        evicted.complete("不能漏前半句", true, 80, 150)
        assertNull(evicted.take("不能漏前半句"))
    }

    @Test fun providerAudioLossDisablesOptionalObservationWithoutChangingFinalWords() {
        val capture = VoiceUtterancePcmCapture()
        capture.append(ByteArray(3200), 16000, true)
        capture.complete("原话", true, 0, 100, timelineAligned = false)
        assertNull(capture.take("原话"))
    }

    @Test fun endpointExcludesSubsequentMicFramesAndKeepsByteExactRegion() {
        val capture = VoiceUtterancePcmCapture()
        capture.append(ByteArray(6400) { (it % 251).toByte() }, 16000, true)
        capture.append(ByteArray(3200) { 9 }, 16000, true)
        capture.complete("精确句界", true, 20, 150)
        val pcm = capture.take("精确句界")!!.pcm
        assertArrayEquals(ByteArray(6400) { (it % 251).toByte() }.copyOfRange(640, 4800), pcm)
    }

    @Test fun endingPlaybackBeforeFirstFrameStillFencesItsPossibleTail() {
        val capture = VoiceUtterancePcmCapture()
        capture.playbackStarted(); capture.playbackEnded()
        capture.append(ByteArray(3200), 16000, true)
        capture.complete("紧接着的声音", true, 0, 100)
        assertNull(capture.take("紧接着的声音"))
    }
}
