package me.rerere.tts.controller

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class PlaybackEnvelopeTest {
    private fun pcm(samples: Int, value: Short) = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
        repeat(samples) { putShort(value) }; flip()
    }
    @Test fun queuedFutureSoundDoesNotAnimateEarlierSilenceAndNeverConsumesAudio() {
        val meter = PlaybackEnvelope()
        meter.addPcm16(pcm(1600, 0), 0, 16000, 1)
        val sound = pcm(1600, 16384)
        val bytes = sound.array().clone()
        meter.addPcm16(sound.asReadOnlyBuffer(), 100000, 16000, 1)
        assertEquals(0, sound.position()); assertArrayEquals(bytes, sound.array())
        assertEquals(0f, meter.at(50000), 0f)
        assertEquals(.5f, meter.at(150000), .001f)
        assertEquals(0f, meter.at(201000), 0f)
    }
    @Test fun stereoNegativeSamplesAndSeekResetAreBounded() {
        val meter = PlaybackEnvelope()
        meter.addPcm16(pcm(3200, Short.MIN_VALUE), 4000000, 16000, 2)
        assertEquals(0f, meter.at(0), 0f)
        assertEquals(1f, meter.at(4050000), .001f)
        meter.clear(); assertEquals(0f, meter.at(4050000), 0f)
        meter.addPcm16(pcm(1600, 8192), 0, 16000, 1)
        assertEquals(.25f, meter.at(30000), .001f)
    }
    @Test fun unsupportedAndPartialFramesAreSafeAndHistoryIsBounded() {
        val meter = PlaybackEnvelope()
        meter.addPcm16(pcm(5, 30000), 0, 0, 1)
        meter.addPcm16(ByteBuffer.wrap(byteArrayOf(127)), 0, 16000, 1)
        assertEquals(0f, meter.at(0), 0f)
        repeat(4000) { meter.addPcm16(pcm(160, 8192), it * 20000L, 8000, 1) }
        assertEquals(0f, meter.at(0), 0f)
        assertEquals(.25f, meter.at(3999 * 20000L), .001f)
    }
}
