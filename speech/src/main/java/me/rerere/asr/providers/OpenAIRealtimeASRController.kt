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

private const val TAG = "OpenAIRealtimeASR"
private const val MAX_WEBSOCKET_QUEUE_BYTES = 100_000L

class OpenAIRealtimeASRController(
    private val context: Context,
    private val httpClient: OkHttpClient,
    private val provider: ASRProviderSetting.OpenAIRealtime,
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
                if (this@OpenAIRealtimeASRController.webSocket !== webSocket ||
                    state.value.status != ASRStatus.Connecting
                ) {
                    webSocket.cancel()
                    return
                }
                webSocket.send(provider.sessionUpdateEvent().apply {
                    if (capturedInput != null) getJSONObject("session").getJSONObject("audio")
                        .getJSONObject("input").put("turn_detection", JSONObject.NULL)
                }.toString())
                _state.update { it.copy(status = ASRStatus.Listening, errorMessage = null) }
                startRecorder(provider, webSocket)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@OpenAIRealtimeASRController.webSocket === webSocket) handleServerEvent(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@OpenAIRealtimeASRController.webSocket !== webSocket) return
                val kind = classifyASRTransportFailure(t, response?.code)
                Log.e(TAG, "Realtime ASR websocket failed: ${kind.name}")
                releaseRecorder()
                setError("语音识别连接未完成 [ASR_${kind.name}]", kind)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (this@OpenAIRealtimeASRController.webSocket !== webSocket) return
                capturedInput?.let { input ->
                    val failure = IllegalStateException("连接已结束，但未收到完整语音转写")
                    input.sent.completeExceptionally(failure)
                    input.result.completeExceptionally(failure)
                }
                releaseRecorder()
                _state.update {
                    it.copy(
                        status = ASRStatus.Idle,
                        errorMessage = null
                    )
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
        recorderJob?.cancel()
        releaseRecorder()
        val socket = webSocket
        if (socket != null) {
            _state.update { it.copy(status = ASRStatus.Stopping) }
            scope.launch {
                delay(500)
                socket.close(1000, "stop")
                if (webSocket === socket) {
                    webSocket = null
                    _state.update { it.copy(status = ASRStatus.Idle) }
                }
            }
        } else {
            _state.update { it.copy(status = ASRStatus.Idle) }
        }
    }

    override fun dispose() {
        pcmObserver.set(null)
        recorderJob?.cancel()
        val socket = webSocket
        webSocket = null
        socket?.cancel()
        releaseRecorder()
        scope.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun startRecorder(
        provider: ASRProviderSetting.OpenAIRealtime,
        socket: WebSocket
    ) {
        recorderJob?.cancel()
        releaseRecorder()
        val pcmEpoch = pcmObserver.captureEpoch()
        recorderJob = scope.launch(Dispatchers.IO) {
            if (capturedInput != null) {
                try {
                    capturedInput.sendFrames { bytes -> socket.send(JSONObject().put("type", "input_audio_buffer.append").put("audio", Base64.encodeToString(bytes, Base64.NO_WRAP)).toString()) }
                    check(socket.send(JSONObject().put("type", "input_audio_buffer.commit").toString()))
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

    private fun handleServerEvent(text: String) {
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

            "conversation.item.input_audio_transcription.completed" -> {
                val itemId = event.optString("item_id", "default")
                val transcript = event.optString("transcript").trim()
                _state.update { it.copy(voiceTurn = it.voiceTurn.completed(itemId, transcript)) }
                partialTranscripts.remove(itemId)
                if (transcript.isNotEmpty()) {
                    completedTranscripts.add(transcript)
                }
                publishTranscript()
                capturedInput?.result?.complete(completedTranscripts.joinToString(" "))
            }

            "conversation.item.input_audio_transcription.failed" -> {
                setError(event.optJSONObject("error")?.optString("message") ?: "ASR transcription failed")
            }

            "error" -> {
                val error = event.optJSONObject("error")
                setError(error?.optString("message") ?: "ASR realtime error")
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

private fun ASRProviderSetting.OpenAIRealtime.websocketEndpoint(): String {
    val endpoint = websocketUrl.trim()
    if (endpoint.contains("intent=transcription")) return endpoint
    if (endpoint.contains("model=")) return endpoint
    val separator = if (endpoint.contains("?")) "&" else "?"
    return "${endpoint.trimEnd('/')}${separator}intent=transcription"
}

private fun ASRProviderSetting.OpenAIRealtime.sessionUpdateEvent(): JSONObject {
    val transcription = JSONObject()
        .put("model", model)
    if (language.isNotBlank()) transcription.put("language", language)
    if (prompt.isNotBlank()) transcription.put("prompt", prompt)

    return JSONObject()
        .put("type", "session.update")
        .put(
            "session",
            JSONObject()
                .put("type", "transcription")
                .put(
                    "audio",
                    JSONObject()
                        .put(
                            "input",
                            JSONObject()
                                .put(
                                    "format",
                                    JSONObject()
                                        .put("type", "audio/pcm")
                                        .put("rate", sampleRate)
                                )
                                .put("transcription", transcription)
                                .put(
                                    "noise_reduction",
                                    JSONObject()
                                        .put("type", "near_field")
                                )
                                .put(
                                    "turn_detection",
                                    JSONObject()
                                        .put("type", "server_vad")
                                        .put("threshold", vadThreshold)
                                        .put("prefix_padding_ms", prefixPaddingMs)
                                        .put("silence_duration_ms", silenceDurationMs)
                                )
                        )
                )
        )
}
