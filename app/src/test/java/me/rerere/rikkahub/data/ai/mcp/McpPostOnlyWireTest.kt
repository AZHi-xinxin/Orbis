package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/** Real SDK + the production transport selector, using only a bounded loopback server.
 * No application, SettingsStore, real key, external DNS, order or other business endpoint. */
class McpPostOnlyWireTest {
    @Test(timeout = 15_000)
    fun `explicit post only preserves query auth session and negotiated protocol without any get`() = runBlocking {
        Fixture().use { f ->
            val client = f.connected()
            try {
                assertTrue(client.listTools().tools.isEmpty())
                assertEquals("synthetic ok", (call(client).content.single() as TextContent).text)
                val requests = f.requests
                assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/call"), requests.map { it.rpcMethod })
                assertTrue(requests.all { it.method == "POST" && it.target.endsWith("?key=synthetic-query") })
                assertTrue(requests.all { it.headers["authorization"] == listOf("Bearer synthetic-header") })
                assertTrue(requests.all { it.headers["x-synthetic-probe"] == listOf("post-only") })
                requests.drop(1).forEach {
                    assertEquals(listOf("synthetic-session"), it.headers["mcp-session-id"])
                    assertEquals(listOf("2025-06-18"), it.headers["mcp-protocol-version"])
                }
                assertEquals(listOf("tools/call"), requests.last().headers["mcp-method"])
                assertEquals(listOf("synthetic_read"), requests.last().headers["mcp-name"])
            } finally { client.close() }
            f.assertNoGetOrReplay(expectedCalls = 1)
        }
    }

    @Test(timeout = 15_000)
    fun `post response can stream progress followed by its correlated result`() = runBlocking {
        Fixture(Reply.SSE).use { f ->
            val client = f.connected()
            val progress = Collections.synchronizedList(mutableListOf<Double>())
            try {
                val result = call(client, RequestOptions(onProgress = { progress.add(it.progress) }, timeout = 3.seconds))
                assertEquals("synthetic ok", (result.content.single() as TextContent).text)
                withTimeout(1_000) { while (progress.isEmpty()) delay(5) }
                assertEquals(listOf(1.0), synchronized(progress) { progress.toList() })
            } finally { client.close() }
            f.assertNoGetOrReplay(expectedCalls = 1)
        }
    }

    @Test(timeout = 20_000)
    fun `http 401 and 404 remain real errors without replay or exposed response body`() = runBlocking {
        for ((reply, status) in listOf(Reply.UNAUTHORIZED to 401, Reply.NOT_FOUND to 404)) {
            Fixture(reply).use { f ->
                val client = f.connected()
                try {
                    val error = runCatching { callMcpToolOnce { call(client) } }.exceptionOrNull() as McpToolCallFailure
                    assertEquals(if (status == 401) "mcp_auth_rejected" else "mcp_http_failed", error.code)
                    assertEquals(status, error.httpStatus)
                    assertFalse(error.message.orEmpty().contains("PRIVATE_SYNTHETIC_SECRET"))
                    assertFalse(error.message.orEmpty().contains("?key="))
                } finally { client.close() }
                f.assertNoGetOrReplay(expectedCalls = 1)
            }
        }
    }

    @Test(timeout = 15_000)
    fun `json rpc error is delivered as an error rather than a successful result`() = runBlocking {
        Fixture(Reply.RPC_ERROR).use { f ->
            val client = f.connected()
            try {
                val error = runCatching { callMcpToolOnce { call(client) } }.exceptionOrNull() as McpToolCallFailure
                assertEquals("mcp_rpc_failed", error.code)
                assertNull(error.httpStatus)
                assertEquals(-32031, error.rpcCode)
                assertTrue(error.rpcMessage!!.contains("Synthetic payment required"))
                assertFalse(error.stackTraceToString().contains("PRIVATE_SYNTHETIC_SECRET"))
                assertFalse(error.stackTraceToString().contains("PRIVATE_RPC_DATA"))
            } finally { client.close() }
            f.assertNoGetOrReplay(expectedCalls = 1)
        }
    }

    @Test(timeout = 20_000)
    fun `missing wrong id and malformed results fail once without get or recovery replay`() = runBlocking {
        for (reply in listOf(Reply.MISSING, Reply.WRONG_ID, Reply.INVALID)) {
            Fixture(reply).use { f ->
                val client = f.connected()
                try {
                    val error = runCatching { callMcpToolOnce { call(client, RequestOptions(timeout = 2.seconds)) } }.exceptionOrNull()
                    assertTrue("$reply must not become success", error is McpToolCallFailure)
                } finally { client.close() }
                f.assertNoGetOrReplay(expectedCalls = 1)
            }
        }
    }

    @Test(timeout = 15_000)
    fun `parent cancellation propagates and sends no second business request`() = runBlocking {
        Fixture(Reply.HANG).use { f ->
            val client = f.connected()
            val cancelled = AtomicBoolean(false)
            try {
                val running = launch {
                    try { callMcpToolOnce { call(client, RequestOptions(timeout = 5.seconds)) } }
                    catch (error: CancellationException) { cancelled.set(true); throw error }
                }
                withTimeout(3_000) { while (f.requests.none { it.rpcMethod == "tools/call" }) delay(5) }
                running.cancelAndJoin()
                assertTrue(cancelled.get())
                assertTrue(running.isCancelled)
            } finally { client.close() }
            f.assertNoGetOrReplay(expectedCalls = 1)
            assertTrue(f.requests.count { it.rpcMethod == "notifications/cancelled" } <= 1)
        }
    }

    @Test(timeout = 15_000)
    fun `default mode still uses the SDK optional get and accepts 405`() = runBlocking {
        Fixture().use { f ->
            val client = f.connected(postOnly = false)
            try {
                assertTrue(client.listTools().tools.isEmpty())
                withTimeout(3_000) { while (f.requests.none { it.method == "GET" }) delay(5) }
                assertEquals("synthetic ok", (call(client).content.single() as TextContent).text)
                assertEquals(1, f.requests.count { it.method == "GET" })
                assertEquals(1, f.requests.count { it.rpcMethod == "tools/call" })
            } finally { client.close() }
        }
    }

    @Test(timeout = 15_000)
    fun `explicit resumption cannot cause get or resend in post only mode`() = runBlocking {
        Fixture().use { f ->
            val client = f.connected()
            try {
                val error = runCatching {
                    call(client, RequestOptions(resumptionToken = "synthetic-resume", timeout = 2.seconds))
                }.exceptionOrNull()
                assertNotNull(error)
            } finally { client.close() }
            f.assertNoGetOrReplay(expectedCalls = 0)
        }
    }

    private suspend fun call(client: Client, options: RequestOptions? = null) = client.callTool(
        CallToolRequest(CallToolRequestParams(name = "synthetic_read", arguments = buildJsonObject {})), options = options,
    )

    private suspend fun Fixture.connected(postOnly: Boolean = true): Client {
        val client = Client(Implementation("synthetic-post-only", "1"))
        try {
            client.connect(createMcpTransport(McpServerConfig.StreamableHTTPServer(
                url = url,
                commonOptions = McpCommonOptions(name = "Synthetic", postOnly = postOnly,
                    headers = listOf("Authorization" to "Bearer synthetic-header", "X-Synthetic-Probe" to "post-only")),
            ), httpClient))
            return client
        } catch (error: Throwable) { client.close(); throw error }
    }

    private enum class Reply { JSON, SSE, UNAUTHORIZED, NOT_FOUND, RPC_ERROR, MISSING, WRONG_ID, INVALID, HANG }
    private data class Request(val method: String, val target: String, val rpcMethod: String?, val headers: Map<String, List<String>>)

    private class Fixture(private val reply: Reply = Reply.JSON) : Closeable {
        private val loopback = InetAddress.getByName("127.0.0.1")
        private val listener = ServerSocket().apply { bind(InetSocketAddress(loopback, 0)); soTimeout = 200 }
        val url = "http://127.0.0.1:${listener.localPort}/mcp?key=synthetic-query"
        private val captured = Collections.synchronizedList(mutableListOf<Request>())
        val requests: List<Request> get() = synchronized(captured) { captured.toList() }
        private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
        private val handlers = Collections.synchronizedList(mutableListOf<Thread>())
        private val closed = AtomicBoolean(false)
        private val failure = AtomicReference<Throwable?>()
        private val releaseHanging = CountDownLatch(1)
        private val okHttp = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(2, TimeUnit.SECONDS).readTimeout(6, TimeUnit.SECONDS).callTimeout(8, TimeUnit.SECONDS)
            .dns { check(it == "127.0.0.1"); listOf(loopback) }
            .addInterceptor { chain ->
                val target = chain.request().url
                check(target.scheme == "http" && target.host == "127.0.0.1" && target.port == listener.localPort &&
                    target.encodedPath == "/mcp" && target.encodedQuery == "key=synthetic-query")
                chain.proceed(chain.request())
            }.build()
        val httpClient = HttpClient(OkHttp) {
            followRedirects = false
            engine { preconfigured = okHttp }
            install(ContentNegotiation) { json() }
            install(SSE)
        }
        private val worker = thread(name = "synthetic-post-only-listener", isDaemon = true) {
            try {
                while (!closed.get()) {
                    val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                    sockets += socket
                    handlers += thread(name = "synthetic-post-only-response", isDaemon = true) {
                        try { socket.use(::handle) }
                        catch (error: Throwable) {
                            if (!closed.get() && !(reply == Reply.HANG && error is IOException)) failure.compareAndSet(null, error)
                        } finally { sockets.remove(socket) }
                    }
                }
            } catch (error: Throwable) { if (!closed.get()) failure.compareAndSet(null, error) }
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
            val first = line().split(' ')
            check(first.size == 3 && first[1] == "/mcp?key=synthetic-query")
            val headers = mutableMapOf<String, MutableList<String>>()
            var headerBytes = 0
            while (true) {
                val value = line()
                if (value.isEmpty()) break
                headerBytes += value.length
                check(headerBytes < 32_768)
                val colon = value.indexOf(':'); check(colon > 0)
                headers.getOrPut(value.take(colon).lowercase()) { mutableListOf() }.add(value.drop(colon + 1).trim())
            }
            check("transfer-encoding" !in headers)
            val size = headers["content-length"]?.single()?.toInt() ?: 0
            check(size in 0..65_536)
            val raw = ByteArray(size)
            var offset = 0
            while (offset < size) {
                val count = input.read(raw, offset, size - offset); check(count > 0); offset += count
            }
            val body = if (size == 0) null else Json.parseToJsonElement(raw.toString(Charsets.UTF_8)).jsonObject
            val method = body?.get("method")?.jsonPrimitive?.content
            synchronized(captured) { captured += Request(first[0], first[1], method, headers.mapValues { it.value.toList() }); check(captured.size <= 20) }
            check(headers["authorization"] == listOf("Bearer synthetic-header"))
            val id = body?.get("id") ?: JsonNull
            val result = """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"synthetic ok"}]}}"""
            var type = "application/json"
            val (status, response) = when {
                first[0] == "GET" -> 405 to ""
                first[0] == "DELETE" -> 204 to ""
                method in listOf("notifications/initialized", "notifications/cancelled") -> 202 to ""
                method == "initialize" -> 200 to """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"synthetic","version":"1"}}}"""
                method == "tools/list" -> 200 to """{"jsonrpc":"2.0","id":$id,"result":{"tools":[]}}"""
                method == "tools/call" -> when (reply) {
                    Reply.UNAUTHORIZED -> 401 to "PRIVATE_SYNTHETIC_SECRET https://synthetic.invalid/?key=private"
                    Reply.NOT_FOUND -> 404 to "PRIVATE_SYNTHETIC_SECRET https://synthetic.invalid/?key=private"
                    Reply.RPC_ERROR -> 200 to """{"jsonrpc":"2.0","id":$id,"error":{"code":-32031,"message":"Synthetic payment required; token=PRIVATE_SYNTHETIC_SECRET https://synthetic.invalid/?key=private","data":{"private":"PRIVATE_RPC_DATA"}}}"""
                    Reply.INVALID -> 200 to "{invalid"
                    Reply.WRONG_ID -> 200 to """{"jsonrpc":"2.0","id":"not-the-request","result":{"content":[]}}"""
                    Reply.SSE -> {
                        type = "text/event-stream"
                        val token = body!!.getValue("params").jsonObject.getValue("_meta").jsonObject.getValue("progressToken")
                        200 to ": synthetic ping\n\nevent: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"progressToken\":$token,\"progress\":1,\"total\":2}}\n\nevent: message\ndata: $result\n\n"
                    }
                    Reply.MISSING -> { type = "text/event-stream"; 200 to ": synthetic ping\n\n" }
                    Reply.HANG -> {
                        socket.getOutputStream().apply {
                            write("HTTP/1.1 200 Synthetic\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n: waiting\n\n".toByteArray())
                            flush()
                        }
                        releaseHanging.await(7, TimeUnit.SECONDS)
                        return
                    }
                    Reply.JSON -> 200 to result
                }
                else -> error("Unexpected synthetic RPC")
            }
            val bytes = response.toByteArray(Charsets.UTF_8)
            val session = if (method == "initialize") "Mcp-Session-Id: synthetic-session\r\n" else ""
            socket.getOutputStream().apply {
                write(("HTTP/1.1 $status Synthetic\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n$session\r\n").toByteArray(Charsets.US_ASCII))
                write(bytes); flush()
            }
        }

        fun assertNoGetOrReplay(expectedCalls: Int) {
            assertFalse(requests.any { it.method == "GET" })
            assertEquals(expectedCalls, requests.count { it.rpcMethod == "tools/call" })
            assertEquals(1, requests.count { it.rpcMethod == "initialize" })
            failure.get()?.let { throw AssertionError("Synthetic server failed", it) }
        }

        override fun close() {
            closed.set(true); releaseHanging.countDown(); listener.close()
            synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            worker.join(1_000)
            synchronized(handlers) { handlers.toList() }.forEach { it.join(1_000); assertFalse("Synthetic handler did not stop", it.isAlive) }
            httpClient.close(); okHttp.connectionPool.evictAll(); okHttp.dispatcher.executorService.shutdownNow()
            assertFalse("Synthetic listener did not stop", worker.isAlive)
            failure.get()?.let { throw AssertionError("Synthetic server failed", it) }
        }
    }

    companion object {
        private const val PROPERTY = "slf4j.provider"
        private var previous: String? = null
        @JvmStatic @BeforeClass fun useJvmLogger() {
            previous = System.getProperty(PROPERTY)
            System.setProperty(PROPERTY, org.slf4j.helpers.NOP_FallbackServiceProvider::class.java.name)
        }
        @JvmStatic @AfterClass fun restoreJvmLogger() {
            previous?.let { System.setProperty(PROPERTY, it) } ?: System.clearProperty(PROPERTY)
        }
    }
}
