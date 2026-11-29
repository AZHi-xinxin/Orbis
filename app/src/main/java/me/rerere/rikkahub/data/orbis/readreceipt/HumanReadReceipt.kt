package me.rerere.rikkahub.data.orbis.readreceipt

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
const val HUMAN_READ_MARKER = "【人类已读】"
private const val DISPLAY_NOTICE = "\n\n$HUMAN_READ_MARKER（界面显示回执，仅表示此回复已在聊天前台显示。）"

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
): List<UIMessage> {
    if (!enabled || receipts.isEmpty()) return messages
    val acknowledged = sourceMessages.filter { source ->
        val receipt = receipts[source.id.toString()]
        receipt != null && readableReply(source) && receipt.sourceDigest == readReceiptDigest(source)
    }.map { it.id }.toSet()
    return messages.map { message ->
        if (message.id !in acknowledged || !readableReply(message) ||
            message.parts.any { it is UIMessagePart.Text && it.text == DISPLAY_NOTICE }) message
        else message.copy(parts = message.parts + UIMessagePart.Text(DISPLAY_NOTICE))
    }
}
