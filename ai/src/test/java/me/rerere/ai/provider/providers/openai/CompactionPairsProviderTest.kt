package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.ui.*
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Instant

/** Final protocol request bodies, including explicit caller overrides. No network or model. */
class CompactionPairsProviderTest {
    private val pairs = listOf(CompactionPair("first thought", "first summary"),
        CompactionPair("", "middle summary"), CompactionPair("last thought\n原词", "last summary\n原词"))
    private val summary = UIMessage.assistant("").copy(parts = buildCompactionPairParts(pairs,
        buildJsonObject { put("event_id", "synthetic-compact") }, Instant.fromEpochMilliseconds(1)))
    private val ordinary = UIMessage.assistant("").copy(parts = listOf(
        UIMessagePart.Reasoning("ordinary native reasoning"), UIMessagePart.Text("ordinary answer")))
    private val human = UIMessage.user("literal human input")
    private val dummyTool = Tool("read", "synthetic read", execute = { error("not executed") })
    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    private fun request(messages: List<UIMessage> = listOf(UIMessage.system("stable"), summary, ordinary, human),
        host: String = "api.deepseek.com", model: String = "deepseek-v4-pro", history: Boolean = true,
        tools: Boolean = true, stream: Boolean = false, custom: List<CustomBody> = emptyList(),
        reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest", List::class.java,
            TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val params = TextGenerationParams(Model(modelId = model, abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
            tools = if (tools) listOf(dummyTool) else emptyList(), customBody = custom, reasoningLevel = reasoningLevel)
        return method.invoke(api, messages, params, ProviderSetting.OpenAI(baseUrl = "https://$host/v1", includeHistoryReasoning = history), stream) as JsonObject
    }
    private fun JsonObject.messages() = getValue("messages").jsonArray.map { it.jsonObject }
    private fun assertNative(body: JsonObject) {
        val messages = body.messages()
        assertEquals(listOf("system", "assistant", "assistant", "assistant", "assistant", "user"), messages.map { it.getValue("role").jsonPrimitive.content })
        pairs.forEachIndexed { index, pair ->
            assertEquals(JsonPrimitive(pair.thought), messages[index + 1]["reasoning_content"])
            assertEquals(JsonPrimitive(pair.summary), messages[index + 1]["content"])
        }
        assertEquals(JsonPrimitive("ordinary native reasoning"), messages[4]["reasoning_content"])
        assertEquals(JsonPrimitive("ordinary answer"), messages[4]["content"])
        assertEquals(JsonPrimitive("literal human input"), messages.last()["content"])
    }
    private fun assertFallback(body: JsonObject) {
        val messages = body.messages()
        assertEquals(4, messages.size)
        assertEquals(JsonPrimitive(pairs.joinToString("\n\n") { it.summary }), messages[1]["content"])
        assertTrue(messages[1]["reasoning_content"] in listOf(null, JsonPrimitive("")))
        assertFalse(body.toString().contains("first thought"))
        assertFalse(body.toString().contains("last thought"))
    }

    @Test fun finalDirectAndRelayBodiesKeepAllOrderedPairsAndOriginalHistory() {
        val original = Json.encodeToJsonElement(UIMessage.serializer(), summary)
        for (stream in listOf(false, true)) for (host in listOf("api.deepseek.com", "synthetic-st.invalid")) {
            assertNative(request(host = host, stream = stream))
        }
        assertEquals(original, Json.encodeToJsonElement(UIMessage.serializer(), summary))
        assertEquals(pairs, summary.compactionPairs())
    }

    @Test fun historyOptOutKeepsEverySummaryAndDoesNotRewriteSettingOrSavedThoughts() {
        for (stream in listOf(false, true)) {
            val body = request(history = false, stream = stream)
            assertFallback(body)
            assertTrue(body.messages().none { "reasoning_content" in it || "reasoning_details" in it })
        }
        assertEquals(pairs, summary.compactionPairs())
    }

    @Test fun missingToolsThinkingOffAndNonDsUseFullSummaryFallback() {
        for (stream in listOf(false, true)) {
            val cases = listOf(
                request(tools = false, stream = stream),
                request(custom = listOf(CustomBody("tools", JsonArray(emptyList()))), stream = stream),
                request(custom = listOf(CustomBody("tool_choice", JsonPrimitive("none"))), stream = stream),
                request(custom = listOf(CustomBody("thinking", buildJsonObject { put("type", "disabled") })), stream = stream),
                request(custom = listOf(CustomBody("reasoning_effort", JsonPrimitive("none"))), stream = stream),
                request(custom = listOf(CustomBody("enable_thinking", JsonPrimitive(false))), stream = stream),
                request(host = "generic.invalid", model = "generic-model", stream = stream),
                request(host = "openrouter.ai", model = "deepseek/deepseek-v4-pro", stream = stream))
            cases.forEach(::assertFallback)
            for (host in listOf("api.deepseek.com", "synthetic-st.invalid")) {
                val off = request(host = host, reasoningLevel = ReasoningLevel.OFF, stream = stream)
                assertFallback(off)
                if (host == "api.deepseek.com") assertEquals(JsonPrimitive("disabled"), off.getValue("thinking").jsonObject["type"])
                else assertEquals(JsonPrimitive("none"), off["reasoning_effort"])
            }
            assertFalse("tools" in cases[0])
            assertEquals(JsonArray(emptyList()), cases[1]["tools"])
            assertEquals(JsonPrimitive("none"), cases[2]["tool_choice"])
        }
    }

    @Test fun finalCustomModelAndMessagesRemainAuthoritativeAndToolsStayUnchanged() {
        assertFallback(request(host = "synthetic-st.invalid", custom = listOf(CustomBody("model", JsonPrimitive("other-model")))))
        assertNative(request(host = "synthetic-st.invalid", model = "other-model", custom = listOf(CustomBody("model", JsonPrimitive("deepseek/deepseek-v4-pro")))))
        val explicit = buildJsonArray { add(buildJsonObject {
            put("role", "assistant"); put("content", "caller-owned"); put("reasoning_content", "caller-reasoning")
        }) }
        assertEquals(explicit, request(custom = listOf(CustomBody("messages", explicit)))["messages"])
        assertEquals(request(messages = listOf(UIMessage.system("stable"), ordinary, human))["tools"], request()["tools"])
    }

    @Test fun unmarkedReasoningKeepsOrdinarySerializationRatherThanExpanding() {
        val raw = summary.copy(parts = summary.parts.map { when (it) {
            is UIMessagePart.Reasoning -> it.copy(metadata = null)
            is UIMessagePart.Text -> it.copy(metadata = null)
            else -> it
        } })
        for (source in listOf(raw)) {
            assertNull(source.compactionPairs())
            val body = request(messages = listOf(source, human)).messages()
            assertEquals(2, body.size)
            assertEquals(JsonPrimitive("first thought"), body.first()["reasoning_content"])
            assertEquals(pairs.map { it.summary }, body.first().getValue("content").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content })
        }
    }

    @Test fun editedOrMalformedPairMaterialKeepsEveryTextAndOnlyOrdinaryNativeReasoning() {
        val edited = summary.copy(parts = summary.parts.mapIndexed { index, part ->
            if (index == 1) (part as UIMessagePart.Text).copy(text = "edited summary") else part
        })
        val corrupted = summary.copy(parts = summary.parts.mapIndexed { index, part ->
            if (index == 0) (part as UIMessagePart.Reasoning).copy(metadata = JsonObject(part.metadata!! + (COMPACTION_PAIR_COUNT to JsonPrimitive(9)))) else part
        })
        val mixed = edited.copy(parts = edited.parts + UIMessagePart.Reasoning("ordinary native reasoning"))
        for (source in listOf(edited, corrupted, mixed)) {
            assertNull(source.compactionPairs())
            val before = Json.encodeToJsonElement(UIMessage.serializer(), source)
            val sent = request(messages = listOf(source, human)).messages()
            assertEquals(2, sent.size)
            assertEquals(source.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }, sent.first().getValue("content").jsonArray.map { it.jsonObject.getValue("text").jsonPrimitive.content })
            assertEquals(JsonPrimitive(if (source === mixed) "ordinary native reasoning" else ""), sent.first()["reasoning_content"])
            assertFalse(sent.toString().contains("first thought"))
            assertFalse(sent.toString().contains("last thought"))
            assertEquals(before, Json.encodeToJsonElement(UIMessage.serializer(), source))
        }
    }

    @Test fun completeToolTailStaysAfterExpandedSummaryWithSameCallIdsAndResults() {
        val tool = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Reasoning("native call reasoning"),
            UIMessagePart.Tool("call1", "read", "{}", output = listOf(UIMessagePart.Text("exact result")))))
        val body = request(messages = listOf(summary, human, tool)).messages()
        assertEquals(listOf("assistant", "assistant", "assistant", "user", "assistant", "tool"), body.map { it.getValue("role").jsonPrimitive.content })
        assertEquals(JsonPrimitive("call1"), body[4].getValue("tool_calls").jsonArray.single().jsonObject["id"])
        assertEquals(JsonPrimitive("native call reasoning"), body[4]["reasoning_content"])
        assertEquals(JsonPrimitive("call1"), body[5]["tool_call_id"])
        assertEquals(JsonPrimitive("exact result"), body[5]["content"])
    }

    @Test fun responsesClaudeAndGoogleFinalRequestsUseCompleteSummaryWithoutAuthoredThoughts() {
        val messages = listOf(UIMessage.system("stable"), summary, human)
        val params = TextGenerationParams(Model(modelId = "synthetic-model"))
        val responses = ResponseAPI(OkHttpClient(), KeyRoulette.default()).buildRequestBody(ProviderSetting.OpenAI(), messages, params, false)
        val claudeMethod = ClaudeProvider::class.java.getDeclaredMethod("buildMessageRequest", ProviderSetting.Claude::class.java,
            List::class.java, TextGenerationParams::class.java, Boolean::class.javaPrimitiveType).apply { isAccessible = true }
        val claude = claudeMethod.invoke(ClaudeProvider(OkHttpClient()), ProviderSetting.Claude(promptCaching = false), messages, params, false) as JsonObject
        val googleMethod = GoogleProvider::class.java.getDeclaredMethod("buildCompletionRequestBody", List::class.java, TextGenerationParams::class.java).apply { isAccessible = true }
        val google = googleMethod.invoke(GoogleProvider(OkHttpClient()), messages, params) as JsonObject
        for (body in listOf(responses, claude, google)) {
            val encoded = body.toString()
            assertFalse(encoded.contains("first thought"))
            assertFalse(encoded.contains("last thought"))
            assertFalse(encoded.contains("orbis_compaction_pairs"))
            assertFalse(encoded.contains("reasoning_content"))
            for (pair in pairs) assertEquals(1, Regex(Regex.escape(JsonPrimitive(pair.summary).toString().removeSurrounding("\""))).findAll(encoded).count())
        }
        assertEquals(pairs, summary.compactionPairs())
    }
}
