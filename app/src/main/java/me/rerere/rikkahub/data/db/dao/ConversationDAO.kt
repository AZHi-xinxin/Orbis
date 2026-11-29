package me.rerere.rikkahub.data.db.dao

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.repository.LightConversationEntity

@Dao
interface ConversationDAO {
    @Query("SELECT title FROM conversationentity WHERE id=:id AND consultation_binding=''")
    suspend fun getObservationTitle(id: String): String?

    @Query("SELECT COUNT(*) FROM conversationentity WHERE assistant_id=:owner AND consultation_binding=''")
    suspend fun observationWindowCount(owner: String): Long

    @Query("SELECT MAX(update_at) FROM conversationentity WHERE assistant_id=:owner AND consultation_binding=''")
    suspend fun observationLastActive(owner: String): Long?

    @Query("SELECT id, substr(title,1,256) AS title FROM conversationentity WHERE assistant_id=:owner AND consultation_binding='' ORDER BY update_at DESC,id LIMIT :limit OFFSET :offset")
    suspend fun observationWindows(owner: String, limit: Int, offset: Int): List<RescueWindowMetadata>
    /** Recovery catalogue cannot depend on decoding or loading full conversation headers. */
    @Query("SELECT id, substr(title, 1, 256) AS title FROM conversationentity " +
        "WHERE consultation_binding = '' AND instr(lower(title), lower(:query)) > 0 " +
        "ORDER BY is_pinned DESC, update_at DESC, id ASC LIMIT :limit OFFSET :offset")
    suspend fun getRescueWindows(query: String, limit: Int, offset: Int): List<RescueWindowMetadata>

    /** Bound legacy nodes/prompts before SELECT * can put them into a CursorWindow or heap. */
    @Query("SELECT length(CAST(id AS BLOB)) + length(CAST(assistant_id AS BLOB)) + " +
        "length(CAST(title AS BLOB)) + length(CAST(nodes AS BLOB)) + length(CAST(suggestions AS BLOB)) + " +
        "length(CAST(custom_system_prompt AS BLOB)) + length(CAST(orbis_prompt AS BLOB)) + " +
        "length(CAST(mode_injection_ids AS BLOB)) + length(CAST(lorebook_ids AS BLOB)) + " +
        "length(CAST(workspace_cwd AS BLOB)) + length(CAST(folder_id AS BLOB)) + " +
        "length(CAST(consultation_binding AS BLOB)) FROM conversationentity " +
        "WHERE id = :id AND consultation_binding = ''")
    suspend fun getRescueHeaderBytes(id: String): Long?

    @Query("SELECT * FROM conversationentity WHERE consultation_binding = '' ORDER BY is_pinned DESC, update_at DESC")
    fun getAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversationentity WHERE consultation_binding = '' ORDER BY is_pinned DESC, update_at DESC")
    fun getAllPaging(): PagingSource<Int, ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE consultation_binding = '' AND assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistant(assistantId: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE consultation_binding = '' AND assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfAssistantPaging(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE consultation_binding = '' AND assistant_id = :assistantId AND folder_id = '' ORDER BY is_pinned DESC, update_at DESC")
    fun getUnfiledConversationsOfAssistantPaging(assistantId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE consultation_binding = '' AND folder_id = :folderId ORDER BY is_pinned DESC, update_at DESC")
    fun getConversationsOfFolderPaging(folderId: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE consultation_binding = '' AND assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC LIMIT :limit")
    suspend fun getRecentConversationsOfAssistant(assistantId: String, limit: Int): List<ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE assistant_id = :assistantId ORDER BY is_pinned DESC, update_at DESC LIMIT :limit")
    suspend fun getRecentAssistantContext(assistantId: String, limit: Int): List<ConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE consultation_binding = '' AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversations(searchText: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE consultation_binding = '' AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsPaging(searchText: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE consultation_binding = '' AND assistant_id = :assistantId AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistant(assistantId: String, searchText: String): Flow<List<ConversationEntity>>

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE consultation_binding = '' AND assistant_id = :assistantId AND title LIKE '%' || :searchText || '%' ORDER BY is_pinned DESC, update_at DESC")
    fun searchConversationsOfAssistantPaging(assistantId: String, searchText: String): PagingSource<Int, LightConversationEntity>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    fun getConversationFlowById(id: String): Flow<ConversationEntity?>

    @Query("SELECT id FROM conversationentity")
    suspend fun getAllIds(): List<String>

    @Query("SELECT * FROM conversationentity WHERE id = :id")
    suspend fun getConversationById(id: String): ConversationEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM conversationentity WHERE id = :id)")
    suspend fun existsById(id: String): Boolean

    @Insert
    suspend fun insert(conversation: ConversationEntity)

    @Update
    suspend fun update(conversation: ConversationEntity)

    @Delete
    suspend fun delete(conversation: ConversationEntity)

    @Query("UPDATE conversationentity SET nodes = '[]' WHERE id = :id")
    suspend fun resetConversationNodes(id: String)

    @Query("DELETE FROM conversationentity WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM conversationentity")
    suspend fun deleteAll()

    @Query("SELECT * FROM conversationentity WHERE consultation_binding = '' AND is_pinned = 1 ORDER BY update_at DESC")
    fun getPinnedConversations(): Flow<List<ConversationEntity>>

    @Query("UPDATE conversationentity SET is_pinned = :isPinned WHERE id = :id")
    suspend fun updatePinStatus(id: String, isPinned: Boolean)

    @Query("UPDATE conversationentity SET title = :title WHERE id = :id")
    suspend fun updateTitle(id: String, title: String): Int

    @Query("UPDATE conversationentity SET orbis_prompt = :prompt WHERE id = :id")
    suspend fun updateOrbisPrompt(id: String, prompt: String): Int

    @Query("UPDATE conversationentity SET mode_injection_ids = :modeIds, lorebook_ids = :lorebookIds " +
        "WHERE id = :id AND assistant_id = :assistantId")
    suspend fun updateInjectionSelection(id: String, assistantId: String, modeIds: String, lorebookIds: String): Int

    @Query("UPDATE conversationentity SET title = :title WHERE id = :id AND assistant_id = :assistantId AND title = :expectedTitle")
    suspend fun updateTitleIfUnchanged(id: String, assistantId: String, expectedTitle: String, title: String): Int

    // The repository compares message rows in the same transaction before calling this CAS.
    // Optional suggestions must never update timestamps, messages, prompts or other metadata.
    @Query("UPDATE conversationentity SET suggestions = :suggestions WHERE id = :id AND assistant_id = :assistantId AND compaction_epoch = :epoch AND update_at = :expectedUpdateAt")
    suspend fun updateSuggestionsIfUnchanged(
        id: String, assistantId: String, epoch: Long, expectedUpdateAt: Long, suggestions: String,
    ): Int

    @Query("SELECT id, assistant_id as assistantId, title, is_pinned as isPinned, create_at as createAt, update_at as updateAt, folder_id as folderId FROM conversationentity WHERE consultation_binding = '' AND id = :id AND assistant_id = :assistantId")
    suspend fun getSummaryOfAssistant(id: String, assistantId: String): LightConversationEntity?

    @Query("UPDATE conversationentity SET folder_id = :folderId WHERE id = :id")
    suspend fun updateFolderId(id: String, folderId: String)

    @Query("UPDATE conversationentity SET assistant_id = :targetAssistantId, folder_id = '' " +
        "WHERE id = :id AND assistant_id = :expectedAssistantId AND consultation_binding = ''")
    suspend fun moveAssistantIfOwned(id: String, expectedAssistantId: String, targetAssistantId: String): Int

    @Query("UPDATE conversationentity SET folder_id = '' WHERE folder_id = :folderId")
    suspend fun clearFolder(folderId: String)

    @Query("SELECT COUNT(*) FROM conversationentity")
    suspend fun countAll(): Int

    @Query(
        "SELECT strftime('%Y-%m-%d', create_at/1000, 'unixepoch', 'localtime') AS day, " +
            "COUNT(*) AS count " +
            "FROM conversationentity " +
            "WHERE create_at >= :startMillis " +
            "GROUP BY day"
    )
    suspend fun getConversationCountPerDay(startMillis: Long): List<ConversationDayCount>
}

data class RescueWindowMetadata(val id: String, val title: String)

data class ConversationDayCount(val day: String, val count: Int)
