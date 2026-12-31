package me.rerere.tts.controller

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.tts.model.PlaybackState
import me.rerere.tts.model.PlaybackStatus
import me.rerere.tts.model.TTSResponse
import me.rerere.tts.provider.TTSManager
import me.rerere.tts.provider.TTSProviderException
import me.rerere.tts.provider.TTSProviderSetting
import java.io.IOException
import java.util.UUID

private const val TAG = "TtsController"
private const val MAX_SYNTHESIS_ATTEMPTS = 3
private const val SYNTHESIS_RETRY_BASE_DELAY_MS = 500L

internal interface TtsAudioBackend {
    val playbackState: StateFlow<PlaybackState>
    suspend fun play(response: TTSResponse, snapshot: VoicePlaybackSnapshot)
    fun pause()
    fun resume()
    fun seekBy(ms: Long)
    fun setOutputMuted(muted: Boolean)
    fun setOutputVolume(volume: Float)
    fun stop()
    fun clear()
    fun release()
}

private class ExoTtsAudioBackend(
    private val player: AudioPlayer,
) : TtsAudioBackend {
    override val playbackState: StateFlow<PlaybackState> = player.playbackState
    override suspend fun play(response: TTSResponse, snapshot: VoicePlaybackSnapshot) = player.play(response, snapshot)
    override fun pause() = player.pause()
    override fun resume() = player.resume()
    override fun seekBy(ms: Long) = player.seekBy(ms)
    override fun setOutputMuted(muted: Boolean) = player.setOutputMuted(muted)
    override fun setOutputVolume(volume: Float) = player.setOutputVolume(volume)
    override fun stop() = player.stop()
    override fun clear() = player.clear()
    override fun release() = player.release()
}

private data class StartedTtsRound(
    val job: Job,
    val token: Long,
)

/**
 * TTS 控制器（重构版）
 * - 负责文本分片、预取合成、排队播放与状态上报
 * - 对外 API 与原版兼容
 */
class TtsController internal constructor(
    private val audio: TtsAudioBackend,
    private val synthesizeChunk: suspend (TTSProviderSetting, TtsChunk) -> TTSResponse,
    workerDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val synthesisDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val systemInputLimitProvider: () -> Int = { 4_000 },
    private val retryBaseDelayMs: Long = SYNTHESIS_RETRY_BASE_DELAY_MS,
) {
    constructor(
        context: Context,
        ttsManager: TTSManager,
        audioUsage: Int = android.media.AudioAttributes.USAGE_MEDIA,
    ) : this(
        audio = ExoTtsAudioBackend(AudioPlayer(context, audioUsage)),
        synthesizeChunk = TtsSynthesizer(ttsManager).let { synth -> { provider, chunk -> synth.synthesize(provider, chunk) } },
        workerDispatcher = Dispatchers.Main.immediate,
        synthesisDispatcher = Dispatchers.IO,
        systemInputLimitProvider = { android.speech.tts.TextToSpeech.getMaxSpeechInputLength() },
    )

    // 协程作用域
    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val stateLock = Any()

    // Provider & 作业
    private var currentProvider: TTSProviderSetting? = null
    private var nextSpeed = 1f
    private var workerJob: Job? = null
    @Volatile private var isPaused = false
    private val generation = PlaybackGeneration()
    @Volatile private var disposed = false

    // 队列与缓存（基于稳定 ID）
    private val queue: java.util.concurrent.ConcurrentLinkedQueue<QueuedTtsChunk> = java.util.concurrent.ConcurrentLinkedQueue()
    private val allChunks: MutableList<QueuedTtsChunk> = mutableListOf()
    private val cache = java.util.concurrent.ConcurrentHashMap<UUID, kotlinx.coroutines.Deferred<TTSResponse>>()

    // 行为参数
    private val prefetchCount = 2

    // 状态流（保留与旧版兼容的 StateFlow）
    private val _isAvailable = MutableStateFlow(false)
    val isAvailable: StateFlow<Boolean> = _isAvailable.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _currentChunk = MutableStateFlow(0)
    val currentChunk: StateFlow<Int> = _currentChunk.asStateFlow()

    private val _totalChunks = MutableStateFlow(0)
    val totalChunks: StateFlow<Int> = _totalChunks.asStateFlow()

    // 统一播放状态（融合音频播放 + 分片进度）
    private val _playbackState = MutableStateFlow(PlaybackState())
    val playbackState: StateFlow<PlaybackState> = _playbackState.asStateFlow()

    init {
        // 同步底层播放器状态到统一状态，并补充分片信息
        scope.launch {
            audio.playbackState.collectLatest { audioState ->
                _playbackState.update {
                    audioState.copy(
                        currentChunkIndex = _currentChunk.value,
                        totalChunks = _totalChunks.value,
                        nextSpeed = nextSpeed,
                        status = if (!_isAvailable.value && !_isSpeaking.value) PlaybackStatus.Idle else audioState.status
                    )
                }
            }
        }
    }

    /** Select the provider for future utterances without invalidating already captured rounds. */
    fun setProvider(provider: TTSProviderSetting?) {
        synchronized(stateLock) {
            if (disposed) return
            currentProvider = provider
            _isAvailable.update { provider != null }
        }
    }

    /**
     * 朗读文本
     * - flush=true: 清空当前进度并重新开始
     * - flush=false: 继续队列，追加朗读
     */
    fun speak(text: String, flush: Boolean = true, mixerConfig: VoiceMixerConfig = VoiceMixer.config.value) {
        speakInternal(text, flush, mixerConfig)
    }

    /**
     * 朗读文本并挂起等待本轮播放完成；若无可用引擎或合成/播放失败则抛出异常。
     * 同步置位 `_isSpeaking = true` 并绑定本轮 generation，避免非主线程调用时的抢跑掉声竞态。
     */
    suspend fun speakAndAwait(
        text: String,
        flush: Boolean = true,
        mixerConfig: VoiceMixerConfig = VoiceMixer.config.value,
    ) {
        val started = speakInternal(text, flush, mixerConfig)
        if (started == null) {
            val err = _error.value
            if (err != null) throw IllegalStateException(err)
            return
        }
        try {
            combine(_isSpeaking, _error) { speaking, err ->
                if (err != null && generation.isCurrent(started.token)) {
                    throw IllegalStateException(err)
                }
                !speaking || !generation.isCurrent(started.token)
            }.first { it }
            val finalErr = _error.value
            if (finalErr != null && generation.isCurrent(started.token)) {
                throw IllegalStateException(finalErr)
            }
        } catch (t: Throwable) {
            stopIfCurrent(started.token)
            throw t
        }
    }

    /**
     * 消费流式短句通道并边收边播：
     * - 第 1 句立即以 `flush=true` 启播，降低首声延迟；
     * - 后续短句（含工具执行完毕后继续生成的新句）以 `flush=false` 追播并自动并发预取；
     * - 直到通道关闭且最后一句播完才返回；中途取消/打断立即停播清队列。
     */
    suspend fun speakStreamAndAwait(
        sentences: kotlinx.coroutines.channels.ReceiveChannel<String>,
        mixerConfig: VoiceMixerConfig = VoiceMixer.config.value,
    ) {
        var lastToken: Long? = null
        var firstDispatched = false
        try {
            for (rawSentence in sentences) {
                if (lastToken != null && !generation.isCurrent(lastToken)) return
                val sentence = rawSentence.trim()
                if (sentence.isEmpty()) continue
                val started = speakInternal(sentence, flush = !firstDispatched, mixerConfig = mixerConfig)
                if (started == null) {
                    val err = _error.value
                    if (err != null) throw IllegalStateException(err)
                    continue
                }
                firstDispatched = true
                lastToken = started.token
                val errNow = _error.value
                if (errNow != null && generation.isCurrent(started.token)) {
                    throw IllegalStateException(errNow)
                }
            }
            val finalToken = lastToken ?: return
            combine(_isSpeaking, _error) { speaking, err ->
                if (err != null && generation.isCurrent(finalToken)) {
                    throw IllegalStateException(err)
                }
                !speaking || !generation.isCurrent(finalToken)
            }.first { it }
            val finalErr = _error.value
            if (finalErr != null && generation.isCurrent(finalToken)) {
                throw IllegalStateException(finalErr)
            }
        } catch (t: Throwable) {
            lastToken?.let { stopIfCurrent(it) }
            throw t
        }
    }

    private fun speakInternal(
        text: String,
        flush: Boolean,
        mixerConfig: VoiceMixerConfig,
    ): StartedTtsRound? {
        var oldWorker: Job? = null
        var needsAudioReset = false
        var startedJob: Job? = null
        var roundJob: Job? = null
        var token = 0L

        synchronized(stateLock) {
            if (disposed) return null
            if (text.isBlank()) return null
            val provider = currentProvider
            if (provider == null) {
                _error.update { "No TTS provider selected" }
                return null
            }

            val newChunks = planTtsRound(
                text, provider, VoicePlaybackSnapshot.capture(nextSpeed, mixerConfig),
                systemInputLimit = if (provider is TTSProviderSetting.SystemTTS) systemInputLimitProvider() else 4_000,
            )
            if (newChunks.isEmpty()) return null

            if (flush) {
                oldWorker = resetStateLocked()
                needsAudioReset = true
                allChunks.addAll(newChunks)
                queue.addAll(newChunks)
                _currentChunk.update { 0 }
            } else {
                // 追加时，重映射 index 以保持全局顺序
                val startIndex = (allChunks.lastOrNull()?.index ?: -1) + 1
                val remapped = newChunks.mapIndexed { i, c -> c.copy(chunk = c.chunk.copy(index = startIndex + i)) }
                allChunks.addAll(remapped)
                queue.addAll(remapped)
            }
            _totalChunks.update { queue.size }
            _error.update { null }

            _playbackState.update {
                it.copy(
                    currentChunkIndex = _currentChunk.value,
                    totalChunks = _totalChunks.value,
                    status = PlaybackStatus.Buffering
                )
            }

            token = generation.current()
            val activeWorker = workerJob
            if (activeWorker == null || activeWorker.isCompleted || activeWorker.isCancelled) {
                // Synchronously publish speaking=true before returning so background callers
                // (e.g. VoiceMode / VoiceWake) cannot observe a stale false before worker launch.
                // Also treat a newly registered LAZY worker (!isActive && !isCompleted && !isCancelled)
                // as already occupying the slot so concurrent flush=false appends never spawn a second worker.
                _isSpeaking.update { true }
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    runWorker(token)
                }
                workerJob = job
                startedJob = job
                roundJob = job
            } else {
                _isSpeaking.update { true }
                roundJob = activeWorker
            }
        }

        oldWorker?.cancel()
        if (needsAudioReset) {
            audio.stop()
            audio.clear()
        }
        startedJob?.let { job ->
            job.start()
            if (job.isCompleted) {
                synchronized(stateLock) {
                    if (generation.isCurrent(token) && workerJob === job && queue.isEmpty()) {
                        workerJob = null
                        _isSpeaking.update { false }
                    }
                }
            }
        }
        return roundJob?.let { StartedTtsRound(it, token) }
    }

    private fun resetStateLocked(): Job? {
        // Reset current session while keeping provider availability
        generation.advance()
        val prev = workerJob
        workerJob = null
        isPaused = false
        queue.clear()
        allChunks.clear()
        cache.values.forEach { it.cancel(CancellationException("Reset")) }
        cache.clear()
        _isSpeaking.update { false }
        _currentChunk.update { 0 }
        _totalChunks.update { 0 }
        _error.update { null }
        _playbackState.update { PlaybackState(status = PlaybackStatus.Idle, nextSpeed = nextSpeed) }
        return prev
    }

    /** 暂停播放（保留进度） */
    fun pause() {
        if (disposed) return
        isPaused = true
        audio.pause()
        _playbackState.update { it.copy(status = PlaybackStatus.Paused) }
    }

    /** 恢复播放 */
    fun resume() {
        if (disposed) return
        isPaused = false
        audio.resume()
        _playbackState.update { it.copy(status = PlaybackStatus.Playing) }
    }

    /** 快进当前音频 */
    fun fastForward(ms: Long = 5_000) {
        audio.seekBy(ms)
    }

    /** Set the next utterance's base speed; queued/synthesizing/playing rounds stay unchanged. */
    fun setSpeed(speed: Float) {
        require(speed.isFinite() && speed > 0f)
        synchronized(stateLock) {
            if (disposed) return
            nextSpeed = speed
            _playbackState.update { it.copy(nextSpeed = speed) }
        }
    }

    /** Local output only; unlike pause/stop, synthesis, queued chunks and media time continue. */
    fun setOutputMuted(muted: Boolean) { if (!disposed) audio.setOutputMuted(muted) }

    fun setOutputVolume(volume: Float) { if (!disposed) audio.setOutputVolume(volume) }

    /** 跳过下一段（不打断当前正在播放） */
    fun skipNext() {
        synchronized(stateLock) {
            if (queue.isNotEmpty()) {
                queue.poll()
                _totalChunks.update { queue.size }
            }
        }
    }

    /** 停止并清空状态 */
    fun stop() {
        val prev = synchronized(stateLock) { stopStateLocked() }
        prev?.cancel()
        audio.stop()
        audio.clear()
    }

    private fun stopIfCurrent(token: Long) {
        var shouldStopAudio = false
        val prev = synchronized(stateLock) {
            if (!generation.isCurrent(token)) null
            else {
                shouldStopAudio = true
                stopStateLocked()
            }
        }
        prev?.cancel()
        if (shouldStopAudio) {
            audio.stop()
            audio.clear()
        }
    }

    private fun stopStateLocked(): Job? {
        generation.advance()
        val prev = workerJob
        workerJob = null
        isPaused = false
        queue.clear()
        allChunks.clear()
        cache.values.forEach { it.cancel(CancellationException("Stopped")) }
        cache.clear()
        _isSpeaking.update { false }
        _currentChunk.update { 0 }
        _totalChunks.update { 0 }
        _playbackState.update { PlaybackState(status = PlaybackStatus.Idle, nextSpeed = nextSpeed) }
        return prev
    }

    /** 释放资源 */
    fun dispose() {
        val shouldDispose = synchronized(stateLock) {
            if (disposed) false
            else {
                disposed = true
                true
            }
        }
        if (!shouldDispose) return
        stop()
        scope.cancel()
        audio.release()
    }

    // region 内部：播放调度
    private suspend fun runWorker(token: Long) {
        val currentJob = currentCoroutineContext()[Job]
        var processedCount = _currentChunk.value
        try {
            while (currentCoroutineContext().isActive) {
                generation.requireCurrent(token)
                if (isPaused) {
                    delay(80)
                    continue
                }

                var prefetchTargets: List<QueuedTtsChunk> = emptyList()
                val chunk = synchronized(stateLock) {
                    if (!generation.isCurrent(token)) return
                    val next = queue.poll()
                    if (next == null) {
                        if (workerJob === currentJob) {
                            workerJob = null
                            _isSpeaking.update { false }
                            _playbackState.update { it.copy(status = PlaybackStatus.Ended) }
                        }
                        return
                    }
                    // 更新状态（1-based）
                    _currentChunk.update { processedCount + 1 }
                    _totalChunks.update { queue.size + 1 }
                    _playbackState.update {
                        it.copy(
                            currentChunkIndex = _currentChunk.value,
                            totalChunks = _totalChunks.value
                        )
                    }
                    val begin = next.index + 1
                    val endExclusive = (begin + prefetchCount).coerceAtMost(allChunks.size)
                    if (begin < endExclusive) {
                        prefetchTargets = allChunks.subList(begin, endExclusive).toList()
                    }
                    next
                }

                // 仅预取当前分片后的固定窗口
                prefetchNextChunks(prefetchTargets, token)

                val response = try {
                    awaitOrCreate(chunk, token)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    generation.requireCurrent(token)
                    runCatching { Log.e(TAG, "Synthesis error", e) }
                    _error.update { e.message ?: "TTS synthesis error" }
                    processedCount++
                    continue
                }

                // 播放
                try {
                    currentCoroutineContext().ensureActive()
                    generation.requireCurrent(token)
                    audio.play(response, chunk.round.playback)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    generation.requireCurrent(token)
                    runCatching { Log.e(TAG, "Playback error", e) }
                    _error.update { e.message ?: "Audio playback error" }
                }

                processedCount++
            }
        } finally {
            synchronized(stateLock) {
                if (generation.isCurrent(token) && workerJob === currentJob) {
                    workerJob = null
                    _isSpeaking.update { false }
                    if (queue.isEmpty()) {
                        _playbackState.update { it.copy(status = PlaybackStatus.Ended) }
                    }
                }
            }
        }
    }

    private fun prefetchNextChunks(targets: List<QueuedTtsChunk>, token: Long) {
        generation.requireCurrent(token)
        for (chunk in targets) {
            getOrCreateSynthesis(chunk, token)
        }
    }

    private suspend fun awaitOrCreate(chunk: QueuedTtsChunk, token: Long): TTSResponse {
        val deferred = getOrCreateSynthesis(chunk, token)
        return try {
            generation.awaitCurrent(token) { deferred.await() }
        } catch (e: Exception) {
            // 避免后续复用已经失败或取消的 Deferred
            cache.remove(chunk.id, deferred)
            throw e
        }
    }

    private fun getOrCreateSynthesis(
        chunk: QueuedTtsChunk,
        token: Long,
    ): kotlinx.coroutines.Deferred<TTSResponse> {
        generation.requireCurrent(token)
        return cache.computeIfAbsent(chunk.id) {
            scope.async(synthesisDispatcher) {
                synthesizeWithRetry(chunk.round.provider, chunk.chunk, token)
            }
        }
    }

    private suspend fun synthesizeWithRetry(
        provider: TTSProviderSetting,
        chunk: TtsChunk,
        token: Long,
    ): TTSResponse {
        var attempt = 1
        while (true) {
            currentCoroutineContext().ensureActive()
            generation.requireCurrent(token)
            try {
                return generation.awaitCurrent(token) { synthesizeChunk(provider, chunk) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!e.isRetryableSynthesisError() || attempt >= MAX_SYNTHESIS_ATTEMPTS) throw e

                val retryDelayMs = retryBaseDelayMs * (1L shl (attempt - 1))
                runCatching {
                    Log.w(
                        TAG,
                        "Synthesis attempt $attempt/$MAX_SYNTHESIS_ATTEMPTS failed for chunk ${chunk.index}; " +
                            "retrying in ${retryDelayMs}ms",
                        e
                    )
                }
                delay(retryDelayMs)
                attempt++
            }
        }
    }
    // endregion
}

private fun Exception.isRetryableSynthesisError(): Boolean {
    return this is IOException || this is TTSProviderException && isRetryable
}
