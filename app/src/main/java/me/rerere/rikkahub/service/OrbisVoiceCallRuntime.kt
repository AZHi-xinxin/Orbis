package me.rerere.rikkahub.service

import me.rerere.rikkahub.data.model.callAudioAnalysisEnabled
import me.rerere.rikkahub.data.model.callNativeAudioEligible

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioDeviceInfo
import android.os.Build
import androidx.annotation.MainThread
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import me.rerere.asr.ASRController
import me.rerere.asr.ASRCorrectionResult
import me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig
import me.rerere.rikkahub.data.orbis.audioanalysis.hasSupportedAudioAnalysisModel
import me.rerere.rikkahub.data.orbis.voice.ObservedVoiceUtteranceAsr
import me.rerere.rikkahub.data.orbis.voice.VoiceUtteranceAudio
import me.rerere.rikkahub.ui.pages.chat.VoiceSessionController
import me.rerere.rikkahub.ui.pages.chat.VoiceAudioFocusState
import me.rerere.rikkahub.ui.pages.chat.VoiceAudioFocusEvent
import me.rerere.rikkahub.ui.pages.chat.nextVoiceAudioFocusState
import kotlin.uuid.Uuid

enum class OrbisVoiceCallEndReason { USER, AI_END, ERROR, SERVICE_STOPPED, STARTUP_FAILED }

data class OrbisVoiceCallEnd(
    val callId: String,
    val reason: OrbisVoiceCallEndReason,
    val connectedAtMillis: Long?,
    val endedAtMillis: Long,
    val durationMillis: Long?,
    val error: String? = null,
    val endReasonText: String? = null,
)

data class OrbisVoiceCallState(
    val callId: String? = null,
    val conversationId: Uuid? = null,
    val title: String = "语音通话",
    val connectedAtMillis: Long? = null,
    val connectedElapsedMillis: Long? = null,
    val endedAtMillis: Long? = null,
    val durationMillis: Long? = null,
    val ending: Boolean = false,
    val error: String? = null,
    val returnScreenDismissed: Boolean = false,
    val audioInterruption: String? = null,
    val canResumeAudio: Boolean = false,
    val reviewingReplies: Boolean = false,
    val audioRoute: VoiceCallAudioRouteSnapshot = VoiceCallAudioRouteSnapshot(),
    val audioRouteSwitching: Boolean = false,
    val assistantId: String? = null,
) {
    val isActive: Boolean get() = callId != null && endedAtMillis == null
}

/** One process-owned call. Neither activity recreation nor leaving the chat owns its lifetime. */
class OrbisVoiceCallRuntime private constructor(private val context: Context) {
    companion object {
        @Volatile private var instance: OrbisVoiceCallRuntime? = null

        internal fun getIfInitialized(): OrbisVoiceCallRuntime? = instance

        fun get(context: Context): OrbisVoiceCallRuntime = instance ?: synchronized(this) {
            instance ?: OrbisVoiceCallRuntime(context.applicationContext).also { instance = it }
        }
    }

    internal fun permitsLiveCallNativeAudio(assistantId: String, conversationId: String?, callId: String): Boolean {
        val state = mutableCallState.value
        return state.isActive && !state.ending &&
            state.callId == callId &&
            state.conversationId != null &&
            state.conversationId.toString() == conversationId &&
            (state.assistantId == null || state.assistantId == assistantId)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutableCallState = MutableStateFlow(OrbisVoiceCallState())
    val callState = mutableCallState.asStateFlow()
    private var current: Session? = null
    private var acoustics: me.rerere.rikkahub.data.orbis.voice.LiveCallAcoustics? = null
    fun acousticNote(callId: String, messageId: String, address: me.rerere.ai.ui.HostUserAddress = me.rerere.ai.ui.HostUserAddress()): String? =
        acoustics?.takeIf { it.callId == callId && mutableCallState.value.isActive }?.claim(messageId, address)
    fun resetAcousticWindow() { current?.audioCapture?.invalidate(); acoustics?.routeChanged() }
    private var displayedToken: String? = null

    /** Presentation only. Never cancel archiving or reopen the microphone from the return screen. */
    @MainThread
    fun dismissReturnScreen(callId: String) {
        val state = mutableCallState.value
        if (state.callId == callId && !state.isActive) {
            mutableCallState.value = state.copy(returnScreenDismissed = true)
        }
    }

    val voiceSession = VoiceSessionController(scope, context::getString) { text ->
        val session = checkNotNull(current) { "Voice call has ended" }
        check(!session.ending && session.connectedAtMillis != null) { "Voice call is not connected" }
        session.enqueueMessage(text)
    }

    private class Session(
        val callId: String,
        val conversationId: Uuid,
        val enqueueMessage: (String) -> Deferred<String?>,
        val onEnded: suspend (OrbisVoiceCallEnd) -> Unit,
        val checkReplyResume: suspend () -> Boolean,
    ) {
        // A fresh token also rejects delayed notification actions from a previous call ID.
        val token = Uuid.random().toString()
        val foregroundReady = CompletableDeferred<Unit>()
        var startupJob: Job? = null
        var service: OrbisVoiceCallForegroundService? = null
        var connectedAtMillis: Long? = null
        var connectedElapsedMillis: Long? = null
        var audioCapture: ObservedVoiceUtteranceAsr? = null
        var ending = false
        var focus: AudioFocusRequest? = null
        var audioRouting: AndroidVoiceCallAudioRouting? = null
        var audioResumeJob: Job? = null
        var focusState = VoiceAudioFocusState.AVAILABLE
    }

    /**
     * Must be called from a visible activity after RECORD_AUDIO permission is granted.
     * True transfers cleanup ownership to onEnded, including asynchronous startup failure.
     * False means another call owns the runtime and no callback will be made for this request.
     */
    @MainThread
    fun start(
        callId: String,
        conversationId: Uuid,
        title: String,
        createAsr: () -> ASRController,
        enqueueMessage: (String) -> Deferred<String?>,
        speak: (suspend (String) -> Unit)?,
        stopSpeaking: () -> Unit,
        initialMicrophoneEnabled: Boolean = true,
        initialSpeakerEnabled: Boolean = true,
        initialAssistantText: String? = null,
        cancelPendingReply: (Deferred<String?>) -> Unit = {},
        onConnected: suspend (Long) -> Unit = {},
        onEnded: suspend (OrbisVoiceCallEnd) -> Unit,
        setOutputMuted: (Boolean) -> Unit = {},
        requestOpening: (suspend () -> Deferred<String?>?)? = null,
        correctTranscript: (String) -> ASRCorrectionResult = { ASRCorrectionResult(it, it) },
        enqueueRecognizedMessage: ((ASRCorrectionResult) -> Deferred<String?>)? = null,
        checkReplyResume: suspend () -> Boolean = { false },
        audioAnalysisConfig: () -> AudioAnalysisConfig? = { null },
        callNativeAudioAssistantId: () -> String? = { null },
        enqueueObservedMessage: ((ASRCorrectionResult, VoiceUtteranceAudio?) -> Deferred<String?>)? = null,
        assistantId: String? = null,
        streamForReply: ((Deferred<String?>) -> me.rerere.rikkahub.data.orbis.voice.VoiceStreamingReplyChannel?)? = null,
        speakStream: (suspend (kotlinx.coroutines.channels.ReceiveChannel<String>) -> Unit)? = null,
    ): Boolean {
        if (current != null) return false
        val session = Session(callId, conversationId, enqueueMessage, onEnded, checkReplyResume)
        current = session
        val wakeMicrophone = VoiceWakeRuntime.get(context).microphoneHandoff
        wakeMicrophone.pauseForCall(session.token)
        displayedToken = session.token
        mutableCallState.value = OrbisVoiceCallState(callId, conversationId, title, assistantId = assistantId)
        acoustics = runCatching { me.rerere.rikkahub.data.orbis.voice.LiveCallAcoustics(context, callId,
            config = { org.koin.core.context.GlobalContext.get().get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value.callAcoustics },
            usable = {
                val call = mutableCallState.value; val voice = voiceSession.state.value
                call.callId == callId && call.isActive && call.connectedAtMillis != null && call.audioInterruption == null &&
                    voice.phase == me.rerere.rikkahub.ui.pages.chat.VoicePhase.Listening && voice.microphoneEnabled &&
                    !voice.audioFocusSuspended && !voice.reconnecting && !voice.replyBlocked && voice.pendingReplies == 0 && voice.playbackToken == null
            }) }.getOrNull()
        if (initialMicrophoneEnabled && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            finish(session, OrbisVoiceCallEndReason.STARTUP_FAILED, "需要麦克风权限才能开始通话")
            return true
        }
        session.startupJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var startupFailure = "系统未能启动通话服务，请从聊天页面重新发起。[CALL_FOREGROUND_START_FAILED]"
            try {
                OrbisVoiceCallForegroundService.start(context, session.token)
                // ASR must not open its microphone until Android has accepted the foreground type.
                withTimeout(10_000) { session.foregroundReady.await() }
                startupFailure = "语音唤醒暂未释放麦克风，请关闭语音唤醒后重试通话。[CALL_WAKE_MICROPHONE_BUSY]"
                // The wake service may still be reading a frame (or the rest of a phrase).
                // Wait for its actual AudioRecord release before checking other recorders.
                withTimeout(3_000) { wakeMicrophone.awaitCaptureReleased() }
                if (current !== session || session.ending) return@launch
                val audio = context.getSystemService(AudioManager::class.java)
                startupFailure = "手机正在处理其他语音通话，请结束后重试。[CALL_OTHER_AUDIO_ACTIVE]"
                check(audio.mode == AudioManager.MODE_NORMAL) { "手机正在处理其他语音通话" }
                // Do not take over ordinary dictation or another recorder, including on a
                // muted answer: its microphone switch must not imply that old capture stopped.
                startupFailure = "麦克风仍被其他录音或听写占用，请结束后重试。[CALL_OTHER_RECORDER_ACTIVE]"
                check(audio.activeRecordingConfigurations.isEmpty()) { "请先结束当前录音或听写" }
                val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setWillPauseWhenDucked(true)
                    .setOnAudioFocusChangeListener { change ->
                        scope.launch(start = CoroutineStart.UNDISPATCHED) { handleAudioFocusChange(session, change) }
                    }.build()
                startupFailure = "系统暂未允许 Orbis 使用通话音频。[CALL_AUDIO_FOCUS_DENIED]"
                check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "暂时无法取得通话音频" }
                session.focus = focus
                session.audioRouting = AndroidVoiceCallAudioRouting(audio, scope,
                    mayUpdate = { current === session && !session.ending && session.focusState == VoiceAudioFocusState.AVAILABLE },
                    microphoneMuted = { !voiceSession.state.value.microphoneEnabled },
                    onWaiting = {
                        session.audioCapture?.invalidate()
                        acoustics?.routeChanged()
                        if (current === session && !session.ending) {
                            voiceSession.setAudioFocusSuspended(true)
                            mutableCallState.value = mutableCallState.value.copy(
                                audioInterruption = "正在确认通话音频输出，收音与朗读暂时暂停。", canResumeAudio = false)
                        }
                    },
                    onReady = {
                        if (current === session && !session.ending && session.focusState == VoiceAudioFocusState.AVAILABLE) {
                            publishConfirmedAudio(session)
                        }
                    },
                    onUnavailable = {
                        publishFocusPause(session, "通话音频暂未恢复，收音与朗读已暂停。请点“恢复通话音频”重试。[AUDIO_ROUTE_UNAVAILABLE]", manual = true)
                    },
                    onRouteChanged = { snapshot ->
                        if (current === session && !session.ending) {
                            mutableCallState.value = mutableCallState.value.copy(audioRoute = snapshot)
                        }
                    },
                    onRouteChanging = {
                        session.audioCapture?.invalidate()
                        acoustics?.routeChanged()
                    },
                )
                startupFailure = "通话音频输出未能就绪，请检查耳机或扬声器。[CALL_AUDIO_ROUTE_UNAVAILABLE]"
                check(session.audioRouting?.start() == true) { "Audio route unavailable" }
                check(current === session && !session.ending) { "Voice call has ended" }
                // Route confirmation suspends. A focus-loss callback may have paused this
                // owner while it waited; never open ASR from that stale startup continuation.
                check(session.focusState == VoiceAudioFocusState.AVAILABLE) { "Audio focus lost during startup" }
                startupFailure = "语音识别或通话初始化失败，请检查语音设置。[CALL_VOICE_SESSION_START_FAILED]"
                voiceSession.start(
                    freshHumanReplies = true,
                    createAsr = {
                        session.audioCapture?.invalidate()
                        session.audioCapture = null
                        val raw = createAsr()
                        val config = runCatching(audioAnalysisConfig).getOrNull()?.takeIf { it.errorCode == null }
                        val nativeAssistantId = runCatching(callNativeAudioAssistantId).getOrNull()?.takeIf { it.isNotBlank() }
                        val effectiveAssistantId = config?.assistantId ?: nativeAssistantId
                        val recorder = if ((config != null || nativeAssistantId != null) && enqueueObservedMessage != null) {
                            ObservedVoiceUtteranceAsr(raw, session.callId, Uuid.random().toString(), config,
                                allowed = {
                                    (config != null && audioCaptureAllowed(session, config)) ||
                                        (nativeAssistantId != null && nativeCallAudioCaptureAllowed(session, nativeAssistantId))
                                },
                                possiblePlayback = { voiceSession.state.value.playbackToken != null },
                                assistantId = effectiveAssistantId.orEmpty()).also { session.audioCapture = it }
                        } else raw
                        runCatching { acoustics?.bind(recorder) }
                        recorder
                    },
                    speak = speak?.let { original -> { text ->
                        // Keep the timeline alive for the next sentence on the same duplex ASR.
                        // Mark possible output overlap instead of permanently invalidating it.
                        val capture = session.audioCapture
                        capture?.playbackStarted()
                        try { original(text) } finally { capture?.playbackEnded() }
                    } },
                    stopSpeaking = stopSpeaking,
                    initialMicrophoneEnabled = initialMicrophoneEnabled,
                    initialSpeakerEnabled = initialSpeakerEnabled,
                    initialAssistantText = initialAssistantText,
                    cancelPendingReply = cancelPendingReply,
                    setOutputMuted = setOutputMuted,
                    requestOpening = requestOpening?.let { opening -> {
                        check(current === session && !session.ending && session.connectedAtMillis != null) {
                            "Voice call has ended"
                        }
                        opening()
                    } },
                    correctTranscript = correctTranscript,
                    enqueueRecognizedMessage = { transcript ->
                        check(current === session && !session.ending && session.connectedAtMillis != null) {
                            "Voice call has ended"
                        }
                        val originalAudio = session.audioCapture?.take(transcript.original)
                        session.audioCapture?.invalidate()
                        session.audioCapture = null
                        enqueueObservedMessage?.invoke(transcript, originalAudio)
                            ?: enqueueRecognizedMessage?.invoke(transcript) ?: session.enqueueMessage(transcript.corrected)
                    },
                    isHeadsetConnected = { confirmedHeadsetRoute(audio) },
                    onConnected = {
                        check(current === session && !session.ending) { "Voice call has ended" }
                        val connectedAt = System.currentTimeMillis()
                        session.connectedAtMillis = connectedAt
                        session.connectedElapsedMillis = SystemClock.elapsedRealtime()
                        mutableCallState.value = mutableCallState.value.copy(connectedAtMillis = connectedAt,
                            connectedElapsedMillis = session.connectedElapsedMillis)
                        session.service?.refresh(session.token)
                        // Await the durable start marker before VoiceSessionController can enqueue.
                        onConnected(connectedAt)
                    },
                    onEnded = { error ->
                        if (current === session && !session.ending) {
                            finish(session, OrbisVoiceCallEndReason.ERROR, error ?: "语音会话意外停止")
                        }
                    },
                    onReplyPauseChanged = { if (current === session && !session.ending) session.service?.refresh(session.token) },
                    checkReplyResume = {
                        canResumeOwnedVoiceReplies(stillOwned = { current === session && !session.ending },
                            checkReady = session.checkReplyResume)
                    },
                    streamForReply = streamForReply,
                    speakStream = speakStream?.let { original -> { chunks ->
                        val capture = session.audioCapture
                        capture?.playbackStarted()
                        try { original(chunks) } finally { capture?.playbackEnded() }
                    } },
                    allowHardwareAecDuplex = {
                        runCatching { android.media.audiofx.AcousticEchoCanceler.isAvailable() }.getOrDefault(false)
                    },
                )
                if (session.focusState != VoiceAudioFocusState.AVAILABLE) voiceSession.setAudioFocusSuspended(true)
            } catch (e: CancellationException) {
                if (!session.ending && current === session) {
                    finish(session, OrbisVoiceCallEndReason.STARTUP_FAILED, startupFailure)
                }
            } catch (e: Exception) {
                finish(session, OrbisVoiceCallEndReason.STARTUP_FAILED, startupFailure)
            }
        }
        return true
    }

    private fun audioCaptureAllowed(session: Session, config: AudioAnalysisConfig): Boolean {
        if (current !== session || session.ending || session.focusState != VoiceAudioFocusState.AVAILABLE) return false
        val call = mutableCallState.value
        val voice = voiceSession.state.value
        if (!call.isActive || call.callId != session.callId || call.audioInterruption != null ||
            !voice.microphoneEnabled || voice.audioFocusSuspended || voice.reconnecting || voice.replyBlocked) return false
        val settings = org.koin.core.context.GlobalContext.get()
            .get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
        return !settings.init && settings.orbisAudioAnalysisModelId?.toString() == config.modelId &&
            settings.callAudioAnalysisEnabled(config.assistantId) &&
            hasSupportedAudioAnalysisModel(settings)
    }

    private fun nativeCallAudioCaptureAllowed(session: Session, assistantId: String): Boolean {
        if (current !== session || session.ending || session.focusState != VoiceAudioFocusState.AVAILABLE) return false
        val call = mutableCallState.value
        val voice = voiceSession.state.value
        if (!call.isActive || call.callId != session.callId || call.audioInterruption != null ||
            !voice.microphoneEnabled || voice.audioFocusSuspended || voice.reconnecting || voice.replyBlocked) return false
        val settings = org.koin.core.context.GlobalContext.get()
            .get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
        return settings.callNativeAudioEligible(assistantId)
    }

    @MainThread
    fun sendTypedUtterance(callId: String, text: String): Boolean {
        val session = current?.takeIf { it.callId == callId && !it.ending && it.connectedAtMillis != null }
            ?: return false
        return voiceSession.submitTypedUtterance(text)
    }

    @MainThread
    fun hangUp() {
        current?.let { finish(it, OrbisVoiceCallEndReason.USER) }
    }

    /** Caller has durably checked assistant ownership; never end a different or future call. */
    @MainThread
    internal fun endFromAssistant(callId: String, conversationId: String, reason: String?): Boolean {
        val session = current?.takeIf { it.callId == callId &&
            it.conversationId.toString() == conversationId && !it.ending && it.connectedAtMillis != null }
            ?: return false
        require(reason == null || reason.length <= 2000)
        finish(session, OrbisVoiceCallEndReason.AI_END, endReasonText = reason)
        return true
    }

    @MainThread
    fun setMicrophoneEnabled(enabled: Boolean): Boolean {
        val session = current?.takeUnless { it.ending } ?: return false
        if (enabled) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
            if (session.service?.enableMicrophone(session.token) != true) return false
        }
        if (!enabled) session.audioCapture?.invalidate()
        voiceSession.setMicrophoneEnabled(enabled)
        return true
    }

    @MainThread
    fun setSpeakerEnabled(enabled: Boolean) { voiceSession.setSpeakerEnabled(enabled) }

    @MainThread
    fun selectAudioOutput(callId: String, deviceId: Int): Boolean =
        runManualAudioRouteChange(callId) { it.selectDevice(deviceId) }

    @MainThread
    fun selectLegacySpeakerOutput(callId: String, speaker: Boolean): Boolean =
        runManualAudioRouteChange(callId) { it.selectLegacySpeaker(speaker) }

    @MainThread
    fun restoreAutoAudioOutput(callId: String): Boolean =
        runManualAudioRouteChange(callId) { it.restoreAuto() }

    private fun runManualAudioRouteChange(
        callId: String,
        action: suspend (AndroidVoiceCallAudioRouting) -> Boolean,
    ): Boolean {
        val session = current?.takeIf { it.callId == callId && !it.ending } ?: return false
        val routing = session.audioRouting ?: return false
        if (session.focusState != VoiceAudioFocusState.AVAILABLE) {
            val audio = context.getSystemService(AudioManager::class.java)
            val focus = session.focus ?: return false
            if (!safeToResumeAudio(audio)) return false
            if (runCatching { audio.requestAudioFocus(focus) }.getOrNull() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
            if (current !== session || session.ending) return false
            session.focusState = VoiceAudioFocusState.AVAILABLE
        }
        val previousJob = session.audioResumeJob
        mutableCallState.value = mutableCallState.value.copy(audioRouteSwitching = true)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previousJob?.cancelAndJoin()
                if (current !== session || session.ending) return@launch
                action(routing)
            } finally {
                if (current === session && !session.ending && session.audioResumeJob === currentCoroutineContext().job) {
                    session.audioResumeJob = null
                    mutableCallState.value = mutableCallState.value.copy(
                        audioRouteSwitching = false,
                        audioRoute = routing.snapshot(),
                    )
                }
            }
        }
        session.audioResumeJob = job
        job.start()
        return true
    }

    /** Readiness only: handle the chat separately, then explicitly resume future call audio. */
    @MainThread
    fun resumeReplies(callId: String): Boolean {
        val session = current?.takeIf { it.callId == callId && !it.ending && it.connectedAtMillis != null }
            ?: return false
        return voiceSession.requestReplyResume {
            canResumeOwnedVoiceReplies(stillOwned = { current === session && !session.ending },
                checkReady = session.checkReplyResume)
        }
    }

    @MainThread
    fun setReviewingReplies(callId: String, reviewing: Boolean) {
        if (current?.let { it.callId == callId && !it.ending } != true) return
        mutableCallState.value = mutableCallState.value.copy(reviewingReplies = reviewing)
    }

    /** Explicit human action only. A stale overlay cannot acquire focus for another call. */
    @MainThread
    fun resumeAudio(callId: String): Boolean {
        val session = current?.takeIf { it.callId == callId && !it.ending &&
            it.focusState != VoiceAudioFocusState.AVAILABLE && it.audioResumeJob?.isActive != true } ?: return false
        val audio = context.getSystemService(AudioManager::class.java)
        if (!safeToResumeAudio(audio)) {
            publishFocusPause(session, "其他通话或录音仍在使用音频，请结束后再点击恢复。[AUDIO_BUSY]", manual = true)
            return false
        }
        val focus = session.focus ?: return false
        if (runCatching { audio.requestAudioFocus(focus) }.getOrNull() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            publishFocusPause(session, "音频仍被占用，未开始收音；请稍后点击恢复。[AUDIO_FOCUS_DENIED]", manual = true)
            return false
        }
        if (current !== session || session.ending) return false
        return resumeGrantedAudio(session)
    }

    private fun safeToResumeAudio(audio: AudioManager): Boolean = runCatching {
        (!voiceSession.state.value.microphoneEnabled ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) &&
            audio.mode != AudioManager.MODE_IN_CALL && audio.mode != AudioManager.MODE_RINGTONE &&
            audio.activeRecordingConfigurations.isEmpty()
    }.getOrDefault(false)

    private fun resumeGrantedAudio(session: Session): Boolean {
        if (current !== session || session.ending) return false
        session.audioResumeJob?.cancel()
        voiceSession.setAudioFocusSuspended(true)
        mutableCallState.value = mutableCallState.value.copy(
            audioInterruption = "正在确认通话音频输出，收音与朗读暂时暂停。", canResumeAudio = false)
        session.audioResumeJob = scope.launch(start = CoroutineStart.LAZY) {
            val confirmed = session.audioRouting?.resume() == true
            if (current !== session || session.ending) return@launch
            if (confirmed) publishConfirmedAudio(session)
            else publishFocusPause(session, "通话音频暂未恢复，收音与朗读保持暂停。请稍后点“恢复通话音频”重试。[AUDIO_ROUTE_UNAVAILABLE]", manual = true)
        }.also { it.start() }
        // Only the attempt was accepted. Capture/playback stays paused until actual readback.
        return true
    }

    private fun publishConfirmedAudio(session: Session) {
        if (current !== session || session.ending) return
        session.focusState = VoiceAudioFocusState.AVAILABLE
        mutableCallState.value = mutableCallState.value.copy(audioInterruption = null, canResumeAudio = false)
        voiceSession.setAudioFocusSuspended(false)
        session.service?.refresh(session.token)
    }

    private fun publishFocusPause(session: Session, message: String, manual: Boolean) {
        if (current !== session || session.ending) return
        session.audioCapture?.invalidate()
        if (manual) session.focusState = VoiceAudioFocusState.MANUAL_PAUSE
        session.audioResumeJob?.cancel()
        session.audioResumeJob = null
        voiceSession.setAudioFocusSuspended(true)
        session.audioRouting?.suspendRouting()
        mutableCallState.value = mutableCallState.value.copy(audioInterruption = message, canResumeAudio = manual)
        session.service?.refresh(session.token)
    }

    private fun handleAudioFocusChange(session: Session, change: Int) {
        if (current !== session || session.ending) return
        val event = when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> VoiceAudioFocusEvent.PERMANENT_LOSS
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> VoiceAudioFocusEvent.TRANSIENT_LOSS
            AudioManager.AUDIOFOCUS_GAIN -> VoiceAudioFocusEvent.GAIN
            else -> return
        }
        val before = session.focusState
        val after = nextVoiceAudioFocusState(before, event)
        if (event == VoiceAudioFocusEvent.GAIN && after == before) return
        session.focusState = after
        if (after != VoiceAudioFocusState.AVAILABLE) {
            val manual = after == VoiceAudioFocusState.MANUAL_PAUSE
            publishFocusPause(session, if (manual) "被其他音频占用，麦克风和朗读已暂停。请点击恢复。[AUDIO_FOCUS_LOSS]"
                else "其他音频暂时占用，麦克风和朗读已暂停，等待系统归还。[AUDIO_FOCUS_TRANSIENT]", manual)
            return
        }
        val audio = context.getSystemService(AudioManager::class.java)
        if (!safeToResumeAudio(audio)) {
            publishFocusPause(session, "音频尚未空闲，麦克风保持暂停。请稍后点击恢复。[AUDIO_BUSY]", manual = true)
            return
        }
        // The system granted focus; never request it again to compete with another application.
        resumeGrantedAudio(session)
    }

    @MainThread
    fun hangUpCall(callId: String) { current?.takeIf { it.callId == callId }?.let { finish(it, OrbisVoiceCallEndReason.STARTUP_FAILED, "来电请求已结束") } }

    /** Notification actions are generation-specific, so an old notification cannot end a new call. */
    @MainThread
    internal fun hangUp(token: String) {
        current?.takeIf { it.token == token }?.let { finish(it, OrbisVoiceCallEndReason.USER) }
    }

    internal fun acceptsService(token: String): Boolean = current?.let { it.token == token && !it.ending } == true

    internal fun serviceReady(token: String, service: OrbisVoiceCallForegroundService) {
        current?.takeIf { it.token == token && !it.ending }?.let {
            it.service = service
            it.foregroundReady.complete(Unit)
        }
    }

    internal fun serviceFailed(token: String, error: String) {
        current?.takeIf { it.token == token }?.let {
            finish(it, if (it.connectedAtMillis == null) OrbisVoiceCallEndReason.STARTUP_FAILED else OrbisVoiceCallEndReason.SERVICE_STOPPED, error)
        }
    }

    internal fun serviceDestroyed(token: String) {
        current?.takeIf { it.token == token && !it.ending }?.let {
            it.service = null
            finish(it, OrbisVoiceCallEndReason.SERVICE_STOPPED, "系统结束了语音服务。[FOREGROUND_STOPPED]")
        }
    }

    private fun finish(session: Session, reason: OrbisVoiceCallEndReason, error: String? = null,
        endReasonText: String? = null) {
        if (current !== session || session.ending) return
        session.ending = true
        session.audioCapture?.invalidate()
        session.audioCapture = null
        val endedAt = System.currentTimeMillis()
        val duration = session.connectedElapsedMillis?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0) }
        val cleanup = VoiceCallCleanup()
        // These are synchronous, finite release attempts, independent of archive work.
        // A native stop can still block; catching an exception is not proof of mic release.
        // The owner is fenced first, so callbacks/late route confirmation cannot revive it.
        cleanup.attempt("VOICE_STARTUP_CANCEL") { session.startupJob?.cancel() }
        cleanup.attempt("VOICE_SESSION_STOP") { cleanup.include(voiceSession.stop()) }
        val ownedAcoustics = acoustics
        acoustics = null
        cleanup.attempt("VOICE_ACOUSTICS_CLOSE") { ownedAcoustics?.close() }
        cleanup.attempt("VOICE_VIDEO_END") { OrbisVideoCallRuntime.get(context).end(session.callId) }
        val resumeJob = session.audioResumeJob
        session.audioResumeJob = null
        cleanup.attempt("VOICE_RESUME_CANCEL") { resumeJob?.cancel() }
        val routing = session.audioRouting
        session.audioRouting = null
        cleanup.attempt("AUDIO_ROUTING_CLOSE") { routing?.let { cleanup.include(it.close()) } }
        val focus = session.focus
        session.focus = null
        cleanup.attempt("AUDIO_FOCUS_RELEASE") {
            if (focus != null) {
                val audio = context.getSystemService(AudioManager::class.java)
                check(audio.abandonAudioFocusRequest(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            }
        }
        val service = session.service
        session.service = null
        cleanup.attempt("VOICE_FOREGROUND_STOP") { service?.let { cleanup.include(it.stopForCall(session.token)) } }
        val cleanupError = voiceCallCleanupError(error, cleanup.failures)
        if (cleanup.failures.isNotEmpty()) {
            android.util.Log.w("OrbisVoiceCall", "Cleanup unconfirmed: ${cleanup.failures.joinToString(",")}")
        }
        // Logical call completion must not be skipped by a failed release. Its diagnostic
        // remains visible; ending below describes archive work, not an active audio session.
        mutableCallState.value = mutableCallState.value.copy(
            endedAtMillis = endedAt, durationMillis = duration, ending = true, error = cleanupError,
            audioInterruption = null, canResumeAudio = false,
            audioRoute = VoiceCallAudioRouteSnapshot(), audioRouteSwitching = false,
        )
        scope.launch {
            completeVoiceCallShutdown(
                cleanup = cleanup,
                joinStartup = { session.startupJob?.cancelAndJoin() },
                joinVoice = { cleanup.include(voiceSession.stopAndJoin()) },
                releaseConfirmed = { session.startupJob?.isCompleted != false && voiceSession.isStopped },
                releaseOwner = {
                    if (current === session) current = null
                    VoiceWakeRuntime.get(context).microphoneHandoff.resumeAfterCall(session.token)
                },
                persistEnd = { failures ->
                    session.onEnded(OrbisVoiceCallEnd(session.callId, reason, session.connectedAtMillis,
                        endedAt, duration, voiceCallCleanupError(error, failures), endReasonText))
                },
                finished = { failures ->
                    // A release failure leaves the old owner fenced, not logically active.
                    // Archive completion must not overwrite a newer call's state.
                    if (displayedToken == session.token && (current == null || current === session)) {
                        val releaseError = voiceCallCleanupError(error, failures.filterNot { it == "CALL_END_PERSIST_FAILED" })
                        mutableCallState.value = mutableCallState.value.copy(ending = false, error = listOfNotNull(
                            releaseError,
                            "通话已挂断，记录待恢复。[CALL_END_PERSIST_FAILED]".takeIf { "CALL_END_PERSIST_FAILED" in failures },
                        ).takeIf { it.isNotEmpty() }?.joinToString("\n"))
                    }
                    if (failures.isNotEmpty()) android.util.Log.w("OrbisVoiceCall",
                        "Final cleanup unconfirmed: ${failures.joinToString(",")}")
                },
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun confirmedHeadsetRoute(audio: AudioManager): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        audio.communicationDevice?.type in setOf(AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID)
    } else audio.isWiredHeadsetOn || audio.isBluetoothScoOn
}
