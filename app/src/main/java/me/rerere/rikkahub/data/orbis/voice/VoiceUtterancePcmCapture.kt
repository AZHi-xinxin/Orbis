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
    val config: AudioAnalysisConfig?,
    val assistantId: String = config?.assistantId.orEmpty(),
) {
    override fun toString(): String = "VoiceUtteranceAudio(redacted)"
}

/**
 * A bounded microphone timeline for one recognizer. Server endpoints select one contiguous
 * sentence after long idle/playback periods. Missing boundaries only permit the old whole
 * recording fallback when nothing was evicted and no playback can overlap it.
 */
internal class VoiceUtterancePcmCapture(private val maxDurationMs: Long = 120_000) {
    data class Complete(val pcm: ByteArray, val sampleRate: Int) {
        val durationMs: Long get() = pcm.size.toLong() * 1000 / (sampleRate * 2L)
        override fun toString(): String = "CompletePcm(redacted)"
    }
    private data class Frame(val start: Long, val bytes: ByteArray, val possiblePlayback: Boolean) {
        val end: Long get() = start + bytes.size
    }
    private val frames = ArrayDeque<Frame>()
    private var totalBytes = 0L
    private var rate = 0
    private var invalid = false
    private var paused = false
    private var finished = false
    private var taken = false
    private var finalText: String? = null
    private var startMs: Long? = null
    private var endMs: Long? = null
    private var playback = false
    private var playbackTailUntil = 0L
    private var tailBeforeFirstFrame = false

    init { require(maxDurationMs in 1..120_000) }

    @Synchronized fun playbackStarted() {
        if (!finished && !invalid) playback = true
    }

    @Synchronized fun playbackEnded() {
        if (!finished && !invalid) {
            playback = false
            if (rate == 0) tailBeforeFirstFrame = true
            // Retain a conservative tail, including a microphone read that straddles stop.
            playbackTailUntil = maxOf(playbackTailUntil, totalBytes + rate * 2L * 300 / 1000)
        }
    }

    @Synchronized fun append(frame: ByteArray, sampleRate: Int, allowed: Boolean, possiblePlayback: Boolean = false) {
        if (invalid || taken || paused || finished) return
        if (!allowed || frame.isEmpty() || frame.size % 2 != 0 || sampleRate !in 8000..48000 ||
            (rate != 0 && rate != sampleRate)) {
            invalidate(); return
        }
        rate = sampleRate
        if (tailBeforeFirstFrame) {
            playbackTailUntil = maxOf(playbackTailUntil, totalBytes + rate * 2L * 300 / 1000)
            tailBeforeFirstFrame = false
        }
        val nextEnd = totalBytes + frame.size
        if (playback || possiblePlayback) {
            playbackTailUntil = maxOf(playbackTailUntil, nextEnd + rate * 2L * 300 / 1000)
        }
        frames.addLast(Frame(totalBytes, frame.copyOf(), totalBytes < playbackTailUntil))
        totalBytes = nextEnd
        val capacity = maxDurationMs * rate * 2L / 1000
        val earliest = (totalBytes - capacity).coerceAtLeast(0)
        while (frames.isNotEmpty() && frames.first().end <= earliest) frames.removeFirst()
        if (frames.isNotEmpty() && frames.first().start < earliest) {
            val first = frames.removeFirst()
            // Round inward to a whole PCM16 sample. A missing prefix never becomes a full sentence.
            val remove = ((earliest - first.start + 1) / 2 * 2).toInt()
            frames.addFirst(first.copy(start = first.start + remove, bytes = first.bytes.copyOfRange(remove, first.bytes.size)))
        }
    }

    @Synchronized fun pause(speechEnded: Boolean) {
        if (!speechEnded) invalidate()
        paused = true
    }

    @Synchronized fun complete(text: String?, complete: Boolean, audioStartMs: Long? = null,
                               audioEndMs: Long? = null, timelineAligned: Boolean = true) {
        finished = true
        paused = true
        if (!complete || text.isNullOrBlank() || !timelineAligned) invalidate()
        else {
            finalText = text
            startMs = audioStartMs
            endMs = audioEndMs
        }
    }

    @Synchronized fun invalidate() {
        invalid = true
        frames.clear()
        finalText = null
    }

    @Synchronized fun take(expectedOriginal: String): Complete? {
        if (taken || invalid || !finished || finalText != expectedOriginal || frames.isEmpty() || rate == 0) return null
        val hasRange = startMs != null || endMs != null
        val start: Long
        val end: Long
        if (hasRange) {
            val from = startMs ?: return null
            val until = endMs ?: return null
            // Check before multiplication: an invalid remote offset must not overflow into this buffer.
            val capturedMs = totalBytes * 1000 / (rate * 2L)
            if (from < 0 || until <= from || until > capturedMs || until - from > maxDurationMs) return null
            start = from * rate / 1000 * 2
            end = until * rate / 1000 * 2
        } else {
            start = 0
            end = totalBytes
        }
        if (start < frames.first().start || end > totalBytes || end <= start ||
            end - start > maxDurationMs * rate * 2L / 1000) return null
        val selected = frames.filter { it.start < end && it.end > start }
        if (selected.any { it.possiblePlayback }) return null
        val result = ByteArrayOutputStream((end - start).toInt())
        for (frame in selected) {
            val from = (start - frame.start).coerceAtLeast(0).toInt()
            val until = (end - frame.start).coerceAtMost(frame.bytes.size.toLong()).toInt()
            result.write(frame.bytes, from, until - from)
        }
        if (result.size().toLong() != end - start) return null
        taken = true
        frames.clear(); finalText = null
        return Complete(result.toByteArray(), rate)
    }
}

/** One observer multiplexer on the existing microphone; keeps legacy local acoustics intact. */
internal class ObservedVoiceUtteranceAsr(
    private val delegate: ASRController,
    private val callId: String,
    private val captureId: String,
    private val config: AudioAnalysisConfig?,
    private val allowed: () -> Boolean,
    private val capture: VoiceUtterancePcmCapture = VoiceUtterancePcmCapture(),
    private val possiblePlayback: () -> Boolean = { false },
    private val assistantId: String = config?.assistantId.orEmpty(),
) : ASRController by delegate {
    @Volatile private var downstream: ((ByteArray, Int) -> Unit)? = null
    override fun setPcmObserver(observer: ((ByteArray, Int) -> Unit)?) { downstream = observer }
    override fun start(onTranscriptChange: (String) -> Unit) {
        delegate.setPcmObserver { frame, rate ->
            // Local measurement must still receive the exact frames even if retention is disabled.
            runCatching { downstream?.invoke(frame, rate) }
            runCatching { capture.append(frame, rate, allowed() && delegate.state.value.status == ASRStatus.Listening,
                possiblePlayback()) }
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
        capture.complete(turn.finalText, turn.isComplete && delegate.state.value.status != ASRStatus.Error,
            turn.audioStartMs, turn.audioEndMs, delegate.state.value.pcmTimelineAligned)
        try { delegate.dispose() }
        catch (error: Exception) { capture.invalidate(); throw error }
        finally { downstream = null }
    }
    fun playbackStarted() = capture.playbackStarted()
    fun playbackEnded() = capture.playbackEnded()
    fun invalidate() = capture.invalidate()
    fun take(originalTranscript: String): VoiceUtteranceAudio? {
        if (!runCatching(allowed).getOrDefault(false)) { capture.invalidate(); return null }
        val complete = capture.take(originalTranscript) ?: return null
        return VoiceUtteranceAudio(callId, captureId, pcm16MonoWav(complete.pcm, complete.sampleRate),
            complete.sampleRate, complete.durationMs, config, assistantId)
    }
}
