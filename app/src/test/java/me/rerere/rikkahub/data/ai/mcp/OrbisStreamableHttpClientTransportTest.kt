package me.rerere.rikkahub.data.ai.mcp

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import java.io.BufferedInputStream
import java.io.Closeable
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

class OrbisStreamableHttpClientTransportTest {
    @Test(timeout = 10_000)
    fun `server form is answered before POST EOF and tool result releases the stream`() = runBlocking {
        Fixture(Reply.FORM).use { fixture ->
            val client = fixture.connect()
            try {
                val result = withTimeout(2_000) { call(client) }
                assertEquals("accepted", (result.content.single() as TextContent).text)
                assertTrue(fixture.replyBeforeTerminal.get())
                assertTrue(fixture.closedStream.await(1, TimeUnit.SECONDS))
                assertEquals(1, fixture.calls)
                assertEquals("2025-11-25", fixture.callProtocol)
                assertEquals("synthetic-session", fixture.callSession)
            } finally { client.close() }
        }
    }

    @Test(timeout = 10_000)
    fun `mismatched SSE response id never becomes current tool success`() = runBlocking {
        Fixture(Reply.WRONG_ID).use { fixture ->
            val client = fixture.connect()
            try {
                val failure = runCatching { withTimeout(1_000) { call(client) } }.exceptionOrNull()
                assertNotNull(failure)
                assertFalse("Must reject the bad frame before deadline", failure is TimeoutCancellationException)
                assertTrue(fixture.closedStream.await(1, TimeUnit.SECONDS))
                assertEquals(1, fixture.calls)
            } finally { client.close() }
        }
    }

    @Test(timeout = 10_000)
    fun `matching RPC error completes without waiting for SSE EOF`() = runBlocking {
        Fixture(Reply.RPC_ERROR).use { fixture ->
            val client = fixture.connect()
            try {
                val failure = runCatching { withTimeout(1_000) { call(client) } }.exceptionOrNull()
                assertTrue(failure is McpException)
                assertTrue(fixture.closedStream.await(1, TimeUnit.SECONDS))
                assertEquals(1, fixture.calls)
            } finally { client.close() }
        }
    }

    @Test(timeout = 10_000)
    fun `transport close cancels an active POST and releases its response`() = runBlocking {
        Fixture(Reply.HANG).use { fixture ->
            val client = fixture.connect()
            try {
                supervisorScope {
                    val running = async { runCatching { call(client) }.exceptionOrNull() }
                    withTimeout(1_000) { while (fixture.calls == 0) delay(5) }
                    client.close()
                    assertNotNull(withTimeout(1_000) { running.await() })
                    assertTrue(fixture.closedStream.await(1, TimeUnit.SECONDS))
                }
            } finally { client.close() }
        }
    }

    private suspend fun call(client: Client) = client.callTool(
        CallToolRequest(CallToolRequestParams("synthetic", JsonObject(emptyMap()))),
        RequestOptions(timeout = 3.seconds),
    )

    private enum class Reply { FORM, WRONG_ID, RPC_ERROR, HANG }

    private class Fixture(private val reply: Reply) : Closeable {
        private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val stopped = AtomicBoolean(false)
        private val sockets = Collections.synchronizedList(mutableListOf<Socket>())
        private val handlers = Collections.synchronizedList(mutableListOf<Thread>())
        private val failure = AtomicReference<Throwable?>()
        private val answered = CountDownLatch(1)
        val closedStream = CountDownLatch(1)
        val replyBeforeTerminal = AtomicBoolean(false)
        @Volatile var calls = 0
        @Volatile var callProtocol: String? = null
        @Volatile var callSession: String? = null
        private val ok = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
            .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
            .readTimeout(0, TimeUnit.MILLISECONDS).build()
        private val http = HttpClient(OkHttp) { engine { preconfigured = ok }; install(SSE) }
        private val worker = thread(name = "mcp-stream-test-listener", isDaemon = true) {
            while (!stopped.get()) {
                val socket = try { listener.accept() } catch (_: Exception) { break }
                sockets += socket
                handlers += thread(name = "mcp-stream-test-request", isDaemon = true) {
                    socket.use {
                        try { handle(socket) }
                        catch (error: Throwable) { if (!stopped.get()) failure.compareAndSet(null, error) }
                    }
                }
            }
        }

        suspend fun connect(): Client {
            val client = Client(Implementation("synthetic", "1"), ClientOptions(
                capabilities = ClientCapabilities(elicitation = ClientCapabilities.Elicitation(form = JsonObject(emptyMap())))
            ))
            client.setRequestHandler<ElicitRequest>(Method.Defined.ElicitationCreate) { _, _ ->
                delay(40)
                ElicitResult(ElicitResult.Action.Accept, buildJsonObject { put("approved", true) })
            }
            try {
                client.connect(OrbisStreamableHttpClientTransport(http, "http://127.0.0.1:${listener.localPort}/mcp"))
                return client
            } catch (error: Throwable) { client.close(); throw error }
        }

        private fun handle(socket: Socket) {
            socket.soTimeout = 4_000
            val input = BufferedInputStream(socket.getInputStream())
            fun line(): String {
                val bytes = ArrayList<Byte>()
                while (true) {
                    val ch = input.read(); check(ch >= 0)
                    if (ch == 10) break
                    if (ch != 13) bytes += ch.toByte()
                    check(bytes.size < 16_384)
                }
                return bytes.toByteArray().toString(Charsets.UTF_8)
            }
            val first = line().split(' ')
            val headers = mutableMapOf<String, String>()
            while (true) {
                val item = line(); if (item.isEmpty()) break
                headers[item.substringBefore(':').lowercase()] = item.substringAfter(':').trim()
            }
            val size = headers["content-length"]?.toInt() ?: 0; check(size in 0..65_536)
            val body = if (size == 0) null else Json.parseToJsonElement(input.readNBytes(size).toString(Charsets.UTF_8)).jsonObject
            val method = body?.get("method")?.jsonPrimitive?.content
            val id = body?.get("id") ?: JsonNull
            val output = socket.getOutputStream()
            fun response(status: Int, value: String = "", session: Boolean = false) {
                val data = value.toByteArray()
                output.write(("HTTP/1.1 $status Synthetic\r\nContent-Type: application/json\r\nContent-Length: ${data.size}\r\nConnection: close\r\n" +
                    if (session) "Mcp-Session-Id: synthetic-session\r\n\r\n" else "\r\n").toByteArray())
                output.write(data); output.flush()
            }
            when {
                first[0] == "GET" -> response(405)
                method == "initialize" -> response(200,
                    """{"jsonrpc":"2.0","id":$id,"result":{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"synthetic","version":"1"}}}""", true)
                method in listOf("notifications/initialized", "notifications/cancelled") -> response(202)
                id == JsonPrimitive("synthetic-ask") -> {
                    check(body!!.getValue("result").jsonObject["content"]?.jsonObject?.get("approved") == JsonPrimitive(true))
                    answered.countDown(); response(202)
                }
                method == "tools/call" -> {
                    calls++
                    callProtocol = headers["mcp-protocol-version"]
                    callSession = headers["mcp-session-id"]
                    output.write("HTTP/1.1 200 Synthetic\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n: ready\n\n".toByteArray()); output.flush()
                    if (reply == Reply.FORM) {
                        output.write("""data: {"jsonrpc":"2.0","id":"synthetic-ask","method":"elicitation/create","params":{"mode":"form","message":"Synthetic only","requestedSchema":{"type":"object","properties":{"approved":{"type":"boolean"}},"required":["approved"]}}}""".toByteArray())
                        output.write("\n\n".toByteArray()); output.flush()
                        replyBeforeTerminal.set(answered.await(1, TimeUnit.SECONDS))
                        check(replyBeforeTerminal.get()) { "The server cannot end its tool stream before the client answers" }
                    }
                    if (reply != Reply.HANG) {
                        val terminalId = if (reply == Reply.WRONG_ID) JsonPrimitive("wrong-id") else id
                        val terminal = if (reply == Reply.RPC_ERROR)
                            """{"jsonrpc":"2.0","id":$terminalId,"error":{"code":-32602,"message":"synthetic_error"}}"""
                        else """{"jsonrpc":"2.0","id":$terminalId,"result":{"content":[{"type":"text","text":"accepted"}]}}"""
                        output.write("data: $terminal\n\n".toByteArray()); output.flush()
                    }
                    // Deliberately do not send EOF; the transport must finish or cancel its own response.
                    check(input.read() == -1)
                    closedStream.countDown()
                }
                else -> error("Unexpected synthetic request: $method")
            }
        }

        override fun close() {
            stopped.set(true); listener.close(); answered.countDown()
            synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            worker.join(1_000)
            synchronized(handlers) { handlers.toList() }.forEach { it.join(1_000); assertFalse(it.isAlive) }
            http.close(); ok.connectionPool.evictAll(); ok.dispatcher.executorService.shutdownNow()
            assertFalse(worker.isAlive)
            failure.get()?.let { throw AssertionError("Synthetic server failed", it) }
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
