package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import me.rerere.rikkahub.data.db.entity.ExternalAssistantReceiptEntity

@Dao
interface ExternalAssistantReceiptDAO {
    @Query("SELECT * FROM external_assistant_receipt WHERE caller_identity = :caller AND conversation_id = :conversationId AND source = :source AND request_id = :requestId")
    suspend fun get(caller: String, conversationId: String, source: String, requestId: String): ExternalAssistantReceiptEntity?

    @Insert
    suspend fun insert(receipt: ExternalAssistantReceiptEntity)
}
