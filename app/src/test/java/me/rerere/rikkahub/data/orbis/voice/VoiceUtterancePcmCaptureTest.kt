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
}
