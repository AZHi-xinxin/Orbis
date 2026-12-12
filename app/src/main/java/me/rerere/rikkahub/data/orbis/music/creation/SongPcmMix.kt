package me.rerere.rikkahub.data.orbis.music.creation

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal const val SONG_MIX_RATE = 44100
internal const val SONG_MIX_MAX_FRAMES = SONG_MIX_RATE.toLong() * 20 * 60

/** Streaming linear conversion to stereo. Absolute input/output positions avoid chunk drift. */
internal class SongPcmResampler(private val sourceRate: Int, private val channels: Int, private val emit: (ShortArray) -> Unit) {
    init { require(sourceRate in 8000..192000 && channels in 1..2) }
    private var inputFrame = -1L
    private var outputFrame = 0L
    private var previousLeft = 0f
    private var previousRight = 0f
    fun write(samples: FloatArray) {
        require(samples.size % channels == 0)
        val out = ArrayList<Short>((samples.size.toLong() * SONG_MIX_RATE / sourceRate * 2 / channels + 4).coerceAtMost(2_000_000).toInt())
        var at = 0
        while(at < samples.size) {
            val left = samples[at].takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
            val right = if(channels == 1) left else samples[at + 1].takeIf { it.isFinite() }?.coerceIn(-1f, 1f) ?: 0f
            inputFrame++
            if(inputFrame == 0L) { previousLeft = left; previousRight = right }
            while(outputFrame.toDouble() * sourceRate / SONG_MIX_RATE <= inputFrame) {
                check(outputFrame < SONG_MIX_MAX_FRAMES) { "本机混音目前支持20分钟以内的音轨" }
                val sourcePosition = outputFrame.toDouble() * sourceRate / SONG_MIX_RATE
                val fraction = (sourcePosition - (inputFrame - 1)).coerceIn(0.0, 1.0)
                out += ((previousLeft + (left - previousLeft) * fraction) * 32767).toInt().coerceIn(-32768, 32767).toShort()
                out += ((previousRight + (right - previousRight) * fraction) * 32767).toInt().coerceIn(-32768, 32767).toShort()
                outputFrame++
            }
            previousLeft = left; previousRight = right; at += channels
        }
        if(out.isNotEmpty()) emit(out.toShortArray())
    }
    fun finish() {
        // Last source sample spans a frame; extend it only to the exact resampled duration.
        val expected = ((inputFrame + 1) * SONG_MIX_RATE.toLong() + sourceRate - 1) / sourceRate
        val out = ArrayList<Short>()
        while(outputFrame < expected) {
            check(outputFrame < SONG_MIX_MAX_FRAMES)
            out += (previousLeft * 32767).toInt().toShort(); out += (previousRight * 32767).toInt().toShort(); outputFrame++
        }
        if(out.isNotEmpty()) emit(out.toShortArray())
    }
}

internal data class SongMixResult(val frames: Long, val normalisation: Double)

/** Bounded memory, two passes: measure peak then render with a shared gain, preserving the relative mix. */
internal fun mixSongPcm(backing: File, vocals: File, destination: File, backingGain: Float, vocalGain: Float,
                        vocalOffsetMs: Int, checkActive: () -> Unit = {}): SongMixResult {
    require(backingGain in 0f..2f && vocalGain in 0f..2f && vocalOffsetMs in -5000..5000)
    require(backing.length() > 0 && vocals.length() > 0 && backing.length() % 4L == 0L && vocals.length() % 4L == 0L)
    val offset = vocalOffsetMs.toLong() * SONG_MIX_RATE / 1000
    val backFrames = backing.length() / 4; val voiceFrames = vocals.length() / 4
    val frames = max(backFrames, voiceFrames + offset)
    require(frames in 1..SONG_MIX_MAX_FRAMES) { "本机混音目前支持20分钟以内的音轨" }
    var peak = 0.0
    fun pass(emit: ((DoubleArray, Int) -> Unit)?) {
        RandomAccessFile(backing, "r").use { back -> RandomAccessFile(vocals, "r").use { voice ->
            val backBytes = ByteArray(4096 * 4); val voiceBytes = ByteArray(4096 * 4)
            val values = DoubleArray(4096 * 2)
            var cursor = 0L
            while(cursor < frames) {
                checkActive()
                val count = min(4096L, frames - cursor).toInt()
                java.util.Arrays.fill(backBytes, 0.toByte()); java.util.Arrays.fill(voiceBytes, 0.toByte())
                if(cursor < backFrames) { back.seek(cursor * 4); back.readFully(backBytes, 0, min(count.toLong(), backFrames - cursor).toInt() * 4) }
                val voiceStart = cursor - offset
                val readStart = max(0L, voiceStart)
                val leftPadding = max(0L, -voiceStart).coerceAtMost(count.toLong()).toInt()
                val available = min((count - leftPadding).toLong(), voiceFrames - readStart).coerceAtLeast(0).toInt()
                if(available > 0) { voice.seek(readStart * 4); voice.readFully(voiceBytes, leftPadding * 4, available * 4) }
                val b = ByteBuffer.wrap(backBytes).order(ByteOrder.LITTLE_ENDIAN)
                val v = ByteBuffer.wrap(voiceBytes).order(ByteOrder.LITTLE_ENDIAN)
                for(i in 0 until count * 2) {
                    val value = b.short.toDouble() * backingGain + v.short.toDouble() * vocalGain
                    values[i] = value; if(emit == null) peak = max(peak, abs(value))
                }
                emit?.invoke(values, count * 2); cursor += count
            }
        } }
    }
    pass(null)
    val gain = if(peak > 31784.0) 31784.0 / peak else 1.0
    destination.outputStream().buffered().use { out ->
        val bytes = frames * 4
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray()).putInt((bytes + 36).toInt()).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(SONG_MIX_RATE).putInt(SONG_MIX_RATE * 4).putShort(4).putShort(16)
            .put("data".toByteArray()).putInt(bytes.toInt())
        out.write(header.array())
        val buffer = ByteBuffer.allocate(4096 * 4).order(ByteOrder.LITTLE_ENDIAN)
        pass { values, count ->
            buffer.clear(); for(i in 0 until count) buffer.putShort((values[i] * gain).roundToInt().coerceIn(-32768, 32767).toShort())
            out.write(buffer.array(), 0, count * 2)
        }
    }
    return SongMixResult(frames, gain)
}
