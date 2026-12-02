package me.rerere.rikkahub.data.orbis.voice

import java.io.ByteArrayOutputStream
import me.rerere.asr.ASRController
import me.rerere.asr.ASRStatus
import me.rerere.rikkahub.data.model.pcm16MonoWav
import me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig

/** In-memory only. The submitting owner chooses the message ID and persists on IO. */
class VoiceUtteranceAudio internal constructor(
    val callId: String,
    val captureId: String,
    val wavBytes: ByteArray,
    val sampleRate: Int,
    val durationMs: Long,
    val config: AudioAnalysisConfig,
) {
    override fun toString(): String = "VoiceUtteranceAudio(redacted)"
}

/** One recognizer = one endpointed utterance. Never return a truncated/partially paused recording. */
internal class VoiceUtterancePcmCapture(private val maxDurationMs: Long = 120_000) {
    data class Complete(val pcm: ByteArray, val sampleRate: Int) {
        val durationMs: Long get() = pcm.size.toLong() * 1000 / (sampleRate * 2L)
        override fun toString(): String = "CompletePcm(redacted)"
    }
    private val bytes = ByteArrayOutputStream()
    private var rate = 0
    private var invalid = false
    private var paused = false
    private var finished = false
    private var taken = false
    private var finalText: String? = null

    @Synchronized fun append(frame: ByteArray, sampleRate: Int, allowed: Boolean) {
        if (invalid || taken || paused || finished) return
        if (!allowed || frame.isEmpty() || frame.size % 2 != 0 || sampleRate !in 8000..48000 ||
            (rate != 0 && rate != sampleRate) ||
            bytes.size().toLong() + frame.size > maxDurationMs * sampleRate * 2L / 1000) {
            invalidate(); return
        }
        rate = sampleRate
        bytes.write(frame) // ByteArrayOutputStream copies the microphone's reused buffer.
    }

    @Synchronized fun pause(speechEnded: Boolean) {
        if (!speechEnded) invalidate()
        paused = true
    }

    @Synchronized fun complete(text: String?, complete: Boolean) {
        finished = true
        paused = true
        if (!complete || text.isNullOrBlank()) invalidate() else finalText = text
    }

    @Synchronized fun invalidate() {
        invalid = true
        bytes.reset()
        finalText = null
    }

    @Synchronized fun take(expectedOriginal: String): Complete? {
        if (taken || invalid || !finished || finalText != expectedOriginal || bytes.size() < 2 || rate == 0) return null
        taken = true
        val result = Complete(bytes.toByteArray(), rate)
        bytes.reset(); finalText = null
        return result
    }
}

/** One observer multiplexer on the existing microphone; keeps legacy local acoustics intact. */
internal class ObservedVoiceUtteranceAsr(
    private val delegate: ASRController,
    private val callId: String,
    private val captureId: String,
    private val config: AudioAnalysisConfig,
    private val allowed: () -> Boolean,
    private val capture: VoiceUtterancePcmCapture = VoiceUtterancePcmCapture(),
) : ASRController by delegate {
    @Volatile private var downstream: ((ByteArray, Int) -> Unit)? = null
    override fun setPcmObserver(observer: ((ByteArray, Int) -> Unit)?) { downstream = observer }
    override fun start(onTranscriptChange: (String) -> Unit) {
        delegate.setPcmObserver { frame, rate ->
            // Local measurement must still receive the exact frames even if retention is disabled.
            runCatching { downstream?.invoke(frame, rate) }
            runCatching { capture.append(frame, rate, allowed() && delegate.state.value.status == ASRStatus.Listening) }
                .onFailure { capture.invalidate() }
        }
        try { delegate.start(onTranscriptChange) }
        catch (error: Exception) { capture.invalidate(); throw error }
    }
    override fun pauseCapture() {
        capture.pause(delegate.state.value.voiceTurn.speechEnded)
        delegate.pauseCapture()
    }
    override fun stop() {
        capture.invalidate()
        delegate.stop()
    }
    override fun dispose() {
        val turn = delegate.state.value.voiceTurn
        capture.complete(turn.finalText, turn.isComplete && delegate.state.value.status != ASRStatus.Error)
        try { delegate.dispose() }
        catch (error: Exception) { capture.invalidate(); throw error }
        finally { downstream = null }
    }
    fun invalidate() = capture.invalidate()
    fun take(originalTranscript: String): VoiceUtteranceAudio? {
        if (!runCatching(allowed).getOrDefault(false)) { capture.invalidate(); return null }
        val complete = capture.take(originalTranscript) ?: return null
        return VoiceUtteranceAudio(callId, captureId, pcm16MonoWav(complete.pcm, complete.sampleRate),
            complete.sampleRate, complete.durationMs, config)
    }
}
