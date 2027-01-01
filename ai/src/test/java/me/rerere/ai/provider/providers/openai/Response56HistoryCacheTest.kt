package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.OpenAiPromptCacheTtl
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class Response56HistoryCacheTest {
    private val url = "https://api.openai.com/v1/responses"
    private val chatUrl = "https://api.openai.com/v1/chat/completions"
    private val marker = "prompt_cache_breakpoint"
    private val api = ResponseAPI(OkHttpClient())
    private val endpoint = url.toHttpUrl()
    private val provider = ProviderSetting.OpenAI(
        useResponseApi = true,
        responses56HistoryBreakpoints = true,
    )
    private val params = TextGenerationParams(
        model = Model(modelId = "gpt-5.6-sol", displayName = "test"),
        orbisConversationId = "synthetic",
        customBody = listOf(CustomBody("service_tier", JsonPrimitive("flex"))),
    )

    private fun msg(role: String, content: JsonElement) = buildJsonObject {
        put("role", role)
        put("content", content)
    }

    private fun user(text: String) = msg("user", JsonPrimitive(text))

    private fun body(vararg items: JsonElement) = buildJsonObject {
        put("model", "gpt-5.6-sol")
        put("stream", true)
        put("store", false)
        put("input", JsonArray(items.toList()))
    }

    private val two = body(user("old"), msg("assistant", JsonPrimitive("reply")), user("new"))

    private fun run(
        b: JsonObject = two,
        dest: String = url,
        enabled: Boolean = true,
        plan: Boolean = false,
        session: String? = "local",
        custom: List<String> = emptyList(),
    ): Response56HistoryCache.Projection? {
        val count = b.getValue("input").jsonArray.count { (it as? JsonObject)?.get("role") == JsonPrimitive("user") }
        return Response56HistoryCache.project(b, dest.toHttpUrl(), enabled, plan, session, custom, List(count) { it < count - 1 })
    }

    @Test
    fun actualBuilderPreservesInstructionsRolesAndCustomFlex() {
        val messages = listOf(
            UIMessage.system("stable"),
            UIMessage.user("first"),
            UIMessage.assistant("answer"),
            UIMessage.user("second"),
        )
        val flags = mutableListOf<Boolean>()
        val raw = api.buildRequestBody(provider, messages, params, true, flags)
        val snapshot = raw.toString()
        val result = checkNotNull(api.projectResponse56History(provider, params, raw, endpoint, flags))
        assertEquals(snapshot, raw.toString())
        assertEquals(listOf(0), result.indices)
        assertEquals(JsonPrimitive("stable"), result.body["instructions"])
        assertEquals(JsonPrimitive("flex"), result.body["service_tier"])
        assertEquals(raw - "input", result.body - "input")
        assertEquals(raw["input"]!!.jsonArray.drop(1), result.body["input"]!!.jsonArray.drop(1))
        assertFalse(result.body.containsKey("prompt_cache_options"))
        assertFalse(result.toString().contains("first"))
    }

    @Test
    fun currentOnlyHasNoExplicitWrites() {
        assertNull(run(body(user("turn-only"))))
        assertNull(run(body(user("turn-only"), buildJsonObject { put("type", "function_call_output") })))
        assertNull(run(body(user(" "), user("active"))))
    }

    @Test
    fun sevenTurnReplayAlwaysReoffersPriorStableBoundary() {
        var previous: JsonArray? = null
        var previousIndex: Int? = null
        for (turn in 1..7) {
            val messages = mutableListOf(UIMessage.system("constant"))
            for (j in 1 until turn) {
                messages += UIMessage.user("history$j")
                messages += UIMessage.assistant("reply".repeat(j * 130))
            }
            messages += UIMessage.user("request-only-$turn" + "Z".repeat(1000))
            val flags = mutableListOf<Boolean>()
            val raw = api.buildRequestBody(provider, messages, params, true, flags)
            val view = api.projectResponse56History(provider, params, raw, endpoint, flags)
            if (turn == 1) {
                assertNull(view)
                continue
            }
            val marked = checkNotNull(view)
            val items = marked.body.getValue("input").jsonArray
            val expected = (listOf(0) + (0 until turn - 1).map { 2 * it }.takeLast(2)).distinct()
            assertEquals(expected, marked.indices)
            assertEquals(expected, items.indices.filter { marker in items[it].toString() })
            assertEquals(raw["input"]!!.jsonArray.last(), items.last())
            assertTrue(marked.indices.size <= 3)
            val last = previousIndex
            if (last != null) {
                assertTrue(last in marked.indices)
                fun logicalPrefix(a: JsonArray) = a.take(last + 1).map { item ->
                    val m = item.jsonObject
                    val parts = m["content"] as? JsonArray
                    if (parts == null) m else JsonObject(
                        m + ("content" to JsonArray(parts.map { JsonObject(it.jsonObject - marker) }))
                    )
                }
                assertEquals(logicalPrefix(checkNotNull(previous)), logicalPrefix(items))
            }
            previous = items
            previousIndex = marked.indices.last()
        }
    }

    @Test
    fun noMutationOfToolReasoningAssistantOrCurrentUser() {
        val tool = buildJsonObject { put("type", "function_call"); put("call_id", "a") }
        val result = buildJsonObject { put("type", "function_call_output"); put("call_id", "a"); put("output", "ok") }
        val reason = buildJsonObject { put("type", "reasoning"); put("encrypted_content", "dummy") }
        val raw = body(user("a"), msg("assistant", JsonPrimitive("b")), user("turn"), reason, tool, result)
        val projection = checkNotNull(run(raw))
        assertEquals(listOf(0), projection.indices)
        assertEquals(raw["input"]!!.jsonArray.drop(1), projection.body["input"]!!.jsonArray.drop(1))
    }

    @Test
    fun mixedMediaAreSkippedAndOnlyLastTextBlockMarked() {
        val text = buildJsonObject { put("type", "input_text"); put("text", "  保留空白\n") }
        val image = buildJsonObject { put("type", "input_image"); put("image_url", "https://example.invalid/") }
        val mixed = msg("user", JsonArray(listOf(text, image)))
        val multi = msg("user", JsonArray(listOf(text, text)))
        val view = checkNotNull(run(body(mixed, multi, user("now"))))
        assertEquals(listOf(1), view.indices)
        val a = view.body["input"]!!.jsonArray
        assertEquals(mixed, a[0])
        val b = a[1].jsonObject["content"]!!.jsonArray
        assertEquals(text, b[0])
        assertEquals(text, b[1].jsonObject - marker)
        assertEquals(JsonPrimitive("explicit"), b[1].jsonObject[marker]!!.jsonObject["mode"])
        assertFalse("ttl" in b[1].jsonObject[marker]!!.jsonObject)
    }

    @Test
    fun excludeForeignRoutesAndNonStreamingRequests() {
        for (dest in listOf(
            "http://api.openai.com/v1/responses",
            "https://example.com/v1/responses",
            "https://api.openai.com:8000/v1/responses",
            "$url?x=1",
            "$url/",
            chatUrl,
        )) {
            assertNull(run(dest = dest))
        }
        assertNull(run(enabled = false))
        assertNull(run(plan = true))
        assertNull(run(session = null))
        assertNull(run(JsonObject(two + ("store" to JsonPrimitive(true)))))
        assertNull(run(JsonObject(two + ("stream" to JsonPrimitive(false)))))
        assertNull(run(JsonObject(two + ("model" to JsonPrimitive("gpt-6.2-sol")))))
        assertNull(api.projectResponse56History(provider.copy(responses56HistoryBreakpoints = false), params, two, endpoint, listOf(true, false)))
        assertNull(api.projectResponse56History(provider.copy(useResponseApi = false), params, two, endpoint, listOf(true, false)))
    }

    @Test
    fun preserveCallerOverridesAndDoNotDoubleMark() {
        for (key in listOf(
            "input", "model", "instructions", "prompt_cache_options", "prompt_cache_key",
            "prompt_cache_retention", "conversation", "previous_response_id", "prompt", "truncation", marker,
        )) {
            assertNull(run(custom = listOf(key)))
        }
        val b = checkNotNull(run()).body
        assertNull(run(b))
        val original = JsonObject(two + ("prompt_cache_options" to buildJsonObject { put("ttl", "12h") }))
        assertNull(run(original))
        assertNull(run(body(JsonPrimitive("invalid"), user("new"))))
    }

    @Test
    fun cacheTtlOptionApplies12hOnlyToOfficialGpt56WithoutOverridingCaller() {
        // Default 30m leaves body untouched.
        assertEquals(two, Response56HistoryCache.applyCacheTtlOption(two, endpoint, OpenAiPromptCacheTtl.DEFAULT_30M, false, emptyList()))

        // 12h attaches prompt_cache_options: {"ttl": "12h"} on official Responses & Chat Completions.
        val resp12h = Response56HistoryCache.applyCacheTtlOption(two, endpoint, OpenAiPromptCacheTtl.TWELVE_HOURS, false, emptyList())
        assertEquals(JsonPrimitive("12h"), resp12h["prompt_cache_options"]?.jsonObject?.get("ttl"))

        val chat12h = Response56HistoryCache.applyCacheTtlOption(two, chatUrl.toHttpUrl(), OpenAiPromptCacheTtl.TWELVE_HOURS, false, emptyList())
        assertEquals(JsonPrimitive("12h"), chat12h["prompt_cache_options"]?.jsonObject?.get("ttl"))

        // Excluded on non-OpenAI, ChatGPT Plan, non-5.6 models, store=true, non-stream, or caller overrides.
        assertEquals(two, Response56HistoryCache.applyCacheTtlOption(two, "https://proxy.example/v1/responses".toHttpUrl(), OpenAiPromptCacheTtl.TWELVE_HOURS, false, emptyList()))
        assertEquals(two, Response56HistoryCache.applyCacheTtlOption(two, endpoint, OpenAiPromptCacheTtl.TWELVE_HOURS, true, emptyList()))
        val non56 = JsonObject(two + ("model" to JsonPrimitive("gpt-6.2-sol")))
        assertEquals(non56, Response56HistoryCache.applyCacheTtlOption(non56, endpoint, OpenAiPromptCacheTtl.TWELVE_HOURS, false, emptyList()))
        assertEquals(two, Response56HistoryCache.applyCacheTtlOption(two, endpoint, OpenAiPromptCacheTtl.TWELVE_HOURS, false, listOf("prompt_cache_options")))
        assertEquals(two, Response56HistoryCache.applyCacheTtlOption(two, endpoint, OpenAiPromptCacheTtl.TWELVE_HOURS, false, listOf("prompt_cache_retention")))
    }

    @Test
    fun countOnlyUsageSeparatesWritesForResponsesAndChatCompletions() {
        val uResp = Json.parseToJsonElement(
            """{"input_tokens_details":{"cached_tokens":30,"cache_write_tokens":11,"cache_write_tokens_details":{"ttl_30m_tokens":11,"ttl_12h_tokens":0,"other":"private"}}}"""
        ).jsonObject
        val fResp = prefixUsageSnapshot(uResp).fields
        assertEquals(11, fResp["input_tokens_details.cache_write_tokens_details.ttl_30m_tokens"])
        assertEquals(0, fResp["input_tokens_details.cache_write_tokens_details.ttl_12h_tokens"])
        assertEquals(4, fResp.size)

        val uChat = Json.parseToJsonElement(
            """{"prompt_tokens_details":{"cached_tokens":50,"cache_write_tokens":20,"cache_write_tokens_details":{"ttl_30m_tokens":0,"ttl_12h_tokens":20}}}"""
        ).jsonObject
        val fChat = prefixUsageSnapshot(uChat).fields
        assertEquals(0, fChat["prompt_tokens_details.cache_write_tokens_details.ttl_30m_tokens"])
        assertEquals(20, fChat["prompt_tokens_details.cache_write_tokens_details.ttl_12h_tokens"])
    }

    @Test
    fun oldSettingsDefaultOffAndExplicitOptInSurvivesRoundTrip() {
        val old = Json.decodeFromString(ProviderSetting.OpenAI.serializer(), "{}")
        assertFalse(old.responses56HistoryBreakpoints)
        assertEquals(OpenAiPromptCacheTtl.DEFAULT_30M, old.openAi56CacheTtl)
        val configured = provider.copy(openAi56CacheTtl = OpenAiPromptCacheTtl.TWELVE_HOURS)
        val encoded = Json.encodeToString(ProviderSetting.OpenAI.serializer(), configured)
        val loaded = Json.decodeFromString(ProviderSetting.OpenAI.serializer(), encoded)
        assertTrue(loaded.responses56HistoryBreakpoints)
        assertEquals(OpenAiPromptCacheTtl.TWELVE_HOURS, loaded.openAi56CacheTtl)
        val copied = loaded.copyProvider() as ProviderSetting.OpenAI
        assertTrue(copied.responses56HistoryBreakpoints)
        assertEquals(OpenAiPromptCacheTtl.TWELVE_HOURS, copied.openAi56CacheTtl)
    }

    @Test
    fun interceptedStreamUsesMarkersAndOptional12hTtlOnlyWhenEnabled() = runBlocking {
        val sent = CopyOnWriteArrayList<JsonObject>()
        val observations = CopyOnWriteArrayList<PrefixObservation>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            check(req.url == endpoint)
            val buffer = Buffer()
            checkNotNull(req.body).writeTo(buffer)
            sent.add(Json.parseToJsonElement(buffer.readUtf8()).jsonObject)
            val sse = """data: {"type":"response.completed","response":{"id":"resp_fixture","model":"gpt-5.6-sol","status":"completed","usage":{"input_tokens":1200,"output_tokens":2,"total_tokens":1202,"input_tokens_details":{"cached_tokens":1000,"cache_write_tokens":197,"cache_write_tokens_details":{"ttl_30m_tokens":0,"ttl_12h_tokens":197}}}}}

"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(sse.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val transport = ResponseAPI(client)
        val p = provider.copy(apiKey = "local-test-only", cacheDiagnostics = true)
        val options = params.copy(onPrefixObservation = { observations.add(it) })
        val history = listOf(
            UIMessage.system("stable"),
            UIMessage.user("old"),
            UIMessage.assistant("reply"),
            UIMessage.user("active"),
        )
        transport.streamText(p.copy(responses56HistoryBreakpoints = false, openAi56CacheTtl = OpenAiPromptCacheTtl.DEFAULT_30M), history, options).toList()
        transport.streamText(p.copy(responses56HistoryBreakpoints = true, openAi56CacheTtl = OpenAiPromptCacheTtl.TWELVE_HOURS), history, options).toList()
        transport.streamText(p.copy(responses56HistoryBreakpoints = false, openAi56CacheTtl = OpenAiPromptCacheTtl.DEFAULT_30M), history, options).toList()

        assertEquals(3, sent.size)
        assertEquals(sent[0], sent[2])
        assertFalse(marker in sent.first().toString())
        assertFalse("prompt_cache_options" in sent.first())

        val changed = sent[1].getValue("input").jsonArray
        assertTrue(marker in changed[0].toString())
        assertEquals(JsonPrimitive("12h"), sent[1]["prompt_cache_options"]?.jsonObject?.get("ttl"))
        assertEquals(sent.first().getValue("input").jsonArray.drop(1), changed.drop(1))
        assertEquals(JsonPrimitive("flex"), sent[1]["service_tier"])
        assertTrue(observations.any { it.responses56HistoryIndices == listOf(0) && it.cachedTokens == 1000 })
        assertTrue(observations.last().responses56HistoryIndices.isEmpty())
    }

    private fun checkOrigins(messages: List<UIMessage>, expected: List<Int>) {
        val flags = mutableListOf<Boolean>()
        val raw = api.buildRequestBody(provider, messages, params, true, flags)
        val plain = api.buildRequestBody(provider, messages, params, true)
        assertEquals(plain, raw)
        val result = api.projectResponse56History(provider, params, raw, endpoint, flags)
        assertEquals(expected, result?.indices.orEmpty())
        val source = plain.getValue("input").jsonArray
        val sent = (result?.body ?: plain).getValue("input").jsonArray
        assertEquals(source.size, sent.size)
        assertEquals(expected, sent.indices.filter { marker in sent[it].toString() })
        var n = 0
        for (i in source.indices) {
            val before = source[i].jsonObject
            if (before["role"] != JsonPrimitive("user") || !flags[n++]) {
                assertEquals(source[i], sent[i])
            } else {
                val after = sent[i].jsonObject
                assertEquals(before - "content", after - "content")
                val normalized = after.getValue("content").jsonArray.single().jsonObject
                assertEquals(mapOf("type" to JsonPrimitive("input_text"), "text" to before.getValue("content")), normalized - marker)
            }
        }
        assertNull(api.projectResponse56History(provider, params, raw, endpoint, flags + false))
        assertNull(api.projectResponse56History(provider, params, raw, endpoint, List(flags.size) { true }))
    }

    @Test
    fun skipMovingWorldbookEvenWhenIdenticalToHuman() {
        val u = UIMessage.user("same text")
        val a = UIMessage.assistant("answer")
        val w = UIMessage.user("same text").copy(isSynthetic = true)
        checkOrigins(listOf(w, u), emptyList())
        checkOrigins(listOf(u, a, w, u), listOf(0))
        checkOrigins(listOf(w, u, a, w, u, a, w, u), listOf(1, 4))
        checkOrigins(listOf(u, a, u, w), listOf(0))
    }

    @Test
    fun recalledAndRequestOnlyItemsAreNotEligible() {
        val u = UIMessage.user("human")
        val meta = buildJsonObject { put("human_authored", false); put("request_only", true) }
        val request = u.copy(parts = listOf(UIMessagePart.Text("temporary", meta)))
        val mixed = u.copy(parts = u.parts + request.parts)
        checkOrigins(listOf(mixed, u, UIMessage.assistant("answer"), u), listOf(1))
        checkOrigins(listOf(u.copy(orbisRecalled = true), request, u, UIMessage.assistant("answer"), u), listOf(2))
        checkOrigins(listOf(u.copy(parts = emptyList()), u, UIMessage.assistant("answer"), u), listOf(0))
    }

    @Test
    fun historyTimeProjectionRetainsHumanButRejectsTemporaryMemory() {
        val human = UIMessage.user("human")
        val time = UIMessagePart.Text(
            "fixed timestamp",
            buildJsonObject {
                put("source", "orbis_user_message_time")
                put("request_only", true)
                put("human_authored", false)
                put("orbis_user_message_time_projection", true)
            },
        )
        val memory = UIMessagePart.Text(
            "conditional",
            buildJsonObject {
                put("source", "orbis_local_memory")
                put("request_only", true)
                put("human_authored", false)
            },
        )
        val timed = human.copy(parts = human.parts + time)
        val flags = mutableListOf<Boolean>()
        val raw = api.buildRequestBody(
            provider,
            listOf(timed, UIMessage.assistant("ok"), timed.copy(parts = timed.parts + memory), UIMessage.assistant("ok"), UIMessage.user("today")),
            params,
            true,
            flags,
        )
        assertEquals(listOf(true, false, false), flags)
        val plan = requireNotNull(api.projectResponse56History(provider, params, raw, endpoint, flags))
        assertEquals(listOf(0), plan.indices)
        assertTrue("fixed timestamp" in plan.body.toString())
        assertTrue("conditional" in plan.body.toString())
    }
}
