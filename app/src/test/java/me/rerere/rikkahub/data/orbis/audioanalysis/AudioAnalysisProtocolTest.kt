package me.rerere.rikkahub.data.orbis.audioanalysis

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.provider.*
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class AudioAnalysisProtocolTest {
    private val answer = """{"observation":"听不清，无法确定。","transcript":"啊、啊[听不清]……"}"""
    private fun qwenResponse(content: String = answer, finish: String = "stop") = buildJsonObject {
        put("choices", buildJsonArray { add(buildJsonObject { put("finish_reason", finish)
            put("message", buildJsonObject { put("content", content) }) }) })
    }.toString()
    private fun config(protocol: String) = AudioAnalysisConfig("assistant", "model", "Display",
        AudioAnalysisEndpoint(protocol, "http://127.0.0.1/synthetic", "qwen3.8-omni-flash", "synthetic-key", listOf("X-Custom" to "synthetic-header")))
    private val audio = AudioAnalysisInput(byteArrayOf(1, 2, 3), "wav", "audio/wav", false)

    @Test fun requestContainsOnlyOneAudioAndFixedPromptWithActualAuthorizationAndOneShotBody() {
        for (protocol in listOf("qwen_omni", "google")) {
            val request = audioAnalysisRequest(config(protocol), audio)
            assertEquals("synthetic-header", request.header("X-Custom"))
            assertEquals(if (protocol == "google") "synthetic-key" else "Bearer synthetic-key",
                request.header(if (protocol == "google") "x-goog-api-key" else "Authorization"))
            assertTrue(request.body!!.isOneShot())
            val body = Buffer().use { request.body!!.writeTo(it); Json.parseToJsonElement(it.readUtf8()).jsonObject }
            assertFalse(body.toString().contains("synthetic-key")); assertFalse(body.toString().contains("synthetic-header"))
            assertFalse(body.containsKey("tools")); assertFalse(body.containsKey("system")); assertFalse(body.containsKey("systemInstruction"))
            if (protocol == "qwen_omni") {
                val content = body["messages"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
                assertEquals(audioObservationPrompt(config(protocol)), content[0].jsonObject["text"]!!.jsonPrimitive.content)
                assertEquals("data:audio/wav;base64,AQID", content[1].jsonObject["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content)
                assertEquals(JsonPrimitive(false), body["stream"]); assertEquals(JsonPrimitive("none"), body["reasoning_effort"])
            } else {
                val parts = body["contents"]!!.jsonArray.single().jsonObject["parts"]!!.jsonArray
                assertEquals(audioObservationPrompt(config(protocol)), parts[0].jsonObject["text"]!!.jsonPrimitive.content)
                assertEquals("AQID", parts[1].jsonObject["inlineData"]!!.jsonObject["data"]!!.jsonPrimitive.content)
            }
        }
    }

    @Test fun parsesOnlyCompletedStructuredOutputWithoutInventingOrTruncatingTranscription() {
        assertEquals(AudioAnalysisResult("听不清，无法确定。", "啊、啊[听不清]……"), parseAudioAnalysisResponse("qwen_omni", qwenResponse()))
        val google = buildJsonObject { put("candidates", buildJsonArray { add(buildJsonObject {
            put("finishReason", "STOP"); put("content", buildJsonObject { put("parts", buildJsonArray {
                add(buildJsonObject { put("thought", true); put("text", "not a transcript") })
                add(buildJsonObject { put("text", answer) })
            }) })
        }) }) }.toString()
        assertEquals("啊、啊[听不清]……", parseAudioAnalysisResponse("google", google).transcript)
        for (invalid in listOf(qwenResponse(finish = "length"), qwenResponse("not JSON"), qwenResponse("{\"transcript\":\"partial\"}"))) {
            assertTrue(runCatching { parseAudioAnalysisResponse("qwen_omni", invalid) }.exceptionOrNull() is AudioAnalysisFailure)
        }
        assertEquals(AudioAnalysisResult("", ""), parseAudioAnalysisResponse("qwen_omni", qwenResponse("{\"observation\":\"\",\"transcript\":\"\"}")))
    }

    @Test fun callProfileUsesShortObservationOnlyAndKeepsOrdinaryVoiceProfileUnchanged() {
        for (protocol in listOf("qwen_omni", "google")) {
            val config = config(protocol).forCall()
            val body = Buffer().use { audioAnalysisRequest(config, audio).body!!.writeTo(it); Json.parseToJsonElement(it.readUtf8()).jsonObject }
            assertTrue(body.toString().contains("20–40")); assertTrue(body.toString().contains("5–15"))
            assertFalse(body.toString().contains("80–140"))
            assertEquals(JsonPrimitive(512), if (protocol == "qwen_omni") body["max_tokens"] else body["generationConfig"]!!.jsonObject["maxOutputTokens"])
        }
        assertTrue(audioObservationPrompt(config("qwen_omni")).contains("80–140"))
        val noisy = qwenResponse("{\"observation\":\"说话者有轻笑。\",\"transcript\":\"额外转写不得替换原话\"}")
        assertEquals(AudioAnalysisResult("说话者有轻笑。", ""), parseAudioAnalysisResponse("qwen_omni", noisy, true))
        val long = buildJsonObject { put("observation", "语速偏慢，原因不明。" + "其他冗长观察".repeat(30)); put("transcript", "额外转写") }.toString()
        assertEquals(AudioAnalysisResult("语速偏慢，原因不明。", ""), parseAudioAnalysisResponse("qwen_omni", qwenResponse(long), true))
        val noSentence = buildJsonObject { put("observation", "过长的未完成句".repeat(30)); put("transcript", "") }.toString()
        assertEquals(AudioAnalysisResult("", ""), parseAudioAnalysisResponse("qwen_omni", qwenResponse(noSentence), true))
    }

    @Test fun callHttpBudgetIsTenSecondsWhileOrdinaryAudioKeepsTwenty() = runBlocking {
        val deadlines = mutableListOf<Long>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            deadlines += java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(qwenResponse("{\"observation\":\"短观察\",\"transcript\":\"\"}").toResponseBody("application/json".toMediaType())).build()
        }.build()
        val transport = HttpAudioAnalysisTransport(client)
        transport.analyze(config("qwen_omni").forCall(), audio)
        transport.analyze(config("qwen_omni"), audio)
        assertEquals(listOf(10_000L, 20_000L), deadlines)
    }

    @Test fun unsupportedFormatAndInlineSizeNeverProduceARequest() {
        assertEquals("audio_format_not_supported", (runCatching {
            audioAnalysisRequest(config("qwen_omni"), audio.copy(format = "ogg", mime = "audio/ogg"))
        }.exceptionOrNull() as AudioAnalysisFailure).code)
        val googleOgg = audioAnalysisRequest(config("google"), audio.copy(format = "ogg", mime = "audio/ogg"))
        val body = Buffer().use { googleOgg.body!!.writeTo(it); it.readUtf8() }
        assertTrue(body.contains("audio/ogg"))
        assertEquals("audio_provider_size_limit", (runCatching {
            audioAnalysisRequest(config("qwen_omni"), audio.copy(bytes = ByteArray(7_500_000)))
        }.exceptionOrNull() as AudioAnalysisFailure).code)
    }

    @Test fun selectedModelSnapshotIsIndependentFromAsrAndLaterProviderMutation() {
        val model = Model(modelId = "qwen3.8-omni-flash", displayName = "Selected Omni")
        val provider = ProviderSetting.OpenAI(models = listOf(model), apiKey = "chosen-key", baseUrl = "https://example.invalid/v1")
        val assistant = Assistant(orbisAudioAnalysisEnabled = true)
        val settings = Settings(providers = listOf(provider), orbisAudioAnalysisModelId = model.id)
        val captured = OrbisAudioAnalysis.captureConfig(settings, assistant)!!
        provider.apiKey = "later-key"; provider.baseUrl = "https://later.invalid"
        assertEquals("chosen-key", captured.endpoint!!.apiKey); assertEquals("https://example.invalid/v1/chat/completions", captured.endpoint.url)
        assertFalse(captured.toString().contains("key")); assertEquals(assistant.id.toString(), captured.assistantId)
        assertTrue(hasSupportedAudioAnalysisModel(settings))
        assertNull(OrbisAudioAnalysis.captureConfig(settings, assistant.copy(orbisAudioAnalysisEnabled = false)))
        assertEquals("model_not_configured", OrbisAudioAnalysis.captureConfig(settings.copy(orbisAudioAnalysisModelId = null), assistant)!!.errorCode)
        val unsupported = model.copy(modelId = "text-only-model")
        assertFalse(hasSupportedAudioAnalysisModel(settings.copy(providers = listOf(provider.copy(models = listOf(unsupported))))))
    }

    @Test fun httpFailureReturnsOnlyStatusCodeAndNeverRetriesOrLeaksResponseBody() = runBlocking {
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                .body("raw private server diagnostic secret".toResponseBody("text/plain".toMediaType())).build()
        }.build()
        val error = runCatching { HttpAudioAnalysisTransport(client).analyze(config("qwen_omni"), audio) }.exceptionOrNull()
        assertTrue(error is AudioAnalysisFailure); assertEquals("http_401", error!!.message); assertEquals(1, calls)
    }
}
