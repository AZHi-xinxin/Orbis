package me.rerere.rikkahub.data.ai.compaction

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.GenerationContextSelection
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import me.rerere.rikkahub.data.model.OrbisReasoningExperimentRequest
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Real provider API and finite localhost HTTP. No model, Koin, app settings or private data. */
@RunWith(AndroidJUnit4::class)
class ReasoningCompactionProviderLoopbackDeviceTest {
    @Test(timeout = 30_000)
    fun realProviderPreservesCurrentToolPairThenUsesSummaryAtNextHumanTurn() = runBlocking {
        val authored = "我想：\nSynthetic authored example.\n\n正文：\nComplete synthetic summary.\nSecond summary paragraph."
        val summaryText = "Complete synthetic summary.\nSecond summary paragraph."
        val source = listOf(UIMessage.user("Synthetic old human turn."))
        val system = UIMessage.system("Synthetic stable system.")
        val call = UIMessagePart.Tool("synthetic-loopback-compact", "compact", "{}")
        val response = UIMessage.assistant(authored).copy(parts = listOf(
            UIMessagePart.Reasoning("Native provider reasoning, not the example."), UIMessagePart.Text(authored), call,
        ))
        val pending = OrbisReasoningExperimentRequest("synthetic-loopback-request", 1, 1L,
            "synthetic-loopback-chat", "synthetic-loopback-assistant")
        fun compact(experiment: Boolean): CompactionReplacement {
            val ordinary = prepareCompaction(Json.parseToJsonElement("{\"keep_recent\":0}"), source, response)
            // Reconstruct a legacy stored experiment directly; the current control has one switch.
            val prepared = if (experiment) prepareReasoningCompaction(ordinary.summary, authored, pending).let {
                ordinary.copy(summary = it.summary, reasoningExperimentAudit = it.audit)
            } else ordinary
            val completed = response.copy(parts = response.parts.map {
                if (it is UIMessagePart.Tool) it.copy(output = listOf(UIMessagePart.Text("prepared"))) else it
            })
            return buildCompactionReplacement(prepared, source + completed, call.toolCallId)
        }
        val replacement = compact(true)
        val storedBefore = Json.encodeToString(replacement.messages)
        val snapshot = GenerationInputSnapshot()
        snapshot.initializeInput { listOf(system) + source }
        val tools = replacement.messages.last().getTools()
        val continuation = snapshot.prepareCompactionInput(replacement.messages, response, tools, response.id)
        snapshot.acceptCompactionInput(continuation, response, tools, response.id)
        val current = snapshot.input { error("Must keep the accepted request snapshot.") }
        val next = UIMessage.user("Synthetic next human turn.")
        val nextInput = listOf(system) + GenerationContextSelection(replacement.messages + next, 0,
            reasoningExperimentProjection = true).requestMessages()
        val ordinary = compact(false)
        val ordinaryInput = listOf(system) + GenerationContextSelection(ordinary.messages + next, 0,
            reasoningExperimentProjection = true).requestMessages()

        CaptureServer(3).use { server ->
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
                .followRedirects(false).followSslRedirects(false)
                .callTimeout(5, TimeUnit.SECONDS).connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS).writeTimeout(5, TimeUnit.SECONDS)
                .addInterceptor { chain ->
                    check(chain.request().url.host == "127.0.0.1" && chain.request().url.port == server.port)
                    chain.proceed(chain.request())
                }.build()
            try {
                val api = ChatCompletionsAPI(client, KeyRoulette.default())
                val provider = ProviderSetting.OpenAI(baseUrl = "http://127.0.0.1:${server.port}/v1",
                    apiKey = "synthetic-local-key", includeHistoryReasoning = true)
                val params = TextGenerationParams(
                    Model(modelId = "deepseek-v4-pro", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
                    tools = listOf(Tool("compact", "Synthetic declaration.", execute = { error("No tool execution in fixture.") })),
                )
                for (input in listOf(current, nextInput, ordinaryInput)) {
                    val result = withTimeout(6_000) { api.generateText(provider, input, params) }
                    assertEquals("Synthetic response.", result.message.toText())
                    assertEquals("stop", result.finishReason)
                }
                server.awaitComplete()
                val received = server.requests.toList().map { body ->
                    body.getValue("messages").jsonArray.map { it.jsonObject }
                }
                fun roles(messages: List<JsonObject>) = messages.map { it.getValue("role").jsonPrimitive.content }
                assertEquals(3, received.size)
                assertEquals(listOf("system", "assistant", "assistant", "tool"), roles(received[0]))
                assertEquals(JsonPrimitive("Synthetic authored example."), received[0][1]["reasoning_content"])
                assertEquals(JsonPrimitive(summaryText), received[0][1]["content"])
                assertEquals(JsonPrimitive("Native provider reasoning, not the example."), received[0][2]["reasoning_content"])
                assertEquals(JsonPrimitive(call.toolCallId), received[0][2]["tool_calls"]!!.jsonArray.single().jsonObject["id"])
                assertEquals(JsonPrimitive(call.toolCallId), received[0][3]["tool_call_id"])
                val receipt = Json.parseToJsonElement(received[0][3].getValue("content").jsonPrimitive.content).jsonObject
                assertEquals(JsonPrimitive("compacted"), receipt["status"])
                assertEquals(JsonPrimitive(true), receipt["reasoning_experiment"]!!.jsonObject["has_template"])
                assertEquals(listOf("system", "assistant", "user"), roles(received[1]))
                assertEquals(JsonPrimitive("Synthetic authored example."), received[1][1]["reasoning_content"])
                assertEquals(JsonPrimitive(summaryText), received[1][1]["content"])
                assertEquals(JsonPrimitive(next.toText()), received[1].last()["content"])
                assertFalse(received[1].any { "tool_calls" in it || "tool_call_id" in it })
                assertEquals(listOf("system", "assistant", "assistant", "tool", "user"), roles(received[2]))
                assertEquals(JsonPrimitive(authored), received[2][1]["content"])
                assertEquals(JsonPrimitive(""), received[2][1]["reasoning_content"])
                assertEquals(JsonPrimitive(call.toolCallId), received[2][3]["tool_call_id"])
                assertEquals(storedBefore, Json.encodeToString(replacement.messages))
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdownNow()
            }
        }
    }

    private class CaptureServer(private val count: Int) : Closeable {
        private val server = ServerSocket().apply {
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            soTimeout = 5_000
        }
        val port: Int get() = server.localPort
        val requests = Collections.synchronizedList(mutableListOf<JsonObject>())
        private val failure = AtomicReference<Throwable?>()
        private val worker = thread(name = "reasoning-compaction-loopback-$port", isDaemon = true) {
            try {
                repeat(count) {
                    server.accept().use { socket ->
                        check(socket.inetAddress.isLoopbackAddress)
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().buffered()
                        fun line(): String {
                            val out = ByteArrayOutputStream()
                            while (true) {
                                val value = input.read()
                                check(value >= 0) { "Unexpected request EOF." }
                                if (value == 10) break
                                check(out.size() < 8_192) { "Header line is too long." }
                                out.write(value)
                            }
                            return out.toString(Charsets.US_ASCII.name()).removeSuffix("\r")
                        }
                        check(line() == "POST /v1/chat/completions HTTP/1.1")
                        val headers = mutableMapOf<String, String>()
                        var headerCount = 0
                        while (true) {
                            val value = line()
                            if (value.isEmpty()) break
                            check(++headerCount <= 64)
                            headers[value.substringBefore(':').lowercase()] = value.substringAfter(':').trim()
                        }
                        check(headers["authorization"] == "Bearer synthetic-local-key")
                        check("transfer-encoding" !in headers)
                        val size = checkNotNull(headers["content-length"]).toInt()
                        check(size in 1..131_072)
                        val bytes = ByteArray(size)
                        var offset = 0
                        while (offset < size) {
                            val read = input.read(bytes, offset, size - offset)
                            check(read > 0)
                            offset += read
                        }
                        requests += Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
                        val payload = """{"id":"synthetic-response","model":"deepseek-v4-pro","choices":[{"message":{"role":"assistant","content":"Synthetic response."},"finish_reason":"stop"}]}"""
                            .toByteArray(Charsets.UTF_8)
                        val head = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                        socket.getOutputStream().apply {
                            write(head.toByteArray(Charsets.US_ASCII)); write(payload); flush()
                        }
                    }
                }
            } catch (error: Throwable) {
                failure.set(error)
            }
        }

        fun awaitComplete() {
            worker.join(2_000)
            failure.get()?.let { throw AssertionError("Synthetic loopback failed.", it) }
            check(!worker.isAlive && requests.size == count) { "Incomplete synthetic HTTP capture." }
        }

        override fun close() {
            server.close()
            worker.join(2_000)
        }
    }
}
