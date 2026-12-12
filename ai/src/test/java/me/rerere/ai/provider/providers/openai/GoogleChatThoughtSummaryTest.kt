package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class GoogleChatThoughtSummaryTest {
    private fun request(level: ReasoningLevel, stream: Boolean, host: String = "generativelanguage.googleapis.com",
        custom: List<CustomBody> = emptyList()): JsonObject {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest",
            List::class.java, TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        return method.invoke(api, listOf(UIMessage.user("synthetic original")),
            TextGenerationParams(model = Model(modelId = "gemini-4-argon", abilities = listOf(ModelAbility.REASONING)),
                reasoningLevel = level, customBody = custom),
            ProviderSetting.OpenAI(baseUrl = "https://$host/v1beta/openai"), stream) as JsonObject
    }
    private fun config(body: JsonObject) = body.getValue("extra_body").jsonObject
        .getValue("google").jsonObject.getValue("thinking_config").jsonObject

    @Test fun `both request modes include summary and preserve auto or selected level without conflict`() {
        for (stream in listOf(false, true)) for (level in listOf(ReasoningLevel.AUTO, ReasoningLevel.LOW,
            ReasoningLevel.MEDIUM, ReasoningLevel.HIGH)) {
            val body = request(level, stream)
            assertEquals(JsonPrimitive(true), config(body)["include_thoughts"])
            assertFalse("reasoning_effort" in body)
            if (level == ReasoningLevel.AUTO) assertFalse("thinking_level" in config(body))
            else assertEquals(JsonPrimitive(level.effort), config(body)["thinking_level"])
            assertEquals(JsonPrimitive(stream), body["stream"])
            assertTrue(body.getValue("messages").toString().contains("synthetic original"))
        }
    }

    @Test fun `relay aliases and unsupported explicit levels are not guessed or silently changed`() {
        assertFalse("extra_body" in request(ReasoningLevel.AUTO, true, "synthetic-st.invalid"))
        assertEquals(JsonPrimitive("none"), request(ReasoningLevel.OFF, true)["reasoning_effort"])
        assertFalse("extra_body" in request(ReasoningLevel.OFF, true))
    }

    @Test fun `custom summary off and native tuning keep precedence`() {
        val extra = buildJsonObject { put("google", buildJsonObject {
            put("thinking_config", buildJsonObject { put("include_thoughts", false); put("thinking_level", "high") })
        }) }
        val body = request(ReasoningLevel.AUTO, true, custom = listOf(CustomBody("extra_body", extra)))
        assertEquals(extra, body["extra_body"])
        val conflict = request(ReasoningLevel.LOW, true, custom = listOf(CustomBody("extra_body", extra)))
        assertEquals(extra, conflict["extra_body"])
        assertEquals(JsonPrimitive("low"), conflict["reasoning_effort"])
    }

    @Test fun `gemini 3_8 flash and gemini 4 family include thought summaries and preserve thinking levels`() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest",
            List::class.java, TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        for (modelId in listOf("gemini-3.8-flash", "gemini-4-carbon", "gemini-4-neon")) {
            val body = method.invoke(api, listOf(UIMessage.user("hi")),
                TextGenerationParams(model = Model(modelId = modelId, abilities = listOf(ModelAbility.REASONING)),
                    reasoningLevel = ReasoningLevel.HIGH),
                ProviderSetting.OpenAI(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"), true) as JsonObject
            assertEquals(JsonPrimitive(true), config(body)["include_thoughts"])
            assertEquals(JsonPrimitive("high"), config(body)["thinking_level"])
            assertFalse("reasoning_effort" in body)
        }
    }
}
