package me.rerere.rikkahub.data.ai

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.last
import kotlinx.serialization.json.*
import me.rerere.ai.provider.*
import me.rerere.rikkahub.data.datastore.Settings
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.util.Locale
import java.util.UUID

/** Runs the real translation/provider serializers. Every HTTP request is intercepted locally. */
class TranslationSessionDeviceTest {
    @Test fun goStreamHasStableTaskSessionAndDistinctTranslationsDoNotShareIt() = runBlocking {
        verify("https://opencode.ai/inference/go/openai/v1", "synthetic", true)
    }
    @Test fun goNonStreamingTranslationAlsoHasSession() = runBlocking {
        verify("https://opencode.ai/inference/go/openai/v1", "qwen-mt-synthetic", true)
    }
    @Test fun unrelatedHostsDoNotReceiveGoSessionOrIdentityHeaders() = runBlocking {
        verify("https://opencode.ai.example.invalid/v1", "synthetic", false)
    }

    private suspend fun verify(base: String, name: String, isGo: Boolean) {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner && inst.targetContext.packageName.endsWith(".bodylab"))
        val requests = mutableListOf<Request>()
        val bodies = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests.add(request)
            val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            bodies.add(body)
            val stream = body["stream"]?.jsonPrimitive?.booleanOrNull == true
            val text = if (stream) "data: {\"id\":\"synthetic\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"译文\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
                else """{"id":"synthetic","choices":[{"index":0,"message":{"role":"assistant","content":"译文"},"finish_reason":"stop"}]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("synthetic")
                .body(text.toResponseBody((if (stream) "text/event-stream" else "application/json").toMediaType())).build()
        }.build()
        try {
            val model = Model(modelId = name)
            val settings = Settings(providers = listOf(ProviderSetting.OpenAI(baseUrl = base,
                apiKey = "synthetic-not-a-credential", models = listOf(model))), translateModeId = model.id,
                translateThinkingBudget = -1)
            val handler = TranslationHandler(ProviderManager(client, inst.targetContext))
            val task = handler.translateText(settings, "Synthetic source.", Locale.CHINESE, isolated = true)
            assertEquals("译文", task.last().trim())
            assertEquals("译文", task.last().trim())
            assertEquals("译文", handler.translateText(settings, "Other source.", Locale.CHINESE, isolated = true).last().trim())
            assertEquals(3, requests.size)
            if (isGo) {
                val id = requests[0].header("x-opencode-session")!!
                assertEquals(id, UUID.fromString(id).toString())
                assertEquals(id, requests[1].header("x-opencode-session"))
                assertNotEquals(id, requests[2].header("x-opencode-session"))
                requests.forEach { assertTrue(it.header("User-Agent")!!.startsWith("Orbis/")) }
            } else requests.forEach {
                assertNull(it.header("x-opencode-session")); assertNull(it.header("User-Agent"))
            }
            requests.forEach { assertNull(it.header("X-ST-Thread-ID")) }
            bodies.forEach { body ->
                assertEquals(1, body.getValue("messages").jsonArray.size)
                assertFalse(body.containsKey("tools"))
            }
        } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdownNow() }
    }
}
