package me.rerere.rikkahub.data.ai.mcp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.client.HttpClient
import io.ktor.client.plugins.expectSuccess
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.charsets.TooLongLineException
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readUTF8Line
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.McpJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.io.encoding.Base64

/** Explicit per-server mode. A request has exactly one real POST, with JSON or inline
 * SSE responses. It never opens GET, retries a POST, or pretends an upstream error is 405.
 * Server-initiated independent notifications and GET resumption are unavailable in this mode.
 * The owning registry supplies its no-redirect/no-connection-retry HTTP client. */
internal class PostOnlyMcpTransport(
    private val client: HttpClient,
    private val url: String,
    private val requestBuilder: HttpRequestBuilder.() -> Unit = {},
) : AbstractClientTransport() {
    override val logger = KotlinLogging.logger {}
    @Volatile private var sessionId: String? = null
    @Volatile private var protocolVersion: String? = null
    private val lock = Any()
    private val operations = mutableSetOf<Job>()
    private var closed = false

    override suspend fun initialize() = Unit

    override suspend fun performSend(message: JSONRPCMessage, options: TransportSendOptions?) = coroutineScope {
        // A resumption request is not permission to send the original business operation again.
        if (options?.resumptionToken != null) fail("mcp_post_only_resumption_unavailable")
        val operation = currentCoroutineContext().job
        synchronized(lock) {
            if (closed) throw CancellationException("mcp_post_only_closed")
            operations.add(operation)
        }
        try {
            client.preparePost(url) {
                expectSuccess = false
                headers.append(HttpHeaders.Accept, "application/json, text/event-stream")
                contentType(ContentType.Application.Json)
                sessionId?.let { headers.append("Mcp-Session-Id", it) }
                protocolVersion?.let { headers.append("MCP-Protocol-Version", it) }
                appendMessageHeaders(message)
                setBody(McpJson.encodeToString(message))
                requestBuilder()
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    // Never retain a remote error body or URL: either can contain a credential.
                    throw StreamableHttpError(response.status.value, "mcp_post_http_error_${response.status.value}")
                }
                if (response.status == HttpStatusCode.Accepted) {
                    if (message is JSONRPCRequest) fail("mcp_post_response_missing")
                    return@execute
                }
                when (response.contentType()?.withoutParameters()) {
                    ContentType.Application.Json -> {
                        val text = response.readBoundedJson()
                        if (text.isBlank() && message !is JSONRPCRequest) return@execute
                        if (!deliver(text, message, response)) fail("mcp_post_response_missing")
                    }
                    ContentType.Text.EventStream -> readPostEvents(response, message)
                    else -> fail("mcp_post_response_content_type")
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: StreamableHttpError) {
            throw error
        } catch (_: SerializationException) {
            throw SerializationException("mcp_post_response_invalid")
        } catch (_: IOException) {
            throw IOException("mcp_post_network_failed")
        } catch (_: Exception) {
            fail("mcp_post_transport_failed")
        } finally {
            synchronized(lock) { operations.remove(operation) }
        }
    }

    override suspend fun closeResources() {
        val active = synchronized(lock) { closed = true; operations.toList() }
        active.forEach { it.cancel(CancellationException("mcp_post_only_closed")) }
        // The HTTP client is shared and belongs to McpManager, not this server transport.
    }

    /** Returns true only for this request's terminal response (success or JSON-RPC error).
     * Do not rewrite IDs, consume another request's result, or turn a missing result into success. */
    private suspend fun deliver(text: String, request: JSONRPCMessage, response: HttpResponse): Boolean {
        val incoming = McpJson.decodeFromString<JSONRPCMessage>(text)
        val responseId = when (incoming) {
            is JSONRPCResponse -> incoming.id
            is JSONRPCError -> incoming.id
            else -> null
        }
        val terminal = incoming is JSONRPCResponse || incoming is JSONRPCError
        if (terminal && (request !is JSONRPCRequest || responseId != request.id)) {
            fail("mcp_post_response_id_mismatch")
        }
        if (request is JSONRPCRequest && request.method == "initialize" && incoming is JSONRPCResponse) {
            val result = McpJson.parseToJsonElement(text).jsonObject["result"]?.jsonObject
            protocolVersion = result?.get("protocolVersion")?.jsonPrimitive?.contentOrNull
                ?: fail("mcp_post_initialize_version_missing")
            sessionId = response.headers["Mcp-Session-Id"]
        }
        _onMessage(incoming)
        return terminal || request !is JSONRPCRequest
    }

    private suspend fun readPostEvents(response: HttpResponse, request: JSONRPCMessage) {
        val channel = response.bodyAsChannel()
        val data = StringBuilder()
        var event: String? = null
        var firstLine = true
        var received = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val raw = try { channel.readUTF8Line(MAX_RESPONSE) }
                catch (_: TooLongLineException) { fail("mcp_post_response_too_large") }
            // Per SSE, an unterminated final event is not dispatched as a complete response.
            if (raw == null) break
            val line = if (firstLine) raw.removePrefix("\uFEFF") else raw
            firstLine = false
            if (line.isEmpty()) {
                if (data.isNotEmpty()) {
                    val payload = data.toString().removeSuffix("\n")
                    when (event) {
                        null, "message" -> received = deliver(payload, request, response) || received
                        "error" -> fail("mcp_post_sse_error")
                    }
                }
                data.clear(); event = null
                if (received && request is JSONRPCRequest) return
            } else if (!line.startsWith(':')) {
                val name = line.substringBefore(':')
                val value = line.substringAfter(':', "").removePrefix(" ")
                when (name) {
                    "event" -> event = value
                    "data" -> {
                        if (data.length.toLong() + value.length + 1 > MAX_RESPONSE) fail("mcp_post_response_too_large")
                        data.append(value).append('\n')
                    }
                    // id/retry do not authorize an independent GET or replay in POST-only mode.
                }
            }
        }
        if (request is JSONRPCRequest && !received) fail("mcp_post_response_missing")
    }

    private suspend fun HttpResponse.readBoundedJson(): String {
        val input = bodyAsChannel()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.readAvailable(buffer, 0, buffer.size)
            if (count < 0) break
            if (output.size().toLong() + count > MAX_RESPONSE) fail("mcp_post_response_too_large")
            output.write(buffer, 0, count)
        }
        return output.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    private fun HttpRequestBuilder.appendMessageHeaders(message: JSONRPCMessage) {
        val (method, params) = when (message) {
            is JSONRPCRequest -> message.method to message.params
            is JSONRPCNotification -> message.method to message.params
            else -> return
        }
        headers.append("Mcp-Method", method)
        val values = params as? JsonObject ?: return
        val name = listOf("name", "uri").firstNotNullOfOrNull { key ->
            (values[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        } ?: return
        // Match SDK 0.15's header encoding, including its base64 sentinel escaping.
        val unsafe = name.any { it != '\t' && it.code !in 0x20..0x7e } ||
            name.firstOrNull()?.isWhitespace() == true || name.lastOrNull()?.isWhitespace() == true ||
            (name.startsWith("=?base64?") && name.endsWith("?="))
        headers.append("Mcp-Name", if (unsafe) "=?base64?${Base64.Default.encode(name.encodeToByteArray())}?=" else name)
    }

    private fun fail(code: String): Nothing = throw StreamableHttpError(null, code)

    private companion object { const val MAX_RESPONSE = 16 * 1024 * 1024 }
}
