package me.rerere.rikkahub.web

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import java.net.HttpURLConnection
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendException
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.ExternalAssistantMessageRequest
import me.rerere.rikkahub.web.dto.ExternalAssistantMessageResponse
import me.rerere.rikkahub.web.routes.externalAssistantMessageRoute
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.BeforeClass
import org.junit.Test
import kotlin.uuid.Uuid

/** Real HTTP/parser coverage with a synthetic commit boundary; no Android state or model. */
class ExternalAssistantMessageRouteTest {
    companion object {
        private var previousLoggingProvider: String? = null
        private const val CID = "66dddb2b-a12f-435e-9b33-623b1ab2f378"
        @JvmStatic @BeforeClass fun useJvmLogging() {
            previousLoggingProvider = System.getProperty("slf4j.provider")
            System.setProperty("slf4j.provider", org.slf4j.helpers.NOP_FallbackServiceProvider::class.java.name)
        }
        @JvmStatic @AfterClass fun restoreJvmLogging() {
            previousLoggingProvider?.let { System.setProperty("slf4j.provider", it) }
                ?: System.clearProperty("slf4j.provider")
        }
    }

    private fun receipt(duplicate: Boolean = false, present: Boolean = true) = ExternalAssistantMessageResponse(
        request_id = "caller-stable-id", message_id = "11dddb2b-a12f-435e-9b33-623b1ab2f378",
        conversation_id = CID, assistant_id = "22dddb2b-a12f-435e-9b33-623b1ab2f378",
        created_at = "2026-12-01T00:00:00Z", duplicate = duplicate,
        message_present = present, message_selected = present,
    )

    private fun withServer(
        append: suspend (Uuid, ExternalAssistantMessageRequest) -> ExternalAssistantMessageResponse,
        check: (String) -> Unit,
    ) {
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(ContentNegotiation) { json(JsonInstant) }
            install(StatusPages) {
                exception<ApiException> { call, failure ->
                    call.respond(failure.status, ErrorResponse(failure.message, failure.status.value))
                }
                exception<Throwable> { call, failure ->
                    if (failure is CancellationException) throw failure
                    call.respond(HttpStatusCode.InternalServerError, ErrorResponse("request_failed", 500))
                }
            }
            routing { route("/api/conversations") { externalAssistantMessageRoute(append) } }
        }.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().single().port }
            check("http://127.0.0.1:$port")
        } finally { server.stop(0, 1000) }
    }

    private data class Reply(val status: Int, val body: String) {
        fun json() = Json.parseToJsonElement(body).jsonObject
    }

    private fun request(base: String, body: String, id: String = CID, type: String = "application/json"): Reply =
        requestBytes(base, body.toByteArray(), id, type)

    private fun requestBytes(base: String, body: ByteArray, id: String = CID, type: String = "application/json"): Reply {
        val connection = URI.create("$base/api/conversations/$id/assistant-message").toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.requestMethod = "POST"
            connection.setRequestProperty("Content-Type", type)
            connection.doOutput = true
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            return Reply(status, (connection.errorStream ?: connection.inputStream).bufferedReader().use { it.readText() })
        } finally { connection.disconnect() }
    }

    @Test fun textOnlyDefaultsPreserveEveryCharacterAndReturnCommitted201() {
        val text = "  外部原文\n第二行\n  "
        var calls = 0
        withServer(append = { id, input ->
            calls++
            assertEquals(Uuid.parse(CID), id)
            assertEquals(text, input.text)
            assertEquals("external", input.source)
            assertNull(input.request_id)
            receipt()
        }) { base ->
            val response = request(base, JsonObject(mapOf("text" to JsonPrimitive(text))).toString())
            assertEquals(201, response.status)
            assertEquals("committed", response.json().getValue("status").jsonPrimitive.content)
            assertEquals("ASSISTANT", response.json().getValue("role").jsonPrimitive.content)
            assertEquals("caller-stable-id", response.json().getValue("request_id").jsonPrimitive.content)
            assertEquals(1, calls)
        }
    }

    @Test fun duplicateReturnsOriginalReceipt200IncludingDeletedMessageState() {
        withServer(append = { _, input ->
            assertEquals("stable", input.request_id)
            assertEquals("VPS 自主醒来", input.source)
            receipt(duplicate = true, present = false)
        }) { base ->
            val response = request(base, """{"text":"既成消息","request_id":"stable","source":"VPS 自主醒来"}""")
            assertEquals(200, response.status)
            val body = response.json()
            assertTrue(body.getValue("duplicate").jsonPrimitive.boolean)
            assertFalse(body.getValue("message_present").jsonPrimitive.boolean)
            assertFalse(body.getValue("message_selected").jsonPrimitive.boolean)
            assertEquals(receipt().message_id, body.getValue("message_id").jsonPrimitive.content)
            assertEquals(receipt().created_at, body.getValue("created_at").jsonPrimitive.content)
        }
    }

    @Test fun roleToolGenerationAndCallerFieldsAreRejectedBeforeCommit() {
        var calls = 0
        withServer(append = { _, _ -> calls++; receipt() }) { base ->
            for ((key, value) in listOf(
                "role" to "\"SYSTEM\"", "parts" to "[]", "tools" to "[]", "generate" to "false",
                "callerIdentity" to "\"another-owner\"", "metadata" to "{}",
            )) {
                val response = request(base, """{"text":"valid","$key":$value}""")
                assertEquals(key, 400, response.status)
                assertEquals("external_assistant_invalid_request", response.json().getValue("error").jsonPrimitive.content)
            }
            assertEquals(0, calls)
        }
    }

    @Test fun missingOrWrongTypedTextCannotBecomeAnEmptyAssistantMessage() {
        var calls = 0
        withServer(append = { _, _ -> calls++; receipt() }) { base ->
            for (body in listOf("{}", "{\"text\":null}", "{\"text\":42}", "{\"text\":\"ok\",\"source\":null}")) {
                assertEquals(body, 400, request(base, body).status)
            }
            assertEquals(0, calls)
        }
    }

    @Test fun coreRejectionsPreserveTypedHttpStatusAndNeverReturnAccepted() {
        withServer(append = { _, input -> throw ExternalAssistantAppendException(input.text) }) { base ->
            val cases = mapOf(
                "external_assistant_text_required" to 400,
                "external_assistant_identity_required" to 400,
                "external_assistant_content_too_large" to 413,
                "external_assistant_conversation_missing" to 404,
                "external_assistant_request_id_conflict" to 409,
                "external_assistant_conversation_owner_changed" to 409,
                "external_assistant_history_busy" to 409,
                "external_assistant_history_conflict" to 409,
            )
            for ((code, status) in cases) {
                val response = request(base, "{\"text\":\"$code\"}")
                assertEquals(code, status, response.status)
                assertEquals(code, response.json().getValue("error").jsonPrimitive.content)
            }
        }
    }

    @Test fun unknownCommitFailureIsNotReportedAsSavedOrEchoed() {
        withServer(append = { _, _ -> throw ExternalAssistantAppendException("private-path-or-content") }) { base ->
            val response = request(base, "{\"text\":\"private external text\"}")
            assertEquals(500, response.status)
            assertEquals("external_assistant_write_unconfirmed", response.json().getValue("error").jsonPrimitive.content)
            assertFalse(response.body.contains("private"))
        }
    }

    @Test fun malformedUtf8AndOversizedBodyDoNotReachCommit() {
        var calls = 0
        withServer(append = { _, _ -> calls++; receipt() }) { base ->
            assertEquals(400, requestBytes(base, byteArrayOf(0xc3.toByte(), 0x28)).status)
            assertEquals(400, request(base, "{\"text\":\"" + "x".repeat(1024 * 1024) + "\"}").status)
            assertEquals(400, request(base, "{\"text\":\"x\"}", type = "text/plain").status)
            assertEquals(0, calls)
        }
    }

    @Test fun invalidConversationIdDoesNotReachCommit() {
        var calls = 0
        withServer(append = { _, _ -> calls++; receipt() }) { base ->
            assertEquals(400, request(base, "{\"text\":\"x\"}", id = "not-a-uuid").status)
            assertEquals(0, calls)
        }
    }
}
