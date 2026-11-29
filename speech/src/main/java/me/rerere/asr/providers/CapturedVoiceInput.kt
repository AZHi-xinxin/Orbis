package me.rerere.asr.providers

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import me.rerere.asr.ASRController
import me.rerere.asr.ASRProviderSetting
import me.rerere.asr.ASRStatus
import okhttp3.OkHttpClient

/** The wake listener owns the microphone. Only its bounded, explicitly triggered utterance is sent. */
class CapturedVoiceInput(val pcm: ByteArray, val sampleRate: Int) {
    val sent = CompletableDeferred<Unit>()
    val result = CompletableDeferred<String>()

    suspend fun sendFrames(send: (ByteArray) -> Boolean) {
        require(pcm.size in 2..1_920_000 && pcm.size % 2 == 0)
        val chunk = sampleRate / 25 * 2
        // A small, bounded amount of real-time pacing also works with strict streaming services.
        for (offset in pcm.indices step chunk) {
            check(send(pcm.copyOfRange(offset, minOf(pcm.size, offset + chunk)))) { "语音数据未能完整送达" }
            delay(20)
        }
        sent.complete(Unit)
    }
}

internal fun resampleCapturedPcm(pcm: ByteArray, targetRate: Int): ByteArray {
    require(pcm.isNotEmpty() && pcm.size % 2 == 0 && targetRate in setOf(16000, 24000))
    if (targetRate == 16000) return pcm
    val n = pcm.size / 2
    fun sample(i: Int): Int = ((pcm[i * 2].toInt() and 255) or (pcm[i * 2 + 1].toInt() shl 8)).toShort().toInt()
    val output = ByteArray(n * targetRate / 16000 * 2)
    for (i in 0 until output.size / 2) {
        val position = i.toDouble() * 16000 / targetRate
        val a = position.toInt().coerceAtMost(n - 1)
        val b = (a + 1).coerceAtMost(n - 1)
        val value = (sample(a) + (sample(b) - sample(a)) * (position - a)).toInt()
        output[i * 2] = value.toByte(); output[i * 2 + 1] = (value shr 8).toByte()
    }
    return output
}

/** Uses the human-selected ASR, with no new credentials and no continuous cloud transcription. */
suspend fun transcribeCapturedVoice(context: Context, client: OkHttpClient, provider: ASRProviderSetting,
    pcm16k: ByteArray): String = withContext(Dispatchers.Main.immediate) {
    require(pcm16k.size in 2..1_440_000 && pcm16k.size % 2 == 0)
    if (provider is ASRProviderSetting.MiMo || provider is ASRProviderSetting.Step ||
        provider is ASRProviderSetting.SiliconFlow || provider is ASRProviderSetting.DeepSeek) {
        return@withContext withContext(Dispatchers.IO) { BatchVoiceTranscriber(client, when (provider) {
            is ASRProviderSetting.MiMo -> provider.copy(sampleRate = 16000)
            is ASRProviderSetting.Step -> provider.copy(sampleRate = 16000)
            is ASRProviderSetting.SiliconFlow -> provider.copy(sampleRate = 16000)
            else -> provider
        }).transcribe(pcm16k) }
    }
    val rate = if (provider is ASRProviderSetting.OpenAIRealtime) provider.sampleRate else 16000
    val input = CapturedVoiceInput(resampleCapturedPcm(pcm16k, rate), rate)
    val controller: ASRController = when (provider) {
        is ASRProviderSetting.DashScope -> DashScopeASRController(context, client, provider.copy(sampleRate = 16000), capturedInput = input)
        is ASRProviderSetting.OpenAIRealtime -> OpenAIRealtimeASRController(context, client, provider, capturedInput = input)
        is ASRProviderSetting.Volcengine -> VolcengineASRController(context, client, provider, capturedInput = input)
        else -> error("不支持的语音识别服务")
    }
    try {
        controller.start { }
        withTimeout(45_000) {
            while (!input.sent.isCompleted) {
                check(controller.state.value.status != ASRStatus.Error) { "本次语音识别失败，未发送聊天" }
                delay(40)
            }
            input.sent.await()
            // DashScope/Volcengine require final-session responses; OpenAI explicitly commits
            // this complete capture with server VAD disabled. A partial result is never accepted.
            if (provider !is ASRProviderSetting.OpenAIRealtime) controller.stop()
            input.result.await().trim().also { require(it.isNotBlank()) { "未识别到本次完整话语" } }
        }
    } finally { controller.dispose() }
}
