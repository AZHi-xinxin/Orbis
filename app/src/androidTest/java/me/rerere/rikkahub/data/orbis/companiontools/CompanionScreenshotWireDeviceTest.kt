package me.rerere.rikkahub.data.orbis.companiontools

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lover.connect.CompanionToolDescriptor
import com.lover.connect.CompanionToolImage
import com.lover.connect.CompanionToolResult
import com.lover.connect.LcExternalRecoveryGate
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Synthetic solid-color pixels only. No screen capture, Koin, app settings, real tools or network.
 * Requires IsolatedGenerationLoopRunner so companion/background recovery stays closed.
 */
@RunWith(AndroidJUnit4::class)
class CompanionScreenshotWireDeviceTest {
    @Test fun nativeImageSurvivesTheActualOpenAiToolResultSerializer() = runBlocking {
        withSyntheticImage { imageFile ->
            val output = syntheticToolOutput(imageFile)
            val wire = serialize(output, listOf(Modality.TEXT, Modality.IMAGE))
            val receipt = wire.map { it.jsonObject }.single { it["role"] == JsonPrimitive("tool") }
            val content = receipt.getValue("content").jsonArray.map { it.jsonObject }
            assertTrue(content.any { it["type"] == JsonPrimitive("text") && it.getValue("text").jsonPrimitive.content.contains("synthetic raw observation") })
            val image = content.single { it["type"] == JsonPrimitive("image_url") }
            assertTrue(image.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,/9j/"))
            assertEquals("synthetic-screen-call", receipt.getValue("tool_call_id").jsonPrimitive.content)
            assertTrue(output.any { it is UIMessagePart.Image })
        }
    }

    @Test fun textOnlyModelGetsAnExplicitImageOmissionNotAnInventedCaption() = runBlocking {
        withSyntheticImage { imageFile ->
            val wire = serialize(syntheticToolOutput(imageFile), listOf(Modality.TEXT))
            val receipt = wire.map { it.jsonObject }.single { it["role"] == JsonPrimitive("tool") }
            val content = receipt.getValue("content").jsonPrimitive.content
            assertTrue(content.contains("synthetic raw observation"))
            assertTrue(content.contains("Image output omitted: current model does not support image input"))
            assertFalse(content.contains("data:image"))
        }
    }

    @Test fun nonStClaudeCompatHttpWireCarriesEncodedBitmapScreenshotInAttributedUserMessage() = runBlocking {
        withSyntheticImage { imageFile ->
            val output = syntheticToolOutput(imageFile)
            val captured = sendToolContinuationLoopback(output, advertiseSt = false)
            val wire = captured.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool", "user"), wire.map { it.getValue("role").jsonPrimitive.content })
            assertTrue(wire[2].getValue("content") is JsonPrimitive)
            assertFalse(wire[2].toString().contains("data:image"))
            val carrier = wire[3]
            assertEquals(JsonPrimitive("orbis_provider_image_data_v1"), carrier["name"])
            val content = carrier.getValue("content").jsonArray.map { it.jsonObject }
            assertTrue(content[0].getValue("text").jsonPrimitive.content.contains("\"source_role\":\"tool\""))
            assertTrue(content[1].getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,/9j/"))
        }
    }

    @Test fun stGatewayHttpWirePreservesToolMessageTailForSourceBinding() = runBlocking {
        withSyntheticImage { imageFile ->
            val output = syntheticToolOutput(imageFile)
            val captured = sendToolContinuationLoopback(output, advertiseSt = true, warmFirst = true)
            val wire = captured.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), wire.map { it.getValue("role").jsonPrimitive.content })
            assertTrue(wire.last().getValue("content").jsonArray.any {
                it.jsonObject["type"] == JsonPrimitive("image_url") &&
                    it.jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,/9j/")
            })
        }
    }

    @Test fun coldStartStGatewayPreservesToolTailWithoutWarmup() = runBlocking {
        withSyntheticImage { imageFile ->
            val output = syntheticToolOutput(imageFile)
            val captured = sendToolContinuationLoopback(output, advertiseSt = true, warmFirst = false)
            val wire = captured.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), wire.map { it.getValue("role").jsonPrimitive.content })
            assertTrue(wire.last().getValue("content").jsonArray.any {
                it.jsonObject["type"] == JsonPrimitive("image_url") &&
                    it.jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,/9j/")
            })
        }
    }

    @Test fun coldStartProbe503PreservesToolTailWithoutUserInjection() = runBlocking {
        withSyntheticImage { imageFile ->
            val output = syntheticToolOutput(imageFile)
            val captured = sendToolContinuationLoopback(
                output = output,
                advertiseSt = true,
                warmFirst = false,
                probeStatus503 = true,
            )
            val wire = captured.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), wire.map { it.getValue("role").jsonPrimitive.content })
            assertTrue(wire.last().getValue("content").jsonArray.any {
                it.jsonObject["type"] == JsonPrimitive("image_url") &&
                    it.jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,/9j/")
            })
        }
    }

    @Test fun coldStartProbe401AndAux200PreserveStToolTail() = runBlocking {
        withSyntheticImage { imageFile ->
            val output = syntheticToolOutput(imageFile)
            val captured = sendToolContinuationLoopback(
                output = output,
                advertiseSt = true,
                warmFirst = true,
                probeStatusCode = 401,
                auxWithoutStHeadersFirst = true,
            )
            val wire = captured.getValue("messages").jsonArray.map { it.jsonObject }
            assertEquals(listOf("user", "assistant", "tool"), wire.map { it.getValue("role").jsonPrimitive.content })
            assertTrue(wire.last().getValue("content").jsonArray.any {
                it.jsonObject["type"] == JsonPrimitive("image_url") &&
                    it.jsonObject.getValue("image_url").jsonObject.getValue("url").jsonPrimitive.content.startsWith("data:image/jpeg;base64,/9j/")
            })
        }
    }

    @Test fun toolExecutesOnceAcrossProbe503AndContinuationRetryOnDeviceWire() = runBlocking {
        val execCount = java.util.concurrent.atomic.AtomicInteger(0)
        val probeCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val chatIdx = java.util.concurrent.atomic.AtomicInteger(0)
        val capturedContinuations = java.util.Collections.synchronizedList(mutableListOf<JsonObject>())
        val server = ServerSocket().apply {
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            soTimeout = 10_000
        }
        val worker = thread(name = "device-single-exec-${server.localPort}", isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: java.net.SocketException) { break }
                socket.use { sock ->
                    sock.soTimeout = 5_000
                    val input = sock.getInputStream()
                    val buf = java.io.ByteArrayOutputStream()
                    while (true) {
                        val b = input.read(); if (b < 0) break; buf.write(b)
                        val a = buf.toByteArray(); val n = a.size
                        if (n >= 4 && a[n - 4] == '\r'.code.toByte() && a[n - 3] == '\n'.code.toByte() &&
                            a[n - 2] == '\r'.code.toByte() && a[n - 1] == '\n'.code.toByte()) break
                    }
                    if (buf.size() == 0) return@use
                    val lines = buf.toByteArray().toString(Charsets.ISO_8859_1).split("\r\n")
                    val path = lines.firstOrNull().orEmpty().split(' ').getOrNull(1).orEmpty()
                    val headers = lines.drop(1).filter { ':' in it }
                        .associate { l -> l.substringBefore(':').lowercase() to l.substringAfter(':').trim() }
                    val len = headers["content-length"]?.toInt() ?: 0
                    val bytes = ByteArray(len); var off = 0
                    while (off < len) { val r = input.read(bytes, off, len - off); if (r <= 0) break; off += r }
                    val reqJson = Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as JsonObject
                    val raw = if (path == "/v1/turns/thread-status") {
                        probeCalls.incrementAndGet()
                        val err = """{"error":"thread_status_unavailable"}"""
                        ("HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nContent-Length: ${err.toByteArray().size}\r\nConnection: close\r\n\r\n$err").toByteArray()
                    } else {
                        val msgs = reqJson.getValue("messages").jsonArray
                        if (msgs.any { it.jsonObject["role"] == JsonPrimitive("tool") }) capturedContinuations.add(reqJson)
                        when (chatIdx.getAndIncrement()) {
                            0 -> {
                                val b = """{"id":"t0","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"device_once_1","type":"function","function":{"name":"synthetic_snap","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${b.toByteArray().size}\r\nConnection: close\r\n\r\n$b").toByteArray()
                            }
                            1 -> {
                                val b = """{"error":{"message":"transient busy"}}"""
                                ("HTTP/1.1 503 Service Unavailable\r\nContent-Type: application/json\r\nContent-Length: ${b.toByteArray().size}\r\nConnection: close\r\n\r\n$b").toByteArray()
                            }
                            else -> {
                                val b = """{"id":"t2","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok once"},"finish_reason":"stop"}]}"""
                                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nX-ST-Turn-Control: st-turn-control/1\r\nContent-Length: ${b.toByteArray().size}\r\nConnection: close\r\n\r\n$b").toByteArray()
                            }
                        }
                    }
                    sock.getOutputStream().write(raw); sock.getOutputStream().flush()
                }
            }
        }
        try {
            val api = ChatCompletionsAPI(
                OkHttpClient.Builder().proxy(Proxy.NO_PROXY).connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build(),
                KeyRoulette.default(),
            )
            val tool = Tool(
                name = "synthetic_snap",
                description = "snap",
                parameters = { me.rerere.ai.core.InputSchema.Obj(JsonObject(emptyMap())) },
                execute = {
                    val c = execCount.incrementAndGet()
                    listOf(UIMessagePart.Text("""{"call":$c}"""), UIMessagePart.Image("data:image/jpeg;base64,/9j/DEVICE_ONCE"))
                },
            )
            val model = Model(
                modelId = "claude-opus-4-6-thinking",
                displayName = "claude-opus-4-6-thinking",
                type = ModelType.CHAT,
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                abilities = listOf(ModelAbility.TOOL),
            )
            val setting = ProviderSetting.OpenAI(name = "device-once", baseUrl = "http://127.0.0.1:${server.localPort}/v1", apiKey = "k-once-${server.localPort}")
            val params = TextGenerationParams(model = model, tools = listOf(tool), orbisConversationId = "conv-dev-once", maxTokens = 128)
            val snapshot = GenerationInputSnapshot()
            val r1 = api.generateText(setting, snapshot.input { listOf(UIMessage.user("snap")) }, params)
            val call = r1.message.parts.filterIsInstance<UIMessagePart.Tool>().single()
            snapshot.appendCompletedResponse(r1.message, listOf(call.copy(output = tool.execute(Json.parseToJsonElement(call.input)))))
            assertTrue(runCatching { api.generateText(setting, snapshot.input { error("reuse") }, params) }.isFailure)
            assertEquals(1, execCount.get())
            val finalRes = api.generateText(setting, snapshot.input { error("reuse retry") }, params)
            assertEquals("ok once", finalRes.message.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
            assertEquals(1, execCount.get())
            assertEquals(2, probeCalls.get())
            assertEquals(2, capturedContinuations.size)
            for (req in capturedContinuations) {
                assertEquals(listOf("user", "assistant", "tool"), req.getValue("messages").jsonArray.map { it.jsonObject.getValue("role").jsonPrimitive.content })
            }
        } finally {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    private suspend fun sendToolContinuationLoopback(
        output: List<UIMessagePart>,
        advertiseSt: Boolean,
        warmFirst: Boolean = true,
        probeStatus503: Boolean = false,
        probeStatusCode: Int? = null,
        auxWithoutStHeadersFirst: Boolean = false,
    ): JsonObject {
        val capturedToolChat = AtomicReference<JsonObject?>()
        val server = ServerSocket().apply {
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            soTimeout = 10_000
        }
        val worker = thread(name = "device-wire-loopback-${server.localPort}", isDaemon = true) {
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
                    val path = headerLines.firstOrNull().orEmpty().split(' ').getOrNull(1).orEmpty()
                    val headers = mutableMapOf<String, String>()
                    for (line in headerLines.drop(1)) {
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    val len = headers["content-length"]?.toInt() ?: 0
                    val bodyBytes = ByteArray(len)
                    var off = 0
                    while (off < len) {
                        val n = input.read(bodyBytes, off, len - off)
                        if (n <= 0) break
                        off += n
                    }
                    check(off == len) { "Truncated body: $off/$len" }
                    val reqJson = Json.parseToJsonElement(bodyBytes.toString(Charsets.UTF_8)) as JsonObject
                    val raw = if (path == "/v1/turns/thread-status") {
                        val effectiveErrCode = probeStatusCode ?: if (probeStatus503) 503 else null
                        if (effectiveErrCode != null) {
                            val errBody = """{"error":"probe_$effectiveErrCode"}"""
                            ("HTTP/1.1 $effectiveErrCode Probe Status\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${errBody.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$errBody").toByteArray(Charsets.UTF_8)
                        } else if (advertiseSt) {
                            val challenge = reqJson["challenge"]?.jsonPrimitive?.content.orEmpty()
                            val threadId = headers["x-st-thread-id"].orEmpty()
                            val probeResp = """{"protocol":"st-thread-recovery/1","external_tool_status":"unknown","challenge":"$challenge","model":"claude-opus-4-6-thinking","thread_id":"$threadId","state":"gateway_lane_idle","can_stop":false}"""
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nCache-Control: no-store\r\n" +
                                "Content-Length: ${probeResp.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$probeResp").toByteArray(Charsets.UTF_8)
                        } else {
                            "HTTP/1.1 404 Not Found\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}".toByteArray(Charsets.UTF_8)
                        }
                    } else {
                        val msgs = reqJson.getValue("messages").jsonArray
                        if (msgs.any { it.jsonObject["role"] == JsonPrimitive("tool") }) {
                            capturedToolChat.set(reqJson)
                        }
                        val isFirstTurn = msgs.size == 1
                        val body = if (isFirstTurn) {
                            """{"id":"t0","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"","tool_calls":[{"id":"synthetic-screen-call","type":"function","function":{"name":"companion_take_screenshot","arguments":"{}"}}]},"finish_reason":"tool_calls"}]}"""
                        } else {
                            """{"id":"t1","model":"claude-opus-4-6-thinking","choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
                        }
                        val isAuxReq = reqJson["model"]?.jsonPrimitive?.content?.endsWith("--auxiliary-no-memory") == true
                        val stHeader = if (advertiseSt && !isAuxReq) "X-ST-Turn-Control: st-turn-control/1\r\n" else ""
                        ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            stHeader +
                            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body").toByteArray(Charsets.UTF_8)
                    }
                    sock.getOutputStream().write(raw)
                    sock.getOutputStream().flush()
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
            val setting = ProviderSetting.OpenAI(
                name = "synthetic-device-compat",
                baseUrl = "http://127.0.0.1:${server.localPort}/v1",
                apiKey = "synthetic-key",
            )
            val model = Model(
                modelId = "claude-opus-4-6-thinking",
                displayName = "claude-opus-4-6-thinking",
                type = ModelType.CHAT,
                inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            )
            val params = TextGenerationParams(model = model, orbisConversationId = "device-conv", maxTokens = 128)
            if (warmFirst) {
                api.generateText(setting, listOf(UIMessage.user("Take a synthetic screenshot")), params)
            }
            if (auxWithoutStHeadersFirst) {
                val auxModel = model.copy(modelId = "${model.modelId}--auxiliary-no-memory")
                api.generateText(setting, listOf(UIMessage.user("aux title")), TextGenerationParams(model = auxModel, maxTokens = 64))
            }
            api.generateText(
                setting,
                listOf(
                    UIMessage.user("Take a synthetic screenshot"),
                    UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "synthetic-screen-call",
                                toolName = "companion_take_screenshot",
                                input = "{}",
                                output = output,
                            )
                        ),
                    ),
                ),
                params,
            )
            return checkNotNull(capturedToolChat.get())
        } finally {
            runCatching { server.close() }
            worker.join(2_000)
        }
    }

    private suspend fun syntheticToolOutput(file: File): List<UIMessagePart> {
        val descriptor = CompanionToolDescriptor("take_screenshot", "synthetic screen capture", """{"type":"object","properties":{}}""", "write", true)
        val tool = buildCompanionTools(listOf(descriptor), null, { "synthetic" },
            imagePart = { UIMessagePart.Image(file.toUri().toString()) }) { _, _, _ ->
                CompanionToolResult(true, "synthetic raw observation; no OCR and no actual phone capture",
                    images = listOf(CompanionToolImage("/9j/synthetic-not-used-by-file-writer", 64, 32)))
            }.single()
        assertTrue(tool.hostApproval!!.rememberable)
        assertFalse(tool.requiresFreshApproval(JsonObject(emptyMap())))
        return tool.execute(JsonObject(emptyMap()))
    }

    private fun serialize(output: List<UIMessagePart>, modalities: List<Modality>): JsonArray {
        val messages = listOf(UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool(
            toolCallId = "synthetic-screen-call", toolName = "companion_take_screenshot", input = "{}", output = output,
        ))))
        val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
        // Exercise the production serializer without a network request or a real provider credential.
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildMessages", List::class.java, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, List::class.java,
        ).apply { isAccessible = true }
        return method.invoke(api, messages, false, false, modalities) as JsonArray
    }

    private suspend fun withSyntheticImage(block: suspend (File) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        check(instrumentation is IsolatedGenerationLoopRunner)
        val owner = instrumentation.targetContext
        assertEquals(Application::class.java, owner.applicationContext.javaClass)
        assertFalse(LcExternalRecoveryGate.isAllowed())
        val root = owner.cacheDir.canonicalFile
        val directory = File(root, "stage29-screen-wire-${UUID.randomUUID()}").canonicalFile
        check(directory.parentFile == root && !directory.exists())
        check(directory.mkdir())
        try {
            val file = File(directory, "synthetic-solid.jpg")
            val bitmap = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.rgb(80, 100, 120))
                file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, it)) }
            } finally { bitmap.recycle() }
            block(file)
        } finally {
            check(directory.canonicalFile.parentFile == root && directory.name.startsWith("stage29-screen-wire-"))
            check(directory.deleteRecursively())
        }
    }
}
