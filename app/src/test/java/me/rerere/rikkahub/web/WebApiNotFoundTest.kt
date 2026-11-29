package me.rerere.rikkahub.web

import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.content.singlePageApplication
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.web.dto.ErrorResponse
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebApiNotFoundTest {
    companion object {
        private const val LOGGING_PROVIDER_PROPERTY = "slf4j.provider"
        private var previousLoggingProvider: String? = null

        @JvmStatic @BeforeClass
        fun useJvmLoggingProvider() {
            previousLoggingProvider = System.getProperty(LOGGING_PROVIDER_PROPERTY)
            // The Android SLF4J binding calls android.util.Log during Ktor startup.
            // Use the API's existing NOP provider in this JVM fixture; HTTP stays real.
            System.setProperty(LOGGING_PROVIDER_PROPERTY,
                org.slf4j.helpers.NOP_FallbackServiceProvider::class.java.name)
        }

        @JvmStatic @AfterClass
        fun restoreJvmLoggingProperty() {
            previousLoggingProvider?.let { System.setProperty(LOGGING_PROVIDER_PROPERTY, it) }
                ?: System.clearProperty(LOGGING_PROVIDER_PROPERTY)
        }
    }

    private fun withServer(hasStaticIndex: Boolean = false, check: (String, AtomicInteger) -> Unit) {
        val sends = AtomicInteger()
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(ContentNegotiation) { json() }
            install(StatusPages) { orbisNotFoundFallback() }
            // Match the real startup order: static SPA registration precedes API routes.
            routing {
                staticResources("/", if (hasStaticIndex) "orbis-not-found-test-static" else "orbis-not-found-test-no-static-assets") {
                    default("index.html")
                    enableAutoHeadResponse()
                    singlePageApplication()
                }
            }
            routing {
                post("/api/external-chat") {
                    if (call.request.queryParameters["wait_ms"] == "-1") {
                        call.respond(HttpStatusCode.BadRequest, ErrorResponse("external_chat_wait_invalid", 400))
                    } else {
                        sends.incrementAndGet()
                        call.respond(HttpStatusCode.NotFound, ErrorResponse("external_chat_conversation_missing", 404))
                    }
                }
                get("/api/external-chat/{receiptId}") {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("external_chat_receipt_missing", 404))
                }
                get("/api/files/missing") {
                    call.respond(HttpStatusCode.NotFound, ErrorResponse("File not found", 404))
                }
                get("/api/protected") {
                    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("Unauthorized", 401))
                }
                get("/api/conversations") { call.respond(listOf(mapOf("id" to "synthetic-conversation"))) }
            }
        }.start(wait = false)
        try {
            val port = runBlocking { server.engine.resolvedConnectors().single().port }
            check("http://127.0.0.1:$port", sends)
        } finally {
            server.stop(0, 1000)
        }
    }

    private data class Response(val status: Int, val body: String)

    private fun request(base: String, path: String, method: String = "GET"): Response {
        val connection = URI.create(base + path).toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5000
            connection.readTimeout = 5000
            connection.requestMethod = method
            if (method == "POST") {
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.outputStream.use { it.write("{}".toByteArray()) }
            }
            val status = connection.responseCode
            val body = (connection.errorStream ?: connection.inputStream).bufferedReader().use { it.readText() }
            return Response(status, body)
        } finally {
            connection.disconnect()
        }
    }

    private fun assertError(response: Response, status: Int, error: String) {
        assertEquals(status, response.status)
        val body = Json.parseToJsonElement(response.body).jsonObject
        assertEquals(status, body.getValue("code").jsonPrimitive.int)
        assertEquals(error, body.getValue("error").jsonPrimitive.content)
    }

    @Test fun explicitConversationAndReceiptErrorsKeepTheirCodes() = withServer { base, _ ->
        assertError(request(base, "/api/external-chat", "POST"), 404, "external_chat_conversation_missing")
        assertError(request(base, "/api/external-chat/missing-receipt"), 404, "external_chat_receipt_missing")
        assertError(request(base, "/api/files/missing"), 404, "File not found")
    }

    @Test fun unmatchedPostRouteKeepsTheUnifiedNotFoundFormat() = withServer { base, _ ->
        assertError(request(base, "/api/no-such-route", "POST"), 404, "Not Found")
    }

    @Test fun missingGetAndStaticResourcesKeepJsonWhenTheIndexIsMissing() = withServer { base, _ ->
        assertError(request(base, "/api/no-such-route"), 404, "Not Found")
        assertError(request(base, "/missing-static.js"), 404, "Not Found")
    }

    @Test fun existingStaticIndexAndSpaFallbackAreStillServed() = withServer(hasStaticIndex = true) { base, _ ->
        for (path in listOf("/", "/client/nested-page", "/missing-static.js", "/api/no-such-route")) {
            val response = request(base, path)
            assertEquals(path, 200, response.status)
            assertTrue(path, response.body.contains("orbis-not-found-fixture"))
        }
        assertError(request(base, "/api/external-chat/missing-receipt"), 404, "external_chat_receipt_missing")
        assertError(request(base, "/api/no-such-route", "POST"), 404, "Not Found")
    }

    @Test fun registeredNegativeWaitProbeDoesNotEnterSend() = withServer { base, sends ->
        assertError(request(base, "/api/external-chat?wait_ms=-1", "POST"), 400, "external_chat_wait_invalid")
        assertEquals(0, sends.get())
    }

    @Test fun otherHandledStatusesAndSuccessfulResponseAreUnchanged() = withServer { base, _ ->
        assertError(request(base, "/api/protected"), 401, "Unauthorized")
        assertEquals(200, request(base, "/api/conversations").status)
    }
}
