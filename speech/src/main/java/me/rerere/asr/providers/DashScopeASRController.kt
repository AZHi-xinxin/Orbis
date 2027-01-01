package me.rerere.asr.providers

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.rerere.asr.ASRController
import me.rerere.asr.ASRPcmObserver
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRState
import me.rerere.asr.ASRFailureKind
import me.rerere.asr.classifyASRTransportFailure
import me.rerere.asr.ASRStatus
import me.rerere.asr.appendAmplitude
import me.rerere.asr.attachRoutedInputObserver
import me.rerere.asr.calculateRmsAmplitude
import me.rerere.asr.toMediaRecorderAudioSource
import me.rerere.asr.EchoCancellationSession
import me.rerere.asr.nativeEchoCancellation
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

private const val TAG = "DashScopeASR"
private const val MAX_WEBSOCKET_QUEUE_BYTES = 100_000L
private const val SESSION_FINISH_TIMEOUT_MS = 10_000L

class DashScopeASRController(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val provider: ASRProviderSetting.DashScope,
    private val enableEchoCancellation: Boolean = false,
    private val capturedInput: CapturedVoiceInput? = null,
    private val audioSource: me.rerere.asr.ASRAudioCaptureSource = me.rerere.asr.ASRAudioCaptureSource.AUTO,
) : ASRController {
    private val pcmObserver = ASRPcmObserver()
    override fun setPcmObserver(observer: ((ByteArray, Int) -> Unit)?) = pcmObserver.set(observer)
    override val supportsConcurrentPlayback: Boolean = true
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow(ASRState(isAvailable = true))
    override val state: StateFlow<ASRState> = _state.asStateFlow()

    private var webSocket: WebSocket? = null
    private var recorderJob: Job? = null
    private var finishTimeoutJob: Job? = null
    @Volatile private var audioRecord: AudioRecord? = null
    private val recorderLock = Any()
    private var echoCancellation: EchoCancellationSession? = null
    private var detachRoutingObserver: (() -> Unit)? = null
    private var onTranscriptChange: ((String) -> Unit)? = null
    private val completedTranscripts = Collections.synchronizedList(mutableListOf<String>())
    private val partialTranscripts = ConcurrentHashMap<String, String>()

    override fun start(onTranscriptChange: (String) -> Unit) {
        if (state.value.isRecording) return
        if (capturedInput == null && ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            setError("Microphone permission is required")
            return
        }

        this.onTranscriptChange = onTranscriptChange
        completedTranscripts.clear()
        partialTranscripts.clear()
        _state.update {
            ASRState(
                status = ASRStatus.Connecting,
                isAvailable = true
            )
        }

        val request = Request.Builder()
            .url(provider.websocketEndpoint())
            .addHeader("Authorization", "Bearer ${provider.apiKey}")
            .build()

        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (this@DashScopeASRController.webSocket !== webSocket ||
                    state.value.status != ASRStatus.Connecting
                ) {
                    webSocket.close(1000, "cancelled")
                    return
                }
                webSocket.send(provider.sessionUpdateEvent().toString())
                _state.update { it.copy(status = ASRStatus.Listening, errorMessage = null) }
                startRecorder(webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@DashScopeASRController.webSocket === webSocket) {
                    handleServerEvent(webSocket, text)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@DashScopeASRController.webSocket !== webSocket) return
                val kind = classifyASRTransportFailure(t, response?.code)
                Log.e(TAG, "DashScope ASR websocket failed: ${kind.name}")

                finishTimeoutJob?.cancel()
                finishTimeoutJob = null
                this@DashScopeASRController.webSocket = null
                releaseRecorder()
                setError("语音识别连接未完成 [ASR_${kind.name}]", kind)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "DashScope ASR websocket closed: code=$code, reason=$reason")
                if (this@DashScopeASRController.webSocket !== webSocket) return

                finishTimeoutJob?.cancel()
                finishTimeoutJob = null
                this@DashScopeASRController.webSocket = null
                capturedInput?.let { input ->
                    val failure = IllegalStateException("连接已结束，但未收到完整语音转写")
                    input.sent.completeExceptionally(failure)
                    input.result.completeExceptionally(failure)
                }
                releaseRecorder()
                _state.update {
                    it.copy(status = ASRStatus.Idle, errorMessage = null)
                }
            }
        })
    }

    override fun pauseCapture() {
        pcmObserver.set(null)
        recorderJob?.cancel()
        releaseRecorder()
    }

    override fun stop() {
        pcmObserver.set(null)
        val wasListening = state.value.status == ASRStatus.Listening
        val activeRecorderJob = recorderJob
        val socket = webSocket
        if (socket == null && activeRecorderJob == null) {
            releaseRecorder()
            _state.update { it.copy(status = ASRStatus.Idle) }
            return
        }

        _state.update { it.copy(status = ASRStatus.Stopping) }
        activeRecorderJob?.cancel()
        // AudioRecord.read() is blocking, so stop it to let the cancelled recorder job finish.
        releaseRecorder()

        finishTimeoutJob?.cancel()
        finishTimeoutJob = scope.launch {
            // Do not enqueue session.finish until the capture loop can no longer send audio frames.
            activeRecorderJob?.join()
            releaseRecorder()

            if (socket == null) {
                _state.update { it.copy(status = ASRStatus.Idle) }
                return@launch
            }
            if (webSocket !== socket) return@launch

            if (!wasListening) {
                socket.cancel()
                webSocket = null
                _state.update { it.copy(status = ASRStatus.Idle) }
                return@launch
            }

            val finishSent = socket.send(sessionFinishEvent().toString())
            if (!finishSent) {
                Log.w(TAG, "Failed to finish DashScope ASR session; closing websocket")
                socket.cancel()
                webSocket = null
                _state.update { it.copy(status = ASRStatus.Idle) }
                return@launch
            }

            delay(SESSION_FINISH_TIMEOUT_MS)
            if (webSocket === socket) {
                Log.w(TAG, "Timed out waiting for session.finished; closing websocket")
                socket.close(1000, "session finish timeout")
                webSocket = null
                _state.update { it.copy(status = ASRStatus.Idle) }
            }
        }
    }

    override fun dispose() {
        pcmObserver.set(null)
        recorderJob?.cancel()
        releaseRecorder()
        finishTimeoutJob?.cancel()
        finishTimeoutJob = null
        webSocket?.cancel()
        webSocket = null
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder(socket: WebSocket) {
        val pcmEpoch = pcmObserver.captureEpoch()
        recorderJob?.cancel()
        releaseRecorder()
        recorderJob = scope.launch(Dispatchers.IO) {
            if (capturedInput != null) {
                try {
                    capturedInput.sendFrames { bytes -> socket.send(JSONObject().put("type", "input_audio_buffer.append").put("audio", Base64.encodeToString(bytes, Base64.NO_WRAP)).toString()) }
                    // The caller sends the protocol finish only after this upload completes.
                } catch (failure: Exception) {
                    capturedInput.sent.completeExceptionally(failure)
                    capturedInput.result.completeExceptionally(failure)
                }
                return@launch
            }
            val minBufferSize = AudioRecord.getMinBufferSize(
                provider.sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val bufferSize = minBufferSize
                .coerceAtLeast(provider.sampleRate / 10 * 2)
                .coerceAtLeast(4096)

            val recorder = try { AudioRecord(
                audioSource.toMediaRecorderAudioSource(),
                provider.sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize * 2
            ) } catch (failure: Exception) {
                if (isActive && webSocket === socket) setError(failure.message ?: "Cannot initialize microphone")
                return@launch
            }
            try {
                synchronized(recorderLock) {
                    ensureActive()
                    check(webSocket === socket) { "ASR session changed" }
                    audioRecord = recorder
                    echoCancellation = nativeEchoCancellation(recorder.audioSessionId, enableEchoCancellation) { echo ->
                        _state.update { if (audioRecord === recorder) it.copy(
                            echoCancellationAvailable = echo.available, echoCancellationActive = echo.active) else it }
                    }
                    recorder.startRecording()
                    detachRoutingObserver = recorder.attachRoutedInputObserver { inputDevice ->
                        _state.update { if (audioRecord === recorder) it.copy(routedInputDevice = inputDevice) else it }
                    }
                }
                val buffer = ByteArray(bufferSize)
                while (isActive) {
                    val read = recorder.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        pcmObserver.emit(pcmEpoch, buffer, read, provider.sampleRate)
                        val amplitude = calculateRmsAmplitude(buffer, read)
                        _state.update { it.copy(amplitudes = it.amplitudes.appendAmplitude(amplitude)) }
                        if (socket.queueSize() < MAX_WEBSOCKET_QUEUE_BYTES) {
                            val encoded = Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                            val event = JSONObject()
                                .put("event_id", "evt_${System.currentTimeMillis()}")
                                .put("type", "input_audio_buffer.append")
                                .put("audio", encoded)
                            if (!socket.send(event.toString())) {
                                _state.update { it.copy(pcmTimelineAligned = false) }
                            }
                        } else {
                            _state.update { it.copy(pcmTimelineAligned = false) }
                            Log.w(TAG, "WebSocket queue full, dropping audio frame")
                        }
                    } else if (read < 0) {
                        throw IllegalStateException("AudioRecord read error: $read")
                    }
                }
            } catch (e: Exception) {
                if (isActive && webSocket === socket && audioRecord === recorder) {
                    Log.e(TAG, "Audio recording failed", e)
                    setError(e.message ?: "Audio recording failed")
                }
            } finally {
                releaseRecorder(recorder)
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }
    }

    private fun handleServerEvent(socket: WebSocket, text: String) {
        val event = runCatching { JSONObject(text) }.getOrElse {
            Log.w(TAG, "Invalid realtime event: $text", it)
            return
        }

        when (val type = event.optString("type")) {
            "input_audio_buffer.speech_started" -> {
                val id = event.optString("item_id")
                _state.update { it.copy(voiceTurn = it.voiceTurn.started(id, event.optLong("audio_start_ms", -1).takeIf { ms -> ms >= 0 })) }
            }

            "input_audio_buffer.speech_stopped" -> {
                val id = event.optString("item_id")
                _state.update { it.copy(voiceTurn = it.voiceTurn.stopped(id, event.optLong("audio_end_ms", -1).takeIf { ms -> ms >= 0 })) }
            }

            "conversation.item.input_audio_transcription.delta" -> {
                val itemId = event.optString("item_id", "default")
                val delta = event.optString("delta")
                if (delta.isNotEmpty()) {
                    partialTranscripts[itemId] = (partialTranscripts[itemId] ?: "") + delta
                    publishTranscript()
                }
            }

            "conversation.item.input_audio_transcription.text" -> {
                val itemId = event.optString("item_id", "default")
                val preview = event.optString("text") + event.optString("stash")
                if (preview.isNotEmpty()) {
                    partialTranscripts[itemId] = preview
                    publishTranscript()
                }
            }

            "conversation.item.input_audio_transcription.completed" -> {
                val itemId = event.optString("item_id", "default")
                val transcript = event.optString("transcript").trim()
                _state.update { it.copy(voiceTurn = it.voiceTurn.completed(itemId, transcript)) }
                partialTranscripts.remove(itemId)
                if (transcript.isNotEmpty()) {
                    completedTranscripts.add(transcript)
                }
                publishTranscript()
            }

            "conversation.item.input_audio_transcription.failed" -> {
                val itemId = event.optString("item_id", "default")
                val error = event.optJSONObject("error")
                val message = error?.optString("message") ?: "ASR transcription failed"
                capturedInput?.result?.completeExceptionally(IllegalStateException("本次语音转写失败，未发送部分内容"))
                Log.e(TAG, "DashScope ASR transcription failed: $message")
                partialTranscripts.remove(itemId)
                publishTranscript()
                _state.update { it.copy(errorMessage = message) }
            }

            "error" -> {
                val error = event.optJSONObject("error")
                val message = error?.optString("message") ?: "ASR realtime error"
                Log.e(TAG, "DashScope ASR server error: $message")
                setError(message)
            }

            "session.finished" -> {
                capturedInput?.let { input ->
                    if (partialTranscripts.isEmpty()) input.result.complete(completedTranscripts.joinToString(" "))
                    else input.result.completeExceptionally(IllegalStateException("语音转写尚未完整结束"))
                }
                finishTimeoutJob?.cancel()
                finishTimeoutJob = null
                socket.close(1000, "session finished")
            }

            else -> {
                Log.v(TAG, "Ignored realtime event: $type")
            }
        }
    }

    private fun publishTranscript() {
        val transcript = (completedTranscripts + partialTranscripts.values)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        _state.update { it.copy(transcript = transcript, errorMessage = null) }
        scope.launch {
            onTranscriptChange?.invoke(transcript)
        }
    }

    private fun setError(message: String, kind: ASRFailureKind = ASRFailureKind.UNKNOWN) {
        pcmObserver.set(null)
        capturedInput?.result?.completeExceptionally(IllegalStateException("本次语音识别失败，未发送聊天"))
        _state.update {
            it.copy(
                status = ASRStatus.Error,
                errorMessage = message,
                errorKind = kind
            )
        }
    }

    private fun releaseRecorder(expected: AudioRecord? = null) = synchronized(recorderLock) {
        if (expected != null && audioRecord !== expected) return@synchronized
        recorderJob = null
        val old = audioRecord
        audioRecord = null
        echoCancellation?.close()
        echoCancellation = null
        detachRoutingObserver?.invoke()
        detachRoutingObserver = null
        _state.update { it.copy(echoCancellationAvailable = false, echoCancellationActive = false, routedInputDevice = null) }
        runCatching { old?.stop() }
        runCatching { old?.release() }
    }
}

private fun sessionFinishEvent(): JSONObject {
    return JSONObject()
        .put("event_id", "evt_session_finish_${System.currentTimeMillis()}")
        .put("type", "session.finish")
}

private fun ASRProviderSetting.DashScope.websocketEndpoint(): String {
    val endpoint = websocketUrl
        .trim()
        .trimEnd('/')
        .replace("/api-ws/v1/inference", "/api-ws/v1/realtime")
    val separator = if (endpoint.contains("?")) "&" else "?"
    return if (endpoint.contains("model=")) endpoint
    else "${endpoint}${separator}model=${model}"
}

private fun ASRProviderSetting.DashScope.sessionUpdateEvent(): JSONObject {
    val transcription = JSONObject()
    if (language.isNotBlank()) transcription.put("language", language)

    val session = JSONObject()
        .put("input_audio_format", "pcm")
        .put("sample_rate", sampleRate)
        .put("input_audio_transcription", transcription)

    session.put(
        "turn_detection",
        JSONObject()
            .put("type", "server_vad")
            .put("threshold", vadThreshold)
            .put("silence_duration_ms", silenceDurationMs)
    )

    return JSONObject()
        .put("event_id", "evt_session_update")
        .put("type", "session.update")
        .put("session", session)
}
