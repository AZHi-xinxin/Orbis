package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val TIMING_MARKER = "[Orbis工具计时]"
private fun timingNotice(value: String) = UIMessagePart.Text(TIMING_MARKER + value, buildJsonObject {
    put("source", "orbis_tool_timing")
    put("orbis_tool_timing_projection", "v1")
    put("request_only", true)
    put("human_authored", false)
    put("instruction_authority", "none")
})

/** Actual SDK serialization only. No endpoint, credentials, Android state or live tools. */
@RunWith(Parameterized::class)
class ToolTimingProviderWireTest(private val protocol: String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun protocols() = listOf("chat", "responses", "claude", "google")
    }
    private val wire = TimingWire(protocol)
    private val main = UIMessage.system("synthetic frozen system instructions")
    private val human = UIMessage.user("synthetic human query")
    private fun call(id: String = "synthetic-call") = UIMessagePart.Tool(id, "synthetic_tool", "{\"n\":1}")
    private fun result(call: UIMessagePart.Tool, value: String = "{\"status\":\"ok\"}") =
        call.copy(output = listOf(UIMessagePart.Text(value)))
    private fun response(vararg parts: UIMessagePart) = UIMessage.assistant("").copy(parts = parts.toList())
    private fun hintCount(wire: JsonObject) = TIMING_MARKER.toRegex(RegexOption.LITERAL).findAll(wire.toString()).count()

    @Test fun appendTimingKeepsPriorRequestPrefixAndAuthoredToolCallBytes() = runTest {
        val snapshot = GenerationInputSnapshot()
        val first = wire.request(snapshot.input { listOf(main, human) })
        val tool = call()
        val raw = response(tool)
        val returned = result(tool)
        snapshot.appendCompletedResponse(raw, listOf(returned), requestOnlyToolNotices =
            mapOf(tool.toolCallId to timingNotice("elapsed=12ms; cumulative=12ms; now=synthetic-time")))
        val continued = wire.request(snapshot.input { error("tool continuation cannot rerender input") })
        assertEquals(wire.system(first), wire.system(continued))
        assertEquals(wire.messages(first), JsonArray(wire.messages(continued).take(wire.messages(first).size)))
        assertEquals(1, hintCount(continued))
        assertFalse(wire.system(continued).contains(TIMING_MARKER))
        assertTrue(wire.messages(continued).last().toString().contains(TIMING_MARKER))
        assertEquals("synthetic human query", human.toText())
        assertEquals(listOf(UIMessagePart.Text("{\"status\":\"ok\"}")), returned.output)
        assertTrue(raw.getTools().single().output.isEmpty())
        if (protocol == "chat") {
            assertEquals("assistant", wire.messages(continued)[wire.messages(continued).lastIndex - 1].jsonObject["role"]!!.jsonPrimitive.content)
            assertEquals("tool", wire.messages(continued).last().jsonObject["role"]!!.jsonPrimitive.content)
            assertFalse(wire.messages(continued).any { it.jsonObject["name"]?.jsonPrimitive?.content == "orbis_host_data_v1" })
        }
    }

    @Test fun noUserCompactedTailReceivesTimingWithoutChangingProtocolShapeOrSystem() {
        val tool = call()
        val returned = result(tool)
        val completed = response(returned)
        val source = listOf(main, UIMessage.assistant("synthetic compacted summary"), completed)
        val projected = source.dropLast(1) + projectToolTimingNotices(completed,
            mapOf(tool.toolCallId to timingNotice("elapsed=20ms; returned")))
        val before = wire.request(source)
        val after = wire.request(projected)
        assertEquals(wire.system(before), wire.system(after))
        assertEquals(wire.messages(before).size, wire.messages(after).size)
        assertEquals(JsonArray(wire.messages(before).dropLast(1)), JsonArray(wire.messages(after).dropLast(1)))
        assertEquals(1, hintCount(after))
        assertTrue(wire.messages(after).last().toString().contains(TIMING_MARKER))
        assertEquals(source.map { it.role }, projected.map { it.role })
        assertEquals(source.map { it.id }, projected.map { it.id })
        assertEquals(returned.output, completed.getTools().single().output)
        if (protocol == "chat") assertEquals(listOf("system", "assistant", "assistant", "tool"),
            wire.messages(after).map { it.jsonObject["role"]!!.jsonPrimitive.content })
    }

    @Test fun knownToolFailureStaysAnErrorAndOriginalResultRemainsReadable() {
        val tool = call()
        val body = "{\"status\":\"error\",\"code\":\"synthetic_failed\"}"
        val returned = result(tool, body)
        val completed = response(returned)
        val projected = projectToolTimingNotices(completed, mapOf(tool.toolCallId to
            timingNotice("elapsed=9ms; invocation returned; business status unchanged")))
        val actual = wire.request(listOf(main, human, projected))
        assertEquals(1, hintCount(actual))
        assertTrue(stringValues(actual).any { it.contains(body) })
        assertEquals("error", Json.parseToJsonElement((returned.output.single() as UIMessagePart.Text).text)
            .jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals(returned.output, projected.getTools().single().output.dropLast(1))
    }

    @Test fun secondBatchRetainsFirstTimingBytesAndDoesNotRewriteCumulativeHistory() = runTest {
        val snapshot = GenerationInputSnapshot()
        snapshot.input { listOf(main, human) }
        val one = call("one")
        snapshot.appendCompletedResponse(response(one), listOf(result(one)),
            requestOnlyToolNotices = mapOf("one" to timingNotice("cumulative=10ms")))
        val first = wire.request(snapshot.input { error("no rebuild") })
        val two = call("two")
        snapshot.appendCompletedResponse(response(two), listOf(result(two)),
            requestOnlyToolNotices = mapOf("two" to timingNotice("cumulative=30ms")))
        val second = wire.request(snapshot.input { error("no rebuild") })
        assertEquals(wire.system(first), wire.system(second))
        assertEquals(wire.messages(first), JsonArray(wire.messages(second).take(wire.messages(first).size)))
        assertEquals(2, hintCount(second))
        assertEquals(1, "cumulative=10ms".toRegex(RegexOption.LITERAL).findAll(second.toString()).count())
        assertEquals(1, "cumulative=30ms".toRegex(RegexOption.LITERAL).findAll(second.toString()).count())
    }

    private fun stringValues(element: JsonElement): List<String> = when (element) {
        is JsonObject -> element.values.flatMap(::stringValues)
        is JsonArray -> element.flatMap(::stringValues)
        is JsonPrimitive -> listOfNotNull(element.contentOrNull.takeIf { element.isString })
    }
}

private class TimingWire(private val protocol: String) {
    private val client = OkHttpClient.Builder().addInterceptor {
        error("Network access is forbidden in timing serialization tests")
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
    fun system(body: JsonObject): String = when (protocol) {
        "chat" -> JsonArray(messages(body).filter { it.jsonObject["role"]?.jsonPrimitive?.content == "system" }).toString()
        "responses" -> body["instructions"].toString()
        "claude" -> body["system"].toString()
        "google" -> body["systemInstruction"].toString()
        else -> error("unknown synthetic protocol")
    }
}
