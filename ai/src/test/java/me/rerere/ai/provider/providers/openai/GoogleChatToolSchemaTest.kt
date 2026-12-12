package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Verifies Google / Gemini OpenAI-compatible empty-enum schema sanitization and relay error surface
 * across both `generateText` (non-streaming) and `streamText` (streaming), using synthetic local
 * HTTP loopback and zero external network access.
 */
class GoogleChatToolSchemaTest {
    private val api = ChatCompletionsAPI(loopbackClient(), KeyRoulette.default())

    private fun loopbackClient() = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun buildRequest(
        host: String,
        modelId: String,
        tools: List<Tool>,
        stream: Boolean,
        customBody: List<CustomBody> = emptyList(),
    ): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = listOf(ModelAbility.TOOL)),
            tools = tools,
            customBody = customBody,
        )
        return method.invoke(
            api,
            listOf(UIMessage.user("hello")),
            params,
            ProviderSetting.OpenAI(baseUrl = "https://$host/v1"),
            stream,
        ) as JsonObject
    }

    private fun sampleKindTool(
        enumValues: List<JsonPrimitive> = listOf("", "design", "sticker").map(::JsonPrimitive),
    ) = Tool(
        name = "sample_tool",
        description = "synthetic schema",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("kind", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(enumValues))
                        put("default", "")
                        put("examples", JsonArray(listOf(JsonPrimitive(""))))
                    })
                    put("enum", buildJsonObject {
                        put("type", "string")
                        put("enum", JsonArray(listOf(JsonPrimitive(""), JsonPrimitive("literal"))))
                    })
                },
                required = listOf("kind"),
            )
        },
        execute = { error("must not execute") },
    )

    private fun runLoopback(
        responseRaw: String,
        block: suspend (baseUrl: String) -> Unit,
    ): List<JsonObject> = runBlocking {
        val captured = Collections.synchronizedList(mutableListOf<JsonObject>())
        val server = ServerSocket().apply {
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
            soTimeout = 10_000
        }
        val failure = AtomicReference<Throwable?>()
        val worker = thread(name = "gemini-schema-loopback-${server.localPort}", isDaemon = true) {
            try {
                while (!server.isClosed) {
                    val sock = try {
                        server.accept()
                    } catch (_: java.net.SocketException) {
                        break
                    }
                    sock.use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream()
                        val headerBuf = ByteArrayOutputStream()
                        while (true) {
                            val b = input.read()
                            if (b < 0) break
                            headerBuf.write(b)
                            val raw = headerBuf.toByteArray()
                            val n = raw.size
                            if (n >= 4 && raw[n - 4] == '\r'.code.toByte() && raw[n - 3] == '\n'.code.toByte() &&
                                raw[n - 2] == '\r'.code.toByte() && raw[n - 1] == '\n'.code.toByte()
                            ) break
                        }
                        val headerText = headerBuf.toString(Charsets.UTF_8.name())
                        val contentLength = headerText.lines()
                            .firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
                            ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
                        val bodyBytes = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val chunk = input.read(bodyBytes, read, contentLength - read)
                            if (chunk < 0) break
                            read += chunk
                        }
                        captured.add(Json.parseToJsonElement(String(bodyBytes, Charsets.UTF_8)).jsonObject)
                        socket.getOutputStream().write(responseRaw.toByteArray(Charsets.UTF_8))
                        socket.getOutputStream().flush()
                    }
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        try {
            block("http://127.0.0.1:${server.localPort}/v1")
        } finally {
            server.close()
            worker.join(3_000)
        }
        failure.get()?.let { throw it }
        captured.toList()
    }

    @Test
    fun `strips empty enum strings on Gemini OpenAI routes for both streaming and non-streaming`() {
        val nonStreamOk = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n" +
            """{"id":"resp_1","choices":[{"message":{"role":"assistant","content":"ok"}}]}"""
        val streamOk = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n" +
            "data: {\"id\":\"resp_2\",\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"}}]}\n\n" +
            "data: [DONE]\n\n"

        val params = TextGenerationParams(
            model = Model(modelId = "gemini-2.5-pro", type = ModelType.CHAT, abilities = listOf(ModelAbility.TOOL)),
            tools = listOf(sampleKindTool()),
        )

        for ((rawResp, isStream) in listOf(nonStreamOk to false, streamOk to true)) {
            val captured = runLoopback(rawResp) { baseUrl ->
                val provider = ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "k-test")
                if (isStream) {
                    api.streamText(provider, listOf(UIMessage.user("hi")), params).toList()
                } else {
                    api.generateText(provider, listOf(UIMessage.user("hi")), params)
                }
            }
            assertEquals(1, captured.size)
            val props = captured.single()["tools"]!!.jsonArray.single()
                .jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!.jsonObject
            val kindSchema = props["kind"]!!.jsonObject
            assertEquals(
                listOf(JsonPrimitive("design"), JsonPrimitive("sticker")),
                kindSchema["enum"]!!.jsonArray.toList(),
            )
            // Data keys like default/examples and property named "enum" remain intact.
            assertEquals(JsonPrimitive(""), kindSchema["default"])
            assertEquals(listOf(JsonPrimitive("")), kindSchema["examples"]!!.jsonArray.toList())
            assertEquals(listOf(JsonPrimitive("literal")), props["enum"]!!.jsonObject["enum"]!!.jsonArray.toList())
        }
    }

    @Test
    fun `keeps empty enum on non-Google OpenAI, DeepSeek, and ST routes and honors customBody model override`() {
        val tool = sampleKindTool()
        for (stream in listOf(false, true)) {
            for ((host, modelId) in listOf(
                "api.openai.com" to "gpt-4o",
                "api.deepseek.com" to "deepseek-chat",
                "st.local" to "st-proxy-model",
            )) {
                val req = buildRequest(host, modelId, listOf(tool), stream)
                val kindEnum = req["tools"]!!.jsonArray.single()
                    .jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!
                    .jsonObject["kind"]!!.jsonObject["enum"]!!.jsonArray.toList()
                assertEquals(listOf(JsonPrimitive(""), JsonPrimitive("design"), JsonPrimitive("sticker")), kindEnum)
            }

            // Official Google / Vertex OpenAI-compatible hosts sanitize regardless of alias.
            for (googleHost in listOf(
                "generativelanguage.googleapis.com",
                "aiplatform.googleapis.com",
                "us-central1-aiplatform.googleapis.com",
            )) {
                val req = buildRequest(googleHost, "custom-alias", listOf(tool), stream)
                val kindEnum = req["tools"]!!.jsonArray.single()
                    .jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!
                    .jsonObject["kind"]!!.jsonObject["enum"]!!.jsonArray.toList()
                assertEquals(
                    "googleHost=$googleHost stream=$stream kindEnum=$kindEnum",
                    listOf(JsonPrimitive("design"), JsonPrimitive("sticker")),
                    kindEnum,
                )
            }

            // customBody model override into Gemini sanitizes; override out of Gemini keeps raw enum.
            val promoted = buildRequest(
                host = "relay.example",
                modelId = "custom-alias",
                tools = listOf(tool),
                stream = stream,
                customBody = listOf(CustomBody("model", JsonPrimitive("gemini-2.5-flash"))),
            )
            assertEquals(
                listOf(JsonPrimitive("design"), JsonPrimitive("sticker")),
                promoted["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["parameters"]!!
                    .jsonObject["properties"]!!.jsonObject["kind"]!!.jsonObject["enum"]!!.jsonArray.toList(),
            )

            val demoted = buildRequest(
                host = "relay.example",
                modelId = "gemini-2.5-pro",
                tools = listOf(tool),
                stream = stream,
                customBody = listOf(CustomBody("model", JsonPrimitive("gpt-4o"))),
            )
            assertEquals(
                listOf(JsonPrimitive(""), JsonPrimitive("design"), JsonPrimitive("sticker")),
                demoted["tools"]!!.jsonArray.single().jsonObject["function"]!!.jsonObject["parameters"]!!
                    .jsonObject["properties"]!!.jsonObject["kind"]!!.jsonObject["enum"]!!.jsonArray.toList(),
            )
        }
    }

    @Test
    fun `sanitizes empty-only, nested, union, and mixed-type enums while omitting empty enum arrays`() {
        val raw = Json.parseToJsonElement(
            """
            {
              "type": "object",
              "properties": {
                "emptyOnly": { "type": "string", "enum": ["", ""] },
                "numericMixed": { "type": "number", "enum": [1, "", 2, false, null] },
                "listObj": {
                  "type": "array",
                  "items": { "type": "string", "enum": ["", "x"] }
                },
                "tuple": {
                  "type": "array",
                  "prefixItems": [
                    { "type": "string", "enum": [""] },
                    { "type": "string", "enum": ["", "y"] }
                  ]
                },
                "union": {
                  "anyOf": [
                    { "type": "string", "enum": ["", "z"] },
                    { "type": "null" }
                  ]
                },
                "extra": {
                  "type": "object",
                  "additionalProperties": { "type": "string", "enum": ["", "ap"] }
                },
                "literalDefault": { "type": "string", "default": "" }
              },
              "${'$'}defs": {
                "Shared": {
                  "type": "object",
                  "oneOf": [{ "type": "string", "enum": ["", "d"] }]
                }
              }
            }
            """.trimIndent(),
        )
        val out = raw.forGoogleOpenAICompatibleToolParameters().jsonObject
        val props = out["properties"]!!.jsonObject

        assertNull(props["emptyOnly"]!!.jsonObject["enum"])
        assertEquals("string", props["emptyOnly"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(
            listOf(JsonPrimitive(1), JsonPrimitive(2), JsonPrimitive(false), JsonNull),
            props["numericMixed"]!!.jsonObject["enum"]!!.jsonArray.toList(),
        )
        assertEquals(
            listOf(JsonPrimitive("x")),
            props["listObj"]!!.jsonObject["items"]!!.jsonObject["enum"]!!.jsonArray.toList(),
        )
        val tuple = props["tuple"]!!.jsonObject["prefixItems"]!!.jsonArray
        assertFalse(tuple[0].jsonObject.containsKey("enum"))
        assertEquals(listOf(JsonPrimitive("y")), tuple[1].jsonObject["enum"]!!.jsonArray.toList())
        assertEquals(
            listOf(JsonPrimitive("z")),
            props["union"]!!.jsonObject["anyOf"]!!.jsonArray[0].jsonObject["enum"]!!.jsonArray.toList(),
        )
        assertEquals(
            listOf(JsonPrimitive("ap")),
            props["extra"]!!.jsonObject["additionalProperties"]!!.jsonObject["enum"]!!.jsonArray.toList(),
        )
        assertEquals(JsonPrimitive(""), props["literalDefault"]!!.jsonObject["default"])
        assertEquals(
            listOf(JsonPrimitive("d")),
            out["${'$'}defs"]!!.jsonObject["Shared"]!!.jsonObject["oneOf"]!!.jsonArray[0].jsonObject["enum"]!!.jsonArray.toList(),
        )
    }

    @Test
    fun `surfaces MMDB-PG RPC empty-enum 400 error details in both non-streaming and SSE streaming`() {
        val mmdbJson = """{"error":{"message":"Google RPC 3: GenerateContentRequest.tools[0].function_declarations[54].parameters.properties[kind].enum[0]: cannot be empty","type":"relay_error","code":"upstream_rpc_error"}}"""
        val nonStreamErr = "HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n$mmdbJson"
        val streamErr = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\ndata: $mmdbJson\n\n"
        val params = TextGenerationParams(model = Model(modelId = "gemini-2.5-pro", type = ModelType.CHAT))

        val nonStreamEx = runCatching {
            runLoopback(nonStreamErr) { baseUrl ->
                api.generateText(ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "k-test"), listOf(UIMessage.user("hi")), params)
            }
        }.exceptionOrNull() as HttpException
        assertEquals(400, nonStreamEx.httpStatus)
        assertEquals("upstream_rpc_error", nonStreamEx.code)
        assertEquals("relay_error", nonStreamEx.errorType)
        assertTrue(nonStreamEx.message.orEmpty().contains("properties[kind].enum[0]: cannot be empty"))

        val streamEx = runCatching {
            runLoopback(streamErr) { baseUrl ->
                api.streamText(ProviderSetting.OpenAI(baseUrl = baseUrl, apiKey = "k-test"), listOf(UIMessage.user("hi")), params).toList()
            }
        }.exceptionOrNull() as HttpException
        assertEquals("upstream_rpc_error", streamEx.code)
        assertEquals("relay_error", streamEx.errorType)
        assertTrue(streamEx.message.orEmpty().contains("properties[kind].enum[0]: cannot be empty"))
    }

    @Test
    fun `preserves empty enum on OpenAI fine-tuned user suffixes containing gemini while matching explicit Gemini relay slugs`() {
        val tool = sampleKindTool()
        val ftModel = "ft:gpt-4.1-mini-2025-04-14:example:gemini-migration:7p4lURel"
        val expectedRawEnum = listOf(JsonPrimitive(""), JsonPrimitive("design"), JsonPrimitive("sticker"))

        for (stream in listOf(false, true)) {
            // Direct OpenAI endpoint with fine-tuned suffix containing "gemini" (and via customBody.model)
            for (req in listOf(
                buildRequest("api.openai.com", ftModel, listOf(tool), stream),
                buildRequest(
                    host = "api.openai.com",
                    modelId = "gpt-4.1-mini",
                    tools = listOf(tool),
                    stream = stream,
                    customBody = listOf(CustomBody("model", JsonPrimitive(ftModel))),
                ),
                buildRequest("relay.example", ftModel, listOf(tool), stream),
                buildRequest(
                    host = "relay.example",
                    modelId = "custom-alias",
                    tools = listOf(tool),
                    stream = stream,
                    customBody = listOf(CustomBody("model", JsonPrimitive(ftModel))),
                ),
            )) {
                val kindEnum = req["tools"]!!.jsonArray.single()
                    .jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!
                    .jsonObject["kind"]!!.jsonObject["enum"]!!.jsonArray.toList()
                assertEquals(expectedRawEnum, kindEnum)
            }

            // Third-party relay explicit Gemini slugs (including MMDB pg-gemini-... and provider prefix/tag)
            for (geminiModel in listOf("pg-gemini-2.5-pro", "mmdb-gemini-2.5-flash", "google/gemini-2.5-pro:free", "gemini")) {
                val req = buildRequest("mmdb-relay.example", geminiModel, listOf(tool), stream)
                val kindEnum = req["tools"]!!.jsonArray.single()
                    .jsonObject["function"]!!.jsonObject["parameters"]!!.jsonObject["properties"]!!
                    .jsonObject["kind"]!!.jsonObject["enum"]!!.jsonArray.toList()
                assertEquals(listOf(JsonPrimitive("design"), JsonPrimitive("sticker")), kindEnum)
            }
        }
    }
}
