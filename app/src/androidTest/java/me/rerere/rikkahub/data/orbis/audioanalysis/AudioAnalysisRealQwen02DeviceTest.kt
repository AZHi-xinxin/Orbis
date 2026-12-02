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
class AudioAnalysisRealQwen02DeviceTest {
    @Test fun authorizedOriginalAudioUsesActualProductTransportOnce() = runBlocking {
        assumeTrue("Explicit private acceptance flag is required",
            InstrumentationRegistry.getArguments().getString("orbisRealAudioProbe") == "20261201-02")
        val originalContext = InstrumentationRegistry.getInstrumentation().targetContext
        check(originalContext.packageName == "org.orbis.agent.bodylab")
        check(android.os.Build.FINGERPRINT.startsWith("google/sdk_gphone") || android.os.Build.FINGERPRINT.startsWith("Android/sdk"))
        check(GlobalContext.getOrNull() == null) { "Do not replace another test's Koin application" }
        val root = File(originalContext.noBackupFilesDir, "audio-analysis-paid-20261201-02")
        val configFile = File(root, "private-config.json")
        val sample = File(root, "authorized-sample.wav")
        check(configFile.isFile && sample.isFile) { "Explicit private fixtures are required" }
        val configBytes = configFile.readBytes()
        val fixture = Json.parseToJsonElement(String(configBytes, Charsets.UTF_8)).jsonObject
        fun field(name: String): String = (fixture[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: error("Private fixture field missing")
        check(fixture["schema"] == JsonPrimitive(1))
        check(field("intent_id") == "audio-analysis-paid-20261201-02")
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
        var stage = "setup"
        var httpStatus: Int? = null
        var encodedResponse = false
        var providerErrorCode: String? = null
        var responseJsonParsed = false
        var productStatus: String? = null
        var productErrorCode: String? = null
        var failureClass: String? = null
        val start = android.os.SystemClock.elapsedRealtime()
        var audioTokens: Int? = null; var promptTokens: Int? = null; var completionTokens: Int? = null
        val diagnosticLock = Any()
        fun diagnostic(status: String): JsonObject = buildJsonObject {
            put("schema", 2); put("intent_id", "audio-analysis-paid-20261201-02")
            put("status", status); put("stage", stage); put("failure_class", failureClass)
            put("requests", count.get()); put("network_exchanges", networkCount.get())
            put("http_status", httpStatus); put("encoded_response", encodedResponse)
            put("provider_error_code", providerErrorCode); put("response_json_parsed", responseJsonParsed)
            put("product_status", productStatus); put("product_error_code", productErrorCode)
            put("audio_tokens", audioTokens); put("prompt_tokens", promptTokens); put("completion_tokens", completionTokens)
            put("source_sha256", originalHash); put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - start)
        }
        fun checkpoint(next: String? = null) = synchronized(diagnosticLock) {
            if (next != null) stage = next
            save(File(root, "diagnostics.json"), diagnostic("in_progress_no_retry"))
        }
        fun safeCode(value: JsonElement?): String? {
            val code = (value as? JsonPrimitive)?.contentOrNull ?: return null
            return if (code in setOf("InvalidParameter", "InvalidApiKey", "AccessDenied", "Throttling", "DataInspectionFailed",
                "InvalidRequest", "BadRequest", "ModelNotFound", "invalid_api_key", "invalid_request_error",
                "rate_limit_exceeded", "insufficient_quota", "Unauthorized", "InternalError")) code else "other_code"
        }
        checkpoint()
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .followRedirects(false).followSslRedirects(false).callTimeout(20, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val url = chain.request().url
                check(url.scheme == "https" && url.host == "dashscope.aliyuncs.com" && url.encodedPath == "/compatible-mode/v1/chat/completions")
                check(count.incrementAndGet() == 1) { "Second paid request refused" }
                checkpoint("request_started")
                val response = chain.proceed(chain.request())
                // Application interceptor observes the decoded body after BridgeInterceptor (gzip).
                httpStatus = response.code
                runCatching {
                    val json = Json.parseToJsonElement(response.peekBody(256 * 1024L).string()).jsonObject
                    responseJsonParsed = true
                    val usage = json["usage"] as? JsonObject
                    promptTokens = (usage?.get("prompt_tokens") as? JsonPrimitive)?.intOrNull
                    completionTokens = (usage?.get("completion_tokens") as? JsonPrimitive)?.intOrNull
                    audioTokens = ((usage?.get("prompt_tokens_details") as? JsonObject)?.get("audio_tokens") as? JsonPrimitive)?.intOrNull
                    providerErrorCode = safeCode((json["error"] as? JsonObject)?.get("code") ?: json["code"])
                }
                checkpoint("response_received")
                response
            }.addNetworkInterceptor { chain ->
                check(networkCount.incrementAndGet() == 1) { "Repeated network exchange refused" }
                checkpoint()
                val response = chain.proceed(chain.request())
                httpStatus = response.code
                encodedResponse = response.header("Content-Encoding") != null
                checkpoint()
                response
            }.build()
        var ownsKoin = false
        try {
            checkpoint("managed_source")
            val context = object : ContextWrapper(originalContext) {
                override fun getFilesDir() = File(root, "managed").apply { mkdirs() }
                override fun getNoBackupFilesDir() = File(root, "tasks-root").apply { mkdirs() }
            }
            val copy = File(context.filesDir, "upload/original.wav").apply { parentFile.mkdirs(); sample.copyTo(this, overwrite = false) }
            val model = Model(modelId = field("model"), displayName = "Qwen3.8-Omni-Flash",
                id = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c5001"))
            val provider = ProviderSetting.OpenAI(models = listOf(model), baseUrl = field("base_url"), apiKey = field("api_key"))
            val assistant = Assistant(id = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c5002"), orbisAudioAnalysisEnabled = true)
            val settings = Settings(providers = listOf(provider), orbisAudioAnalysisModelId = model.id)
            checkpoint("capture_config")
            val selected = OrbisAudioAnalysis.captureConfig(settings, assistant)
            check(selected != null && selected.errorCode == null)
            startKoin { modules(module { single<OkHttpClient> { client } }) }; ownsKoin = true
            val originalText = "仅用于核验文字保持的本地占位；不得随原声分析上传。"
            val message = UIMessage(id = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c5003"), role = MessageRole.USER,
                parts = listOf(UIMessagePart.Audio(copy.toURI().toString(), orbisVoiceNoteMetadata(originalText, originalText, noteId = "paid-probe-only"))))
            val conversation = Uuid.parse("c0a9117b-4d8f-4d4d-9d7e-f902190c5004")
            checkpoint("product_prepare")
            val prepared = OrbisAudioAnalysis.prepare(context, selected, conversation, message)
            checkpoint("extract_metadata")
            val audio = prepared.parts.single() as UIMessagePart.Audio
            val observation = audio.metadata!![AUDIO_OBSERVATION_KEY]!!.jsonObject
            productStatus = (observation["status"] as? JsonPrimitive)?.contentOrNull?.takeIf { it in setOf("completed", "failed", "unconfirmed", "started") } ?: "unknown"
            productErrorCode = (observation["error_code"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.matches(Regex("[a-z_0-9]{1,64}")) } ?: "absent_or_other"
            checkpoint("assert_product_completed")
            check(observation["status"] == JsonPrimitive("completed")) { "Product did not return a completed observation" }
            checkpoint("assert_source_and_asr")
            check(observation["source_sha256"] == JsonPrimitive(originalHash))
            check(audio.metadata!!["transcript"] == JsonPrimitive(originalText))
            checkpoint("assert_audio_usage")
            check(audioTokens != null && audioTokens!! > 0) { "No positive audio usage receipt" }
            checkpoint("assert_reuse")
            val repeated = OrbisAudioAnalysis.prepare(context, selected, conversation, message)
            check(repeated == prepared) { "Existing result was not reused exactly" }
            checkpoint("assert_projection")
            val projected = prepared.withVoiceNoteTranscripts()
            check(projected.parts.single() is UIMessagePart.Text)
            checkpoint("assert_request_count_and_source")
            check(count.get() == 1 && networkCount.get() == 1)
            check(audioSha256(sample.readBytes()) == originalHash && audioSha256(copy.readBytes()) == originalHash)
            checkpoint("completed")
            save(File(root, "result.json"), buildJsonObject {
                put("intent_id", "audio-analysis-paid-20261201-02"); put("http_status", httpStatus)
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
        } catch (error: Throwable) {
            failureClass = error.javaClass.simpleName.takeIf { it.matches(Regex("[A-Za-z0-9_]{1,80}")) } ?: "Unknown"
            save(File(root, "failed.json"), diagnostic("unconfirmed_or_failed_no_retry"))
            save(File(root, "diagnostics.json"), diagnostic("unconfirmed_or_failed_no_retry"))
            throw AssertionError("Explicit audio acceptance 02 failed at $stage; inspect sanitized receipts; never repeat this intent")
        } finally {
            runCatching { save(File(root, "diagnostics.json"), diagnostic(if (File(root, "result.json").isFile) "completed" else "unconfirmed_or_failed_no_retry")) }
            if (ownsKoin) stopKoin()
            client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown()
            configFile.delete() // Never keep the injected key in a receipt or an emulator settings file.
        }
    }
}
