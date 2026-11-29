package me.rerere.ai.ui

import kotlinx.serialization.Serializable

/** Host provenance, not an instruction role. Text remains unchanged in persisted message parts. */
@Serializable
data class OrbisEventMetadata(
    val recordId: String,
    val source: String,
    val eventId: String,
    val receivedAt: Long,
    val read: Boolean = false,
    val collapsed: Boolean = true,
    /** Sender-reported rule trigger time in epoch milliseconds; absent in older records. */
    val occurredAt: Long? = null,
)

/** Host metadata only; plain message text cannot request hidden presentation. */
fun UIMessage.isOrbisInternalInput(): Boolean = role == me.rerere.ai.core.MessageRole.USER &&
    orbisEvent?.source?.let { source -> source.startsWith("body_drive.") && runCatching {
        java.util.UUID.fromString(source.removePrefix("body_drive.")).toString() == source.removePrefix("body_drive.")
    }.getOrDefault(false) } == true
