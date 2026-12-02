package me.rerere.rikkahub.data.orbis.external

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import java.security.MessageDigest
import java.util.UUID

/** Transport-neutral input. External content is data in the original conversation. */
@Serializable
data class ExternalChatRequest(
    val conversation_id: String,
    val message: String = "",
    val source: String = "external",
    val request_id: String = UUID.randomUUID().toString(),
    val attachments: List<ExternalChatAttachment> = emptyList(),
    val generate: Boolean = true,
    val occurred_at: Long? = null,
    val callback_url: String? = null,
    val callback_headers: Map<String, String> = emptyMap(),
)

@Serializable
data class ExternalChatAttachment(
    val type: String = "file",
    val file_id: Long? = null,
    val url: String? = null,
    /** A file in this plugin's own directory, available to plugin callers only. */
    val name: String? = null,
    val filename: String? = null,
    val mime_type: String? = null,
)

@Serializable
data class ExternalChatDelivery(
    val requestId: String,
    val fingerprint: String,
    val actor: String,
    val parts: List<UIMessagePart>,
    val pluginId: String? = null,
    val pluginHash: String? = null,
    val callbackUrl: String? = null,
    val callbackHeaders: Map<String, String> = emptyMap(),
)

@Serializable
data class ExternalChatReply(val id: String, val parts: List<UIMessagePart>)

@Serializable
data class ExternalChatResult(
    val receipt_id: String,
    val request_id: String,
    val conversation_id: String,
    val assistant_id: String,
    val state: String,
    val finished: Boolean,
    val duplicate: Boolean = false,
    val message_id: String? = null,
    val replies: List<ExternalChatReply> = emptyList(),
    val text: String = "",
    val error: String? = null,
    val callback_status: String? = null,
)

private val externalJson = Json { encodeDefaults = true }
fun externalChatFingerprint(request: ExternalChatRequest): String = MessageDigest.getInstance("SHA-256")
    .digest(externalJson.encodeToString(request).toByteArray()).joinToString("") { "%02x".format(it) }

fun externalChatSource(conversation: String, actor: String, label: String): String =
    "external_chat.${UUID.nameUUIDFromBytes("$conversation\u0000$actor".toByteArray())}.$label"

fun isExternalChatSource(source: String): Boolean = source.startsWith("external_chat.") &&
    source.removePrefix("external_chat.").let {
        runCatching { UUID.fromString(it.substringBefore('.')) }.isSuccess && it.substringAfter('.', "").isNotBlank()
    }

fun externalChatSourceLabel(source: String): String = source.removePrefix("external_chat.").substringAfter('.')

fun externalChatFinished(event: OrbisInboxEvent): Boolean = event.state in
    setOf("replied", "failed", "skipped", "suppressed", "target_invalid", "unknown") ||
    event.state == "displayed" && !event.wake

/** An input or independently appended assistant reply starts a different result boundary. */
fun externalChatResult(event: OrbisInboxEvent, messages: List<UIMessage>, duplicate: Boolean = false): ExternalChatResult {
    val delivery = requireNotNull(event.externalChat)
    val index = messages.indexOfFirst { it.id.toString() == event.id && it.orbisEvent?.recordId == event.id }
    val replies = if (index < 0) emptyList() else messages.drop(index + 1)
        .takeWhile { it.role != MessageRole.USER && it.orbisExternalAssistant == null }
        .filter { it.role == MessageRole.ASSISTANT && !it.orbisBodyDriveReply && !it.orbisRecalled }
        .map { message -> ExternalChatReply(message.id.toString(), message.parts.filter {
            it is UIMessagePart.Text || it is UIMessagePart.Image || it is UIMessagePart.Document ||
                it is UIMessagePart.Audio || it is UIMessagePart.Video
        }) }.filter { it.parts.isNotEmpty() }
    return ExternalChatResult(event.id, delivery.requestId, event.conversationId, event.assistantId,
        event.state, externalChatFinished(event), duplicate, event.id.takeIf { index >= 0 }, replies,
        replies.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text },
        event.error, event.externalCallbackStatus)
}
