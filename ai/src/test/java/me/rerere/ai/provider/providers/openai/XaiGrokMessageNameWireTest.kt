package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.buildCompactionPairParts
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.StGatewayPeers
import okhttp3.Dns
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Instant

/**
 * Offline synthetic wire tests for xAI Grok's constraint that only `role == "user"` messages may
 * carry top-level `name`, while preserving ST gateway (`orbis_host_data_v1`) and all other providers.
 */
class XaiGrokMessageNameWireTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun clearPeersBefore() {
        StGatewayPeers.configureStorage(null)
        StGatewayPeers.clear(clearStorage = false)
    }

    @After
    fun clearPeersAfter() {
        StGatewayPeers.configureStorage(null)
        StGatewayPeers.clear(clearStorage = false)
    }

    private fun hostDataPart(text: String) = UIMessagePart.Text(text, buildJsonObject {
        put("orbis_model_continuity_projection", "v1")
        put("source", "orbis_model_continuity")
        put("human_authored", false)
        put("instruction_authority", "none")
        put("request_only", true)
    })

    private fun syntheticConversationWithToolsAndHostData(): List<UIMessage> {
        val toolCall = UIMessagePart.Tool(
            toolCallId = "call_synth_1",
            toolName = "synthetic_lookup",
            input = "{\"q\":\"test\"}",
            output = listOf(UIMessagePart.Text("{\"ok\":true}")),
            approvalState = ToolApprovalState.Auto,
        )
        return listOf(
            UIMessage.system("Synthetic stable instructions"),
            UIMessage.user("Earlier question from human"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Text("Calling lookup"),
                    toolCall,
                    UIMessagePart.Text("Synthetic answer after tool"),
                ),
            ),
            UIMessage.user("Current question").let { user ->
                user.copy(parts = user.parts + hostDataPart("[Orbis 宿主资料] 模型状态"))
            },
        )
    }

    private fun buildRequest(
        messages: List<UIMessage>,
        baseUrl: String,
        modelId: String,
        stream: Boolean = false,
        customHeaders: List<CustomHeader> = emptyList(),
        customBody: List<CustomBody> = emptyList(),
    ): JsonObject {
        val api = ChatCompletionsAPI(
            OkHttpClient.Builder().addInterceptor { error("No network in buildRequest test") }.build(),
            KeyRoulette.default(),
        )
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val params = TextGenerationParams(
            model = Model(
                modelId = modelId,
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                abilities = listOf(ModelAbility.TOOL),
            ),
            tools = listOf(Tool("synthetic_lookup", "synthetic tool", execute = { error("never") })),
            customHeaders = customHeaders,
            customBody = customBody,
        )
        val provider = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "sk-synthetic")
        return method.invoke(api, messages, params, provider, stream) as JsonObject
    }

    private fun assertNoNonUserMessageName(body: JsonObject) {
        val messages = body.getValue("messages").jsonArray.map { it.jsonObject }
        val offending = messages.filter { msg ->
            msg["role"]?.jsonPrimitive?.contentOrNull != "user" && "name" in msg
        }
        assertTrue("Expected zero non-user messages with top-level name, got: $offending", offending.isEmpty())
    }

    @Test
    fun directXaiStripsNonUserNamesOnSystemAndToolWhileKeepingFunctionNames() {
        val conversation = syntheticConversationWithToolsAndHostData()
        for (stream in listOf(false, true)) {
            for (baseUrl in listOf("https://api.x.ai/v1", "https://us-east.api.x.ai/v1")) {
                val body = buildRequest(conversation, baseUrl = baseUrl, modelId = "grok-4", stream = stream)
                assertNoNonUserMessageName(body)
                val messages = body.getValue("messages").jsonArray.map { it.jsonObject }
                assertTrue(messages.any { it["role"]?.jsonPrimitive?.contentOrNull == "system" })
                val toolMsg = messages.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" }
                assertEquals("call_synth_1", toolMsg["tool_call_id"]?.jsonPrimitive?.contentOrNull)
                assertEquals("{\"ok\":true}", toolMsg["content"]?.jsonPrimitive?.contentOrNull)
                val assistantToolCall = messages
                    .first { it["role"]?.jsonPrimitive?.contentOrNull == "assistant" && "tool_calls" in it }
                    .getValue("tool_calls").jsonArray.single().jsonObject
                assertEquals(
                    "synthetic_lookup",
                    assistantToolCall.getValue("function").jsonObject.getValue("name").jsonPrimitive.content,
                )
                val advertisedTool = body.getValue("tools").jsonArray.single().jsonObject
                assertEquals(
                    "synthetic_lookup",
                    advertisedTool.getValue("function").jsonObject.getValue("name").jsonPrimitive.content,
                )
            }
        }
    }

    @Test
    fun deferredMessageBuildOnDirectXaiAlsoStripsNonUserNames() {
        val pairMessage = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = buildCompactionPairParts(
                pairs = listOf(CompactionPair(thought = "synth thought", summary = "synth summary")),
                baseMetadata = JsonObject(emptyMap()),
                createdAt = Instant.fromEpochMilliseconds(0),
            ),
        )
        val conversation = listOf(
            UIMessage.system("Synthetic base"),
            pairMessage,
            UIMessage.user("Next question").let { u -> u.copy(parts = u.parts + hostDataPart("host notice")) },
        )
        val body = buildRequest(conversation, baseUrl = "https://api.x.ai/v1", modelId = "grok-3-mini")
        assertNoNonUserMessageName(body)
    }

    @Test
    fun openRouterAndNonStRelayWithGrokModelStripNonUserNames() {
        val conversation = syntheticConversationWithToolsAndHostData()
        for ((baseUrl, modelId) in listOf(
            "https://openrouter.ai/api/v1" to "x-ai/grok-4",
            "https://relay.example.invalid/v1" to "grok-4-0709",
            "https://relay.example.invalid/v1" to "xai/grok-3-beta",
            "https://api.dzzi.ai/v1" to "[按次]grok-4.7",
            "https://relay.example.invalid/v1" to "【官转】grok-4",
            "https://relay.example.invalid/v1" to "vip-grok4",
        )) {
            val body = buildRequest(conversation, baseUrl = baseUrl, modelId = modelId)
            assertNoNonUserMessageName(body)
        }
    }

    @Test
    fun stGatewayAndOtherProvidersPreserveExistingMessageNamesUnchanged() {
        val conversation = syntheticConversationWithToolsAndHostData()
        val cases = listOf(
            Triple("https://st.example.invalid/v1", "grok-4", listOf(CustomHeader("X-ST-Source-Kind", "consultation-peer"))),
            Triple("https://st.example.invalid/v1", "deepseek-v4-pro", emptyList()),
            Triple("https://api.deepseek.com/v1", "deepseek-chat", emptyList()),
            Triple("https://api.openai.com/v1", "gpt-5", emptyList()),
            Triple("https://openrouter.ai/api/v1", "anthropic/claude-sonnet-4", emptyList()),
            Triple("https://relay.example.invalid/v1", "grokking-custom-model", emptyList()),
        )
        for ((baseUrl, modelId, headers) in cases) {
            val body = buildRequest(conversation, baseUrl = baseUrl, modelId = modelId, customHeaders = headers)
            val messages = body.getValue("messages").jsonArray.map { it.jsonObject }
            val hostData = messages.singleOrNull {
                it["role"]?.jsonPrimitive?.contentOrNull == "system" &&
                    it["name"]?.jsonPrimitive?.contentOrNull == "orbis_host_data_v1"
            }
            assertNotNull("Expected orbis_host_data_v1 preserved for $baseUrl / $modelId", hostData)
            val toolMsg = messages.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" }
            assertEquals(
                "Expected tool name preserved for $baseUrl / $modelId",
                "synthetic_lookup",
                toolMsg["name"]?.jsonPrimitive?.contentOrNull,
            )
        }
    }

    @Test
    fun callerOwnedMessagesCustomBodyIsNeverModifiedOnXai() {
        val explicit = buildJsonArray {
            add(buildJsonObject { put("role", "system"); put("name", "caller_owned"); put("content", "hi") })
            add(buildJsonObject { put("role", "user"); put("content", "hello") })
        }
        val body = buildRequest(
            emptyList(),
            baseUrl = "https://api.x.ai/v1",
            modelId = "grok-4",
            customBody = listOf(CustomBody("messages", explicit)),
        )
        assertEquals(explicit, body["messages"])
    }

    @Test
    fun prepareOutboundRequestDistinguishesDirectXaiNonStRelayAndStGateway() = runBlocking {
        val conversation = syntheticConversationWithToolsAndHostData()
        val okCompletion = """{"id":"synth","model":"grok-4","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}"""

        fun captureDirectXai(
            inputMessages: List<UIMessage>,
            model: Model,
            tools: List<Tool>,
        ): JsonObject {
            val captured = Collections.synchronizedList(mutableListOf<JsonObject>())
            val client = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .addInterceptor(Interceptor { chain ->
                    val req = chain.request()
                    val buf = Buffer().also { req.body?.writeTo(it) }
                    captured += json.parseToJsonElement(buf.readUtf8()).jsonObject
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(okCompletion.toResponseBody("application/json".toMediaType()))
                        .build()
                })
                .build()
            runBlocking {
                ChatCompletionsAPI(client, KeyRoulette.default()).generateText(
                    ProviderSetting.OpenAI(baseUrl = "https://api.x.ai/v1", apiKey = "sk-synthetic"),
                    inputMessages,
                    TextGenerationParams(model = model, tools = tools),
                )
            }
            return captured.single()
        }

        fun captureLoopback(
            modelId: String,
            probeIsSt: Boolean,
        ): Pair<JsonObject, Int> {
            val captured = Collections.synchronizedList(mutableListOf<JsonObject>())
            val probes = AtomicInteger(0)
            val server = ServerSocket().apply {
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                soTimeout = 10_000
            }
            val worker = thread(name = "xai-grok-loopback-${server.localPort}", isDaemon = true) {
                while (!server.isClosed) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sock.use { s ->
                        s.soTimeout = 5_000
                        val input = s.getInputStream()
                        val headerBuf = java.io.ByteArrayOutputStream()
                        var prev = -1
                        var stage = 0
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            headerBuf.write(b)
                            stage = when {
                                stage == 0 && b == '\r'.code -> 1
                                stage == 1 && b == '\n'.code -> 2
                                stage == 2 && b == '\r'.code -> 3
                                stage == 3 && b == '\n'.code -> 4
                                else -> 0
                            }
                            if (stage == 4) break
                            prev = b
                        }
                        val headerText = headerBuf.toString(Charsets.UTF_8)
                        val firstLine = headerText.lineSequence().firstOrNull().orEmpty()
                        val path = firstLine.split(" ").getOrNull(1).orEmpty()
                        val contentLength = headerText.lineSequence()
                            .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(bodyBytes, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        val reqJson = json.parseToJsonElement(bodyBytes.decodeToString()).jsonObject
                        val (status, extraHeader, respBody) = if (path == "/v1/turns/thread-status") {
                            probes.incrementAndGet()
                            val challenge = reqJson["challenge"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            if (probeIsSt) {
                                Triple(
                                    "200 OK",
                                    "Cache-Control: no-store\r\n",
                                    """{"protocol":"st-thread-recovery/1","challenge":"$challenge"}""",
                                )
                            } else {
                                Triple("404 Not Found", "", """{"error":"not_found"}""")
                            }
                        } else {
                            captured += reqJson
                            Triple("200 OK", "", okCompletion)
                        }
                        val outBytes = respBody.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n${extraHeader}Content-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.UTF_8))
                            write(outBytes)
                            flush()
                        }
                    }
                }
            }
            try {
                val client = OkHttpClient.Builder()
                    .proxy(Proxy.NO_PROXY)
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build()
                val api = ChatCompletionsAPI(client, KeyRoulette.default())
                val params = TextGenerationParams(
                    model = Model(modelId = modelId, abilities = listOf(ModelAbility.TOOL)),
                    tools = listOf(Tool("synthetic_lookup", "synthetic tool", execute = { error("never") })),
                )
                runBlocking {
                    api.generateText(
                        ProviderSetting.OpenAI(baseUrl = "http://127.0.0.1:${server.localPort}/v1", apiKey = "sk-synthetic"),
                        conversation,
                        params,
                    )
                }
            } finally {
                server.close()
                worker.join(2_000)
            }
            return captured.single() to probes.get()
        }

        // 1. Direct api.x.ai: zero ST probe, non-user names stripped.
        val directBody = captureDirectXai(
            conversation,
            Model(modelId = "grok-4", abilities = listOf(ModelAbility.TOOL)),
            listOf(Tool("synthetic_lookup", "synthetic tool", execute = { error("never") })),
        )
        assertNoNonUserMessageName(directBody)

        // 2. Custom ST gateway serving grok-4 (no X-ST-* headers yet): probes once -> CONFIRMED_ST -> names preserved!
        val (stBody, stProbes) = captureLoopback("grok-4", probeIsSt = true)
        assertEquals(1, stProbes)
        val stMsgs = stBody.getValue("messages").jsonArray.map { it.jsonObject }
        assertTrue(stMsgs.any { it["role"]?.jsonPrimitive?.contentOrNull == "system" && it["name"]?.jsonPrimitive?.contentOrNull == "orbis_host_data_v1" })
        assertEquals("synthetic_lookup", stMsgs.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" }["name"]?.jsonPrimitive?.contentOrNull)

        // 3. Custom non-ST relay serving grok-4: probes once -> 404 CONFIRMED_NON_ST -> non-user names stripped!
        val (relayBody, relayProbes) = captureLoopback("grok-4", probeIsSt = false)
        assertEquals(1, relayProbes)
        assertNoNonUserMessageName(relayBody)

        // 4. Direct api.x.ai with tool image: tool image lifts to role="user" with attribution and zero non-user names.
        val imgToolCall = UIMessagePart.Tool(
            toolCallId = "call_img_1",
            toolName = "synthetic_screenshot",
            input = "{}",
            output = listOf(
                UIMessagePart.Text("Captured image"),
                UIMessagePart.Image("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="),
            ),
            approvalState = ToolApprovalState.Auto,
        )
        val imgConversation = listOf(
            UIMessage.system("Synthetic base"),
            UIMessage.user("Take a screenshot").let { u -> u.copy(parts = u.parts + hostDataPart("host notice")) },
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(imgToolCall)),
        )
        val imgBody = captureDirectXai(
            imgConversation,
            Model(
                modelId = "grok-4",
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                abilities = listOf(ModelAbility.TOOL),
            ),
            listOf(Tool("synthetic_screenshot", "synthetic screenshot", execute = { error("never") })),
        )
        assertNoNonUserMessageName(imgBody)
        val imgMsgs = imgBody.getValue("messages").jsonArray.map { it.jsonObject }
        val userImageCarrier = imgMsgs.single {
            it["role"]?.jsonPrimitive?.contentOrNull == "user" &&
                it["name"]?.jsonPrimitive?.contentOrNull == "orbis_provider_image_data_v1"
        }
        assertTrue(userImageCarrier.toString().contains("synthetic_screenshot"))
        assertFalse("name" in imgMsgs.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" })
    }

    @Test
    fun customGrokRelayWithToolImageAndNamedMessagesProbesOnceAcross503StAnd404() = runBlocking {
        val okCompletion = """{"id":"synth","model":"grok-4","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}"""
        val imgToolCall = UIMessagePart.Tool(
            toolCallId = "call_img_503",
            toolName = "synthetic_screenshot",
            input = "{}",
            output = listOf(
                UIMessagePart.Text("Captured image"),
                UIMessagePart.Image("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="),
            ),
            approvalState = ToolApprovalState.Auto,
        )
        val conversation = listOf(
            UIMessage.system("Synthetic base"),
            UIMessage.user("Take a screenshot").let { u -> u.copy(parts = u.parts + hostDataPart("host notice")) },
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(imgToolCall)),
        )

        fun runLoopbackProbeMode(mode: String): Pair<JsonObject, Int> {
            StGatewayPeers.clear(clearStorage = false)
            val captured = Collections.synchronizedList(mutableListOf<JsonObject>())
            val probes = AtomicInteger(0)
            val server = ServerSocket().apply {
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                soTimeout = 10_000
            }
            val worker = thread(name = "xai-grok-tristate-$mode-${server.localPort}", isDaemon = true) {
                while (!server.isClosed) {
                    val sock = try { server.accept() } catch (_: Exception) { break }
                    sock.use { s ->
                        s.soTimeout = 5_000
                        val input = s.getInputStream()
                        val headerBuf = java.io.ByteArrayOutputStream()
                        var stage = 0
                        while (true) {
                            val b = input.read()
                            if (b == -1) break
                            headerBuf.write(b)
                            stage = when {
                                stage == 0 && b == '\r'.code -> 1
                                stage == 1 && b == '\n'.code -> 2
                                stage == 2 && b == '\r'.code -> 3
                                stage == 3 && b == '\n'.code -> 4
                                else -> 0
                            }
                            if (stage == 4) break
                        }
                        val headerText = headerBuf.toString(Charsets.UTF_8)
                        val path = headerText.lineSequence().firstOrNull().orEmpty().split(" ").getOrNull(1).orEmpty()
                        val contentLength = headerText.lineSequence()
                            .firstOrNull { it.startsWith("content-length:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(bodyBytes, read, contentLength - read)
                            if (n <= 0) break
                            read += n
                        }
                        val reqJson = json.parseToJsonElement(bodyBytes.decodeToString()).jsonObject
                        val (status, extraHeader, respBody) = if (path == "/v1/turns/thread-status") {
                            probes.incrementAndGet()
                            val challenge = reqJson["challenge"]?.jsonPrimitive?.contentOrNull.orEmpty()
                            when (mode) {
                                "st" -> Triple("200 OK", "Cache-Control: no-store\r\n", """{"protocol":"st-thread-recovery/1","challenge":"$challenge"}""")
                                "503" -> Triple("503 Service Unavailable", "", """{"error":"temporary_unavailable"}""")
                                else -> Triple("404 Not Found", "", """{"error":"not_found"}""")
                            }
                        } else {
                            captured += reqJson
                            Triple("200 OK", "", okCompletion)
                        }
                        val outBytes = respBody.toByteArray(Charsets.UTF_8)
                        val resp = "HTTP/1.1 $status\r\nContent-Type: application/json\r\n${extraHeader}Content-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
                        s.getOutputStream().apply {
                            write(resp.toByteArray(Charsets.UTF_8))
                            write(outBytes)
                            flush()
                        }
                    }
                }
            }
            try {
                val client = OkHttpClient.Builder()
                    .proxy(Proxy.NO_PROXY)
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .build()
                runBlocking {
                    ChatCompletionsAPI(client, KeyRoulette.default()).generateText(
                        ProviderSetting.OpenAI(baseUrl = "http://127.0.0.1:${server.localPort}/v1", apiKey = "sk-synthetic"),
                        conversation,
                        TextGenerationParams(
                            model = Model(
                                modelId = "grok-4",
                                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                                abilities = listOf(ModelAbility.TOOL),
                            ),
                            tools = listOf(Tool("synthetic_screenshot", "synthetic screenshot", execute = { error("never") })),
                        ),
                    )
                }
            } finally {
                server.close()
                worker.join(2_000)
            }
            return captured.single() to probes.get()
        }

        // 1. 503 (UNCONFIRMED): must probe ONLY ONCE and fail-safe preserve tool image + host/tool names.
        val (body503, probes503) = runLoopbackProbeMode("503")
        assertEquals("503 relay must be probed only once per send", 1, probes503)
        val msgs503 = body503.getValue("messages").jsonArray.map { it.jsonObject }
        assertTrue(msgs503.any { it["role"]?.jsonPrimitive?.contentOrNull == "system" && it["name"]?.jsonPrimitive?.contentOrNull == "orbis_host_data_v1" })
        val tool503 = msgs503.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" }
        assertEquals("synthetic_screenshot", tool503["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("call_img_503", tool503["tool_call_id"]?.jsonPrimitive?.contentOrNull)
        assertTrue(tool503["content"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "image_url" })
        assertFalse(msgs503.any { it["name"]?.jsonPrimitive?.contentOrNull == "orbis_provider_image_data_v1" })

        // 2. Confirmed ST: probes once, preserves host marker, tool_call_id/name linkage, and role="tool" image.
        val (bodySt, probesSt) = runLoopbackProbeMode("st")
        assertEquals(1, probesSt)
        val msgsSt = bodySt.getValue("messages").jsonArray.map { it.jsonObject }
        assertTrue(msgsSt.any { it["role"]?.jsonPrimitive?.contentOrNull == "system" && it["name"]?.jsonPrimitive?.contentOrNull == "orbis_host_data_v1" })
        val toolSt = msgsSt.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" }
        assertEquals("synthetic_screenshot", toolSt["name"]?.jsonPrimitive?.contentOrNull)
        assertEquals("call_img_503", toolSt["tool_call_id"]?.jsonPrimitive?.contentOrNull)
        assertTrue(toolSt["content"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "image_url" })
        assertFalse(msgsSt.any { it["name"]?.jsonPrimitive?.contentOrNull == "orbis_provider_image_data_v1" })

        // 3. 404 (CONFIRMED_NON_ST): probes once, lifts tool image preserving tool_name attribution, strips non-user names.
        val (body404, probes404) = runLoopbackProbeMode("404")
        assertEquals(1, probes404)
        assertNoNonUserMessageName(body404)
        val msgs404 = body404.getValue("messages").jsonArray.map { it.jsonObject }
        val carrier404 = msgs404.single {
            it["role"]?.jsonPrimitive?.contentOrNull == "user" &&
                it["name"]?.jsonPrimitive?.contentOrNull == "orbis_provider_image_data_v1"
        }
        assertTrue(carrier404.toString().contains("synthetic_screenshot"))
        assertEquals("call_img_503", msgs404.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" }["tool_call_id"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun nonGrokOpenRouterToolImagePathIsNotShortCircuitedByXaiFix() = runBlocking {
        val okCompletion = """{"id":"synth","model":"anthropic/claude-sonnet-4","choices":[{"index":0,"message":{"role":"assistant","content":"OK"},"finish_reason":"stop"}]}"""
        val imgToolCall = UIMessagePart.Tool(
            toolCallId = "call_or_img",
            toolName = "synthetic_screenshot",
            input = "{}",
            output = listOf(
                UIMessagePart.Text("Captured image"),
                UIMessagePart.Image("data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+ip1sAAAAASUVORK5CYII="),
            ),
            approvalState = ToolApprovalState.Auto,
        )
        val conversation = listOf(
            UIMessage.system("Synthetic base"),
            UIMessage.user("Inspect image").let { u -> u.copy(parts = u.parts + hostDataPart("host notice")) },
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(imgToolCall)),
        )
        val dnsLookups = AtomicInteger(0)
        val captured = Collections.synchronizedList(mutableListOf<JsonObject>())
        val offlineClient = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .dns(Dns { host ->
                dnsLookups.incrementAndGet()
                throw UnknownHostException("offline-test: $host")
            })
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer().also { req.body?.writeTo(it) }
                captured += json.parseToJsonElement(buf.readUtf8()).jsonObject
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(okCompletion.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        ChatCompletionsAPI(offlineClient, KeyRoulette.default()).generateText(
            ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", apiKey = "sk-synthetic"),
            conversation,
            TextGenerationParams(
                model = Model(
                    modelId = "anthropic/claude-sonnet-4",
                    inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                    abilities = listOf(ModelAbility.TOOL),
                ),
                tools = listOf(Tool("synthetic_screenshot", "synthetic screenshot", execute = { error("never") })),
            ),
        )
        // Non-Grok OpenRouter still goes through normal ST probe (not hardcoded non-ST), so an
        // unconfirmed probe keeps role="tool" image + orbis_host_data_v1 + tool name intact.
        assertEquals(1, dnsLookups.get())
        val msgs = captured.single().getValue("messages").jsonArray.map { it.jsonObject }
        assertTrue(msgs.any { it["role"]?.jsonPrimitive?.contentOrNull == "system" && it["name"]?.jsonPrimitive?.contentOrNull == "orbis_host_data_v1" })
        val toolMsg = msgs.single { it["role"]?.jsonPrimitive?.contentOrNull == "tool" }
        assertEquals("synthetic_screenshot", toolMsg["name"]?.jsonPrimitive?.contentOrNull)
        assertTrue(toolMsg["content"]!!.jsonArray.any { it.jsonObject["type"]?.jsonPrimitive?.contentOrNull == "image_url" })
        assertFalse(msgs.any { it["name"]?.jsonPrimitive?.contentOrNull == "orbis_provider_image_data_v1" })
    }
}
