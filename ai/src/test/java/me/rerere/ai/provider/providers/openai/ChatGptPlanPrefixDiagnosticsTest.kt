package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.chatgpt.ChatGptPlanFailure
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ChatGptPlanPrefixDiagnosticsTest {
    private class FakePlanSession(
        private val token: String = "secret-siwc-access-token",
        private val revokeImmediately: Boolean = false,
    ) : ChatGptPlanSession {
        var untrackCalls = 0
        override suspend fun accessToken(accountId: String): String = token
        override fun track(accountId: String, token: String, onRevoked: () -> Unit): String {
            if (revokeImmediately) onRevoked()
            return "track-1"
        }
        override fun untrack(tracking: String) { untrackCalls++ }
    }

    private fun sseCompleted(
        inputTokens: Int,
        outputTokens: Int,
        cachedTokens: Int?,
        cacheWriteTokens: Int? = null,
        text: String = "收到",
    ): String {
        val details = buildJsonObject {
            cachedTokens?.let { put("cached_tokens", it) }
            cacheWriteTokens?.let { put("cache_write_tokens", it) }
        }
        val usage = buildJsonObject {
            put("input_tokens", inputTokens)
            put("output_tokens", outputTokens)
            put("total_tokens", inputTokens + outputTokens)
            if (details.isNotEmpty()) put("input_tokens_details", details)
        }
        val delta = """{"type":"response.output_text.delta","item_id":"msg_1","delta":"$text"}"""
        val completed = buildJsonObject {
            put("type", "response.completed")
            put("response", buildJsonObject {
                put("id", "resp_synthetic")
                put("model", "gpt-6.3-astra")
                put("status", "completed")
                put("usage", usage)
            })
        }.toString()
        return "data: $delta\n\ndata: $completed\n\n"
    }

    private fun mockClient(
        wires: MutableList<JsonObject>,
        responses: () -> String,
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor { chain ->
        val buffer = Buffer()
        chain.request().body!!.writeTo(buffer)
        wires.add(Json.parseToJsonElement(buffer.readUtf8()).jsonObject)
        Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("x-request-id", "req_0123456789abcdef0123456789abcdef")
            .body(responses().toResponseBody("text/event-stream".toMediaType()))
            .build()
    }.build()

    private fun sampleTool(name: String) = Tool(
        name = name,
        description = "Private tool description for $name",
        parameters = { InputSchema.Obj(properties = JsonObject(emptyMap())) },
        execute = { error("must not execute") },
    )

    @Test fun `plan stream and generate observe request sections, worldbook vs tail attribution, and cache_write_tokens without leaking secrets`() = runBlocking {
        val probe = DeepSeekPrefixProbe()
        val wires = mutableListOf<JsonObject>()
        val callIndex = AtomicInteger(0)
        val payloads = listOf(
            sseCompleted(inputTokens = 19626, outputTokens = 5, cachedTokens = 0, cacheWriteTokens = 19000),
            sseCompleted(inputTokens = 19643, outputTokens = 5, cachedTokens = 0, cacheWriteTokens = 0),
            sseCompleted(inputTokens = 19800, outputTokens = 5, cachedTokens = 19200, cacheWriteTokens = 400),
        )
        val session = FakePlanSession()
        val api = ChatGptPlanAPI(
            session = session,
            client = mockClient(wires) { payloads[callIndex.getAndIncrement()] },
            prefixProbe = probe,
            endpointUrl = "https://synthetic.invalid/v1/responses",
        )
        val provider = ProviderSetting.OpenAI(
            chatGptAccountId = "oaiapp_private_account_id",
            cacheDiagnostics = true,
        )
        val model = Model(modelId = "gpt-6.3-astra", abilities = listOf(ModelAbility.TOOL))
        val observations = mutableListOf<PrefixObservation>()
        val params = TextGenerationParams(
            model = model,
            tools = listOf(sampleTool("private_orbis_tool_secret")),
            orbisConversationId = "private-conversation-uuid",
            orbisTurnId = "turn_1",
            orbisStepIndex = 0,
            orbisWakeSource = "user",
            onPrefixObservation = { observations.add(it) },
        )

        val sysPart = UIMessagePart.Text(
            "private system instruction",
            metadata = buildJsonObject {
                put("source", "orbis_prompt_injection")
                putJsonArray("diagnostic_sources") { add("system_prompt"); add("worldbook") }
            },
        )
        val bodyPart = UIMessagePart.Text(
            "private body status",
            metadata = buildJsonObject {
                put("orbis_body_status_projection", "v1")
                put("source", "orbis_body_status")
                put("request_only", true)
            },
        )
        val memPart = UIMessagePart.Text(
            "private recalled memory",
            metadata = buildJsonObject {
                put("orbis_local_memory_projection", true)
                put("source", "orbis_local_memory")
                put("request_only", true)
            },
        )

        // Round 1 (stream): system+worldbook + user+memory+body
        val turn1 = listOf(
            UIMessage.system("").copy(parts = listOf(sysPart)),
            UIMessage.user("").copy(parts = listOf(UIMessagePart.Text("private human 1"), memPart, bodyPart)),
        )
        api.stream(provider, turn1, params).toList()

        // Round 2 (generate): instructions unchanged, tail user changes (body_status + local_memory)
        val turn2 = listOf(
            UIMessage.system("").copy(parts = listOf(sysPart)),
            UIMessage.user("private human 1"),
            UIMessage.assistant("收到"),
            UIMessage.user("").copy(parts = listOf(UIMessagePart.Text("private human 2"), memPart.copy(text = "private memory 2"), bodyPart)),
        )
        val gen2 = api.generate(provider, turn2, params.copy(orbisTurnId = "turn_2"))
        assertEquals(0, gen2.usage?.cachedTokens)
        assertEquals(true, gen2.usage?.cachedTokensReported)

        // Round 3 (stream): worldbook entry in instructions drops -> firstChangedMessage == 0 with worldbook attribution
        val sysPartChanged = sysPart.copy(text = "private system instruction without worldbook")
        val turn3 = listOf(
            UIMessage.system("").copy(parts = listOf(sysPartChanged)),
            UIMessage.user("private human 1"),
            UIMessage.assistant("收到"),
            UIMessage.user("private human 2"),
        )
        api.stream(provider, turn3, params.copy(orbisTurnId = "turn_3")).toList()

        assertEquals(6, observations.size)
        val r1Req = observations[0]; val r1Use = observations[1]
        val r2Req = observations[2]; val r2Use = observations[3]
        val r3Req = observations[4]; val r3Use = observations[5]

        assertEquals("chatgpt_plan_responses", r1Req.protocol)
        assertEquals("request", r1Req.phase)
        assertEquals("usage", r1Use.phase)
        assertEquals(r1Req.slot, r1Use.slot)
        assertEquals(1, r1Use.sequence)
        assertEquals(0, r1Use.cachedTokens)
        assertEquals(19626, r1Use.promptTokens)
        assertEquals(19000, r1Use.usageSnapshots.single().fields["input_tokens_details.cache_write_tokens"])
        assertEquals(0, r1Use.usageSnapshots.single().fields["input_tokens_details.cached_tokens"])

        // Section byte accounting invariant: instructions + history + tail == messageBytes, toolsBytes > 0
        assertTrue((r1Req.instructionsBytes ?: 0) > 0)
        assertTrue((r1Req.toolsBytes ?: 0) > 0)
        assertEquals(0, r1Req.historyBytes)
        assertTrue((r1Req.tailBytes ?: 0) > 0)
        assertEquals(r1Req.messageBytes, (r1Req.instructionsBytes ?: 0) + (r1Req.historyBytes ?: 0) + (r1Req.tailBytes ?: 0))

        // Round 2: instructions matched (commonMessages == 1), first changed is index 1 (previous had local_memory + body_status)
        assertEquals(r1Req.slot, r2Req.slot)
        assertEquals(2, r2Req.sequence)
        assertTrue(r2Req.toolsSame)
        assertEquals(1, r2Req.commonMessages)
        assertEquals(1, r2Req.firstChangedMessage)
        assertEquals(listOf("body_status", "local_memory", "user"), r2Req.previousChangedSources)
        assertTrue((r2Req.historyBytes ?: 0) > 0)
        assertEquals(r2Req.messageBytes, (r2Req.instructionsBytes ?: 0) + (r2Req.historyBytes ?: 0) + (r2Req.tailBytes ?: 0))
        assertEquals(0, r2Use.cachedTokens)

        // Round 3: instructions changed -> firstChangedMessage == 0 with worldbook attribution, usage captures hit + write
        assertEquals(3, r3Req.sequence)
        assertEquals(0, r3Req.firstChangedMessage)
        assertEquals("system", r3Req.firstChangedRole)
        assertEquals(listOf("system_prompt", "worldbook"), r3Req.firstChangedSources)
        assertEquals(19200, r3Use.cachedTokens)
        assertEquals(400, r3Use.usageSnapshots.single().fields["input_tokens_details.cache_write_tokens"])

        // Zero secrets or raw private text anywhere in serialized observations
        val serialized = observations.joinToString("\n") { Json.encodeToString(it) }
        for (secret in listOf(
            "oaiapp_private_account_id",
            "secret-siwc-access-token",
            "private-conversation-uuid",
            "private system instruction",
            "private body status",
            "private recalled memory",
            "private human 1",
            "private_orbis_tool_secret",
            "gpt-6.3-astra",
            "req_0123456789abcdef",
        )) {
            assertFalse("Secret leaked into diagnostics: $secret", serialized.contains(secret))
        }
        // Wire request body must stay faithful to SIWC contract (no unexpected prompt_cache_key injected)
        assertFalse(wires.any { it.containsKey("prompt_cache_key") })
        assertEquals(3, session.untrackCalls)
    }

    @Test fun `disabled toggle emits zero observations and keeps wire body identical`() = runBlocking {
        val wiresOn = mutableListOf<JsonObject>()
        val wiresOff = mutableListOf<JsonObject>()
        val observations = mutableListOf<PrefixObservation>()
        val messages = listOf(UIMessage.system("sys"), UIMessage.user("hi"))
        val params = TextGenerationParams(
            model = Model(modelId = "gpt-6.3-astra"),
            orbisConversationId = "conv-1",
            onPrefixObservation = { observations.add(it) },
        )
        ChatGptPlanAPI(
            session = FakePlanSession(),
            client = mockClient(wiresOff) { sseCompleted(100, 5, 0) },
            prefixProbe = DeepSeekPrefixProbe(),
            endpointUrl = "https://synthetic.invalid/v1/responses",
        ).stream(ProviderSetting.OpenAI(chatGptAccountId = "acct", cacheDiagnostics = false), messages, params).toList()

        assertTrue(observations.isEmpty())

        ChatGptPlanAPI(
            session = FakePlanSession(),
            client = mockClient(wiresOn) { sseCompleted(100, 5, 0) },
            prefixProbe = DeepSeekPrefixProbe(),
            endpointUrl = "https://synthetic.invalid/v1/responses",
        ).stream(ProviderSetting.OpenAI(chatGptAccountId = "acct", cacheDiagnostics = true), messages, params).toList()

        assertEquals(2, observations.size)
        assertEquals(wiresOff.single(), wiresOn.single())
    }

    @Test fun `throwing diagnostics callback never breaks plan response and failed streams never emit usage`() = runBlocking {
        val throwingApi = ChatGptPlanAPI(
            session = FakePlanSession(),
            client = mockClient(mutableListOf()) { sseCompleted(120, 4, 80) },
            prefixProbe = DeepSeekPrefixProbe(),
            endpointUrl = "https://synthetic.invalid/v1/responses",
        )
        val result = throwingApi.generate(
            ProviderSetting.OpenAI(chatGptAccountId = "acct", cacheDiagnostics = true),
            listOf(UIMessage.user("hi")),
            TextGenerationParams(
                model = Model(modelId = "gpt-6.3-astra"),
                orbisConversationId = "conv-throw",
                onPrefixObservation = { error("boom from diagnostics") },
            ),
        )
        assertEquals(80, result.usage?.cachedTokens)

        // Incomplete response must not emit usage observation
        val observed = mutableListOf<PrefixObservation>()
        val incompletePayload = """data: {"type":"response.incomplete","response":{"status":"incomplete","usage":{"input_tokens":100,"output_tokens":2,"input_tokens_details":{"cached_tokens":50}}}}""" + "\n\n"
        val failingApi = ChatGptPlanAPI(
            session = FakePlanSession(),
            client = mockClient(mutableListOf()) { incompletePayload },
            prefixProbe = DeepSeekPrefixProbe(),
            endpointUrl = "https://synthetic.invalid/v1/responses",
        )
        assertThrows(ChatGptPlanFailure::class.java) {
            runBlocking {
                failingApi.stream(
                    ProviderSetting.OpenAI(chatGptAccountId = "acct", cacheDiagnostics = true),
                    listOf(UIMessage.user("hi")),
                    TextGenerationParams(
                        model = Model(modelId = "gpt-6.3-astra"),
                        orbisConversationId = "conv-fail",
                        onPrefixObservation = { observed.add(it) },
                    ),
                ).toList()
            }
        }
        assertEquals(listOf("request"), observed.map { it.phase })
    }

    @Test fun `synchronous revocation before dispatch emits zero observations and makes zero http calls`() {
        val wires = mutableListOf<JsonObject>()
        val observed = mutableListOf<PrefixObservation>()
        val api = ChatGptPlanAPI(
            session = FakePlanSession(revokeImmediately = true),
            client = mockClient(wires) { sseCompleted(100, 5, 0) },
            prefixProbe = DeepSeekPrefixProbe(),
            endpointUrl = "https://synthetic.invalid/v1/responses",
        )
        assertThrows(ChatGptPlanFailure::class.java) {
            runBlocking {
                api.stream(
                    ProviderSetting.OpenAI(chatGptAccountId = "acct", cacheDiagnostics = true),
                    listOf(UIMessage.user("hi")),
                    TextGenerationParams(
                        model = Model(modelId = "gpt-6.3-astra"),
                        orbisConversationId = "conv-revoked",
                        onPrefixObservation = { observed.add(it) },
                    ),
                ).toList()
            }
        }
        assertTrue(wires.isEmpty())
        assertTrue(observed.isEmpty())
    }

    @Test fun `failure allowlist recognizes prompt cache diagnostic parameters`() {
        assertEquals("prompt_cache_key", ChatGptPlanFailure.safeParameter("prompt_cache_key"))
        assertEquals("prompt_cache_options", ChatGptPlanFailure.safeParameter("prompt_cache_options"))
        assertEquals("prompt_cache_retention", ChatGptPlanFailure.safeParameter("prompt_cache_retention"))
    }

    @Test fun `ordinary ResponseAPI also records worldbook source hints, section bytes, and cache_write_tokens`() = runBlocking {
        val callIndex = AtomicInteger(0)
        val nonStreamResp = """{"id":"r1","model":"gpt-6.3-astra","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"ok"}]}],"usage":{"input_tokens":5000,"output_tokens":3,"total_tokens":5003,"input_tokens_details":{"cached_tokens":0,"cache_write_tokens":4800}}}"""
        val streamResp = sseCompleted(inputTokens = 5100, outputTokens = 4, cachedTokens = 4800, cacheWriteTokens = 200)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val idx = callIndex.getAndIncrement()
            val bodyStr = if (idx == 0) nonStreamResp else streamResp
            val media = if (idx == 0) "application/json" else "text/event-stream"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(bodyStr.toResponseBody(media.toMediaType())).build()
        }.build()
        val api = ResponseAPI(client)
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://synthetic.invalid/v1",
            apiKey = "sk-synthetic-secret",
            useResponseApi = true,
            cacheDiagnostics = true,
        )
        val observed = mutableListOf<PrefixObservation>()
        val params = TextGenerationParams(
            model = Model(modelId = "gpt-6.3-astra"),
            orbisConversationId = "resp-conv-${System.nanoTime()}",
            onPrefixObservation = { observed.add(it) },
        )
        val sys1 = UIMessage.system("").copy(parts = listOf(UIMessagePart.Text("private sys v1", buildJsonObject {
            put("source", "orbis_prompt_injection")
            putJsonArray("diagnostic_sources") { add("system_prompt"); add("worldbook") }
        })))
        val sys2 = UIMessage.system("").copy(parts = listOf(UIMessagePart.Text("private sys v2", buildJsonObject {
            put("source", "orbis_prompt_injection")
            putJsonArray("diagnostic_sources") { add("system_prompt"); add("worldbook") }
        })))
        api.generateText(provider, listOf(sys1, UIMessage.user("u1")), params)
        api.streamText(provider, listOf(sys2, UIMessage.user("u1")), params).toList()

        assertEquals(4, observed.size)
        assertEquals("openai_responses", observed[0].protocol)
        assertEquals(4800, observed[1].usageSnapshots.single().fields["input_tokens_details.cache_write_tokens"])
        assertEquals(0, observed[2].firstChangedMessage)
        assertEquals(listOf("system_prompt", "worldbook"), observed[2].firstChangedSources)
        assertEquals(4800, observed[3].cachedTokens)
        assertEquals(200, observed[3].usageSnapshots.single().fields["input_tokens_details.cache_write_tokens"])
    }

    @Test fun `plan stream enforces terminal usage ordering, cancellation hygiene, and revoke-before-http across malformed and raced streams`() = runBlocking {
        class ControllableSession : ChatGptPlanSession {
            @Volatile var revoke: () -> Unit = {}
            val untracks = AtomicInteger(0)
            override suspend fun accessToken(accountId: String): String = "FLOW53SECRET-TOKEN"
            override fun track(accountId: String, token: String, onRevoked: () -> Unit): String {
                revoke = onRevoked
                return "track-local"
            }
            override fun untrack(tracking: String) { untracks.incrementAndGet() }
        }

        data class RunOutcome(
            val outcome: String,
            val phases: List<String>,
            val httpCalls: Int,
            val untrackCalls: Int,
            val leaked: Boolean,
        )

        suspend fun runCase(label: String, payload: String, code: Int = 200): RunOutcome = supervisorScope {
            val session = ControllableSession()
            val entries = CopyOnWriteArrayList<PrefixObservation>()
            val gate = CountDownLatch(1)
            val block = label in setOf("cancel-buffered", "revoke-buffered")
            val reading = CompletableDeferred<Unit>()
            val closed = CompletableDeferred<Unit>()
            val httpCalls = AtomicInteger(0)
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                httpCalls.incrementAndGet()
                val source = object : ForwardingSource(Buffer().writeUtf8(payload)) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (block) {
                            reading.complete(Unit)
                            check(gate.await(6, TimeUnit.SECONDS))
                        }
                        return super.read(sink, byteCount)
                    }
                    override fun close() {
                        super.close()
                        closed.complete(Unit)
                    }
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("FLOW53SECRET-HTTP")
                    .header("x-request-id", "FLOW53SECRET-ID")
                    .body(source.buffer().asResponseBody((if (code == 200) "text/event-stream" else "application/json").toMediaType()))
                    .build()
            }.build()
            val api = ChatGptPlanAPI(session, client, DeepSeekPrefixProbe(), "https://synthetic.invalid/v1/responses")
            val config = ProviderSetting.OpenAI(chatGptAccountId = "FLOW53SECRET-ACCOUNT", cacheDiagnostics = true)
            val params = TextGenerationParams(
                model = Model(modelId = "gpt-6.3-astra"),
                orbisConversationId = "FLOW53SECRET-CONV",
                onPrefixObservation = { obs ->
                    entries += obs
                    if (label == "throw-${obs.phase}") error("FLOW53SECRET-THROW")
                    if (label == "revoke-${obs.phase}") session.revoke()
                },
            )
            val messages = listOf(UIMessage.system("FLOW53SECRET-SYS"), UIMessage.user("FLOW53SECRET-USER"))
            try {
                val task = async {
                    if (label.startsWith("throw-")) {
                        check(api.generate(config, messages, params).usage?.cachedTokens == 4)
                    } else {
                        api.stream(config, messages, params).toList()
                    }
                    "ok"
                }
                if (block) {
                    withTimeout(4500) { reading.await() }
                    if (label == "cancel-buffered") task.cancelAndJoin() else session.revoke()
                    gate.countDown()
                }
                val error = runCatching { withTimeout(4500) { task.await() } }.exceptionOrNull()
                if (httpCalls.get() > 0) withTimeout(4500) { closed.await() }
                val outcome = when (error) {
                    null -> "ok"
                    is CancellationException -> "job-cancel"
                    is ChatGptPlanFailure -> error.kind.toString()
                    else -> error.javaClass.simpleName
                }
                val leaked = (entries.joinToString { Json.encodeToString(it) } + error?.stackTraceToString())
                    .contains("FLOW53SECRET")
                RunOutcome(outcome, entries.map { it.phase }, httpCalls.get(), session.untracks.get(), leaked)
            } finally {
                gate.countDown()
                client.dispatcher.executorService.shutdown()
            }
        }

        val delta = """data: {"type":"response.output_text.delta","item_id":"msg_1","delta":"FLOW53SECRET-ASSISTANT"}""" + "\n\n"
        val terminal = """data: {"type":"response.completed","response":{"id":"resp_synthetic","status":"completed","usage":{"input_tokens":10,"output_tokens":2,"input_tokens_details":{"cached_tokens":4,"other":"FLOW53SECRET-VALUE"}}}}""" + "\n\n"

        val ok = runCase("ok", delta + terminal)
        assertEquals("ok", ok.outcome)
        assertEquals(listOf("request", "usage"), ok.phases)
        assertEquals(1, ok.httpCalls)
        assertEquals(1, ok.untrackCalls)
        assertFalse(ok.leaked)

        for (label in listOf("throw-request", "throw-usage")) {
            val res = runCase(label, delta + terminal)
            assertEquals(label, "ok", res.outcome)
            assertEquals(label, listOf("request", "usage"), res.phases)
            assertEquals(label, 1, res.untrackCalls)
            assertFalse(label, res.leaked)
        }

        val revokeReq = runCase("revoke-request", delta + terminal)
        assertEquals("CANCELLED", revokeReq.outcome)
        assertEquals(listOf("request"), revokeReq.phases)
        assertEquals(0, revokeReq.httpCalls)
        assertEquals(1, revokeReq.untrackCalls)
        assertFalse(revokeReq.leaked)

        val cancelBuffered = runCase("cancel-buffered", terminal)
        assertEquals("job-cancel", cancelBuffered.outcome)
        assertEquals(listOf("request"), cancelBuffered.phases)
        assertEquals(1, cancelBuffered.untrackCalls)
        assertFalse(cancelBuffered.leaked)

        val revokeBuffered = runCase("revoke-buffered", terminal)
        assertEquals("CANCELLED", revokeBuffered.outcome)
        assertEquals(listOf("request"), revokeBuffered.phases)
        assertEquals(1, revokeBuffered.untrackCalls)
        assertFalse(revokeBuffered.leaked)

        val badId = runCase("bad-id", delta + terminal.replace("\"resp_synthetic\"", "{}"))
        assertEquals("PROTOCOL", badId.outcome)
        assertEquals(listOf("request"), badId.phases)
        assertFalse(badId.leaked)

        val badModel = runCase("bad-model", delta + terminal.replace("\"resp_synthetic\"", "\"resp_synthetic\",\"model\":[]"))
        assertEquals("PROTOCOL", badModel.outcome)
        assertEquals(listOf("request"), badModel.phases)
        assertFalse(badModel.leaked)

        val badTool = runCase("bad-tool", terminal.replace("\"status\"", """"output":[{"type":"function_call","name":"FLOW53SECRET-TOOL","namespace":"other"}],"status""""))
        assertEquals("CAPABILITY", badTool.outcome)
        assertEquals(listOf("request"), badTool.phases)
        assertFalse(badTool.leaked)

        val headerOnly = runCase("header-only", "event: response.completed\n" + delta)
        assertEquals("PROTOCOL", headerOnly.outcome)
        assertEquals(listOf("request"), headerOnly.phases)
        assertFalse(headerOnly.leaked)

        val dup = runCase("duplicate", delta + terminal + terminal)
        assertEquals("ok", dup.outcome)
        assertEquals(listOf("request", "usage"), dup.phases)
        assertFalse(dup.leaked)

        val eof = runCase("eof", delta)
        assertEquals("PROTOCOL", eof.outcome)
        assertEquals(listOf("request"), eof.phases)

        val done = runCase("done", delta + "data: [DONE]\n\n")
        assertEquals("PROTOCOL", done.outcome)
        assertEquals(listOf("request"), done.phases)

        val sseFailed = runCase("sse-failed", delta + """data: {"type":"response.failed","response":{"error":{"message":"FLOW53SECRET-ERROR","code":"FLOW53SECRET-CODE","param":"FLOW53SECRET-PARAM"}}}""" + "\n\n")
        assertEquals(listOf("request"), sseFailed.phases)
        assertFalse(sseFailed.leaked)

        val httpFailed = runCase("http-failed", """{"error":{"message":"FLOW53SECRET-ERROR","param":"FLOW53SECRET-PARAM"}}""", code = 400)
        assertEquals(listOf("request"), httpFailed.phases)
        assertFalse(httpFailed.leaked)
    }

    @Test fun `custom Responses input cannot inherit source labels from same-caption photos`() {
        val api = ResponseAPI(OkHttpClient())
        val provider = ProviderSetting.OpenAI(baseUrl = "https://synthetic.invalid/v1", cacheDiagnostics = true)
        val params = TextGenerationParams(
            model = Model(modelId = "gpt-6.3-astra"),
            orbisConversationId = "test-overridden-photos",
            onPrefixObservation = {},
        )
        val marked = UIMessagePart.Text("same", buildJsonObject { put("source", "orbis_local_memory") })
        val messages = listOf(
            UIMessage.system("keep"),
            UIMessage.user("").copy(parts = listOf(marked, UIMessagePart.Image("https://synthetic.invalid/b"))),
            UIMessage.assistant("middle"),
            UIMessage.user("").copy(parts = listOf(UIMessagePart.Text("same"), UIMessagePart.Image("https://synthetic.invalid/a"))),
        )
        for (stream in listOf(true, false)) {
            val probe = DeepSeekPrefixProbe()
            val original = api.buildRequestBody(provider, messages, params, stream)
            val swapped = JsonArray(original.getValue("input").jsonArray.reversed())
            val custom = params.copy(customBody = listOf(CustomBody("input", swapped)))
            val replaced = api.buildRequestBody(provider, messages, custom, stream)
            assertEquals(swapped, replaced["input"])
            requireNotNull(observeResponsesPrefix(provider, params, original, messages, probe = probe))
            val changed = requireNotNull(observeResponsesPrefix(provider, custom, replaced, messages, probe = probe))
            assertEquals(1, changed.firstChangedMessage)
            assertEquals(listOf("local_memory"), changed.previousChangedSources)
            assertEquals(listOf("user"), changed.firstChangedSources)
        }
    }

    @Test fun `positional source hints prevent duplicate-text misattribution and responses string input is observed`() {
        val api = ResponseAPI(OkHttpClient())
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://synthetic.invalid/v1",
            apiKey = "MASK_key",
            chatGptAccountId = "MASK_account",
            cacheDiagnostics = true,
        )
        val seen = mutableListOf<PrefixObservation>()
        val params = TextGenerationParams(
            model = Model(modelId = "gpt-6.3-astra", abilities = listOf(ModelAbility.TOOL)),
            orbisConversationId = "MASK_conversation",
            onPrefixObservation = { seen.add(it) },
        )
        val probe = DeepSeekPrefixProbe()
        fun part(text: String, source: String) = UIMessagePart.Text(text, buildJsonObject { put("source", source) })
        fun userMsg(vararg parts: UIMessagePart) = UIMessage.user("").copy(parts = parts.toList())
        fun dupMessages(firstText: String) = listOf(
            userMsg(UIMessagePart.Text(firstText), UIMessagePart.Image("https://synthetic.invalid/MASK_a")),
            UIMessage.assistant("MASK_mid"),
            userMsg(part("MASK_dup", "orbis_local_memory"), UIMessagePart.Image("https://synthetic.invalid/MASK_b")),
        )

        for (plan in listOf(true, false)) {
            fun payload(msgs: List<UIMessage>) =
                if (plan) buildChatGptPlanRequestBody(api, provider, msgs, params)
                else api.buildRequestBody(provider, msgs, params, false)
            val suffix = if (plan) "plan_dup" else "responses_dup"
            val d0 = dupMessages("MASK_orig")
            val d1 = dupMessages("MASK_dup")
            assertNotNull(observeResponsesPrefix(provider, params, payload(d0), d0, slotSuffix = suffix, probe = probe))
            val obs = requireNotNull(observeResponsesPrefix(provider, params, payload(d1), d1, slotSuffix = suffix, probe = probe))
            assertEquals("plan=$plan", 0, obs.firstChangedMessage)
            assertEquals("plan=$plan", "user", obs.firstChangedRole)
            assertEquals("plan=$plan", listOf("user"), obs.firstChangedSources)
            assertEquals("plan=$plan", listOf("user"), obs.previousChangedSources)
        }

        // Ordinary Responses API with customBody("input", JsonPrimitive(...)) must observe wire string input changes
        val baseMessages = listOf(UIMessage.user("MASK_input"))
        fun customStringInput(value: String) = api.buildRequestBody(
            provider,
            baseMessages,
            params.copy(customBody = listOf(CustomBody("input", JsonPrimitive(value)))),
            false,
        )
        val bodyA = customStringInput("MASK_input_a")
        val bodyB = customStringInput("MASK_input_b")
        val obsA = requireNotNull(observeResponsesPrefix(provider, params, bodyA, baseMessages, slotSuffix = "custom_str", probe = probe))
        val obsB = requireNotNull(observeResponsesPrefix(provider, params, bodyB, baseMessages, slotSuffix = "custom_str", probe = probe))
        assertEquals(1, obsA.messageCount)
        assertTrue((obsA.tailBytes ?: 0) > 0)
        assertEquals(obsA.messageBytes, (obsA.instructionsBytes ?: 0) + (obsA.historyBytes ?: 0) + (obsA.tailBytes ?: 0))
        assertEquals(1, obsB.messageCount)
        assertTrue((obsB.tailBytes ?: 0) > 0)
        assertEquals(0, obsB.firstChangedMessage)
        assertEquals("user", obsB.firstChangedRole)
        assertEquals(listOf("user"), obsB.firstChangedSources)
        assertTrue(obsB.optionsSame)
        assertEquals(obsB.messageBytes, (obsB.instructionsBytes ?: 0) + (obsB.historyBytes ?: 0) + (obsB.tailBytes ?: 0))

        assertTrue(seen.none { obs ->
            val raw = Json.encodeToString(obs)
            "MASK_" in raw || "synthetic.invalid" in raw || "gpt-6.3-astra" in raw
        })
    }
}
