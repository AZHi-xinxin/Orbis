package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.*
import kotlinx.coroutines.CancellationException
import me.rerere.rikkahub.data.orbis.external.ExternalChatHost
import me.rerere.rikkahub.data.orbis.external.ExternalChatRequest
import me.rerere.rikkahub.web.dto.ErrorResponse

/** Registered alongside ordinary chat/file routes under the same Web authentication policy. */
fun Route.externalChatRoutes(host: ExternalChatHost) {
    route("/external-chat") {
        post {
            try {
                val wait = call.request.queryParameters["wait_ms"]?.toLong() ?: 0L
                require(wait >= 0) { "external_chat_wait_invalid" }
                val accepted = host.send(call.receive<ExternalChatRequest>())
                val result = if (wait > 0) host.result(accepted.receipt_id, waitMs = wait)
                    .copy(duplicate = accepted.duplicate) else accepted
                call.respond(if (result.finished) HttpStatusCode.OK else HttpStatusCode.Accepted, result)
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { externalChatError(call, e) }
        }
        get("/{receiptId}") {
            try {
                val wait = call.request.queryParameters["wait_ms"]?.toLong() ?: 0L
                call.respond(host.result(requireNotNull(call.parameters["receiptId"]), waitMs = wait))
            } catch (e: CancellationException) { throw e }
              catch (e: Exception) { externalChatError(call, e) }
        }
    }
}

private suspend fun externalChatError(call: io.ktor.server.application.ApplicationCall, error: Exception) {
    val code = error.message?.takeIf { it.matches(Regex("(?:external_chat|event|invalid_event)_[a-z0-9_]+")) }
        ?: if (error is IllegalArgumentException) "external_chat_arguments_invalid" else "external_chat_request_failed"
    val status = when {
        code.endsWith("_conflict") -> HttpStatusCode.Conflict
        code.endsWith("_missing") -> HttpStatusCode.NotFound
        code == "external_chat_request_failed" -> HttpStatusCode.InternalServerError
        else -> HttpStatusCode.BadRequest
    }
    call.respond(status, ErrorResponse(code, status.value))
}
