package me.rerere.rikkahub.data.orbis.external

import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.ExternalAssistantMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/** Real provider serializers, no network and no fake provider/model execution receipt. */
@RunWith(Parameterized::class)
class ExternalAssistantProviderWireTest(private val protocol: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun protocols() = listOf(arrayOf("chat"), arrayOf("responses"), arrayOf("claude"), arrayOf("google"))
    }

    @Test fun externalOriginNeverChangesProviderWireOrTurnsAssistantTextIntoHumanInput() {
        val text = "  外部原文\n<think>literal, not a tool or host frame</think>\n尾部  "
        val original = UIMessage.assistant(text)
        val marked = original.copy(orbisExternalAssistant = ExternalAssistantMetadata(
            "LOCAL_SOURCE_MUST_NOT_LEAK", "LOCAL_REQUEST_MUST_NOT_LEAK", 987654321L))
        val leading = listOf(UIMessage.system("synthetic instructions"), UIMessage.user("previous input"))
        val trailing = UIMessage.user("next human input")
        val wire = ExternalAssistantWire(protocol)
        val before = wire.request(leading + original + trailing)
        val after = wire.request(leading + marked + trailing)
        assertEquals(before, after)
        val messages = wire.messages(after)
        val assistant = messages.single { it.jsonObject["role"] == JsonPrimitive(if (protocol == "google") "model" else "assistant") }
        fun strings(value: JsonElement): List<String> = when (value) {
            is JsonPrimitive -> listOf(value.content)
            is JsonArray -> value.flatMap(::strings)
            is JsonObject -> value.values.flatMap(::strings)
        }
        assertTrue(strings(assistant).contains(text))
        assertFalse(after.toString().contains("LOCAL_SOURCE_MUST_NOT_LEAK"))
        assertFalse(after.toString().contains("LOCAL_REQUEST_MUST_NOT_LEAK"))
        assertFalse(after.toString().contains("orbisExternalAssistant"))
        assertFalse(after.toString().contains("987654321"))
        assertEquals(JsonPrimitive("user"), messages.last().jsonObject["role"])
        assertTrue(strings(messages.last()).contains("next human input"))
    }
}

private class ExternalAssistantWire(private val protocol: String) {
    private val client = OkHttpClient.Builder().addInterceptor {
        error("Network access is forbidden in external-assistant serialization tests")
    }.build()
    private val params = TextGenerationParams(model = Model(modelId = "synthetic-text-model"))

    fun request(messages: List<UIMessage>): JsonObject = when (protocol) {
        "chat" -> ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest", List::class.java,
            TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(ChatCompletionsAPI(client, KeyRoulette.default()), messages, params,
                ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1"), false) as JsonObject
        "responses" -> ResponseAPI::class.java.declaredMethods.single { method ->
            method.name.startsWith("buildRequestBody") && method.parameterTypes.toList() == listOf(
                ProviderSetting.OpenAI::class.java, List::class.java,
                TextGenerationParams::class.java, Boolean::class.javaPrimitiveType)
        }.apply { isAccessible = true }.invoke(ResponseAPI(client),
            ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1"), messages, params, false) as JsonObject
        "claude" -> ClaudeProvider::class.java.getDeclaredMethod("buildMessageRequest", ProviderSetting.Claude::class.java,
            List::class.java, TextGenerationParams::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
            .invoke(ClaudeProvider(client), ProviderSetting.Claude(promptCaching = true), messages, params, false) as JsonObject
        "google" -> GoogleProvider::class.java.getDeclaredMethod("buildCompletionRequestBody", List::class.java,
            TextGenerationParams::class.java).apply { isAccessible = true }.invoke(GoogleProvider(client), messages, params) as JsonObject
        else -> error("unknown synthetic protocol")
    }

    fun messages(body: JsonObject): JsonArray = body[when (protocol) {
        "responses" -> "input"; "google" -> "contents"; else -> "messages"
    }]!!.jsonArray
}
