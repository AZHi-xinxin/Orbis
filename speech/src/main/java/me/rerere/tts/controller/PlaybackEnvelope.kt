package me.rerere.tts.controller

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.TreeMap
import kotlin.math.sqrt

/** Decoded PCM only; never records a microphone or changes/retains audio bytes. */
internal class PlaybackEnvelope {
    private data class Window(val endUs: Long, val rms: Float)
    private val windows = TreeMap<Long, Window>()

    @Synchronized fun clear() = windows.clear()

    /** Timestamped windows avoid animating to audio decoded ahead of the play head. */
    @Synchronized fun addPcm16(buffer: ByteBuffer, startUs: Long, sampleRate: Int, channels: Int) {
        if (sampleRate !in 8000..192000 || channels !in 1..8 || startUs < 0) return
        val copy = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val frameBytes = channels * 2
        val blockFrames = (sampleRate / 50).coerceAtLeast(1)
        var frame = 0L
        while (copy.remaining() >= frameBytes) {
            val count = minOf(blockFrames, copy.remaining() / frameBytes)
            var squares = 0.0
            repeat(count * channels) { val value = copy.short / 32768.0; squares += value * value }
            val from = startUs + frame * 1_000_000L / sampleRate
            frame += count
            windows[from] = Window(startUs + frame * 1_000_000L / sampleRate,
                sqrt(squares / (count * channels)).toFloat().coerceIn(0f, 1f))
            while (windows.size > 3000) windows.pollFirstEntry()
        }
    }

    @Synchronized fun at(positionUs: Long): Float {
        val entry = windows.floorEntry(positionUs) ?: return 0f
        return if (positionUs < entry.value.endUs) entry.value.rms else 0f
    }
}
