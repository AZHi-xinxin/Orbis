package me.rerere.rikkahub.data.orbis.audioanalysis

import android.content.ContextWrapper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module
import java.io.File
import java.io.FileOutputStream
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

/** Explicit paid acceptance only. Default discovery skips before reading fixtures or touching network. */
@RunWith(AndroidJUnit4::class)
class AudioAnalysisRealQwenDeviceTest {
    @Test fun authorizedOriginalAudioUsesActualProductTransportOnce() = runBlocking {
        assumeTrue("Explicit private acceptance flag is required",
            InstrumentationRegistry.getArguments().getString("orbisRealAudioProbe") == "20261201-01")
        val originalContext = InstrumentationRegistry.getInstrumentation().targetContext
        check(originalContext.packageName == "org.orbis.agent.bodylab")
        check(android.os.Build.FINGERPRINT.startsWith("google/sdk_gphone") || android.os.Build.FINGERPRINT.startsWith("Android/sdk"))
        check(GlobalContext.getOrNull() == null) { "Do not replace another test's Koin application" }
        val root = File(originalContext.noBackupFilesDir, "audio-analysis-paid-20261201-01")
        val configFile = File(root, "private-config.json")
        val sample = File(root, "authorized-sample.wav")
        check(configFile.isFile && sample.isFile) { "Explicit private fixtures are required" }
        val configBytes = configFile.readBytes()
        val fixture = Json.parseToJsonElement(String(configBytes, Charsets.UTF_8)).jsonObject
        fun field(name: String): String = (fixture[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("Private fixture field missing")
        check(fixture["schema"] == JsonPrimitive(1))
        check(field("intent_id") == "audio-analysis-paid-20261201-01")
        check(field("model") == "qwen3.8-omni-flash")
        check(field("base_url") == "https://dashscope.aliyuncs.com/compatible-mode/v1")
        val originalHash = audioSha256(sample.readBytes())
        check(originalHash == field("sample_sha256")) { "Authorized sample identity mismatch" }
        val intent = File(root, "intent.json")
        check(intent.createNewFile()) { "Consumed acceptance intent: inspect its receipt, never rerun" }
        fun save(file: File, value: JsonObject) {
            FileOutputStream(file).use { stream -> stream.write(value.toString().toByteArray()); stream.fd.sync() }
        }
        save(intent, buildJsonObject {
            put("schema", 1); put("status", "started"); put("sample_sha256", originalHash)
            put("private_config_sha256", audioSha256(configBytes)); put("started_at_ms", System.currentTimeMillis())
            put("max_requests", 1); put("model", "qwen3.8-omni-flash")
        })
        val count = AtomicInteger(); val networkCount = AtomicInteger()
        var audioTokens: Int? = null; var promptTokens: Int? = null; var completionTokens: Int? = null
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).callTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val url = chain.request().url
                check(url.scheme == "https" && url.host == "dashscope.aliyuncs.com" && url.encodedPath == "/compatible-mode/v1/chat/completions")
                check(count.incrementAndGet() == 1) { "Second paid request refused" }
                chain.proceed(chain.request())
            }.addNetworkInterceptor { chain ->
                check(networkCount.incrementAndGet() == 1) { "Repeated network exchange refused" }
                val response = chain.proceed(chain.request())
                if (response.isSuccessful) runCatching {
                    val json = Json.parseToJsonElement(response.peekBody(256 * 1024L).string()).jsonObject
                    val usage = json["usage"]?.jsonObject
                    promptTokens = usage?.get("prompt_tokens")?.jsonPrimitive?.intOrNull
                    completionTokens = usage?.get("completion_tokens")?.jsonPrimitive?.intOrNull
                    audioTokens = usage?.get("prompt_tokens_details")?.jsonObject?.get("audio_tokens")?.jsonPrimitive?.intOrNull
                }
                response
            }.build()
        var ownsKoin = false
        val start = android.os.SystemClock.elapsedRealtime()
        try {
            val context = object : ContextWrapper(originalContext) {
                override fun getFilesDir() = File(root, "managed").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(root, "tasks-root").apply { mkdirs() }
            }
            val copy = File(context.filesDir, "upload/original.wav").apply { parentFile.mkdirs(); sample.copyTo(this, overwrite = false) }
            val model = Model(modelId = field("model"), displayName = "Qwen3.8-Omni-Flash",
                id = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c4001"))
            val provider = ProviderSetting.OpenAI(models = listOf(model), baseUrl = field("base_url"), apiKey = field("api_key"))
            val assistant = Assistant(id = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c4002"), orbisAudioAnalysisEnabled = true)
            val settings = Settings(providers = listOf(provider), orbisAudioAnalysisModelId = model.id)
            val selected = OrbisAudioAnalysis.captureConfig(settings, assistant)
            check(selected != null && selected.errorCode == null)
            startKoin { modules(module { single<OkHttpClient> { client } }) }; ownsKoin = true
            val originalText = "仅用于核验文字保持的本地占位；不得随原声分析上传。"
            val message = UIMessage(id = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c4003"), role = MessageRole.USER,
                parts = listOf(UIMessagePart.Audio(copy.toURI().toString(), orbisVoiceNoteMetadata(originalText, originalText, noteId = "paid-probe-only"))))
            val conversation = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c4004")
            val prepared = OrbisAudioAnalysis.prepare(context, selected, conversation, message)
            val audio = prepared.parts.single() as UIMessagePart.Audio
            val observation = audio.metadata!![AUDIO_OBSERVATION_KEY]!!.jsonObject
            check(observation["status"] == JsonPrimitive("completed")) { "Product did not return a completed observation" }
            check(observation["source_sha256"] == JsonPrimitive(originalHash))
            check(audio.metadata!!["transcript"] == JsonPrimitive(originalText))
            check(audioTokens != null && audioTokens!! > 0) { "No positive audio usage receipt" }
            val repeated = OrbisAudioAnalysis.prepare(context, selected, conversation, message)
            check(repeated == prepared) { "Existing result was not reused exactly" }
            val projected = prepared.withVoiceNoteTranscripts()
            check(projected.parts.single() is UIMessagePart.Text)
            check(count.get() == 1 && networkCount.get() == 1)
            check(audioSha256(sample.readBytes()) == originalHash && audioSha256(copy.readBytes()) == originalHash)
            save(File(root, "result.json"), buildJsonObject {
                put("status", "passed_actual_product_qwen_once"); put("requests", count.get()); put("network_exchanges", networkCount.get())
                put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - start); put("source_sha256", originalHash)
                put("audio_tokens", audioTokens); put("prompt_tokens", promptTokens); put("completion_tokens", completionTokens)
                put("observation_chars", observation["observation"]!!.jsonPrimitive.content.length)
                put("transcript_chars", observation["transcript"]!!.jsonPrimitive.content.length)
                put("observation_sha256", audioSha256(observation["observation"]!!.jsonPrimitive.content.toByteArray()))
                put("transcript_sha256", audioSha256(observation["transcript"]!!.jsonPrimitive.content.toByteArray()))
                put("repeat_reused", true); put("source_unchanged", true); put("asr_unchanged", true)
                put("real_chat_created", false); put("real_phone_touched", false)
            })
        } catch (_: Throwable) {
            save(File(root, "failed.json"), buildJsonObject {
                put("status", "unconfirmed_or_failed_no_retry"); put("requests", count.get()); put("network_exchanges", networkCount.get())
                put("source_sha256", originalHash); put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - start)
            })
            throw AssertionError("Explicit audio acceptance failed; retain private receipts and do not repeat this intent")
        } finally {
            if (ownsKoin) stopKoin()
            client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
            configFile.delete() // Never keep the injected key in a receipt or an emulator settings file.
        }
    }
}
