package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendException
import me.rerere.rikkahub.web.dto.ErrorResponse
import me.rerere.rikkahub.web.dto.ExternalAssistantMessageRequest
import me.rerere.rikkahub.web.dto.ExternalAssistantMessageResponse
import me.rerere.rikkahub.web.dto.decodeExternalAssistantMessageRequest
import kotlin.uuid.Uuid

/** Register inside the existing authenticated conversation route and its visibility guard. */
internal fun Route.externalAssistantMessageRoute(
    append: suspend (Uuid, ExternalAssistantMessageRequest) -> ExternalAssistantMessageResponse,
) {
    post("/{id}/assistant-message") {
        val id = call.parameters["id"].toUuid("conversation id")
        // Bound the wire body independently of the existing encoded message-node budget.
        val request = decodeExternalAssistantMessageRequest(call.receiveBoundedWebJson<JsonObject>(1024 * 1024))
        try {
            val result = append(id, request)
            call.respond(if (result.duplicate) HttpStatusCode.OK else HttpStatusCode.Created, result)
        } catch (failure: ExternalAssistantAppendException) {
            val status = when (failure.code) {
                "external_assistant_text_required", "external_assistant_identity_required" -> HttpStatusCode.BadRequest
                "external_assistant_content_too_large" -> HttpStatusCode.PayloadTooLarge
                "external_assistant_conversation_missing" -> HttpStatusCode.NotFound
                "external_assistant_request_id_conflict", "external_assistant_conversation_owner_changed",
                "external_assistant_history_busy", "external_assistant_history_conflict" -> HttpStatusCode.Conflict
                else -> HttpStatusCode.InternalServerError
            }
            val code = if (status == HttpStatusCode.InternalServerError) "external_assistant_write_unconfirmed" else failure.code
            call.respond(status, ErrorResponse(code, status.value))
        }
    }
}
