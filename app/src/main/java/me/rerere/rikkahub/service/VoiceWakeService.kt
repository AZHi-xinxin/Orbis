package me.rerere.rikkahub.service

import android.Manifest
import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import me.rerere.asr.correctDeviceAsrTranscript
import me.rerere.asr.providers.transcribeCapturedVoice
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getSelectedASRProvider
import me.rerere.rikkahub.data.datastore.getSelectedTTSProvider
import me.rerere.rikkahub.data.orbis.wake.VoiceWakeDetector
import me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings
import me.rerere.rikkahub.data.orbis.wake.WakePcmBuffer
import okhttp3.OkHttpClient
import org.koin.core.context.GlobalContext
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/** Started only by the human's visible settings page. Never start on boot or replay a past wake. */
class VoiceWakeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    @Volatile private var recorder: AudioRecord? = null
    private val recorderLock = Any()
    private var captureLease: Long? = null
    private var stopping = false
    private var wakeLock: PowerManager.WakeLock? = null
    private val runtime get() = VoiceWakeRuntime.get(this)
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != START) { stopSelf(); return START_NOT_STICKY }
        if (job?.isActive == true) return START_NOT_STICKY
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runtime.status("未开启", error = "请先允许使用麦克风"); stopSelf(); return START_NOT_STICKY
        }
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "语音唤醒", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this, 2881, Intent(this, RouteActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val stop = PendingIntent.getService(this, 2882, Intent(this, VoiceWakeService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Orbis 语音唤醒已开启").setContentText("等待你设置的唤醒词 · 点关闭停止收音")
                .setOngoing(true).setContentIntent(open).addAction(0, "关闭", stop).build()
            if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIFICATION, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            else startForeground(NOTIFICATION, notification)
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                "Orbis:VoiceWake").apply { setReferenceCounted(false); acquire(10 * 60_000L) }
            runtime.started()
            job = scope.launch {
                try { listen() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    runtime.status("监听已停止", busy = false, error = "语音唤醒未能继续，请检查唤醒词、语音服务和麦克风后重新开启")
                }
                catch (_: LinkageError) { runtime.status("监听已停止", busy = false, error = "本机暂不兼容唤醒识别组件，请关闭语音唤醒并反馈机型") }
                finally { closeRecorder(); stopSelf() }
            }
            scope.launch { while (isActive) { delay(5 * 60_000L); wakeLock?.acquire(10 * 60_000L) } }
        } catch (_: Exception) { runtime.status("未开启", error = "系统未允许启动麦克风服务，请回到设置页重新开启"); stopSelf() }
        return START_NOT_STICKY
    }

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun listen() {
        val bindings = VoiceWakeSettings.get(this).state.value.bindings
        val settingsStore = GlobalContext.get().get<SettingsStore>()
        check(bindings.isNotEmpty() && settingsStore.settingsFlow.value.getSelectedASRProvider() != null &&
            settingsStore.settingsFlow.value.getSelectedTTSProvider() != null)
        val audio = getSystemService(AudioManager::class.java)
        val buffer = ShortArray(1600)
        val preRoll = WakePcmBuffer()
        var beforeWakeQuiet = 0
        VoiceWakeDetector(this, bindings).use { detector ->
            while (currentCoroutineContext().isActive) {
                val otherRecording = audio.activeRecordingConfigurations.any { it.clientAudioSessionId != recorder?.audioSessionId }
                if (runtime.microphoneHandoff.isPaused || audio.mode != AudioManager.MODE_NORMAL || OrbisVoiceCallRuntime.get(this).callState.value.isActive ||
                    me.rerere.tts.controller.SpeechPlaybackActivity.active.value || otherRecording) {
                    closeRecorder(); preRoll.clear(); detector.reset()
                    runtime.status("其他录音或播放正在使用声音，暂停监听", busy = false)
                    delay(500); continue
                }
                if (recorder == null) {
                    if (!openRecorder()) { delay(100); continue }
                    runtime.status("正在等待唤醒词", busy = false)
                }
                val n = checkNotNull(recorder).read(buffer, 0, buffer.size)
                check(n > 0) { "microphone_read_failed" }
                val energyBeforeWake = sqrt((0 until n).sumOf { buffer[it].toDouble() * buffer[it] } / n)
                beforeWakeQuiet = if (energyBeforeWake < 230) beforeWakeQuiet + n else 0
                if (beforeWakeQuiet >= 16000) {
                    // Drop earlier speech after a quiet gap. Nothing is uploaded until a keyword hits.
                    preRoll.clear(); detector.reset(); beforeWakeQuiet = 0
                }
                preRoll.append(buffer, n)
                val match = detector.accept(buffer, n) ?: continue
                val binding = bindings.firstOrNull { it.id == match } ?: continue
                runtime.status("听到了，正在收完这句话", busy = true)
                val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
                val captured = ByteArrayOutputStream().apply { write(preRoll.bytes()) }
                var quietSamples = 0
                var tailSamples = 0
                var yieldedToCall = false
                while (quietSamples < 16000 * 2 && tailSamples < 16000 * 30) {
                    currentCoroutineContext().ensureActive()
                    if (runtime.microphoneHandoff.isPaused || OrbisVoiceCallRuntime.get(this).callState.value.isActive) {
                        yieldedToCall = true
                        break
                    }
                    val count = checkNotNull(recorder).read(buffer, 0, buffer.size)
                    check(count > 0)
                    val energy = sqrt((0 until count).sumOf { buffer[it].toDouble() * buffer[it] } / count)
                    quietSamples = if (energy < 230) quietSamples + count else 0
                    tailSamples += count
                    for (i in 0 until count) { captured.write(buffer[i].toInt() and 255); captured.write((buffer[i].toInt() shr 8) and 255) }
                }
                closeRecorder(); detector.reset(); preRoll.clear()
                // A human started a call while speaking. Release the microphone promptly;
                // never send an unfinished wake phrase as a separate chat message.
                if (yieldedToCall) continue
                var activeId: String? = null
                val chat = GlobalContext.get().get<ChatService>()
                try {
                    runtime.status("正在识别本次话语", busy = true)
                    val settings = settingsStore.settingsFlow.value
                    val provider = checkNotNull(settings.getSelectedASRProvider())
                    val transcript = transcribeCapturedVoice(this, GlobalContext.get().get<OkHttpClient>(), provider, captured.toByteArray())
                    currentCoroutineContext().ensureActive()
                    val corrected = correctDeviceAsrTranscript(transcript, settingsStore.settingsFlow.value.asrCorrections)
                    val (record, event) = chat.acceptMicrophoneWake(binding, corrected.corrected, locked, corrected.original)
                    activeId = record.id
                    val success = withTimeout(10 * 60_000L) {
                        while (true) {
                            val receipt = chat.orbisEvents.inbox.get(event.id) ?: error("唤醒回执未找到")
                            if (receipt.state == "replied") break
                            if (receipt.state !in setOf("accepted", "queued", "displayed", "generating")) return@withTimeout false
                            delay(250)
                        }
                        true
                    }
                    chat.finishMicrophoneWake(record.id, success)
                    activeId = null
                    val spoken = runtime.spokenCount > 0
                    runtime.release(record.id)
                    if (!success || !spoken) runtime.status("本次文字已保留", busy = false,
                        error = if (success) "助手本轮未完成朗读，可打开窗口查看" else "本轮需要在窗口中处理，请打开查看")
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { runtime.status("本次唤醒未完成", busy = false, error = "未获得完整回复，请检查语音识别或打开绑定窗口查看") }
                finally {
                    activeId?.let { id ->
                        withContext(NonCancellable) { runCatching { chat.finishMicrophoneWake(id, false) } }
                        runtime.release(id)
                    }
                    captured.reset()
                }
                delay(1800) // Discard speaker tails before starting a new microphone capture.
            }
        }
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun openRecorder(): Boolean = synchronized(recorderLock) {
        if (stopping) return@synchronized false
        val lease = runtime.microphoneHandoff.acquireCapture() ?: return@synchronized false
        captureLease = lease
        try {
            val size = maxOf(6400, AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))
            val created = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
            recorder = created
            check(created.state == AudioRecord.STATE_INITIALIZED)
            created.startRecording()
            true
        } catch (failure: Exception) {
            closeRecorder()
            throw failure
        }
    }

    private fun closeRecorder() = synchronized(recorderLock) {
        val old = recorder
        runCatching { old?.stop() }
        val released = runCatching { old?.release() }.isSuccess
        // Do not announce release if the native recorder rejected it.
        if (released) {
            recorder = null
            captureLease?.let { runtime.microphoneHandoff.releaseCapture(it) }
            captureLease = null
        }
    }
    override fun onDestroy() {
        synchronized(recorderLock) { stopping = true }
        scope.cancel(); closeRecorder(); wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        runtime.stopped(); super.onDestroy()
    }
    companion object {
        private const val START = "orbis.voice.wake.START"
        private const val STOP = "orbis.voice.wake.STOP"
        private const val CHANNEL = "orbis_voice_wake"
        private const val NOTIFICATION = 2880
        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, VoiceWakeService::class.java).setAction(START))
        fun stop(context: Context) { context.stopService(Intent(context, VoiceWakeService::class.java)) }
    }
}
