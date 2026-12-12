package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import kotlin.time.Duration.Companion.milliseconds
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/** Real SDK + production transport builder. Only synthetic config files and loopback HTTP;
 * no SettingsStore, application, private database, real credential or external endpoint.
 * This tests serialization/save/readback + reconnect wire, not the Compose Save button. */
class McpStaticAuthorizationWireTest {
    @Test(timeout=15_000)
    fun `McDonalds legacy lifecycle works through production transport without retrying business calls`() = runBlocking {
        Fixture(legacyMcd=true).use { f ->
            f.expectedAuthorization.set("Bearer synthetic-mcd")
            val broken=Client(Implementation("synthetic","1"))
            try {
                val error=runCatching {broken.connect(StreamableHttpClientTransport(url=f.url,client=f.httpClient,requestBuilder={headers.append("Authorization","Bearer synthetic-mcd")}))}.exceptionOrNull()
                assertNotNull(error)
                assertTrue(generateSequence(error){it.cause}.any {it.message?.contains("-32020")==true})
            } finally {runCatching {broken.close()}}
            val client=Client(Implementation("synthetic","1"))
            try {
                client.connect(createMcpTransport(config(f.url,"Authorization","Bearer synthetic-mcd"),f.httpClient))
                assertTrue(client.listTools().tools.isEmpty())
                client.callTool(CallToolRequest(CallToolRequestParams(name="synthetic_read",arguments=buildJsonObject {})))
                assertEquals(1,f.requests.count {it.rpcMethod=="tools/call"})
                assertEquals(2,f.requests.count {it.rpcMethod=="initialize"})
            } finally {client.close()}
        }
    }
    @Test(timeout = 15_000)
    fun `daily profile proposal survives native persistence and every MCP HTTP request`() = runBlocking {
        Fixture(expectedQuery = "tool_profile=daily").use { fixture ->
            val owner = me.rerere.rikkahub.data.model.Assistant(name = "Synthetic")
            val initial = me.rerere.rikkahub.data.datastore.Settings(assistants = listOf(owner), mcpServers = emptyList())
            val draft = me.rerere.rikkahub.data.orbis.integration.ConnectionDraft(
                "mcp_http", "ST daily", fixture.url + "?tool_profile=daily")
            val pending = me.rerere.rikkahub.data.orbis.integration.ConnectionProposalRules.propose(initial, owner.id.toString(), draft)
            val saved = me.rerere.rikkahub.data.orbis.integration.ConnectionProposalRules.approve(
                pending, pending.connectionProposals.single().id, "synthetic-daily", true)
            fixture.expectedAuthorization.set("Bearer synthetic-daily")
            connectAndList(fixture, saveAndReload(saved.mcpServers.single()))
            assertEquals(1, fixture.requests.count { it.rpcMethod == "tools/list" })
            assertEquals(setOf("POST", "GET", "DELETE"), fixture.requests.map { it.method }.toSet())
            fixture.assertHealthy()
        }
    }
    @Test(timeout = 15_000)
    fun `model alias dispatch sends canonical dotted Tencent name to real MCP transport once`() = runBlocking {
        Fixture().use { fixture ->
            fixture.expectedAuthorization.set("Bearer synthetic-alias")
            val client = Client(Implementation("synthetic-alias", "1.0"))
            try {
                client.connect(createMcpTransport(config(fixture.url, "Authorization", "Bearer synthetic-alias"), fixture.httpClient))
                val remoteName = "sheet.get_cell_data"
                val tool = me.rerere.ai.core.Tool("mcp__TencentDocs__$remoteName", "Synthetic read", execute = { arguments ->
                    val result = callMcpToolOnce {
                        client.callTool(CallToolRequest(CallToolRequestParams(name = remoteName, arguments = arguments.jsonObject)))
                    }
                    result.content.map { me.rerere.ai.ui.UIMessagePart.Text((it as io.modelcontextprotocol.kotlin.sdk.types.TextContent).text) }
                }).withMcpModelName()
                val args = buildJsonObject { put("file_id", "synthetic-file"); put("cell", "A1") }
                assertTrue(tool.name.matches(Regex("[a-zA-Z0-9_-]{1,64}")))
                assertEquals("ok", (tool.execute(args).single() as me.rerere.ai.ui.UIMessagePart.Text).text)
                val call = fixture.requests.single { it.rpcMethod == "tools/call" }
                assertEquals(remoteName, call.params!!.getValue("name").jsonPrimitive.content)
                assertEquals(args, call.params.getValue("arguments"))
                fixture.assertHealthy()
            } finally { client.close() }
        }
    }
    companion object {
        private const val LOGGING_PROVIDER_PROPERTY = "slf4j.provider"
        private var previousLoggingProvider: String? = null

        @JvmStatic
        @BeforeClass
        fun useJvmLoggingProvider() {
            previousLoggingProvider = System.getProperty(LOGGING_PROVIDER_PROPERTY)
            // Ktor initializes SLF4J; the app's Android binding calls android.util.Log,
            // which is unavailable in this plain JVM fixture. Keep the actual HTTP/auth
            // transport, but select SLF4J's API-provided no-op logger for this test JVM.
            System.setProperty(
                LOGGING_PROVIDER_PROPERTY,
                org.slf4j.helpers.NOP_FallbackServiceProvider::class.java.name,
            )
        }

        @JvmStatic
        @AfterClass
        fun restoreJvmLoggingProperty() {
            previousLoggingProvider?.let { System.setProperty(LOGGING_PROVIDER_PROPERTY, it) }
                ?: System.clearProperty(LOGGING_PROVIDER_PROPERTY)
        }
    }

    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { encodeDefaults = true }

    @Test(timeout = 15_000)
    fun `unbounded SDK baseline keeps reconnecting after eight empty successful streams`() = runBlocking {
        Fixture(loopingSse = true).use { fixture ->
            fixture.expectedAuthorization.set("Bearer synthetic-baseline")
            val client = Client(Implementation("synthetic-sdk-baseline", "1.0"))
            val transport = StreamableHttpClientTransport(client = fixture.httpClient, url = fixture.url,
                requestBuilder = {
                    headers.append("Authorization", "Bearer synthetic-baseline")
                    headers.append("X-Synthetic-Probe", "synthetic-extra")
                })
            try {
                withTimeout(8_000) {
                    client.connect(transport)
                    while (fixture.requests.count { it.method == "GET" } < 12) delay(5)
                }
                assertTrue(fixture.requests.count { it.method == "GET" } >= 12)
            } finally { client.close() }
        }
    }

    @Test(timeout = 15_000)
    fun `successful but empty SSE reconnects stop without replaying a tool`() = runBlocking {
        Fixture(loopingSse = true).use { fixture ->
            fixture.expectedAuthorization.set("Bearer synthetic-manual-one")
            val config = config(fixture.url, "Authorization", "Bearer synthetic-manual-one")
            val client = Client(Implementation("synthetic-reconnect-only", "1.0"))
            val transport = createMcpTransport(config, fixture.httpClient)
            val exhausted = AtomicBoolean(false)
            transport.onError { if (it.message.orEmpty().contains("Maximum reconnection attempts exceeded")) exhausted.set(true) }
            try {
                withTimeout(8_000) {
                    client.connect(transport)
                    while (!exhausted.get()) delay(10)
                }
                val count = fixture.requests.count { it.method == "GET" }
                assertEquals(8, count)
                delay(200)
                assertEquals(count, fixture.requests.count { it.method == "GET" })
                assertEquals(1, fixture.requests.count { it.rpcMethod == "initialize" })
                assertFalse(fixture.requests.any { it.rpcMethod == "tools/call" })
                fixture.assertHealthy()
            } finally { client.close() }
        }
    }

    @Test(timeout = 30_000)
    fun `saved manual header survives initial connection and reconnect including get and delete`() = runBlocking {
        Fixture().use { fixture ->
            val original = config(fixture.url, "Authorization", "Bearer synthetic-manual-one")
            val saved = saveAndReload(original)
            assertEquals(original, saved)
            fixture.expectedAuthorization.set("Bearer synthetic-manual-one")
            connectAndList(fixture, saved)
            connectAndList(fixture, saveAndReload(saved))
            assertEquals(2, fixture.requests.count { it.rpcMethod == "initialize" })
            assertEquals(2, fixture.requests.count { it.rpcMethod == "tools/list" })
            assertEquals(2, fixture.requests.count { it.method == "GET" })
            assertEquals(2, fixture.requests.count { it.method == "DELETE" })
            fixture.requests.forEach { request ->
                assertEquals(listOf("Bearer synthetic-manual-one"), request.authorization)
                assertEquals("synthetic-extra", request.extraHeader)
            }
            fixture.assertHealthy()
        }
    }

    @Test(timeout = 30_000)
    fun `changed saved manual authorization takes effect on the next connection`() = runBlocking {
        Fixture().use { fixture ->
            for ((index, name) in listOf("Authorization", "authorization", "AUTHORIZATION").withIndex()) {
                val value = "Bearer synthetic-manual-$index"
                fixture.expectedAuthorization.set(value)
                val saved = saveAndReload(config(fixture.url, name, value))
                assertFalse(saved.shouldRefreshOAuth(System.currentTimeMillis()))
                val before = fixture.requests.size
                connectAndList(fixture, saved)
                fixture.requests.drop(before).forEach { assertEquals(listOf(value), it.authorization) }
            }
            assertEquals(3, fixture.requests.count { it.rpcMethod == "tools/list" })
            fixture.assertHealthy()
        }
    }

    @Test(timeout = 15_000)
    fun `rejected manual credential remains an authentication error not an oauth requirement`() = runBlocking {
        Fixture().use { fixture ->
            fixture.expectedAuthorization.set("Bearer synthetic-required")
            val saved = saveAndReload(config(fixture.url, "Authorization", "Bearer synthetic-wrong"))
            val failure = runCatching { connectAndList(fixture, saved) }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(mcpLooksUnauthorized(checkNotNull(failure)))
            assertFalse(needsMcpOAuthAuthorization(saved, failure) { error("Manual auth must not probe OAuth") })
            assertTrue(mcpConnectionError(saved, failure).message.contains("手动认证未通过"))
            assertEquals(1, fixture.requests.size)
            assertEquals(listOf("Bearer synthetic-wrong"), fixture.requests.single().authorization)
            fixture.assertHealthy()
        }
    }

    @Test(timeout = 15_000)
    fun `oauth only connection still sends the stored oauth credential`() = runBlocking {
        Fixture().use { fixture ->
            fixture.expectedAuthorization.set("Bearer synthetic-old-oauth")
            val original = config(fixture.url, "Authorization", "unused")
            val saved = saveAndReload(original.clone(commonOptions = original.commonOptions.copy(headers = emptyList())))
            connectAndList(fixture, saved)
            fixture.requests.forEach { assertEquals(listOf("Bearer synthetic-old-oauth"), it.authorization) }
            fixture.assertHealthy()
        }
    }

    @Test(timeout = 30_000)
    fun `list works then call returns JSON SSE HTTP error malformed JSON or missing result exactly once`() = runBlocking {
        for (mode in listOf("json", "sse", "http502", "invalid", "missing")) {
            Fixture(callReply = mode).use { fixture ->
                fixture.expectedAuthorization.set("Bearer synthetic-call")
                val client = Client(Implementation("synthetic-call", "1.0"))
                try {
                    client.connect(createMcpTransport(config(fixture.url, "Authorization", "Bearer synthetic-call"), fixture.httpClient))
                    assertTrue(client.listTools().tools.isEmpty())
                    val result = runCatching { callMcpToolOnce {
                        client.callTool(CallToolRequest(CallToolRequestParams(name = "read_status", arguments = buildJsonObject {})),
                            options = RequestOptions(timeout = 300.milliseconds))
                    } }
                    if (mode in listOf("json", "sse")) {
                        assertEquals("ok", (result.getOrThrow().content.single() as io.modelcontextprotocol.kotlin.sdk.types.TextContent).text)
                    } else {
                        val failure = result.exceptionOrNull() as McpToolCallFailure
                        val expected = mapOf("http502" to "mcp_http_failed", "invalid" to "mcp_response_invalid", "missing" to "mcp_call_timeout")
                        assertEquals(mode, expected[mode], failure.code)
                        assertEquals(if (mode == "http502") 502 else null, failure.httpStatus)
                    }
                    assertEquals(1, fixture.requests.count { it.rpcMethod == "tools/call" })
                    fixture.assertHealthy()
                } finally { client.close() }
            }
        }
    }

    private fun config(url: String, name: String, value: String): McpServerConfig =
        McpServerConfig.StreamableHTTPServer(
            url = url,
            commonOptions = McpCommonOptions(
                name = "synthetic", headers = listOf(name to value, "X-Synthetic-Probe" to "synthetic-extra"),
                oauth = McpOAuthState(enabled = true, accessToken = "synthetic-old-oauth",
                    refreshToken = "synthetic-expired-refresh", expiresAt = 1,
                    tokenEndpoint = "https://must-not-contact.invalid/token", clientId = "synthetic-client"),
            ),
        )

    private fun saveAndReload(config: McpServerConfig): McpServerConfig {
        val file = temporary.newFile()
        file.writeText(json.encodeToString<McpServerConfig>(config), Charsets.UTF_8)
        return json.decodeFromString<McpServerConfig>(file.readText(Charsets.UTF_8))
    }

    private suspend fun connectAndList(fixture: Fixture, config: McpServerConfig) {
        val previousGets = fixture.requests.count { it.method == "GET" }
        val client = Client(Implementation("synthetic-wire-only", "1.0"))
        val transport = createMcpTransport(config, fixture.httpClient) as OrbisStreamableHttpClientTransport
        try {
            withTimeout(5_000) {
                client.connect(transport)
                assertTrue(client.listTools().tools.isEmpty())
                while (fixture.requests.count { it.method == "GET" } == previousGets) delay(10)
                transport.terminateSession()
            }
        } finally {
            client.close()
        }
    }

    private data class Request(val method: String, val rpcMethod: String?, val authorization: List<String>, val extraHeader: String?, val params: JsonObject?)

    private class Fixture(private val loopingSse: Boolean = false, private val callReply: String = "json",
        private val expectedQuery: String? = null, private val legacyMcd:Boolean=false) : Closeable {
        private val loopback = InetAddress.getByName("127.0.0.1")
        private val listener = ServerSocket().apply { bind(InetSocketAddress(loopback, 0)); soTimeout = 200 }
        val url = if(legacyMcd) "https://mcp.mcd.cn" else "http://127.0.0.1:${listener.localPort}/mcp"
        val expectedAuthorization = AtomicReference("")
        private val captured: MutableList<Request> = Collections.synchronizedList(mutableListOf())
        val requests: List<Request> get() = synchronized(captured) { captured.toList() }
        private val closed = AtomicBoolean()
        private val failure = AtomicReference<Throwable?>()
        private val active = AtomicReference<Socket?>()
        private val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        private val okHttp = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(2, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).callTimeout(5, TimeUnit.SECONDS)
            .dns { if (it != "127.0.0.1") throw IOException("Synthetic fixture disallows external DNS"); listOf(loopback) }
            .addInterceptor { chain ->
                val request = if(legacyMcd) {
                    check(chain.request().url.host=="mcp.mcd.cn")
                    chain.request().newBuilder().url("http://127.0.0.1:${listener.localPort}/mcp").build()
                } else chain.request()
                val target = request.url
                check(target.scheme == "http" && target.host == "127.0.0.1" && target.port == listener.localPort &&
                    target.encodedPath == "/mcp" && target.encodedQuery == expectedQuery) { "Synthetic fixture endpoint violation" }
                chain.proceed(request)
            }.build()
        val httpClient = HttpClient(OkHttp) {
            engine { preconfigured = okHttp }
            install(ContentNegotiation) { json() }
            install(SSE)
        }
        private val worker = thread(name = "synthetic-mcp-auth-loopback", isDaemon = true) {
            try {
                while (!closed.get()) {
                    check(System.nanoTime() < deadline) { "Synthetic fixture deadline exceeded" }
                    val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                    active.set(socket)
                    socket.use { handle(it) }
                    active.set(null)
                }
            } catch (error: Throwable) {
                if (!closed.get()) failure.set(error)
            }
        }

        private fun handle(socket: Socket) {
            check(socket.inetAddress.isLoopbackAddress)
            socket.soTimeout = 3_000
            val input = BufferedInputStream(socket.getInputStream())
            fun line(): String {
                val result = StringBuilder()
                while (true) {
                    val value = input.read()
                    check(value >= 0 && result.length < 16_384)
                    if (value == 10) return result.toString().removeSuffix("\r")
                    result.append(value.toChar())
                }
            }
            val requestLine = line().split(' ')
            check(requestLine.size == 3 && requestLine[1] == "/mcp" + (expectedQuery?.let { "?$it" } ?: ""))
            val headers = mutableMapOf<String, MutableList<String>>()
            var headerSize = 0
            while (true) {
                val value = line()
                if (value.isEmpty()) break
                headerSize += value.length
                check(headerSize < 32_768)
                val colon = value.indexOf(':')
                check(colon > 0)
                headers.getOrPut(value.take(colon).lowercase()) { mutableListOf() }.add(value.drop(colon + 1).trim())
            }
            check("transfer-encoding" !in headers)
            val size = headers["content-length"]?.single()?.toInt() ?: 0
            check(size in 0..65_536)
            val raw = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = input.read(raw, offset, size - offset)
                check(count > 0)
                offset += count
            }
            val body = if (size == 0) null else Json.parseToJsonElement(raw.toString(Charsets.UTF_8)).jsonObject
            val method = body?.get("method")?.jsonPrimitive?.content
            val auth = headers["authorization"].orEmpty().toList()
            synchronized(captured) {
                captured += Request(requestLine[0], method, auth, headers["x-synthetic-probe"]?.single(), body?.get("params") as? JsonObject)
                check(captured.size <= 24)
            }
            val (code, response) = when {
                auth != listOf(expectedAuthorization.get()) -> 401 to """{"error":"invalid_token","error_description":"Authentication required"}"""
                legacyMcd && headers.containsKey("mcp-method") -> 400 to """{"jsonrpc":"2.0","id":null,"error":{"code":-32020,"message":"MCP header does not match request body"}}"""
                requestLine[0] == "GET" -> if (loopingSse) 200 to "id: synthetic-stuck-id\nretry: 1\n\n" else 405 to ""
                requestLine[0] == "DELETE" -> 204 to ""
                method in listOf("notifications/initialized", "notifications/cancelled") -> 202 to ""
                method == "initialize" -> 200 to buildJsonObject {
                    put("jsonrpc", "2.0"); put("id", checkNotNull(body)["id"]!!)
                    put("result", buildJsonObject {
                        put("protocolVersion", body.getValue("params").jsonObject.getValue("protocolVersion"))
                        put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                        put("serverInfo", buildJsonObject { put("name", "synthetic"); put("version", "1.0") })
                    })
                }.toString()
                method == "tools/list" -> 200 to """{"jsonrpc":"2.0","id":${checkNotNull(body)["id"]},"result":{"tools":[]}}"""
                method == "tools/call" -> when(callReply) {
                    "http502" -> 502 to "PRIVATE_UPSTREAM_BODY"
                    "invalid" -> 200 to "{broken"
                    "missing" -> 200 to ": keepalive\n\n"
                    else -> {
                        val result = """{"jsonrpc":"2.0","id":${checkNotNull(body)["id"]},"result":{"content":[{"type":"text","text":"ok"}]}}"""
                        200 to if (callReply == "sse") "event: message\ndata: $result\n\n" else result
                    }
                }
                else -> error("Unexpected synthetic RPC")
            }
            val bytes = response.toByteArray(Charsets.UTF_8)
            val extra = if (method == "initialize" && code == 200) "Mcp-Session-Id: synthetic-session\r\n" else ""
            val output = socket.getOutputStream()
            val type = if ((loopingSse && requestLine[0] == "GET") || (method == "tools/call" && callReply in listOf("sse", "missing"))) "text/event-stream" else "application/json"
            output.write(("HTTP/1.1 $code Synthetic\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n$extra\r\n").toByteArray(Charsets.US_ASCII))
            output.write(bytes)
            output.flush()
        }

        fun assertHealthy() { failure.get()?.let { throw AssertionError("Synthetic server failed", it) } }

        override fun close() {
            closed.set(true)
            listener.close()
            active.getAndSet(null)?.close()
            httpClient.close()
            okHttp.connectionPool.evictAll()
            okHttp.dispatcher.executorService.shutdownNow()
            worker.join(1_000)
            assertFalse("Synthetic server did not stop", worker.isAlive)
            assertHealthy()
        }
    }
}
