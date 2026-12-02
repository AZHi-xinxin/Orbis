package me.rerere.rikkahub.web.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import me.rerere.rikkahub.web.BadRequestException

/** External prose only. Roles, tools and local generation receipts are never caller supplied. */
@Serializable
internal data class ExternalAssistantMessageRequest(
    val text: String,
    val request_id: String? = null,
    val source: String = "external",
)

@Serializable
internal data class ExternalAssistantMessageResponse(
    val request_id: String,
    val message_id: String,
    val conversation_id: String,
    val assistant_id: String,
    val created_at: String,
    val duplicate: Boolean,
    val message_present: Boolean,
    val message_selected: Boolean,
    val status: String = "committed",
    val role: String = "ASSISTANT",
)

private val externalAssistantJson = Json { ignoreUnknownKeys = false }

internal fun decodeExternalAssistantMessageRequest(value: JsonObject): ExternalAssistantMessageRequest =
    try {
        externalAssistantJson.decodeFromJsonElement<ExternalAssistantMessageRequest>(value)
    } catch (_: Exception) {
        // Parser diagnostics may contain the message or caller-supplied fields.
        throw BadRequestException("external_assistant_invalid_request")
    }
