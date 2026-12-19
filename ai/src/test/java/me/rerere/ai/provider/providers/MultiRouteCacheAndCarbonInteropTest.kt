package me.rerere.ai.provider.providers

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudePrefixProbe
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.provider.providers.openai.PrefixObservation
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.providers.openai.googleChatThoughtSummary
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.ui.OpenAIReasoningMetadata
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.ModelReasoningFamily
import me.rerere.ai.util.classifyModelReasoningFamily
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

/**
 * Synthetic local verification for:
 * 1) gemini-4-carbon main entry (st_audio.enabled, thinking summary, tool thought_signature chain, 4A untouched)
 * 2) Multi-route cross-turn cache stability (GPT Responses / ZenMux Astra / Claude Opus / DeepSeek):
 *    deterministic tool & schema ordering, Orbis correlation headers, X-ST-Usage-ID propagation,
 *    Responses prefix diagnostics & cross-model historical reasoning isolation.
 */
class MultiRouteCacheAndCarbonInteropTest {

    private fun makeTool(name: String, propsOrder: List<String>): Tool {
        val props = buildJsonObject {
            propsOrder.forEach { key ->
                put(key, buildJsonObject {
                    put("description", "param $key")
                    put("type", "string")
                })
            }
        }
        return Tool(
            name = name,
            description = "synthetic tool $name",
            parameters = { InputSchema.Obj(props, required = listOf(propsOrder.sorted().first())) },
            execute = { error("unit test must not execute tools") },
        )
    }

    // ---------------------------------------------------------------------
    // Item 1: gemini-4-carbon (4C) main entry + gemini-4-argon (4A) untouched
    // ---------------------------------------------------------------------

    @Test
    fun `gemini-4-carbon listModels reads st_audio enabled without guessing and keeps 4A untouched`() = runBlocking {
        val modelsPayload = """
            {
              "object": "list",
              "data": [
                {"id": "gemini-4-carbon", "st_audio": {"enabled": true}},
                {"id": "gemini-4-argon", "st_audio": {"enabled": false}},
                {"id": "gemini-3.5-flash"}
              ]
            }
        """.trimIndent()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(modelsPayload.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val provider = OpenAIProvider(client)
        val setting = ProviderSetting.OpenAI(baseUrl = "https://st.synthetic.invalid/v1", apiKey = "k")
        val models = provider.listModels(setting)
        val carbon = models.single { it.modelId == "gemini-4-carbon" }
        val argon = models.single { it.modelId == "gemini-4-argon" }
        val legacy = models.single { it.modelId == "gemini-3.5-flash" }

        assertTrue("4C should honor explicit st_audio.enabled=true", carbon.supportsAudioInput)
        assertFalse("4A with st_audio.enabled=false must stay false", argon.supportsAudioInput)
        assertFalse("Absent st_audio must never guess true", legacy.supportsAudioInput)
        assertTrue(ModelRegistry.GEMINI_4.match(carbon.modelId))
        assertTrue(ModelRegistry.GEMINI_4.match(argon.modelId))
        assertEquals(ModelReasoningFamily.GEMINI, classifyModelReasoningFamily(carbon.modelId))
        assertEquals(ModelReasoningFamily.GEMINI, classifyModelReasoningFamily(argon.modelId))

        val googleBase = "https://generativelanguage.googleapis.com/v1beta/openai"
        val carbonSummaryPayload = googleChatThoughtSummary(
            buildJsonObject { put("model", "gemini-4-carbon"); put("reasoning_effort", "medium") },
            googleBase,
        )
        val argonSummaryPayload = googleChatThoughtSummary(
            buildJsonObject { put("model", "gemini-4-argon"); put("reasoning_effort", "medium") },
            googleBase,
        )
        assertTrue(carbonSummaryPayload["extra_body"]?.jsonObject?.get("google")?.jsonObject?.get("thinking_config")?.jsonObject?.get("include_thoughts")?.jsonPrimitive?.content == "true")
        assertTrue(argonSummaryPayload["extra_body"]?.jsonObject?.get("google")?.jsonObject?.get("thinking_config")?.jsonObject?.get("include_thoughts")?.jsonPrimitive?.content == "true")
    }

    @Test
    fun `gemini-4-carbon preserves reasoning summary and tool thought_signature across continuation`() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val carbon = Model(
            modelId = "gemini-4-carbon",
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        val decoder = ChatCompletionsStreamDecoder()
        val handler = StreamChunkHandler(carbon)
        var messages = listOf(UIMessage.user("看看今天日程"))

        val events = listOf(
            """{"id":"c1","model":"gemini-4-carbon","choices":[{"delta":{"reasoning_content":"先查今天的日程再回复"}}]}""",
            """{"id":"c1","model":"gemini-4-carbon","choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_4c_1","type":"function","function":{"name":"read_calendar","arguments":"{\"day\":\"today\"}"}}]}}]}""",
            """{"id":"c1","model":"gemini-4-carbon","choices":[{"delta":{"tool_calls":[{"index":0,"extra_content":{"google":{"thought_signature":"sig-4c-opaque=="}}}]}}]}""",
        )
        events.forEach { raw ->
            decoder.accept(SseEvent(data = raw)).chunks.forEach { messages = handler.handle(messages, it) }
        }
        decoder.onClosed().forEach { messages = handler.handle(messages, it) }

        val assistant = messages.last()
        val reasoning = assistant.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("先查今天的日程再回复", reasoning.reasoning)
        val completedAssistant = assistant.copy(parts = assistant.parts.map { part ->
            if (part is UIMessagePart.Tool) part.copy(output = listOf(UIMessagePart.Text("晚上 8 点散步"))) else part
        })

        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val req = method.invoke(
            api,
            listOf(UIMessage.user("看看今天日程"), completedAssistant),
            TextGenerationParams(model = carbon, reasoningLevel = me.rerere.ai.core.ReasoningLevel.AUTO),
            ProviderSetting.OpenAI(baseUrl = "https://st.synthetic.invalid/v1", apiKey = "k"),
            false,
        ) as JsonObject
        val assistantWire = req["messages"]!!.jsonArray.map { it.jsonObject }.single { "tool_calls" in it }
        val sig = assistantWire["tool_calls"]!!.jsonArray.single().jsonObject["extra_content"]!!
            .jsonObject["google"]!!.jsonObject["thought_signature"]!!.jsonPrimitive.content
        assertEquals("sig-4c-opaque==", sig)
        // Auto thinking mode leaves reasoning_effort unset for ST gateways (no forced override).
        assertFalse(req.containsKey("reasoning_effort"))
    }

    // ---------------------------------------------------------------------
    // Item 2: Deterministic tool & schema order across ALL four protocols
    // ---------------------------------------------------------------------

    @Test
    fun `tool order and schema property keys are deterministic across ChatCompletions Responses Claude and Google`() {
        val toolAlphaA = makeTool("alpha_tool", listOf("zeta", "alpha", "middle"))
        val toolBetaA = makeTool("beta_tool", listOf("second", "first"))
        val toolAlphaB = makeTool("alpha_tool", listOf("alpha", "middle", "zeta"))
        val toolBetaB = makeTool("beta_tool", listOf("first", "second"))
        val list1 = listOf(toolBetaA, toolAlphaA)
        val list2 = listOf(toolAlphaB, toolBetaB)

        // 1. ChatCompletions (non-DeepSeek host too, e.g. ZenMux / ST / OpenRouter)
        val chatApi = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val chatMethod = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val chatSetting = ProviderSetting.OpenAI(baseUrl = "https://zenmux.synthetic.invalid/v1", apiKey = "k")
        val chatModel = Model(modelId = "gpt-5.4-astra", abilities = listOf(ModelAbility.TOOL))
        val chat1 = chatMethod.invoke(chatApi, listOf(UIMessage.user("hi")), TextGenerationParams(model = chatModel, tools = list1), chatSetting, false) as JsonObject
        val chat2 = chatMethod.invoke(chatApi, listOf(UIMessage.user("hi")), TextGenerationParams(model = chatModel, tools = list2), chatSetting, false) as JsonObject
        assertEquals(chat1["tools"]!!.toString(), chat2["tools"]!!.toString())
        assertEquals(listOf("alpha_tool", "beta_tool"), chat1["tools"]!!.jsonArray.map { it.jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content })

        // 2. OpenAI Responses API
        val responseApi = ResponseAPI(OkHttpClient(), KeyRoulette.default())
        val resp1 = responseApi.buildRequestBody(chatSetting, listOf(UIMessage.user("hi")), TextGenerationParams(model = chatModel, tools = list1), false)
        val resp2 = responseApi.buildRequestBody(chatSetting, listOf(UIMessage.user("hi")), TextGenerationParams(model = chatModel, tools = list2), false)
        assertEquals(resp1["tools"]!!.toString(), resp2["tools"]!!.toString())
        assertEquals(listOf("alpha_tool", "beta_tool"), resp1["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })

        // 3. Claude Messages API
        val claudeProvider = ClaudeProvider(OkHttpClient())
        val claudeMethod = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest",
            ProviderSetting.Claude::class.java,
            List::class.java,
            TextGenerationParams::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val claudeSetting = ProviderSetting.Claude(baseUrl = "https://st.synthetic.invalid/v1", apiKey = "k", promptCaching = true)
        val claudeModel = Model(modelId = "claude-opus-4-6", abilities = listOf(ModelAbility.TOOL))
        val claude1 = claudeMethod.invoke(claudeProvider, claudeSetting, listOf(UIMessage.user("hi")), TextGenerationParams(model = claudeModel, tools = list1), false) as JsonObject
        val claude2 = claudeMethod.invoke(claudeProvider, claudeSetting, listOf(UIMessage.user("hi")), TextGenerationParams(model = claudeModel, tools = list2), false) as JsonObject
        assertEquals(claude1["tools"]!!.toString(), claude2["tools"]!!.toString())
        assertEquals(listOf("alpha_tool", "beta_tool"), claude1["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content })

        // 4. Google Gemini native API
        val googleProvider = GoogleProvider(OkHttpClient())
        val googleMethod = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody",
            List::class.java,
            TextGenerationParams::class.java,
        ).apply { isAccessible = true }
        val googleModel = Model(modelId = "gemini-4-carbon", abilities = listOf(ModelAbility.TOOL))
        val google1 = googleMethod.invoke(googleProvider, listOf(UIMessage.user("hi")), TextGenerationParams(model = googleModel, tools = list1)) as JsonObject
        val google2 = googleMethod.invoke(googleProvider, listOf(UIMessage.user("hi")), TextGenerationParams(model = googleModel, tools = list2)) as JsonObject
        assertEquals(google1["tools"]!!.toString(), google2["tools"]!!.toString())
        val googleDecls = google1["tools"]!!.jsonArray.single().jsonObject["functionDeclarations"]!!.jsonArray
        assertEquals(listOf("alpha_tool", "beta_tool"), googleDecls.map { it.jsonObject["name"]!!.jsonPrimitive.content })
    }

    // ---------------------------------------------------------------------
    // Item 2: Responses API prefix diagnostics, X-ST-Usage-ID & cross-model reasoning isolation
    // ---------------------------------------------------------------------

    @Test
    fun `ResponseAPI isolates foreign historical reasoning emits X-ST-Usage-ID and records prefix cached tokens`() = runBlocking {
        val capturedBodies = mutableListOf<JsonObject>()
        val capturedHeaders = mutableListOf<Map<String, String>>()
        val reports = mutableListOf<PrefixObservation>()

        val ssePayload =
            "event: response.output_text.delta\n" +
                "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"msg_1\",\"delta\":\"收到\"}\n\n" +
                "event: response.completed\n" +
                "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_1\",\"status\":\"completed\",\"usage\":{\"input_tokens\":12000,\"output_tokens\":40,\"total_tokens\":12040,\"input_tokens_details\":{\"cached_tokens\":10800}}}}\n\n"

        val respUsageId = "a0".repeat(16)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buf = Buffer()
            chain.request().body!!.writeTo(buf)
            capturedBodies += Json.parseToJsonElement(buf.readUtf8()).jsonObject
            capturedHeaders += chain.request().headers.names().associateWith { chain.request().header(it).orEmpty() }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("X-ST-Usage-ID", respUsageId)
                .body(ssePayload.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()

        val api = ResponseAPI(client, KeyRoulette.default())
        val setting = ProviderSetting.OpenAI(
            baseUrl = "https://st.synthetic.invalid/v1",
            apiKey = "k",
            useResponseApi = true,
            cacheDiagnostics = true,
        )
        val dsModelUuid = Uuid.random()
        val gptModel = Model(modelId = "gpt-5.4", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING))

        // Historical DS turn with unencrypted reasoning + active turn with OpenAI encrypted reasoning metadata
        val historicalForeign = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = dsModelUuid,
            parts = listOf(
                UIMessagePart.Reasoning("foreign deepseek internal thought"),
                UIMessagePart.Text("历史回答"),
            ),
        )
        val activeOpenAiTurn = UIMessage(
            role = MessageRole.ASSISTANT,
            modelId = gptModel.id,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "active summary",
                    metadata = OpenAIReasoningMetadata(reasoningId = "rs_1", encryptedContent = "enc_blob").toMetadata(),
                ),
                UIMessagePart.Tool(
                    toolCallId = "call_1",
                    toolName = "alpha_tool",
                    input = """{"a":"1"}""",
                    output = listOf(UIMessagePart.Text("ok")),
                ),
            ),
        )
        val messages = listOf(
            UIMessage.system("stable system"),
            UIMessage.user("第一轮"),
            historicalForeign,
            UIMessage.user("第二轮"),
            activeOpenAiTurn,
        )
        val params = TextGenerationParams(
            model = gptModel,
            orbisConversationId = "conv-resp-1",
            orbisTurnId = "turn-resp-1",
            orbisStepIndex = 2,
            orbisWakeSource = "human",
            modelIdByUuid = mapOf(dsModelUuid to "deepseek-v4", gptModel.id to gptModel.modelId),
            onPrefixObservation = { reports += it },
        )

        api.streamText(setting, messages, params).toList()

        // 1. Headers forwarded cleanly
        val headers = capturedHeaders.single()
        assertEquals("turn-resp-1", headers["X-Orbis-Turn-ID"])
        assertEquals("2", headers["X-Orbis-Step-Index"])
        assertEquals("human", headers["X-Orbis-Wake-Source"])
        assertTrue(headers["X-ST-Request-ID"]?.isNotBlank() == true)

        // 2. Foreign historical DS reasoning dropped; active OpenAI encrypted reasoning kept
        val inputItems = capturedBodies.single()["input"]!!.jsonArray.map { it.jsonObject }
        val reasoningItems = inputItems.filter { it["type"]?.jsonPrimitive?.content == "reasoning" }
        assertEquals(1, reasoningItems.size)
        assertEquals("rs_1", reasoningItems.single()["id"]!!.jsonPrimitive.content)
        assertEquals("enc_blob", reasoningItems.single()["encrypted_content"]!!.jsonPrimitive.content)

        // 3. X-ST-Usage-ID and Responses prefix diagnostics emitted with input_tokens_details.cached_tokens
        val usageReport = reports.last { it.phase == "usage" }
        assertEquals("openai_responses", usageReport.protocol)
        assertEquals(respUsageId, usageReport.stUsageId)
        assertEquals(12000, usageReport.promptTokens)
        assertEquals(10800, usageReport.cachedTokens)
        assertEquals("input_tokens_details.cached_tokens", usageReport.usageSnapshots.single().cachedTokensSource)
    }

    // ---------------------------------------------------------------------
    // Item 2: Claude & Google Orbis correlation headers + ClaudePrefixProbe invariance
    // ---------------------------------------------------------------------

    @Test
    fun `Claude and Google forward Orbis correlation headers and ClaudePrefixProbe ignores per-step header drift`() = runBlocking {
        val claudeHeaders = mutableListOf<Map<String, String>>()
        val claudeReports = mutableListOf<PrefixObservation>()
        val claudeUsage1 = "c1".repeat(16)
        val claudeUsage2 = "c2".repeat(16)
        val claudeClient = OkHttpClient.Builder().addInterceptor { chain ->
            claudeHeaders += chain.request().headers.names().associateWith { chain.request().header(it).orEmpty() }
            val step = claudeHeaders.size
            val payload = if (step == 1) {
                """{"id":"msg_1","model":"claude-opus-4-6","content":[{"type":"text","text":"part1"}],"stop_reason":"pause_turn","usage":{"input_tokens":100,"output_tokens":10}}"""
            } else {
                """{"id":"msg_2","model":"claude-opus-4-6","content":[{"type":"text","text":"part2"}],"stop_reason":"end_turn","usage":{"input_tokens":120,"output_tokens":15,"cache_read_input_tokens":90}}"""
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("X-ST-Usage-ID", if (step == 1) claudeUsage1 else claudeUsage2)
                .body(payload.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val claudeProvider = ClaudeProvider(claudeClient)
        claudeProvider.generateText(
            providerSetting = ProviderSetting.Claude(baseUrl = "https://st.synthetic.invalid/v1", apiKey = "k", cacheDiagnostics = true),
            messages = listOf(UIMessage.user("hello")),
            params = TextGenerationParams(
                model = Model(modelId = "claude-opus-4-6"),
                orbisConversationId = "conv-c",
                orbisTurnId = "turn-c",
                orbisStepIndex = 1,
                orbisWakeSource = "sentinel",
                onPrefixObservation = { claudeReports += it },
            ),
        )
        assertEquals(2, claudeHeaders.size)
        assertEquals("turn-c", claudeHeaders[0]["X-Orbis-Turn-ID"])
        assertEquals("1", claudeHeaders[0]["X-Orbis-Step-Index"])
        assertEquals("sentinel", claudeHeaders[0]["X-Orbis-Wake-Source"])
        assertEquals("2", claudeHeaders[1]["X-Orbis-Step-Index"])
        assertNotEquals(claudeHeaders[0]["X-ST-Request-ID"], claudeHeaders[1]["X-ST-Request-ID"])
        assertEquals(listOf(claudeUsage1, claudeUsage2), claudeReports.filter { it.phase == "usage" }.map { it.stUsageId })

        // ClaudePrefixProbe must treat per-step correlation headers as invariant in headersSame
        val probe = ClaudePrefixProbe()
        val body = buildJsonObject {
            put("model", "claude-opus-4-6")
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "user"); put("content", "hello") })
            })
        }
        val req1 = Request.Builder().url("https://st.synthetic.invalid/v1/messages")
            .header("x-api-key", "k")
            .header("X-ST-Request-ID", "req-1")
            .header("X-Orbis-Turn-ID", "turn-1")
            .header("X-Orbis-Step-Index", "1")
            .header("X-Orbis-Wake-Source", "user")
            .build()
        val req2 = Request.Builder().url("https://st.synthetic.invalid/v1/messages")
            .header("x-api-key", "k")
            .header("X-ST-Request-ID", "req-2")
            .header("X-Orbis-Turn-ID", "turn-2")
            .header("X-Orbis-Step-Index", "2")
            .header("X-Orbis-Wake-Source", "sentinel")
            .build()
        probe.observe("slot-hdr", body, req1, emptyList())
        val obs = probe.observe("slot-hdr", body, req2, emptyList())
        assertEquals(true, obs.nativeCache!!.headersSame)

        // GoogleProvider also forwards Orbis correlation headers & reads X-ST-Usage-ID
        val googleHeaders = mutableListOf<Map<String, String>>()
        val googleReports = mutableListOf<PrefixObservation>()
        val googleUsageId = "9f".repeat(16)
        val googleClient = OkHttpClient.Builder().addInterceptor { chain ->
            googleHeaders += chain.request().headers.names().associateWith { chain.request().header(it).orEmpty() }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("X-ST-Usage-ID", googleUsageId)
                .body("""{"candidates":[{"content":{"role":"model","parts":[{"text":"ok"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":50,"candidatesTokenCount":5,"totalTokenCount":55,"cachedContentTokenCount":40}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val googleProvider = GoogleProvider(googleClient)
        googleProvider.generateText(
            providerSetting = ProviderSetting.Google(baseUrl = "https://st.synthetic.invalid/v1beta", apiKey = "k", cacheDiagnostics = true),
            messages = listOf(UIMessage.user("hello")),
            params = TextGenerationParams(
                model = Model(modelId = "gemini-4-carbon"),
                orbisConversationId = "conv-g",
                orbisTurnId = "turn-g",
                orbisStepIndex = 3,
                orbisWakeSource = "geofence",
                onPrefixObservation = { googleReports += it },
            ),
        )
        assertEquals("turn-g", googleHeaders.single()["X-Orbis-Turn-ID"])
        assertEquals("3", googleHeaders.single()["X-Orbis-Step-Index"])
        assertEquals("geofence", googleHeaders.single()["X-Orbis-Wake-Source"])
        assertEquals(googleUsageId, googleReports.last { it.phase == "usage" }.stUsageId)
    }
}
