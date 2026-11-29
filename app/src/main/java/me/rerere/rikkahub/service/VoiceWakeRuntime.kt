package me.rerere.rikkahub.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRecord
import me.rerere.tts.controller.TtsController
import me.rerere.tts.provider.TTSManager
import org.koin.core.context.GlobalContext

data class VoiceWakeState(val running: Boolean = false, val busy: Boolean = false,
    val message: String = "未开启", val error: String? = null)

/** Service-owned playback; a page lifecycle cannot swallow a wake tool's speech event. */
class VoiceWakeRuntime private constructor(private val context: Context) {
    internal val microphoneHandoff = me.rerere.rikkahub.data.orbis.wake.VoiceWakeMicrophoneHandoff()
    private val mutable = MutableStateFlow(VoiceWakeState())
    val state = mutable.asStateFlow()
    @Volatile private var current: OrbisVoiceCallRecord? = null
    @Volatile private var player: TtsController? = null
    private val speechMutex = Mutex()
    @Volatile var spokenCount: Int = 0; private set
    fun started() { mutable.value = VoiceWakeState(running = true, message = "正在等待唤醒词") }
    fun status(message: String, busy: Boolean = state.value.busy, error: String? = null) {
        mutable.value = state.value.copy(message = message, busy = busy, error = error)
    }
    fun stopped() {
        current = null; player?.stop()
        mutable.value = VoiceWakeState(message = if (state.value.error == null) "已关闭" else "监听已停止", error = state.value.error)
    }
    @Synchronized fun claim(record: OrbisVoiceCallRecord) {
        check(state.value.running && current == null && record.wakePhrase != null) { "语音唤醒已关闭或正在处理上一轮" }
        current = record; spokenCount = 0
        status("已唤醒，等待助手回应", busy = true)
    }
    fun owns(id: String): Boolean = state.value.running && current?.id == id
    fun release(id: String) { if (current?.id == id) { current = null; status("正在等待唤醒词", busy = false) } }
    fun accepts(id: String, assistant: String, conversation: String): Boolean = owns(id) &&
        current?.assistantId == assistant && current?.conversationId == conversation

    suspend fun speak(id: String, assistant: String, conversation: String, text: String) =
        withContext(Dispatchers.Main.immediate) { speechMutex.withLock {
            check(accepts(id, assistant, conversation)) { "本次语音唤醒已结束，未播放旧回复" }
            require(text.isNotBlank() && text.length <= 16000) { "朗读文本为空或过长" }
            val audio = context.getSystemService(AudioManager::class.java)
            check(audio.mode == AudioManager.MODE_NORMAL && !OrbisVoiceCallRuntime.get(context).callState.value.isActive) {
                "麦克风或音频正在通话中，文字回复已保留"
            }
            val settings = GlobalContext.get().get<SettingsStore>().settingsFlow.value
            val provider = checkNotNull(settings.getSelectedTTSProvider()) { "请先选择朗读服务" }
            val tts = TtsController(context, GlobalContext.get().get<TTSManager>()).also {
                it.setProvider(provider); it.setSpeed(settings.defaultTTSPlaybackSpeed)
            }
            player = tts
            var focusLost = false
            val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setOnAudioFocusChangeListener({ change ->
                    if (change < 0) { focusLost = true; tts.stop() }
                }, Handler(Looper.getMainLooper())).build()
            try {
                check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "暂时无法播放声音" }
                status("助手正在朗读", busy = true)
                withTimeout(180_000) {
                    tts.speak(text, mixerConfig = settings.voiceMixer)
                    combine(tts.isSpeaking, tts.error) { speaking, error -> !speaking || error != null }.first { it }
                }
                check(accepts(id, assistant, conversation) && !focusLost && tts.error.value == null) { "朗读未完整完成，文字已保留" }
                spokenCount++
                status("朗读完成，等待本轮结束", busy = true)
            } finally {
                tts.dispose(); if (player === tts) player = null
                audio.abandonAudioFocusRequest(focus)
            }
        } }

    companion object {
        @Volatile private var instance: VoiceWakeRuntime? = null
        fun get(context: Context): VoiceWakeRuntime = instance ?: synchronized(this) {
            instance ?: VoiceWakeRuntime(context.applicationContext).also { instance = it }
        }
    }
}
