package me.rerere.tts.controller

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** Optional passive observation. Audio processing, routing and focus stay with the original sink. */
@OptIn(UnstableApi::class)
internal class EnvelopeAudioSink(sink: AudioSink, private val envelope: PlaybackEnvelope) : ForwardingAudioSink(sink) {
    private var format: Format? = null
    private var lastTimestamp = Long.MIN_VALUE
    private var streamOffsetUs = 0L

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        super.configure(audioSinkConfig)
        format = audioSinkConfig.format
        envelope.clear()
        lastTimestamp = Long.MIN_VALUE
    }
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        streamOffsetUs = outputStreamOffsetUs
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        // The sink can return false and receive the very same partly consumed buffer again.
        if (presentationTimeUs != lastTimestamp && buffer.hasRemaining()) {
            lastTimestamp = presentationTimeUs
            val pcm = format
            if (pcm?.pcmEncoding == C.ENCODING_PCM_16BIT) runCatching {
                envelope.addPcm16(buffer, presentationTimeUs - streamOffsetUs, pcm.sampleRate, pcm.channelCount)
            }
        }
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }
    override fun flush() { envelope.clear(); lastTimestamp = Long.MIN_VALUE; super.flush() }
    override fun reset() { envelope.clear(); lastTimestamp = Long.MIN_VALUE; format = null; super.reset() }
}
