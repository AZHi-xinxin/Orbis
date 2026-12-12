package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ClaudePromptCacheTtl
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.buildCompactionPairParts
import me.rerere.ai.util.GatewayImageTurn
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.StGatewayPeers
import me.rerere.ai.util.configureStGatewayPeerStorage
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Instant

/**
 * Verifies tool screenshot delivery on OpenAI Chat Completions (especially OpenAI-compatible
 * Claude routes) using synthetic data and finite local HTTP loopback, while verifying
 * credential-bound ST gateway caching, persistence, and cold-start continuation safety.
 */
class ChatCompletionsToolImageLayoutTest {
    private val prettyJson = Json { prettyPrint = true; ignoreUnknownKeys = true }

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

    private fun loopbackClient() = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private val claudeCompatModel = Model(
        modelId = "claude-opus-4-6-thinking",
        displayName = "claude-opus-4-6-thinking",
        type = ModelType.CHAT,
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
    )

    private data class LoopbackResult(
        val chatRequests: List<JsonObject>,
        val probeCount: Int,
        val probeAuths: List<String?>,
    )

    private fun runLoopbackServer(
        onProbe: (headers: Map<String, String>, body: JsonObject) -> String = { _, _ -> notFoundResponse() },
        onChat: (index: Int, headers: Map<String, String>, body: JsonObject) -> String,
        block: suspend (api: ChatCompletionsAPI, baseUrl: String) -> Unit,
    ): LoopbackResult = runBlocking {
        val chatRequests = Collections.synchronizedList(mutableListOf<JsonObject>())
        val probeAuths = Collections.synchronizedList(mutableListOf<String?>())
        val probeCount = AtomicInteger(0)
        val chatIndex = AtomicInteger(0)
        val server = ServerSocket().apply {
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            soTimeout = 10_000
        }
        val serverFailure = AtomicReference<Throwable?>()
        val worker = thread(name = "tool-image-loopback-${server.localPort}", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: java.net.SocketException) {
                        break
                    }
                    socket.use { sock ->
                        sock.soTimeout = 5_000
                        val input = sock.getInputStream()
                        val headerBuf = java.io.ByteArrayOutputStream()
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            val arr = headerBuf.toByteArray()
                            val n = arr.size
                            if (n >= 4 && arr[n - 4] == '\r'.code.toByte() && arr[n - 3] == '\n'.code.toByte() &&
                                arr[n - 2] == '\r'.code.toByte() && arr[n - 1] == '\n'.code.toByte()) {
                                break
                            }
                        }
                        if (headerBuf.size() == 0) return@use
                        val headerLines = headerBuf.toByteArray().toString(Charsets.ISO_8859_1).split("\r\n")
                        val requestLine = headerLines.firstOrNull().orEmpty().split(' ')
                        val path = requestLine.getOrNull(1).orEmpty()
                        val headers = mutableMapOf<String, String>()
                        for (line in headerLines.drop(1)) {
                            if (line.isEmpty()) break
                            headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                        }
                        val len = headers["content-length"]?.toInt() ?: 0
                        val bodyBytes = input.readNBytes(len)
                        check(bodyBytes.size == len) { "Truncated request body: ${bodyBytes.size}/$len" }
                        val bodyObj = if (bodyBytes.isEmpty()) JsonObject(emptyMap())
                        else Json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)) as JsonObject
                        val rawHttp = if (path == "/v1/turns/thread-status") {
                            probeCount.incrementAndGet()
                            probeAuths.add(headers["authorization"])
                            onProbe(headers, bodyObj)
                        } else {
                            val idx = chatIndex.getAndIncrement()
                            chatRequests.add(bodyObj)
                            onChat(idx, headers, bodyObj)
                        }
                        sock.getOutputStream().write(rawHttp.toByteArray(Charsets.UTF_8))
                        sock.getOutputStream().flush()
                    }
                }
            } catch (t: Throwable) {
                if (!server.isClosed) serverFailure.set(t)
            }
        }
        try {
            val api = ChatCompletionsAPI(loopbackClient(), KeyRoulette.default())
            block(api, "http://127.0.0.1:${server.localPort}/v1")
            serverFailure.get()?.let { throw it }
            LoopbackResult(chatRequests.toList(), probeCount.get(), probeAuths.toList())
        } finally {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    private fun jsonHttpResponse(body: String, extraHeaders: String = ""): String =
        "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
            extraHeaders +
            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body"

    private fun sseHttpResponse(events: String, extraHeaders: String = ""): String =
        "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\n" +
            extraHeaders +
            "Content-Length: ${events.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$events"

    private fun notFoundResponse(): String =
        "HTTP/1.1 404 Not Found\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"

    private fun stThreadStatusResponse(body: JsonObject, headers: Map<String, String>): String {
        val challenge = body["challenge"]?.jsonPrimitive?.content.orEmpty()
        val model = body["model"]?.jsonPrimitive?.content.orEmpty()
        val thread = headers["x-st-thread-id"].orEmpty()
        val payload = buildJsonObject {
            put("protocol", "st-thread-recovery/1")
            put("external_tool_status", "unknown")
            put("challenge", challenge)
            put("model", model)
            put("thread_id", thread)
            put("state", "gateway_lane_idle")
            put("can_stop", false)
        }.toString()
        return jsonHttpResponse(payload, "Cache-Control: no-store\r\n")
    }

    private fun screenshotMessages(callId: String = "call_native_screen_1", img: String = "data:image/jpeg;base64,/9j/SYNTHETIC_NATIVE_SCREENSHOT"): List<UIMessage> =
        listOf(
            UIMessage.user("Take a screenshot"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = callId,
                        toolName = "companion_take_screenshot",
                        input = "{}",
                        output = listOf(
                            UIMessagePart.Text("""{"status":"ok","image_count":1,"delivery":"separate_image_content","package_name":"com.synthetic.app"}"""),
                            UIMessagePart.Image(img),
                        ),
                    )
                ),
            ),
        )

    @Test(timeout = 20_000)
    fun nonStClaudeCompatRouteCarriesToolImagesInAttributedUserMessageAndMatchesHumanUpload() {
        val result = runLoopbackServer(
            onChat = { idx, _, _ ->
                when (idx) {
                    0 -> jsonHttpResponse("""{"id":"r0","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"human ok"},"finish_reason":"stop"}]}""")
                    1 -> jsonHttpResponse("""{"id":"r1","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_native_screen_1","type":"function","function":{"name":"companion_take_screenshot","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""")
                    2 -> jsonHttpResponse("""{"id":"r2","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"saw native screen"},"finish_reason":"stop"}]}""")
                    else -> sseHttpResponse("data: {\"id\":\"r3\",\"model\":\"claude-opus-4-6-thinking\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"saw mcp screen\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                }
            }
        ) { api, baseUrl ->
            val setting = ProviderSetting.OpenAI(name = "synthetic-claude-compat", baseUrl = baseUrl, apiKey = "synthetic-key")
            val params = TextGenerationParams(model = claudeCompatModel, maxTokens = 256, reasoningLevel = ReasoningLevel.HIGH)

            // 1. Human upload baseline
            api.generateText(
                setting,
                listOf(
                    UIMessage.user("").copy(
                        parts = listOf(
                            UIMessagePart.Text("Describe this synthetic human image"),
                            UIMessagePart.Image("data:image/jpeg;base64,/9j/SYNTHETIC_HUMAN_IMAGE"),
                        )
                    )
                ),
                params,
            )

            // 2. Turn 1 -> tool_calls (observes non-ST /chat/completions headers), Turn 2 native companion_take_screenshot
            api.generateText(setting, listOf(UIMessage.user("Take a screenshot")), params)
            api.generateText(setting, screenshotMessages(), params)

            // 3. Streaming path with MCP peek_screen result
            api.streamText(
                setting,
                listOf(
                    UIMessage.user("Peek screen via MCP"),
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call_mcp_screen_1",
                                toolName = "peek_screen",
                                input = "{}",
                                output = listOf(
                                    UIMessagePart.Text("""{"ok":true,"package":"com.synthetic.app"}"""),
                                    UIMessagePart.Image("data:image/png;base64,iVBORw0KGgoSYNTHETIC_MCP_SCREENSHOT"),
                                ),
                            )
                        ),
                    ),
                ),
                params,
            ).toList()
        }

        // Turn 1/2 plain 200 responses without ST headers leave host UNCONFIRMED until Turn 2 tool probe gets 404; Turn 3 reuses cached non-ST.
        assertEquals(1, result.probeCount)
        val captured = result.chatRequests

        val humanMessages = captured[0].getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user"), humanMessages.map { it.getValue("role").jsonPrimitive.content })
        assertTrue(humanMessages[0].getValue("content").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("image_url") })

        val nativeMessages = captured[2].getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "tool", "user"), nativeMessages.map { it.getValue("role").jsonPrimitive.content })
        val nativeTool = nativeMessages[2]
        assertTrue(nativeTool["content"] is JsonPrimitive)
        assertTrue(nativeTool.getValue("content").jsonPrimitive.content.contains("com.synthetic.app"))
        assertTrue(nativeTool.getValue("content").jsonPrimitive.content.contains("[图片保留在后续带来源的图片消息中。]"))
        assertFalse(nativeTool.toString().contains("data:image"))

        val nativeCarrier = nativeMessages[3]
        assertEquals(JsonPrimitive("orbis_provider_image_data_v1"), nativeCarrier["name"])
        val carrierContent = nativeCarrier.getValue("content").jsonArray.map { it.jsonObject }
        val attribution = carrierContent[0].getValue("text").jsonPrimitive.content
        assertTrue(attribution.contains("\"source_role\":\"tool\""))
        assertTrue(attribution.contains("\"human_authored\":false"))
        assertFalse(attribution.contains("\"instruction_authority\""))
        assertTrue(attribution.contains("\"tool_call_id\":\"call_native_screen_1\""))
        assertTrue(attribution.contains("\"tool_name\":\"companion_take_screenshot\""))
        assertEquals(
            "data:image/jpeg;base64,/9j/SYNTHETIC_NATIVE_SCREENSHOT",
            carrierContent[1].getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content,
        )

        val mcpMessages = captured[3].getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "tool", "user"), mcpMessages.map { it.getValue("role").jsonPrimitive.content })
        assertEquals(JsonPrimitive("orbis_provider_image_data_v1"), mcpMessages[3]["name"])
        assertEquals(
            "data:image/png;base64,iVBORw0KGgoSYNTHETIC_MCP_SCREENSHOT",
            mcpMessages[3].getValue("content").jsonArray[1].jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content,
        )

        (System.getProperty("orbis.wireAfterOut") ?: System.getenv("ORBIS_WIRE_AFTER_OUT"))?.takeIf { it.isNotBlank() }?.let { path ->
            File(path).writeText(
                prettyJson.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject {
                        put("human_upload_after", captured[0])
                        put("companion_take_screenshot_after", captured[2])
                        put("mcp_peek_screen_after", captured[3])
                    }
                )
            )
        }
    }

    @Test(timeout = 20_000)
    fun sameUrlDifferentCredentialsDoNotShareStGatewayCache() {
        val result = runLoopbackServer(
            onProbe = { headers, body ->
                if (headers["authorization"] == "Bearer st-secret") stThreadStatusResponse(body, headers)
                else notFoundResponse()
            },
            onChat = { idx, headers, _ ->
                if (idx == 0 && headers["authorization"] == "Bearer st-secret") {
                    jsonHttpResponse(
                        """{"id":"st1","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"call_st_1","type":"function","function":{"name":"companion_take_screenshot","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
                        extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                    )
                } else {
                    jsonHttpResponse("""{"id":"ok","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""")
                }
            },
        ) { api, baseUrl ->
            val stSetting = ProviderSetting.OpenAI(name = "same-url-st", baseUrl = baseUrl, apiKey = "st-secret")
            val relaySetting = ProviderSetting.OpenAI(name = "same-url-relay", baseUrl = baseUrl, apiKey = "relay-secret")
            val params = TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-shared", maxTokens = 256)

            // Warm URL with ST credential
            api.generateText(stSetting, listOf(UIMessage.user("hi")), params)
            // Send tool continuation to the SAME URL with a DIFFERENT non-ST credential
            api.generateText(relaySetting, screenshotMessages("call_relay_1"), params)
            // Send tool continuation to the SAME URL with the original ST credential
            api.generateText(stSetting, screenshotMessages("call_st_1"), params)
        }

        // Probe ran only once (for the un-warmed relay credential)
        assertEquals(listOf("Bearer relay-secret"), result.probeAuths)
        val relayRoles = result.chatRequests[1].getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content }
        assertEquals(listOf("user", "assistant", "tool", "user"), relayRoles)
        val stRoles = result.chatRequests[2].getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content }
        assertEquals(listOf("user", "assistant", "tool"), stRoles)
    }

    @Test(timeout = 20_000)
    fun coldStartUnwarmedToolContinuationProbesAndPreservesStTail() {
        val result = runLoopbackServer(
            onProbe = { headers, body ->
                if (headers["authorization"] == "Bearer st-cold-key") stThreadStatusResponse(body, headers)
                else notFoundResponse()
            },
            onChat = { idx, _, _ ->
                if (idx == 0) {
                    jsonHttpResponse(
                        """{"id":"st-cold","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"cold start ok"},"finish_reason":"stop"}]}""",
                        extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                    )
                } else {
                    sseHttpResponse(
                        "data: {\"id\":\"st-cold-2\",\"model\":\"claude-opus-4-6-thinking\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"cold stream ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                        extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                    )
                }
            },
        ) { api, baseUrl ->
            val setting = ProviderSetting.OpenAI(name = "cold-st", baseUrl = baseUrl, apiKey = "st-cold-key")
            // Fresh GatewayImageTurn(), empty StGatewayPeers, straight into tool continuation without Turn 1 warmup!
            val params = TextGenerationParams(
                model = claudeCompatModel,
                orbisConversationId = "conv-cold-st",
                gatewayImageTurn = GatewayImageTurn(),
                maxTokens = 256,
            )
            api.generateText(setting, screenshotMessages("call_cold_st_1", "data:image/jpeg;base64,/9j/SYNTHETIC_ST_SCREENSHOT"), params)
            // Second request reuses cached ST peer with zero extra probes
            api.streamText(setting, screenshotMessages("call_cold_st_2"), params).toList()
        }

        assertEquals(1, result.probeCount)
        assertEquals(2, result.chatRequests.size)
        for (req in result.chatRequests) {
            val msgs = req.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
            assertTrue(msgs.last().getValue("content").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("image_url") })
        }

        (System.getProperty("orbis.wireStOut") ?: System.getenv("ORBIS_WIRE_ST_OUT"))?.takeIf { it.isNotBlank() }?.let { path ->
            File(path).writeText(prettyJson.encodeToString(JsonObject.serializer(), result.chatRequests[0]))
        }
    }

    @Test(timeout = 20_000)
    fun persistedStPeerDigestSurvivesRestartWithoutProbing() {
        val tempDir = Files.createTempDirectory("st-peer-store").toFile()
        val peerFile = File(tempDir, "orbis-st-peers.v1")
        try {
            val result = runLoopbackServer(
                onProbe = { _, _ -> error("Persisted peer should not need a network probe") },
                onChat = { _, _, _ ->
                    jsonHttpResponse(
                        """{"id":"p1","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""",
                        extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                    )
                },
            ) { api, baseUrl ->
                configureStGatewayPeerStorage(peerFile)
                val setting = ProviderSetting.OpenAI(name = "persisted-st", baseUrl = baseUrl, apiKey = "persist-key-secret")
                val params = TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-persist", maxTokens = 128)

                // Warm once in "process 1"
                api.generateText(setting, listOf(UIMessage.user("warm")), params)
                assertTrue(peerFile.isFile)
                val rawStore = peerFile.readText(Charsets.UTF_8)
                assertFalse(rawStore.contains("persist-key-secret"))
                assertFalse(rawStore.contains(baseUrl))
                assertTrue(rawStore.trim().matches(Regex("[0-9a-f]{64}")))

                // Simulate cold process restart: wipe in-memory cache while keeping disk file, then reload
                StGatewayPeers.clear(clearStorage = false)
                configureStGatewayPeerStorage(peerFile)

                // Direct cold-start tool continuation must stay role=tool with ZERO network probes
                api.generateText(setting, screenshotMessages("call_restarted"), params)
            }

            assertEquals(0, result.probeCount)
            val msgs = result.chatRequests[1].getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
        } finally {
            StGatewayPeers.configureStorage(null)
            StGatewayPeers.clear(clearStorage = false)
            tempDir.deleteRecursively()
        }
    }

    @Test(timeout = 20_000)
    fun coldStartNonStToolContinuationProbesOnceThenCachesNegative() {
        val result = runLoopbackServer(
            onProbe = { _, _ -> notFoundResponse() },
            onChat = { _, _, _ ->
                jsonHttpResponse("""{"id":"ok","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""")
            },
        ) { api, baseUrl ->
            val setting = ProviderSetting.OpenAI(name = "cold-relay", baseUrl = baseUrl, apiKey = "relay-k")
            val params = TextGenerationParams(model = claudeCompatModel, maxTokens = 128)
            api.generateText(setting, screenshotMessages("c_cold_1"), params)
            api.generateText(setting, screenshotMessages("c_cold_2"), params)
        }

        assertEquals(1, result.probeCount)
        assertEquals(2, result.chatRequests.size)
        for (req in result.chatRequests) {
            val roles = req.getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content }
            assertEquals(listOf("user", "assistant", "tool", "user"), roles)
        }
    }

    @Test(timeout = 20_000)
    fun non2xxResponseWithStHeaderDoesNotMarkEndpointAsStGateway() {
        val result = runLoopbackServer(
            onChat = { idx, _, _ ->
                if (idx == 0) "HTTP/1.1 500 Server Error\r\nX-ST-Turn-Control: st-turn-control/1\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                else jsonHttpResponse("""{"id":"ok","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""")
            },
        ) { api, baseUrl ->
            val setting = ProviderSetting.OpenAI(name = "untrusted", baseUrl = baseUrl, apiKey = "k")
            val params = TextGenerationParams(model = claudeCompatModel, maxTokens = 128)
            runCatching { api.generateText(setting, listOf(UIMessage.user("hi")), params) }
            api.generateText(setting, screenshotMessages("c1"), params)
        }
        val roles = result.chatRequests[1].getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content }
        assertEquals(listOf("user", "assistant", "tool", "user"), roles)
    }

    @Test
    fun multiToolBatchKeepsToolResultsContiguousBeforeAttributedImageCarrier() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val messages = listOf(
            UIMessage.user("Compare two shots"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call_a",
                        toolName = "companion_take_screenshot",
                        input = "{}",
                        output = listOf(UIMessagePart.Text("A"), UIMessagePart.Image("data:image/jpeg;base64,/9j/AAA")),
                    ),
                    UIMessagePart.Tool(
                        toolCallId = "call_b",
                        toolName = "peek_screen",
                        input = "{}",
                        output = listOf(UIMessagePart.Text("B"), UIMessagePart.Image("data:image/png;base64,iVBORw0KBBB")),
                    ),
                ),
            ),
            UIMessage.user("Follow-up question"),
        )
        val body = invokeBuildChatCompletionRequest(
            api,
            messages,
            TextGenerationParams(model = claudeCompatModel),
            ProviderSetting.OpenAI(baseUrl = "https://relay.invalid/v1"),
        )
        val wire = body.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "tool", "tool", "user", "user"), wire.map { it.getValue("role").jsonPrimitive.content })
        assertEquals(JsonPrimitive("call_a"), wire[2]["tool_call_id"])
        assertEquals(JsonPrimitive("call_b"), wire[3]["tool_call_id"])
        assertEquals(JsonPrimitive("orbis_provider_image_data_v1"), wire[4]["name"])
        assertEquals(2, wire[4].getValue("content").jsonArray.count { it.jsonObject["type"] == JsonPrimitive("image_url") })
        assertEquals(JsonPrimitive("Follow-up question"), wire[5]["content"])
    }

    @Test
    fun compactionPairsAndThinkingModesKeepToolImageCarrier() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val summary = UIMessage.assistant("").copy(
            parts = buildCompactionPairParts(
                listOf(CompactionPair("old thought", "old summary")),
                buildJsonObject { put("event_id", "evt-1") },
                Instant.fromEpochMilliseconds(1),
            )
        )
        val messages = listOf(
            UIMessage.system("sys"),
            summary,
            UIMessage.user("Take a shot"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Reasoning("thinking step"),
                    UIMessagePart.Tool(
                        toolCallId = "call_compact_img",
                        toolName = "companion_take_screenshot",
                        input = "{}",
                        output = listOf(UIMessagePart.Text("ok"), UIMessagePart.Image("data:image/jpeg;base64,/9j/CCC")),
                    ),
                ),
            ),
        )
        for (level in listOf(ReasoningLevel.HIGH, ReasoningLevel.OFF)) {
            val body = invokeBuildChatCompletionRequest(
                api,
                messages,
                TextGenerationParams(model = claudeCompatModel, reasoningLevel = level),
                ProviderSetting.OpenAI(baseUrl = "https://relay.invalid/v1"),
            )
            val wire = body.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("system", "assistant", "user", "assistant", "tool", "user"), wire.map { it.getValue("role").jsonPrimitive.content })
            assertEquals(JsonPrimitive("orbis_provider_image_data_v1"), wire.last()["name"])
        }
    }

    @Test
    fun textOnlyModelOmitsToolImageWithoutInventingCarrier() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val textOnly = Model(
            modelId = "synthetic-text-only",
            inputModalities = listOf(Modality.TEXT),
            abilities = listOf(ModelAbility.TOOL),
        )
        val body = invokeBuildChatCompletionRequest(
            api,
            screenshotMessages("call_t1"),
            TextGenerationParams(model = textOnly),
            ProviderSetting.OpenAI(baseUrl = "https://relay.invalid/v1"),
        )
        val wire = body.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "tool"), wire.map { it.getValue("role").jsonPrimitive.content })
        assertTrue(wire[2].getValue("content").jsonPrimitive.content.contains("Image output omitted"))
        assertFalse(body.toString().contains("orbis_provider_image_data_v1"))
    }

    @Test
    fun explicitStHeaderOrGoogleCompatOrCallerMessagesAndNativeProtocolsRemainIntact() {
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        val toolMsg = listOf(UIMessage.system("sys1"), UIMessage.system("sys2")) + screenshotMessages("call_g1")

        val stHeaderBody = invokeBuildChatCompletionRequest(
            api,
            toolMsg,
            TextGenerationParams(model = claudeCompatModel, customHeaders = listOf(CustomHeader("X-ST-Source-Kind", "human_message"))),
            ProviderSetting.OpenAI(baseUrl = "https://relay.invalid/v1"),
        )
        assertEquals("tool", stHeaderBody.getValue("messages").jsonArray.last().jsonObject.getValue("role").jsonPrimitive.content)

        val googleBody = invokeBuildChatCompletionRequest(
            api,
            toolMsg,
            TextGenerationParams(model = claudeCompatModel),
            ProviderSetting.OpenAI(baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai"),
        )
        val googleMessages = googleBody.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(1, googleMessages.count { it["name"] == JsonPrimitive("orbis_provider_image_data_v1") })

        val rawCustom = """[{"role":"user","content":"owned"}]"""
        val customBody = invokeBuildChatCompletionRequest(
            api,
            toolMsg,
            TextGenerationParams(
                model = claudeCompatModel,
                customBody = listOf(CustomBody("messages", Json.parseToJsonElement(rawCustom))),
            ),
            ProviderSetting.OpenAI(baseUrl = "https://relay.invalid/v1"),
        )
        assertEquals(Json.parseToJsonElement(rawCustom), customBody["messages"])

        val responseApi = ResponseAPI(OkHttpClient())
        val responseInput = responseApi.buildMessages(toolMsg)
        val fcOut = responseInput.map { it.jsonObject }.single { it["type"] == JsonPrimitive("function_call_output") }
        assertTrue(fcOut.getValue("output").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("input_image") })

        val claudeProvider = ClaudeProvider(OkHttpClient())
        val buildClaudeMessages = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessages",
            List::class.java,
            Boolean::class.javaPrimitiveType,
            ClaudePromptCacheTtl::class.java,
        ).apply { isAccessible = true }
        val claudeMessages = buildClaudeMessages.invoke(
            claudeProvider,
            toolMsg,
            false,
            ClaudePromptCacheTtl.FIVE_MINUTES,
        ) as JsonArray
        val toolResultContent = claudeMessages.last().jsonObject.getValue("content").jsonArray[0].jsonObject.getValue("content").jsonArray
        assertTrue(toolResultContent.any { it.jsonObject["type"] == JsonPrimitive("image") })
    }

    @Test
    fun pureHelperCollapsesPlainTextAndPreservesUnknownPartsWithoutMutatingInput() {
        val unknown = buildJsonObject { put("type", "custom_part"); put("value", 42) }
        val img = buildJsonObject {
            put("type", "image_url")
            put("image_url", buildJsonObject { put("url", "data:image/png;base64,AAA") })
        }
        val source = buildJsonObject {
            put("messages", JsonArray(listOf(buildJsonObject {
                put("role", "tool")
                put("name", "peek_screen")
                put("tool_call_id", "c_u")
                put("content", JsonArray(listOf(unknown, img)))
            })))
        }
        val snapshot = source.toString()
        val adapted = chatCompletionsToolImageLayout(source, isStGateway = false)
        assertEquals(snapshot, source.toString())
        assertNotSame(source, adapted)
        assertSame(source, chatCompletionsToolImageLayout(source, isStGateway = true))
        val wire = adapted.getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(unknown, wire[0].getValue("content").jsonArray[0])
        assertEquals(JsonPrimitive("orbis_provider_image_data_v1"), wire[1]["name"])
    }

    @Test(timeout = 20_000)
    fun coldStartProbe503PreservesToolRoleAndLearnsStFromChatResponse() {
        val result = runLoopbackServer(
            onProbe = { _, _ ->
                val body = """{"error":"thread_status_unavailable"}"""
                "HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\n" +
                    "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body"
            },
            onChat = { idx, _, _ ->
                val content = if (idx == 0) "st recovered after 503" else "st cached ok"
                jsonHttpResponse(
                    """{"id":"st503_$idx","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"$content"},"finish_reason":"stop"}]}""",
                    extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                )
            },
        ) { api, baseUrl ->
            val setting = ProviderSetting.OpenAI(name = "st-503", baseUrl = baseUrl, apiKey = "st-503-key")
            val params = TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-503", maxTokens = 256)
            api.generateText(setting, screenshotMessages("call_503_1"), params)
            // 503 probe must NOT poison non-ST cache; chat response header learned ST.
            assertFalse(StGatewayPeers.knownNonSt(okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1").port(baseUrl.substringAfter("127.0.0.1:").substringBefore("/").toInt()).encodedPath("/v1/chat/completions").build(), "Bearer st-503-key"))
            api.generateText(setting, screenshotMessages("call_503_2"), params)
        }

        assertEquals(1, result.probeCount)
        assertEquals(2, result.chatRequests.size)
        for (req in result.chatRequests) {
            val msgs = req.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
            assertTrue(msgs.last().getValue("content").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("image_url") })
        }
    }

    @Test(timeout = 20_000)
    fun coldStartProbe502And429StayUnconfirmedAndDoNotInjectUserCarrier() {
        val probeCalls = AtomicInteger(0)
        val result = runLoopbackServer(
            onProbe = { headers, _ ->
                val n = probeCalls.incrementAndGet()
                val auth = headers["authorization"]
                when {
                    auth == "Bearer k-502" -> "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                    n <= 2 -> "HTTP/1.1 429 Too Many Requests\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
                    else -> notFoundResponse()
                }
            },
            onChat = { idx, headers, _ ->
                if (headers["authorization"] == "Bearer k-502") {
                    jsonHttpResponse(
                        """{"id":"c502_$idx","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"st after 502"},"finish_reason":"stop"}]}""",
                        extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                    )
                } else {
                    jsonHttpResponse(
                        """{"id":"c429_$idx","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"plain after 429"},"finish_reason":"stop"}]}""",
                    )
                }
            },
        ) { api, baseUrl ->
            val params = TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-transient", maxTokens = 256)
            val s502 = ProviderSetting.OpenAI(name = "p502", baseUrl = baseUrl, apiKey = "k-502")
            val s429 = ProviderSetting.OpenAI(name = "p429", baseUrl = baseUrl, apiKey = "k-429")
            api.generateText(s502, screenshotMessages("call_502"), params)
            api.generateText(s429, screenshotMessages("call_429_first"), params)
            val ep = okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1")
                .port(baseUrl.substringAfter("127.0.0.1:").substringBefore("/").toInt())
                .encodedPath("/v1/chat/completions").build()
            assertFalse(StGatewayPeers.knownNonSt(ep, "Bearer k-429"))
            // Next request on k-429 hits 404 probe -> now CONFIRMED_NON_ST -> trailing user image carrier
            api.generateText(s429, screenshotMessages("call_429_confirmed_non_st"), params)
            assertTrue(StGatewayPeers.knownNonSt(ep, "Bearer k-429"))
        }

        assertEquals(3, result.probeCount)
        assertEquals(3, result.chatRequests.size)
        assertEquals(listOf("user", "assistant", "tool"), result.chatRequests[0].getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content })
        assertEquals(listOf("user", "assistant", "tool"), result.chatRequests[1].getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content })
        assertEquals(listOf("user", "assistant", "tool", "user"), result.chatRequests[2].getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content })
    }

    @Test(timeout = 20_000)
    fun verifiedStFollowedByAuxiliaryJsonAndSseWithoutControlHeadersStaysSt() {
        val tempDir = Files.createTempDirectory("st-aux-preserve").toFile()
        val peerFile = File(tempDir, "orbis-st-peers.v1")
        try {
            val result = runLoopbackServer(
                onProbe = { _, _ -> error("Verified ST peer should not re-probe after auxiliary 200") },
                onChat = { idx, headers, body ->
                    when (idx) {
                        0 -> {
                            assertTrue(headers.containsKey("x-st-thread-id"))
                            jsonHttpResponse(
                                """{"id":"st_init","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"init ok"},"finish_reason":"stop"}]}""",
                                extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                            )
                        }
                        1 -> {
                            // Auxiliary non-streaming request (--auxiliary-no-memory) legitimately omits ST control headers
                            assertFalse(headers.containsKey("x-st-thread-id"))
                            assertTrue(body.getValue("model").jsonPrimitive.content.endsWith("--auxiliary-no-memory"))
                            jsonHttpResponse("""{"id":"aux_json","model":"claude-opus-4-6-thinking--auxiliary-no-memory","choices":[{"index":0,"message":{"role":"assistant","content":"标题"},"finish_reason":"stop"}]}""")
                        }
                        2 -> {
                            // Auxiliary streaming request without ST control headers
                            assertFalse(headers.containsKey("x-st-thread-id"))
                            sseHttpResponse("data: {\"id\":\"aux_sse\",\"model\":\"claude-opus-4-6-thinking--auxiliary-no-memory\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"摘要\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
                        }
                        else -> {
                            jsonHttpResponse(
                                """{"id":"st_cont","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"tool image kept"},"finish_reason":"stop"}]}""",
                                extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                            )
                        }
                    }
                },
            ) { api, baseUrl ->
                configureStGatewayPeerStorage(peerFile)
                val setting = ProviderSetting.OpenAI(name = "st-aux", baseUrl = baseUrl, apiKey = "st-aux-secret")
                val interactiveParams = TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-aux", maxTokens = 256)
                val auxModel = claudeCompatModel.copy(modelId = "${claudeCompatModel.modelId}--auxiliary-no-memory")
                val auxJsonParams = TextGenerationParams(model = auxModel, orbisConversationId = "conv-aux", maxTokens = 64)
                val auxSseParams = TextGenerationParams(model = auxModel, orbisConversationId = null, maxTokens = 64)

                api.generateText(setting, listOf(UIMessage.user("warm st")), interactiveParams)
                api.generateText(setting, listOf(UIMessage.user("title task")), auxJsonParams)
                api.streamText(setting, listOf(UIMessage.user("summary task")), auxSseParams).toList()

                val ep = okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1")
                    .port(baseUrl.substringAfter("127.0.0.1:").substringBefore("/").toInt())
                    .encodedPath("/v1/chat/completions").build()
                assertTrue(StGatewayPeers.known(ep, "Bearer st-aux-secret"))
                assertFalse(StGatewayPeers.knownNonSt(ep, "Bearer st-aux-secret"))

                api.generateText(setting, screenshotMessages("call_after_aux"), interactiveParams)

                // Verify persisted verified digest survived auxiliary 200 responses
                StGatewayPeers.clear(clearStorage = false)
                configureStGatewayPeerStorage(peerFile)
                assertTrue(StGatewayPeers.known(ep, "Bearer st-aux-secret"))
            }

            assertEquals(0, result.probeCount)
            assertEquals(4, result.chatRequests.size)
            val msgs = result.chatRequests[3].getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
            assertEquals(1, msgs.count { it.getValue("role").jsonPrimitive.content == "user" })
            assertEquals(JsonPrimitive("Take a screenshot"), msgs[0]["content"])
            assertEquals(JsonPrimitive("call_after_aux"), msgs[2]["tool_call_id"])
            assertTrue(msgs[2].getValue("content").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("image_url") })
        } finally {
            StGatewayPeers.configureStorage(null)
            StGatewayPeers.clear(clearStorage = false)
            tempDir.deleteRecursively()
        }
    }

    @Test(timeout = 20_000)
    fun coldStartAuxiliary200WithoutControlHeadersStillProbesBeforeToolImage() {
        val result = runLoopbackServer(
            onProbe = { headers, body -> stThreadStatusResponse(body, headers) },
            onChat = { idx, _, _ ->
                if (idx == 0) {
                    jsonHttpResponse("""{"id":"aux_cold","model":"claude-opus-4-6-thinking--auxiliary-no-memory","choices":[{"index":0,"message":{"role":"assistant","content":"aux ok"},"finish_reason":"stop"}]}""")
                } else {
                    jsonHttpResponse(
                        """{"id":"st_after_cold_aux","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"st ok"},"finish_reason":"stop"}]}""",
                        extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                    )
                }
            },
        ) { api, baseUrl ->
            val setting = ProviderSetting.OpenAI(name = "cold-aux-st", baseUrl = baseUrl, apiKey = "cold-aux-key")
            val auxModel = claudeCompatModel.copy(modelId = "${claudeCompatModel.modelId}--auxiliary-no-memory")
            api.generateText(setting, listOf(UIMessage.user("aux first")), TextGenerationParams(model = auxModel, maxTokens = 64))
            api.generateText(setting, screenshotMessages("call_cold_aux"), TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-cold-aux", maxTokens = 256))
        }

        assertEquals(1, result.probeCount)
        assertEquals(2, result.chatRequests.size)
        val msgs = result.chatRequests[1].getValue("messages").jsonArray.map { it.jsonObject }
        assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
        assertTrue(msgs.last().getValue("content").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("image_url") })
    }

    @Test(timeout = 20_000)
    fun coldStartProbe401And403StayUnconfirmedAndAllowSubsequentStConfirmation() {
        val result = runLoopbackServer(
            onProbe = { headers, _ ->
                val status = if (headers["authorization"] == "Bearer k-st-401") "401 Unauthorized" else "403 Forbidden"
                "HTTP/1.1 $status\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}"
            },
            onChat = { idx, _, _ ->
                jsonHttpResponse(
                    """{"id":"st_auth_$idx","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""",
                    extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                )
            },
        ) { api, baseUrl ->
            val params = TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-auth-keep", maxTokens = 256)
            val s401 = ProviderSetting.OpenAI(name = "st401", baseUrl = baseUrl, apiKey = "k-st-401")
            val s403 = ProviderSetting.OpenAI(name = "st403", baseUrl = baseUrl, apiKey = "k-st-403")
            val ep = okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1")
                .port(baseUrl.substringAfter("127.0.0.1:").substringBefore("/").toInt())
                .encodedPath("/v1/chat/completions").build()

            api.generateText(s401, screenshotMessages("call_401_1"), params)
            assertFalse(StGatewayPeers.knownNonSt(ep, "Bearer k-st-401"))
            assertTrue(StGatewayPeers.known(ep, "Bearer k-st-401"))
            // Follow-up skips probe cleanly
            api.generateText(s401, screenshotMessages("call_401_2"), params)

            api.generateText(s403, screenshotMessages("call_403_1"), params)
            assertFalse(StGatewayPeers.knownNonSt(ep, "Bearer k-st-403"))
            assertTrue(StGatewayPeers.known(ep, "Bearer k-st-403"))
            api.generateText(s403, screenshotMessages("call_403_2"), params)
        }

        assertEquals(2, result.probeCount)
        assertEquals(4, result.chatRequests.size)
        for (req in result.chatRequests) {
            val msgs = req.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
        }
    }

    @Test(timeout = 25_000)
    fun coldStartProbeTimeoutPreservesToolRoleAndSucceedsOnChatEndpoint() {
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        val probeCount = AtomicInteger(0)
        val chatRequests = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
        val serverFailure = AtomicReference<Throwable?>(null)
        val executor = java.util.concurrent.Executors.newCachedThreadPool()
        val acceptor = kotlin.concurrent.thread(name = "probe-timeout-acceptor", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    val sock = try {
                        server.accept()
                    } catch (_: java.net.SocketException) {
                        break
                    }
                    executor.submit {
                        sock.use {
                            try {
                                val input = it.getInputStream()
                                val headerBuf = java.io.ByteArrayOutputStream()
                                while (true) {
                                    val b = input.read()
                                    if (b < 0) break
                                    headerBuf.write(b)
                                    val arr = headerBuf.toByteArray()
                                    val n = arr.size
                                    if (n >= 4 && arr[n - 4] == '\r'.code.toByte() && arr[n - 3] == '\n'.code.toByte() &&
                                        arr[n - 2] == '\r'.code.toByte() && arr[n - 1] == '\n'.code.toByte()) {
                                        break
                                    }
                                }
                                if (headerBuf.size() == 0) return@submit
                                val headerLines = headerBuf.toByteArray().toString(Charsets.ISO_8859_1).split("\r\n")
                                val path = headerLines.firstOrNull().orEmpty().split(' ').getOrNull(1).orEmpty()
                                val headers = headerLines.drop(1).filter { line -> ':' in line }
                                    .associate { line -> line.substringBefore(':').lowercase() to line.substringAfter(':').trim() }
                                val len = headers["content-length"]?.toInt() ?: 0
                                val bodyBytes = input.readNBytes(len)
                                if (path == "/v1/turns/thread-status") {
                                    probeCount.incrementAndGet()
                                    // Exceed probe's 5s timeout cleanly while client recovers via UNCONFIRMED fallback.
                                    Thread.sleep(6_000)
                                    return@submit
                                }
                                val bodyObj = Json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)) as JsonObject
                                chatRequests.add(bodyObj)
                                val resp = jsonHttpResponse(
                                    """{"id":"st_timeout","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok after probe timeout"},"finish_reason":"stop"}]}""",
                                    extraHeaders = "X-ST-Turn-Control: st-turn-control/1\r\n",
                                )
                                it.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                                it.getOutputStream().flush()
                            } catch (t: Throwable) {
                                if (!server.isClosed && t !is InterruptedException) serverFailure.compareAndSet(null, t)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (!server.isClosed) serverFailure.compareAndSet(null, t)
            }
        }
        try {
            val api = ChatCompletionsAPI(loopbackClient(), KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                name = "st-timeout",
                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                apiKey = "st-timeout-key",
            )
            val params = TextGenerationParams(model = claudeCompatModel, orbisConversationId = "conv-timeout", maxTokens = 256)
            runBlocking {
                api.generateText(setting, screenshotMessages("call_to_1"), params)
                api.generateText(setting, screenshotMessages("call_to_2"), params)
            }
            serverFailure.get()?.let { throw it }
            assertEquals(1, probeCount.get())
            assertEquals(2, chatRequests.size)
            for (req in chatRequests) {
                val msgs = req.getValue("messages").jsonArray.map { it.jsonObject }
                assertEquals(listOf("user", "assistant", "tool"), msgs.map { it.getValue("role").jsonPrimitive.content })
                assertTrue(msgs.last().getValue("content").jsonArray.any { it.jsonObject["type"] == JsonPrimitive("image_url") })
            }
        } finally {
            runCatching { server.close() }
            executor.shutdownNow()
            acceptor.join(2_000)
        }
    }

    private fun invokeBuildChatCompletionRequest(
        api: ChatCompletionsAPI,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        setting: ProviderSetting.OpenAI,
    ): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return method.invoke(api, messages, params, setting, false) as JsonObject
    }
}
