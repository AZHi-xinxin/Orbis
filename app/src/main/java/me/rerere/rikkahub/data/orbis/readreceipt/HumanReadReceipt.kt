package me.rerere.rikkahub.data.orbis.readreceipt

import me.rerere.ai.ui.HostUserAddress
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import java.security.MessageDigest

@Serializable
data class HumanReadReceipt(val messageId: String, val sourceDigest: String, val displayedAt: Long)

/** A display acknowledgement, not evidence that the human read every word or chose not to reply. */
const val HUMAN_READ_MARKER = "（人类已读）"
private const val DISPLAY_NOTICE = "\n\n$HUMAN_READ_MARKER"
private const val READ_PROJECTION = "orbis_human_read_projection_v1"

internal fun readableReply(message: UIMessage): Boolean =
    message.role == MessageRole.ASSISTANT && !message.isSynthetic && !message.orbisRecalled &&
        message.orbisEvent == null && message.orbisVoiceCallId == null &&
        me.rerere.rikkahub.data.orbis.privateroom.privateRoomPublicParts(message.parts, includePlaceholder = false)
            .any { it is UIMessagePart.Text && it.text.isNotBlank() } &&
        message.parts.none { it is UIMessagePart.Tool && it.isPending }

/** Hash only: the sidecar never duplicates private prose, tools or reasoning. Edits invalidate it. */
internal fun readReceiptDigest(message: UIMessage): String = MessageDigest.getInstance("SHA-256")
    .digest(JsonInstant.encodeToString(message.parts).toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

fun humanReadReceipt(message: UIMessage, displayedAt: Long): HumanReadReceipt? =
    if (!readableReply(message)) null else HumanReadReceipt(message.id.toString(), readReceiptDigest(message), displayedAt)

/** Request-only projection AFTER all history filters. Match receipts against untouched sources,
 * then tag only surviving replies. Never invalidate manual pruning's source hash. */
fun projectHumanReadReceipts(
    messages: List<UIMessage>, receipts: Map<String, HumanReadReceipt>, enabled: Boolean,
    sourceMessages: List<UIMessage> = messages,
    address: HostUserAddress = HostUserAddress(),
): List<UIMessage> {
    if (!enabled || receipts.isEmpty()) return messages
    val acknowledged = sourceMessages.filter { source ->
        val receipt = receipts[source.id.toString()]
        receipt != null && readableReply(source) && receipt.sourceDigest == readReceiptDigest(source)
    }.map { it.id }.toSet()
    val notice = "\n\n（${address.human}已读）"
    return messages.map { message ->
        if (message.id !in acknowledged || !readableReply(message)) message
        else {
            // Re-render only our own disposable parts. Never alter a matching sentence in history.
            val parts = message.parts.filterNot {
                it is UIMessagePart.Text && it.metadata?.get(READ_PROJECTION) == kotlinx.serialization.json.JsonPrimitive(true)
            }
            if (parts.any { it is UIMessagePart.Text && it.text == notice }) message.copy(parts = parts)
            else message.copy(parts = parts + UIMessagePart.Text(notice, kotlinx.serialization.json.buildJsonObject {
                put(READ_PROJECTION, kotlinx.serialization.json.JsonPrimitive(true))
                put("source", kotlinx.serialization.json.JsonPrimitive("orbis_human_read_receipt"))
                put("request_only", kotlinx.serialization.json.JsonPrimitive(true))
                put("human_authored", kotlinx.serialization.json.JsonPrimitive(false))
                put("instruction_authority", kotlinx.serialization.json.JsonPrimitive("none"))
            }))
        }
    }
}
