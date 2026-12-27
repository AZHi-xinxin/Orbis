package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Verifies local stateless Streamable HTTP MCP (e.g. ST FastMCP + uvicorn with short keep-alive)
 * against [buildStrictMcpOkHttpClient] and [OrbisStreamableHttpClientTransport]:
 * 1) No background GET SSE stream is opened when the server is stateless (no Mcp-Session-Id).
 * 2) Requests after server keep-alive socket expiry never fail with `unexpected end of stream`
 *    even while `retryOnConnectionFailure(false)` remains enforced.
 */
class McpLoopbackKeepAliveWireTest {
    @Test(timeout = 15_000)
    fun `strict MCP client survives server keep-alive timeout and skips GET for stateless server`() = runBlocking {
        KeepAliveFixture(keepAliveMs = 120, dropReusedConnection = true).use { fixture ->
            val baseOk = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .build()
            val strictOk = buildStrictMcpOkHttpClient(baseOk)
            val ktorClient = HttpClient(OkHttp) {
                followRedirects = false
                engine { preconfigured = strictOk }
                install(ContentNegotiation) { json() }
                install(SSE)
            }
            val sdkClient = Client(Implementation("strict-keepalive-test", "1.0"))
            try {
                sdkClient.connect(
                    OrbisStreamableHttpClientTransport(
                        client = ktorClient,
                        url = fixture.url,
                        requestBuilder = { headers.append("Authorization", "Bearer synthetic-st-token") },
                    )
                )
                assertTrue(sdkClient.listTools().tools.isEmpty())
                // Wait past server's keep-alive timeout so any pooled socket would be closed by server.
                delay(280)
                val result = sdkClient.callTool(
                    CallToolRequest(CallToolRequestParams(name = "stbrain_health", arguments = buildJsonObject {}))
                )
                assertEquals("ok", (result.content.single() as TextContent).text)
                delay(280)
                assertTrue(sdkClient.listTools().tools.isEmpty())
                // Stateless server returned no Mcp-Session-Id -> must NOT open background GET SSE.
                assertFalse("Stateless server must not receive GET /mcp", fixture.methods.contains("GET"))
                assertEquals(1, fixture.rpcMethods.count { it == "tools/call" })
                assertTrue("Strict MCP client must send Connection: close on POSTs, got ${fixture.connectionHeaders}",
                    fixture.connectionHeaders.isNotEmpty() && fixture.connectionHeaders.all { it.equals("close", ignoreCase = true) })
                assertEquals("Strict MCP client must never reuse sockets", fixture.methods.size, fixture.acceptedSockets)
                assertEquals(0, fixture.droppedReusedRequests)
            } finally {
                runCatching { sdkClient.close() }
                ktorClient.close()
                strictOk.connectionPool.evictAll()
                baseOk.connectionPool.evictAll()
                baseOk.dispatcher.executorService.shutdownNow()
            }
        }
    }

    @Test(timeout = 15_000)
    fun `regression control proves legacy keep-alive client reuses sockets and hits dropped requests`() = runBlocking {
        KeepAliveFixture(keepAliveMs = 2_000, dropReusedConnection = true).use { fixture ->
            val legacyStrictOk = OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(4, TimeUnit.SECONDS)
                .build()
            val ktorClient = HttpClient(OkHttp) {
                followRedirects = false
                engine { preconfigured = legacyStrictOk }
                install(ContentNegotiation) { json() }
                install(SSE)
            }
            val sdkClient = Client(Implementation("legacy-eof-control", "1.0"))
            try {
                // Legacy pooled client sends Connection: Keep-Alive and reuses sockets across
                // POSTs, hitting dropped keep-alive connections (EOF or hidden replay).
                runCatching {
                    sdkClient.connect(
                        OrbisStreamableHttpClientTransport(
                            client = ktorClient,
                            url = fixture.url,
                            requestBuilder = { headers.append("Authorization", "Bearer synthetic-st-token") },
                        )
                    )
                    sdkClient.listTools()
                }
                assertTrue("Expected legacy client to send Keep-Alive, got ${fixture.connectionHeaders}",
                    fixture.connectionHeaders.any { it.equals("Keep-Alive", ignoreCase = true) })
                assertTrue("Expected legacy pooled client to hit dropped reused keep-alive socket",
                    fixture.droppedReusedRequests > 0)
            } finally {
                runCatching { sdkClient.close() }
                ktorClient.close()
                legacyStrictOk.connectionPool.evictAll()
                legacyStrictOk.dispatcher.executorService.shutdownNow()
            }
        }
    }

    private class KeepAliveFixture(
        private val keepAliveMs: Int,
        private val dropReusedConnection: Boolean = false,
    ) : Closeable {
        private val loopback = InetAddress.getByName("127.0.0.1")
        private val listener = ServerSocket().apply { bind(InetSocketAddress(loopback, 0)); soTimeout = 150 }
        val url = "http://127.0.0.1:${listener.localPort}/mcp"
        val methods: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val rpcMethods: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val connectionHeaders: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        @Volatile var acceptedSockets = 0
        @Volatile var droppedReusedRequests = 0
        private val closed = AtomicBoolean(false)
        private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
        private val handlers = Collections.synchronizedList(mutableListOf<Thread>())

        private val acceptor = thread(name = "keepalive-mcp-acceptor", isDaemon = true) {
            while (!closed.get()) {
                val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue } catch (_: IOException) { break }
                acceptedSockets++
                sockets += socket
                handlers += thread(name = "keepalive-mcp-conn", isDaemon = true) {
                    socket.use { handleLoop(it) }
                }
            }
        }

        private fun handleLoop(socket: Socket) {
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            var requestsOnSocket = 0
            while (!closed.get()) {
                socket.soTimeout = keepAliveMs
                val firstLine = try { readLine(input) } catch (_: IOException) { return } ?: return
                if (firstLine.isBlank()) return
                requestsOnSocket++
                socket.soTimeout = 3_000
                val parts = firstLine.split(' ')
                if (parts.size < 2) return
                val httpMethod = parts[0]
                methods += httpMethod
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: return
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) headers[line.substring(0, idx).lowercase()] = line.substring(idx + 1).trim()
                }
                connectionHeaders += headers["connection"]
                val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                val body = if (contentLength > 0) {
                    val buf = ByteArray(contentLength)
                    var off = 0
                    while (off < contentLength) {
                        val n = input.read(buf, off, contentLength - off)
                        if (n <= 0) return
                        off += n
                    }
                    Json.parseToJsonElement(buf.decodeToString()).jsonObject
                } else null
                // Simulate the uvicorn HTTP/1.1 keep-alive race: server closes a reused socket right
                // as the client sends the next POST, returning 0 bytes (EOF) with no response headers.
                if (dropReusedConnection && requestsOnSocket >= 2) {
                    droppedReusedRequests++
                    return
                }
                val rpcMethod = body?.get("method")?.jsonPrimitive?.content
                if (rpcMethod != null) rpcMethods += rpcMethod
                val id = body?.get("id") ?: JsonNull
                val (status, payload) = when {
                    httpMethod == "GET" -> 200 to ""
                    rpcMethod == "initialize" -> 200 to """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"stateless-st","version":"1.0"}}}"""
                    rpcMethod == "notifications/initialized" -> 202 to ""
                    rpcMethod == "tools/list" -> 200 to """{"jsonrpc":"2.0","id":$id,"result":{"tools":[]}}"""
                    rpcMethod == "tools/call" -> 200 to """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"ok"}]}}"""
                    else -> 404 to ""
                }
                val bytes = payload.toByteArray(Charsets.UTF_8)
                val clientWantsClose = headers["connection"]?.equals("close", ignoreCase = true) == true
                val connHeader = if (clientWantsClose) "Connection: close\r\n" else "Connection: keep-alive\r\n"
                // Intentionally omit Mcp-Session-Id to match ST FastMCP stateless_http=True.
                output.write(
                    ("HTTP/1.1 $status OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n$connHeader\r\n")
                        .toByteArray(Charsets.US_ASCII)
                )
                output.write(bytes)
                output.flush()
                if (clientWantsClose) return
            }
        }

        private fun readLine(input: BufferedInputStream): String? {
            val sb = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                if (c == 10) return sb.toString().removeSuffix("\r")
                sb.append(c.toChar())
            }
        }

        override fun close() {
            closed.set(true)
            runCatching { listener.close() }
            synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            acceptor.join(1_000)
            synchronized(handlers) { handlers.toList() }.forEach { it.join(1_000) }
        }
    }

    companion object {
        private var previous: String? = null
        @JvmStatic @BeforeClass fun useJvmLogger() {
            previous = System.getProperty("slf4j.provider")
            System.setProperty("slf4j.provider", org.slf4j.helpers.NOP_FallbackServiceProvider::class.java.name)
        }
        @JvmStatic @AfterClass fun restoreJvmLogger() {
            previous?.let { System.setProperty("slf4j.provider", it) } ?: System.clearProperty("slf4j.provider")
        }
    }
}
