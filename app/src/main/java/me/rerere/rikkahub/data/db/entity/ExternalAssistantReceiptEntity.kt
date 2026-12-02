package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity

/** No cascading foreign key: deleting/editing a message must not re-arm an accepted request. */
@Entity(tableName = "external_assistant_receipt",
    primaryKeys = ["caller_identity", "conversation_id", "source", "request_id"])
data class ExternalAssistantReceiptEntity(
    @ColumnInfo(name = "caller_identity") val callerIdentity: String,
    @ColumnInfo(name = "conversation_id") val conversationId: String,
    val source: String,
    @ColumnInfo(name = "request_id") val requestId: String,
    @ColumnInfo(name = "text_sha256") val textSha256: String,
    @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "node_id") val nodeId: String,
    @ColumnInfo(name = "assistant_id") val assistantId: String,
    @ColumnInfo(name = "received_at") val receivedAt: Long,
)
