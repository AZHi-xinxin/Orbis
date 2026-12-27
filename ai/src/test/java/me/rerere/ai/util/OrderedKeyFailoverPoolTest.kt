package me.rerere.ai.util

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ApiKeyPoolMode
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

class OrderedKeyFailoverPoolTest {
    @Before
    fun setup() {
        OrderedKeyFailoverPool.clearAll()
    }

    @After
    fun tearDown() {
        OrderedKeyFailoverPool.clearAll()
    }

    @Test
    fun `ordered pool selects earliest non-cooling key and restores primary after cooldown`() {
        val providerId = "provider-order-1"
        val keys = "sk-primary, sk-backup-1\nsk-backup-2"
        val t0 = 1_000_000L

        assertEquals("sk-primary", OrderedKeyFailoverPool.select(keys, providerId, nowMs = t0))
        OrderedKeyFailoverPool.markCooldown(providerId, "sk-primary", KeyRoulette.RATE_LIMIT_COOLDOWN_MS, nowMs = t0)
        assertTrue(OrderedKeyFailoverPool.isCoolingDown(providerId, "sk-primary", nowMs = t0 + 1_000L))
        assertEquals("sk-backup-1", OrderedKeyFailoverPool.select(keys, providerId, nowMs = t0 + 1_000L))

        // Within the same retry turn, excluding backup-1 moves to backup-2
        assertEquals(
            "sk-backup-2",
            OrderedKeyFailoverPool.select(keys, providerId, excludedKeys = setOf("sk-backup-1"), nowMs = t0 + 1_000L),
        )
        // Once all non-cooling keys are excluded, retry returns null rather than hammering cooling primary
        assertNull(
            OrderedKeyFailoverPool.select(
                keys,
                providerId,
                excludedKeys = setOf("sk-backup-1", "sk-backup-2"),
                nowMs = t0 + 1_000L,
            )
        )

        // After 60s cooldown expires, primary is preferred again
        assertFalse(OrderedKeyFailoverPool.isCoolingDown(providerId, "sk-primary", nowMs = t0 + 60_000L))
        assertEquals("sk-primary", OrderedKeyFailoverPool.select(keys, providerId, nowMs = t0 + 60_000L))
    }

    @Test
    fun `when every key is cooling down a new turn probes whichever expires soonest once`() {
        val providerId = "provider-all-cooling"
        val keys = "sk-a sk-b"
        val t0 = 2_000_000L
        OrderedKeyFailoverPool.markCooldown(providerId, "sk-a", 300_000L, nowMs = t0)
        OrderedKeyFailoverPool.markCooldown(providerId, "sk-b", 60_000L, nowMs = t0)

        assertEquals("sk-b", OrderedKeyFailoverPool.select(keys, providerId, excludedKeys = emptySet(), nowMs = t0 + 1_000L))
        assertNull(OrderedKeyFailoverPool.select(keys, providerId, excludedKeys = setOf("sk-b"), nowMs = t0 + 1_000L))
    }

    @Test
    fun `classifier strictly accepts 402 and 429 and rejects auth bad-request server and ST errors`() {
        assertTrue(isKeyFailoverQuotaError(httpStatus = 429))
        assertTrue(isKeyFailoverQuotaError(httpStatus = 402))
        assertTrue(isKeyFailoverQuotaError(httpStatus = null, code = "insufficient_quota"))
        assertTrue(isKeyFailoverQuotaError(httpStatus = null, errorType = "rate_limit_exceeded"))

        // Strict exclusions
        assertFalse(isKeyFailoverQuotaError(httpStatus = 400, code = "insufficient_quota"))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 401, code = "invalid_api_key"))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 403, code = "forbidden"))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 404))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 500))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 502))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 503))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 429, errorType = "stiller_gateway_error"))
        assertFalse(isKeyFailoverQuotaError(httpStatus = 402, errorType = "stiller_gateway_error"))
        assertFalse(isKeyFailoverQuotaError(httpStatus = null, code = "human_turn_in_progress", errorType = "stiller_gateway_error"))
    }

    @Test
    fun `cooldown resolver distinguishes rate limit, quota exhaustion, and Retry-After header`() {
        assertEquals(60_000L, resolveKeyFailoverCooldownMs(httpStatus = 429, code = "rate_limit_exceeded"))
        assertEquals(300_000L, resolveKeyFailoverCooldownMs(httpStatus = 402, code = "402"))
        assertEquals(300_000L, resolveKeyFailoverCooldownMs(httpStatus = 429, code = "insufficient_quota"))
        assertEquals(120_000L, resolveKeyFailoverCooldownMs(httpStatus = 429, retryAfterSeconds = 120L))
        assertEquals(45L, parseRetryAfterSeconds("45"))
        assertNull(parseRetryAfterSeconds("0"))
        assertNull(parseRetryAfterSeconds("9999"))
        assertNull(parseRetryAfterSeconds("Wed, 21 Oct 2026 07:28:00 GMT"))
    }

    @Test
    fun `stream failover switches pre-first-chunk on 429 but never switches after first chunk emitted`() = runBlocking {
        val roulette = KeyRoulette.default()
        val seenPre = mutableListOf<String>()
        val preChunks = streamWithOrderedKeyFailover(
            keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            apiKeys = "sk-1,sk-2",
            providerId = "stream-pre",
            keyRoulette = roulette,
        ) { key ->
            flow {
                seenPre.add(key)
                if (key == "sk-1") {
                    throw HttpException("rate limited", code = "429", httpStatus = 429)
                }
                emit(StreamChunk.TextDelta(id = "t1", text = "ok-from-backup"))
                emit(StreamChunk.Finish("stop"))
            }
        }.toList()

        assertEquals(listOf("sk-1", "sk-2"), seenPre)
        assertEquals("ok-from-backup", preChunks.filterIsInstance<StreamChunk.TextDelta>().single().text)

        // Mid-stream failure AFTER first chunk must NOT switch keys
        val seenMid = mutableListOf<String>()
        var caught: Throwable? = null
        try {
            streamWithOrderedKeyFailover(
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
                apiKeys = "sk-a,sk-b",
                providerId = "stream-mid",
                keyRoulette = roulette,
            ) { key ->
                flow {
                    seenMid.add(key)
                    emit(StreamChunk.TextDelta(id = "t2", text = "partial"))
                    throw HttpException("late 429", code = "429", httpStatus = 429)
                }
            }.toList()
        } catch (e: Throwable) {
            caught = e
        }
        assertTrue(caught is HttpException)
        assertEquals(listOf("sk-a"), seenMid)
    }

    private data class SyntheticHttpReply(
        val status: Int,
        val contentType: String = "application/json",
        val body: String,
        val extraHeaders: Map<String, String> = emptyMap(),
    )

    private fun withLoopbackServer(
        expectedRequests: Int,
        stThreadStatusResponder: ((requestLine: String, body: String) -> SyntheticHttpReply)? = null,
        handler: (index: Int, headers: Map<String, String>) -> SyntheticHttpReply,
        block: suspend (baseUrl: String, client: OkHttpClient, capturedHeaders: List<Map<String, String>>) -> Unit,
    ) = runBlocking {
        val loopback = InetAddress.getByName("127.0.0.1")
        val server = ServerSocket().apply { bind(InetSocketAddress(loopback, 0)); soTimeout = 200 }
        val port = server.localPort
        val captured = Collections.synchronizedList(mutableListOf<Map<String, String>>())
        val serverErr = AtomicReference<Throwable?>()
        val count = AtomicInteger(0)
        val worker = thread(name = "failover-loopback-$port", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    val accepted = try {
                        server.accept()
                    } catch (_: java.net.SocketTimeoutException) {
                        continue
                    } catch (e: java.net.SocketException) {
                        if (server.isClosed) break
                        throw e
                    }
                    accepted.use { socket ->
                        socket.soTimeout = 4_000
                        val input = socket.getInputStream()
                        val headerBytes = StringBuilder()
                        var prev4 = 0
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBytes.append(b.toChar())
                            prev4 = ((prev4 shl 8) or (b and 0xFF))
                            if (prev4 == 0x0D0A0D0A) break
                        }
                        val lines = headerBytes.toString().split("\r\n").filter { it.isNotEmpty() }
                        val requestLine = lines.firstOrNull().orEmpty()
                        val headerMap = linkedMapOf<String, String>()
                        lines.drop(1).forEach { line ->
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headerMap[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                            }
                        }
                        val contentLength = headerMap["content-length"]?.toIntOrNull() ?: 0
                        var reqBody = ""
                        if (contentLength > 0) {
                            val drain = ByteArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val n = input.read(drain, read, contentLength - read)
                                if (n < 0) break
                                read += n
                            }
                            reqBody = String(drain, 0, read, Charsets.UTF_8)
                        }
                        val reply = if (requestLine.contains("/v1/turns/thread-status")) {
                            stThreadStatusResponder?.invoke(requestLine, reqBody)
                                ?: SyntheticHttpReply(status = 404, body = "{}")
                        } else {
                            val reqIdx = count.getAndIncrement()
                            captured.add(headerMap)
                            handler(reqIdx, headerMap)
                        }
                        val bodyBytes = reply.body.toByteArray(Charsets.UTF_8)
                        val extra = reply.extraHeaders.entries.joinToString("") { (k, v) -> "$k: $v\r\n" }
                        val raw = "HTTP/1.1 ${reply.status} Synthetic\r\n" +
                            "Content-Type: ${reply.contentType}\r\n" +
                            extra +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(raw.toByteArray(Charsets.US_ASCII))
                            write(bodyBytes)
                            flush()
                        }
                    }
                }
            } catch (e: Throwable) {
                if (!server.isClosed) serverErr.set(e)
            }
        }
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
        try {
            block("http://127.0.0.1:$port", client, captured)
            server.close()
            worker.join(2_000)
            serverErr.get()?.let { throw AssertionError("Loopback server error", it) }
            assertEquals("Unexpected loopback request count", expectedRequests, count.get())
        } finally {
            runCatching { server.close() }
            worker.join(1_000)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }

    @Test(timeout = 10_000)
    fun `ChatCompletionsAPI fails over from primary to backup on 429 and skips cooling primary next turn`() {
        val providerId = Uuid.random()
        withLoopbackServer(
            expectedRequests = 3,
            handler = { _, headers ->
                when (headers["authorization"]) {
                    "Bearer sk-primary" -> SyntheticHttpReply(
                        status = 429,
                        body = """{"error":{"message":"rate limit","code":"rate_limit_exceeded"}}""",
                        extraHeaders = mapOf("Retry-After" to "120"),
                    )
                    "Bearer sk-backup" -> SyntheticHttpReply(
                        status = 200,
                        body = """{"id":"c1","model":"gpt-test","choices":[{"message":{"role":"assistant","content":"backup ok"},"finish_reason":"stop"}]}""",
                    )
                    else -> SyntheticHttpReply(status = 500, body = "{}")
                }
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                id = providerId,
                apiKey = "sk-primary, sk-backup",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test"))
            val msgs = listOf(UIMessage.user("hi"))

            // Turn 1: tries primary (429), fails over to backup (200)
            val r1 = api.generateText(setting, msgs, params)
            assertEquals("backup ok", r1.message.toText())
            // Turn 2: primary is cooling down, goes straight to backup on 1st call
            val r2 = api.generateText(setting, msgs, params)
            assertEquals("backup ok", r2.message.toText())

            assertEquals(
                listOf("Bearer sk-primary", "Bearer sk-backup", "Bearer sk-backup"),
                captured.map { it["authorization"] },
            )
        }
    }

    @Test(timeout = 10_000)
    fun `ChatCompletionsAPI refuses to failover on 401 unauthorized`() {
        val providerId = Uuid.random()
        withLoopbackServer(
            expectedRequests = 1,
            handler = { _, _ ->
                SyntheticHttpReply(
                    status = 401,
                    body = """{"error":{"message":"invalid key","code":"invalid_api_key"}}""",
                )
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                id = providerId,
                apiKey = "sk-bad, sk-backup",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test"))
            var caught: Throwable? = null
            try {
                api.generateText(setting, listOf(UIMessage.user("hi")), params)
            } catch (e: Throwable) {
                caught = e
            }
            assertTrue(caught is HttpException)
            assertEquals(401, (caught as HttpException).httpStatus)
            assertEquals(listOf("Bearer sk-bad"), captured.map { it["authorization"] })
        }
    }

    @Test(timeout = 10_000)
    fun `ResponseAPI streamText fails over pre-first-chunk on 402`() {
        val providerId = Uuid.random()
        withLoopbackServer(
            expectedRequests = 2,
            handler = { _, headers ->
                if (headers["authorization"] == "Bearer sk-empty") {
                    SyntheticHttpReply(status = 402, body = """{"error":{"message":"insufficient balance","code":"insufficient_balance"}}""")
                } else {
                    SyntheticHttpReply(
                        status = 200,
                        contentType = "text/event-stream",
                        body = "data: {\"type\":\"response.output_text.delta\",\"item_id\":\"i1\",\"delta\":\"resp-ok\"}\n\ndata: [DONE]\n\n",
                    )
                }
            },
        ) { baseUrl, client, captured ->
            val api = ResponseAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                id = providerId,
                apiKey = "sk-empty\nsk-good",
                baseUrl = baseUrl,
                useResponseApi = true,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test"))
            val chunks = api.streamText(setting, listOf(UIMessage.user("hi")), params).toList()
            assertEquals("resp-ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
            assertEquals(listOf("Bearer sk-empty", "Bearer sk-good"), captured.map { it["authorization"] })
        }
    }

    @Test(timeout = 10_000)
    fun `GoogleProvider streamText fails over on 429 using x-goog-api-key header`() {
        val providerId = Uuid.random()
        withLoopbackServer(
            expectedRequests = 2,
            handler = { _, headers ->
                if (headers["x-goog-api-key"] == "gkey-1") {
                    SyntheticHttpReply(status = 429, body = """{"error":{"code":429,"message":"quota"}}""")
                } else {
                    SyntheticHttpReply(
                        status = 200,
                        contentType = "text/event-stream",
                        body = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"gem-ok\"}]},\"finishReason\":\"STOP\"}]}\n\ndata: [DONE]\n\n",
                    )
                }
            },
        ) { baseUrl, client, captured ->
            val provider = GoogleProvider(client)
            val setting = ProviderSetting.Google(
                id = providerId,
                apiKey = "gkey-1, gkey-2",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(model = Model(modelId = "gemini-test", displayName = "gemini-test"))
            val chunks = provider.streamText(setting, listOf(UIMessage.user("hi")), params).toList()
            assertEquals("gem-ok", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
            assertEquals(listOf("gkey-1", "gkey-2"), captured.map { it["x-goog-api-key"] })
        }
    }

    @Test(timeout = 10_000)
    fun `ClaudeProvider generateText fails over on 429 using x-api-key header`() {
        val providerId = Uuid.random()
        withLoopbackServer(
            expectedRequests = 2,
            handler = { _, headers ->
                if (headers["x-api-key"] == "ckey-1") {
                    SyntheticHttpReply(status = 429, body = """{"type":"error","error":{"type":"rate_limit_error","message":"limit"}}""")
                } else {
                    SyntheticHttpReply(
                        status = 200,
                        body = """{"id":"m1","model":"claude-test","content":[{"type":"text","text":"claude-ok"}],"stop_reason":"end_turn"}""",
                    )
                }
            },
        ) { baseUrl, client, captured ->
            val provider = ClaudeProvider(client)
            val setting = ProviderSetting.Claude(
                id = providerId,
                apiKey = "ckey-1, ckey-2",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(model = Model(modelId = "claude-test", displayName = "claude-test"))
            val result = provider.generateText(setting, listOf(UIMessage.user("hi")), params)
            assertEquals("claude-ok", result.message.toText())
            assertEquals(listOf("ckey-1", "ckey-2"), captured.map { it["x-api-key"] })
        }
    }

    @Test(timeout = 10_000)
    fun `ChatCompletionsAPI ROUND_ROBIN picks key exactly once per request without double consumption`() {
        val providerId = Uuid.random()
        var picks = 0
        val alternating = object : KeyRoulette {
            override fun next(keys: String, providerId: String): String =
                KeyRoulette.splitKeys(keys)[picks++ % 2]
        }
        withLoopbackServer(
            expectedRequests = 4,
            handler = { _, _ ->
                SyntheticHttpReply(
                    status = 200,
                    body = """{"id":"c1","model":"gpt-test","choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}""",
                )
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, alternating)
            val setting = ProviderSetting.OpenAI(
                id = providerId,
                apiKey = "sk-A, sk-B",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ROUND_ROBIN,
            )
            val params = TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test"))
            repeat(4) { api.generateText(setting, listOf(UIMessage.user("hi")), params) }
            assertEquals(4, picks)
            assertEquals(
                listOf("Bearer sk-A", "Bearer sk-B", "Bearer sk-A", "Bearer sk-B"),
                captured.map { it["authorization"] },
            )
        }
    }

    @Test(timeout = 10_000)
    fun `Google and Claude never fail over on 429 stiller_gateway_error and Google honors 300s insufficient_quota cooldown`() {
        val stBody = """{"error":{"type":"stiller_gateway_error","message":"synthetic limit","code":"upstream_error"}}"""
        // Google non-stream + stream with stiller_gateway_error -> stays on key 1
        withLoopbackServer(expectedRequests = 2, handler = { _, _ -> SyntheticHttpReply(status = 429, body = stBody) }) { baseUrl, client, captured ->
            val gp = GoogleProvider(client)
            val setting = ProviderSetting.Google(id = Uuid.random(), apiKey = "g1, g2", baseUrl = baseUrl, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val params = TextGenerationParams(model = Model(modelId = "gemini-test", displayName = "gemini-test"))
            assertTrue(runCatching { gp.generateText(setting, listOf(UIMessage.user("hi")), params) }.isFailure)
            assertTrue(runCatching { gp.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }.isFailure)
            assertEquals(listOf("g1", "g1"), captured.map { it["x-goog-api-key"] })
        }
        // Claude non-stream + stream with stiller_gateway_error -> stays on key 1
        withLoopbackServer(expectedRequests = 2, handler = { _, _ -> SyntheticHttpReply(status = 429, body = stBody) }) { baseUrl, client, captured ->
            val cp = ClaudeProvider(client)
            val setting = ProviderSetting.Claude(id = Uuid.random(), apiKey = "c1, c2", baseUrl = baseUrl, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val params = TextGenerationParams(model = Model(modelId = "claude-test", displayName = "claude-test"))
            assertTrue(runCatching { cp.generateText(setting, listOf(UIMessage.user("hi")), params) }.isFailure)
            assertTrue(runCatching { cp.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }.isFailure)
            assertEquals(listOf("c1", "c1"), captured.map { it["x-api-key"] })
        }
        // Google 429 + insufficient_quota cools primary for 300s (still cooling at +90s)
        val quotaBody = """{"error":{"code":"insufficient_quota","type":"insufficient_quota","message":"quota unavailable"}}"""
        val gId = Uuid.random()
        val nowBefore = System.currentTimeMillis()
        withLoopbackServer(expectedRequests = 2, handler = { _, _ -> SyntheticHttpReply(status = 429, body = quotaBody) }) { baseUrl, client, _ ->
            val gp = GoogleProvider(client)
            val setting = ProviderSetting.Google(id = gId, apiKey = "g-quota-1, g-quota-2", baseUrl = baseUrl, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val params = TextGenerationParams(model = Model(modelId = "gemini-test", displayName = "gemini-test"))
            assertTrue(runCatching { gp.generateText(setting, listOf(UIMessage.user("hi")), params) }.isFailure)
            assertTrue(OrderedKeyFailoverPool.isCoolingDown(gId.toString(), "g-quota-1", nowBefore + 90_000L))
        }
    }

    @Test(timeout = 10_000)
    fun `ChatCompletionsAPI aborts key failover on fresh confirmed ST gateway returning 402 or 429`() {
        val stResponder: (String, String) -> SyntheticHttpReply = { _, body ->
            val challenge = Regex(""""challenge"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1).orEmpty()
            val model = Regex(""""model"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1).orEmpty()
            SyntheticHttpReply(
                status = 200,
                body = """{"protocol":"st-thread-recovery/1","challenge":"$challenge","model":"$model","thread_id":"orbis:st-conv-1","state":"idle"}""",
                extraHeaders = mapOf("Cache-Control" to "no-store"),
            )
        }
        // Non-stream 402 on fresh ST gateway -> aborts failover, preserves 402, does NOT cool primary
        val providerId = Uuid.random()
        withLoopbackServer(
            expectedRequests = 1,
            stThreadStatusResponder = stResponder,
            handler = { _, _ ->
                SyntheticHttpReply(
                    status = 402,
                    body = """{"error":{"message":"upstream quota","code":"insufficient_quota"}}""",
                )
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                id = providerId,
                apiKey = "st-gateway-token, unrelated-backup-token",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(
                model = Model(modelId = "stiller-rikka", displayName = "stiller-rikka"),
                orbisConversationId = "st-conv-1",
            )
            val err = runCatching { api.generateText(setting, listOf(UIMessage.user("hi")), params) }.exceptionOrNull()
            assertTrue(err is HttpException)
            assertEquals(402, (err as HttpException).httpStatus)
            assertEquals(listOf("Bearer st-gateway-token"), captured.map { it["authorization"] })
            assertFalse(OrderedKeyFailoverPool.isCoolingDown(providerId.toString(), "st-gateway-token"))
        }

        // Stream 429 on fresh ST gateway -> aborts failover, preserves 429, does NOT swap to backup key
        val streamProviderId = Uuid.random()
        withLoopbackServer(
            expectedRequests = 1,
            stThreadStatusResponder = stResponder,
            handler = { _, _ ->
                SyntheticHttpReply(
                    status = 429,
                    body = """{"error":{"message":"upstream busy","code":"rate_limit_exceeded"}}""",
                )
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                id = streamProviderId,
                apiKey = "st-stream-token, unrelated-backup-token",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(
                model = Model(modelId = "stiller-rikka", displayName = "stiller-rikka"),
                orbisConversationId = "st-conv-2",
            )
            val err = runCatching { api.streamText(setting, listOf(UIMessage.user("hi")), params).toList() }.exceptionOrNull()
            assertTrue(err is HttpException)
            assertEquals(429, (err as HttpException).httpStatus)
            assertEquals(listOf("Bearer st-stream-token"), captured.map { it["authorization"] })
            assertFalse(OrderedKeyFailoverPool.isCoolingDown(streamProviderId.toString(), "st-stream-token"))
        }
    }

    @Test(timeout = 10_000)
    fun `ChatCompletionsAPI parses embedded HTTP 200 error before choices preserving ST type and failing over on direct quota`() {
        // Case 1: Single-key ST non-stream HTTP 200 with embedded stiller_gateway_error -> throws HttpException (never IllegalStateException)
        withLoopbackServer(
            expectedRequests = 1,
            handler = { _, _ ->
                SyntheticHttpReply(
                    status = 200,
                    body = """{"error":{"message":"gateway upstream quota","type":"stiller_gateway_error","code":"insufficient_quota"}}""",
                )
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                id = Uuid.random(),
                apiKey = "st-single-token",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test"))
            val err = runCatching { api.generateText(setting, listOf(UIMessage.user("hi")), params) }.exceptionOrNull()
            assertTrue("Expected HttpException, got $err", err is HttpException)
            val httpErr = err as HttpException
            assertEquals(200, httpErr.httpStatus)
            assertEquals("stiller_gateway_error", httpErr.errorType)
            assertEquals("insufficient_quota", httpErr.code)
            assertEquals("gateway upstream quota", httpErr.message)
            assertEquals(listOf("Bearer st-single-token"), captured.map { it["authorization"] })
        }

        // Case 2: Direct non-ST relay HTTP 200 with embedded insufficient_quota -> fails over from primary to backup
        withLoopbackServer(
            expectedRequests = 2,
            handler = { _, headers ->
                if (headers["authorization"] == "Bearer sk-200-empty") {
                    SyntheticHttpReply(
                        status = 200,
                        body = """{"error":{"message":"balance depleted","type":"insufficient_quota","code":"insufficient_quota"}}""",
                    )
                } else {
                    SyntheticHttpReply(
                        status = 200,
                        body = """{"id":"c200","model":"gpt-test","choices":[{"message":{"role":"assistant","content":"recovered-200"},"finish_reason":"stop"}]}""",
                    )
                }
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(
                id = Uuid.random(),
                apiKey = "sk-200-empty, sk-200-backup",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            val params = TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test"))
            val res = api.generateText(setting, listOf(UIMessage.user("hi")), params)
            assertEquals("recovered-200", res.message.toText())
            assertEquals(listOf("Bearer sk-200-empty", "Bearer sk-200-backup"), captured.map { it["authorization"] })
        }
    }

    @Test(timeout = 10_000)
    fun `HTTP 200 mixed output, conflicting 401 code, message-less quota code, and type-only quota 300s cooldown`() {
        val goodChat = """{"id":"ok","model":"gpt-test","choices":[{"message":{"role":"assistant","content":"keep-me"},"finish_reason":"stop"}]}"""
        val goodResp = """{"id":"resp_1","model":"gpt-test","output":[{"id":"msg_1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"keep-resp","annotations":[]}]}]}"""

        // 1. Mixed HTTP 200 with non-empty choices/output + error.code=insufficient_quota -> KEEP original result, NO replay to B
        withLoopbackServer(
            expectedRequests = 1,
            handler = { _, _ ->
                SyntheticHttpReply(
                    status = 200,
                    body = goodChat.dropLast(1) + ""","error":{"code":"insufficient_quota","type":"insufficient_quota","message":"quota"}}""",
                )
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(id = Uuid.random(), apiKey = "sk-a, sk-b", baseUrl = baseUrl, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val res = api.generateText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test")))
            assertEquals("keep-me", res.message.toText())
            assertEquals(listOf("Bearer sk-a"), captured.map { it["authorization"] })
        }
        withLoopbackServer(
            expectedRequests = 1,
            handler = { _, _ ->
                SyntheticHttpReply(
                    status = 200,
                    body = goodResp.dropLast(1) + ""","error":{"code":"insufficient_quota","type":"insufficient_quota","message":"quota"}}""",
                )
            },
        ) { baseUrl, client, captured ->
            val api = ResponseAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(id = Uuid.random(), apiKey = "sk-a, sk-b", baseUrl = baseUrl, useResponseApi = true, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val res = api.generateText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test")))
            assertEquals("keep-resp", res.message.toText())
            assertEquals(listOf("Bearer sk-a"), captured.map { it["authorization"] })
        }

        // 2. Conflicting code=401 + type=insufficient_quota -> auth status wins, NO failover to B
        withLoopbackServer(
            expectedRequests = 1,
            handler = { _, _ ->
                SyntheticHttpReply(status = 200, body = """{"error":{"code":401,"type":"insufficient_quota","message":"denied"}}""")
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(id = Uuid.random(), apiKey = "sk-a, sk-b", baseUrl = baseUrl, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val err = runCatching { api.generateText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test"))) }.exceptionOrNull()
            assertTrue(err is HttpException)
            assertEquals("401", (err as HttpException).code)
            assertEquals(listOf("Bearer sk-a"), captured.map { it["authorization"] })
        }

        // 3. Message-less {"error":{"code":"insufficient_quota"}} -> preserves code, fails over A->B, cools A 300s
        val codeOnlyId = Uuid.random()
        val nowCode = System.currentTimeMillis()
        withLoopbackServer(
            expectedRequests = 2,
            handler = { _, headers ->
                if (headers["authorization"] == "Bearer sk-code-a") {
                    SyntheticHttpReply(status = 200, body = """{"error":{"code":"insufficient_quota"}}""")
                } else {
                    SyntheticHttpReply(status = 200, body = goodChat)
                }
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(id = codeOnlyId, apiKey = "sk-code-a, sk-code-b", baseUrl = baseUrl, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val res = api.generateText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test")))
            assertEquals("keep-me", res.message.toText())
            assertEquals(listOf("Bearer sk-code-a", "Bearer sk-code-b"), captured.map { it["authorization"] })
            assertTrue(OrderedKeyFailoverPool.isCoolingDown(codeOnlyId.toString(), "sk-code-a", nowCode + 90_000L))
        }

        // 4. Type-only {"error":{"type":"insufficient_quota","message":"unavailable"}} -> fails over A->B AND cools A 300s (still cooling at +90s)
        val typeOnlyId = Uuid.random()
        val nowType = System.currentTimeMillis()
        withLoopbackServer(
            expectedRequests = 2,
            handler = { _, headers ->
                if (headers["authorization"] == "Bearer sk-type-a") {
                    SyntheticHttpReply(status = 200, body = """{"error":{"type":"insufficient_quota","message":"unavailable"}}""")
                } else {
                    SyntheticHttpReply(status = 200, body = goodResp)
                }
            },
        ) { baseUrl, client, captured ->
            val api = ResponseAPI(client, KeyRoulette.default())
            val setting = ProviderSetting.OpenAI(id = typeOnlyId, apiKey = "sk-type-a, sk-type-b", baseUrl = baseUrl, useResponseApi = true, keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER)
            val res = api.generateText(setting, listOf(UIMessage.user("hi")), TextGenerationParams(model = Model(modelId = "gpt-test", displayName = "gpt-test")))
            assertEquals("keep-resp", res.message.toText())
            assertEquals(listOf("Bearer sk-type-a", "Bearer sk-type-b"), captured.map { it["authorization"] })
            assertTrue(OrderedKeyFailoverPool.isCoolingDown(typeOnlyId.toString(), "sk-type-a", nowType + 90_000L))
        }
    }

    @Test(timeout = 10_000)
    fun `ORDERED_FAILOVER pins verified ST gateway credential across multiple turns without rotating to backup`() {
        val goodChat = """{"id":"ok","model":"stiller-rikka","choices":[{"message":{"role":"assistant","content":"st-ok"},"finish_reason":"stop"}]}"""
        val goodSse = "data: {\"id\":\"ok\",\"model\":\"stiller-rikka\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"st-s\"}}]}\n\ndata: [DONE]\n\n"
        var picks = 0
        val alternating = object : KeyRoulette {
            override fun next(keys: String, providerId: String): String = KeyRoulette.splitKeys(keys)[picks++ % 2]
        }
        withLoopbackServer(
            expectedRequests = 6,
            handler = { idx, headers ->
                if (headers["authorization"] != "Bearer st-valid-a") {
                    SyntheticHttpReply(status = 401, body = """{"error":{"type":"stiller_gateway_error","code":"unauthorized","message":"bad key"}}""")
                } else if (idx >= 3) {
                    SyntheticHttpReply(
                        status = 200,
                        contentType = "text/event-stream",
                        body = goodSse,
                        extraHeaders = mapOf("X-ST-Turn-Control" to "v1"),
                    )
                } else {
                    SyntheticHttpReply(
                        status = 200,
                        body = goodChat,
                        extraHeaders = mapOf("X-ST-Turn-Control" to "v1"),
                    )
                }
            },
        ) { baseUrl, client, captured ->
            val api = ChatCompletionsAPI(client, alternating)
            val setting = ProviderSetting.OpenAI(
                id = Uuid.random(),
                apiKey = "st-valid-a, st-misconfigured-b",
                baseUrl = baseUrl,
                keyPoolMode = ApiKeyPoolMode.ORDERED_FAILOVER,
            )
            // Pre-verify key A just like turn 1 ST response / StGatewayPeers does
            StGatewayPeers.recordVerified("$baseUrl${setting.chatCompletionsPath}".toHttpUrl(), "Bearer st-valid-a")
            val params = TextGenerationParams(model = Model(modelId = "stiller-rikka", displayName = "stiller-rikka"))
            repeat(3) {
                assertEquals("st-ok", api.generateText(setting, listOf(UIMessage.user("hi")), params).message.toText())
            }
            repeat(3) {
                val out = api.streamText(setting, listOf(UIMessage.user("hi")), params).toList()
                    .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
                assertEquals("st-s", out)
            }
            assertEquals(0, picks)
            assertEquals(List(6) { "Bearer st-valid-a" }, captured.map { it["authorization"] })
        }
    }
}
