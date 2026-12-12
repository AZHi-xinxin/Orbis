package me.rerere.rikkahub.web.routes

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.DeviceEventConnection
import me.rerere.rikkahub.data.orbis.DeviceEventInput
import me.rerere.rikkahub.data.orbis.incoming
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.web.dto.ErrorResponse
import java.io.ByteArrayOutputStream
import kotlin.uuid.Uuid

@Serializable
private data class DeviceEventStatus(val protocol: Int = 1, val target_available: Boolean,
    val allow_wake: Boolean, val server_time_ms: Long = System.currentTimeMillis())

@Serializable
private data class DeviceEventReceipt(val event_id: String, val state: String, val duplicate: Boolean,
    val received_at: Long, val occurred_at: Long?, val error: String?)

/** Per-device grants expose only delivery and its own receipts, never a chat/context reader. */
fun Route.deviceEventRoutes(service: ChatService, conversations: ConversationRepository, settings: SettingsStore) {
    suspend fun ApplicationCall.connection(): DeviceEventConnection? {
        val header = request.headers[HttpHeaders.Authorization]
        val token = header?.takeIf { it.startsWith("Bearer ", true) }?.substring(7)?.trim()
        val connection = withContext(Dispatchers.IO) { runCatching { service.orbisEvents.devices.authenticate(token) }.getOrNull() }
        if (connection == null) respond(HttpStatusCode.Unauthorized, ErrorResponse("device_unauthorized", 401))
        return connection
    }
    suspend fun validTarget(connection: DeviceEventConnection): Boolean =
        service.orbisEvents.inbox.binding(connection.source) == connection.binding() &&
            settings.settingsFlow.value.assistants.any { it.id.toString() == connection.assistantId } &&
            conversations.getConversationSummaryOfAssistant(Uuid.parse(connection.conversationId), Uuid.parse(connection.assistantId))?.let {
                it.assistantId.toString() == connection.assistantId && !it.isConsultation
            } == true

    get("/orbis/devices/events/status") {
        val connection = call.connection() ?: return@get
        call.respond(DeviceEventStatus(target_available = validTarget(connection), allow_wake = connection.allowWake))
    }
    get("/orbis/devices/events/receipt") {
        val connection = call.connection() ?: return@get
        val event = withContext(Dispatchers.IO) {
            service.orbisEvents.inbox.receipt(connection.source, call.request.queryParameters["event_id"].orEmpty())
        }
        if (event == null) call.respond(HttpStatusCode.NotFound, ErrorResponse("event_not_found", 404))
        else call.respond(DeviceEventReceipt(event.eventId, event.state, true, event.receivedAt, event.occurredAt, event.error))
    }
    post("/orbis/devices/events") {
        val connection = call.connection() ?: return@post
        try {
            if (!validTarget(connection)) {
                call.respond(HttpStatusCode.Conflict, ErrorResponse("device_target_unavailable", 409)); return@post
            }
            val declared = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            require(declared == null || declared in 0..98_304) { "event_request_too_large" }
            val channel = call.receiveChannel()
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n < 0) break
                if (n == 0) continue
                require(bytes.size() + n <= 98_304) { "event_request_too_large" }
                bytes.write(buffer, 0, n)
            }
            // Strict shape: callers cannot supply source, target, files, callbacks or a context request.
            val input = Json.decodeFromString<DeviceEventInput>(bytes.toString(Charsets.UTF_8.name()))
            val (event, duplicate) = service.acceptOrbisEvent(connection.incoming(input))
            call.respond(if (duplicate) HttpStatusCode.OK else HttpStatusCode.Accepted,
                DeviceEventReceipt(event.eventId, event.state, duplicate, event.receivedAt, event.occurredAt, event.error))
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            val (code, status) = when (error.message) {
                "device_event_wake_not_allowed" -> "device_event_wake_not_allowed" to 403
                "device_connection_unavailable" -> "device_unauthorized" to 401
                else -> orbisEventRequestFailure(error)
            }
            call.respond(HttpStatusCode.fromValue(status), ErrorResponse(code, status))
        }
    }
}
