package me.rerere.rikkahub.data.repository

import me.rerere.rikkahub.data.model.withMessageRecall

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.ai.provider.providers.openai.ManualReasoningExclusionCounts
import me.rerere.ai.provider.providers.openai.REASONING_SCRUB_EXCLUDED_KEY
import me.rerere.ai.provider.providers.openai.countManualReasoningExclusionsInNode
import me.rerere.ai.provider.providers.openai.withManualReasoningScrubExcluded
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.encodeMessageNodeMessages
import me.rerere.rikkahub.data.db.MAX_LEGACY_NODE_COMPARISON_BYTES
import me.rerere.rikkahub.data.db.MessageNodeBudget
import me.rerere.rikkahub.data.db.MessageNodeCapacityException
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.OrbisConversationPrompt
import me.rerere.rikkahub.data.model.OrbisEventPresentationEdit
import me.rerere.rikkahub.data.model.preserveEventPresentation
import me.rerere.rikkahub.data.model.withEventPresentation
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.partsWithToolUndoAttachments
import me.rerere.rikkahub.data.model.preserveHistoricalReasoningEdits
import me.rerere.rikkahub.data.model.preserveToolRecordEdits
import me.rerere.rikkahub.data.model.OrbisToolRecordEdit
import me.rerere.rikkahub.data.model.applyClearAllToolRecords
import me.rerere.rikkahub.data.model.applyRestoreAllToolRecords
import me.rerere.rikkahub.data.model.withToolRecordEdit
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendRequest
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendResult
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendException
import me.rerere.rikkahub.data.db.entity.ExternalAssistantReceiptEntity
import kotlinx.datetime.toLocalDateTime
import java.time.Instant
import kotlin.uuid.Uuid

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
    private val voiceCalls: me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository? = null,
    private val onMessagesDeleted: (Long) -> Unit = {},
    private val onConversationDeleted: (assistantId: Uuid, conversationId: Uuid) -> Unit = { _, _ -> },
    private val onMessageIdsDeleted: suspend (assistantId: Uuid, messageIds: Set<String>?) -> Unit = { _, _ -> },
) {
    private val historyCache = me.rerere.rikkahub.data.orbis.history.ConversationHistoryCache(database)

    internal suspend fun listRemovedHistory(current: Conversation, limit: Int, offset: Int) =
        historyCache.listRemoved(current, limit, offset)

    internal suspend fun readRemovedHistory(current: Conversation, messageId: String) =
        historyCache.readRemoved(current, messageId)

    internal suspend fun verifyCurrentHistoryScope(current: Conversation) = historyCache.verifyCurrent(current)

    companion object {
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
    }

    /** A retry is a read, including after deletion, compaction or a process restart. */
    suspend fun externalAssistantReceipt(request: ExternalAssistantAppendRequest): ExternalAssistantAppendResult? =
        database.withTransaction { externalAssistantReceiptInTransaction(request) }

    private suspend fun externalAssistantReceiptInTransaction(request: ExternalAssistantAppendRequest): ExternalAssistantAppendResult? {
        val receipt = database.externalAssistantReceiptDao().get(request.callerIdentity,
            request.conversationId.toString(), request.source, request.requestId) ?: return null
        if (receipt.textSha256 != request.textSha256)
            throw ExternalAssistantAppendException("external_assistant_request_id_conflict")
        val node = messageNodeDAO.getBoundedNodeOfConversation(receipt.conversationId, receipt.nodeId)
        val messages = node?.let { JsonInstant.decodeFromString<List<UIMessage>>(it.messages) }.orEmpty()
        val present = messages.any { it.id.toString() == receipt.messageId }
        val selected = node != null && messages.getOrNull(node.selectIndex)?.id?.toString() == receipt.messageId
        return receipt.result(duplicate = true, present = present, selected = selected)
    }

    private fun ExternalAssistantReceiptEntity.result(duplicate: Boolean, present: Boolean, selected: Boolean) =
        ExternalAssistantAppendResult(requestId, messageId, conversationId, assistantId,
            Instant.ofEpochMilli(receivedAt).toString(), duplicate, present, selected)

    data class ExternalAssistantCommit(val result: ExternalAssistantAppendResult, val conversation: Conversation?)

    /** The message, search index and hash-only receipt commit together, or none commit.
     * A duplicate never publishes an old snapshot and never resurrects a deleted message. */
    suspend fun appendExternalAssistant(expected: Conversation, request: ExternalAssistantAppendRequest): ExternalAssistantCommit =
        database.withTransaction {
            require(expected.id == request.conversationId)
            externalAssistantReceiptInTransaction(request)?.let { return@withTransaction ExternalAssistantCommit(it, null) }
            val entity = conversationDAO.getConversationById(expected.id.toString())
                ?: throw ExternalAssistantAppendException("external_assistant_conversation_missing")
            val current = conversationEntityToConversation(entity, loadMessageNodes(entity.id))
            if (current.assistantId != expected.assistantId)
                throw ExternalAssistantAppendException("external_assistant_conversation_owner_changed")
            if (current.compactionEpoch != expected.compactionEpoch || current.consultation != expected.consultation ||
                current.messageNodes.size != expected.messageNodes.size || current.messageNodes.zip(expected.messageNodes).any { (a, b) ->
                    a.id != b.id || a.selectIndex != b.selectIndex || a.messages != b.messages
                }) throw ExternalAssistantAppendException("external_assistant_history_conflict")
            val receivedAt = System.currentTimeMillis()
            val localTime = kotlin.time.Instant.fromEpochMilliseconds(receivedAt)
                .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
            val message = UIMessage(role = me.rerere.ai.core.MessageRole.ASSISTANT,
                parts = listOf(me.rerere.ai.ui.UIMessagePart.Text(request.text)),
                createdAt = localTime, finishedAt = localTime,
                orbisExternalAssistant = me.rerere.ai.ui.ExternalAssistantMetadata(request.source, request.requestId, receivedAt))
            try { MessageNodeBudget.measureNode(listOf(message)) }
            catch (_: MessageNodeCapacityException) { throw ExternalAssistantAppendException("external_assistant_content_too_large") }
            val node = MessageNode.of(message)
            val receipt = ExternalAssistantReceiptEntity(request.callerIdentity, current.id.toString(), request.source,
                request.requestId, request.textSha256, message.id.toString(), node.id.toString(), current.assistantId.toString(), receivedAt)
            val candidate = current.copy(messageNodes = current.messageNodes + node, updateAt = Instant.ofEpochMilli(receivedAt))
            updateConversation(candidate, requireExistingOwner = current.assistantId)
            database.externalAssistantReceiptDao().insert(receipt)
            ExternalAssistantCommit(receipt.result(duplicate = false, present = true, selected = true),
                checkNotNull(getConversationById(current.id)))
        }

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl)) ||
            database.orbisCompactionDao().hasFileReference(JsonInstant.encodeToString(fileUrl)) || hasVoiceFileReference(fileUrl)

    suspend fun hasMessageIdReference(messageId: String): Boolean {
        val needle = JsonInstant.encodeToString(messageId)
        return messageNodeDAO.hasFileReference(needle) ||
            database.orbisCompactionDao().hasMessageReference(needle)
    }

    suspend fun observationWindows(owner: String, limit: Int, offset: Int) =
        conversationDAO.observationWindows(owner, limit.coerceIn(1, 101), offset.coerceAtLeast(0))

    suspend fun hasCompactionFileReference(fileUrl: String): Boolean =
        database.orbisCompactionDao().hasFileReference(JsonInstant.encodeToString(fileUrl)) || hasVoiceFileReference(fileUrl)

    /** Before a live page is persisted, its old rows still refer to removed files. Check other
     * windows (including independent manual archives), plus rollback/voice ownership instead. */
    suspend fun hasExternalFileReference(fileUrl: String, editedConversationId: Uuid): Boolean =
        messageNodeDAO.hasFileReferenceOutsideConversation(JsonInstant.encodeToString(fileUrl), editedConversationId.toString()) ||
            hasCompactionFileReference(fileUrl)

    private suspend fun hasVoiceFileReference(fileUrl: String): Boolean {
        val archive = voiceCalls ?: return false
        val encoded = JsonInstant.encodeToString(fileUrl)
        var offset = 0
        while (true) {
            val page = archive.list(limit = 100, offset = offset)
            if (page.any { it.sourceNodesJson?.contains(encoded) == true }) return true
            if (page.size < 100) return false
            offset += page.size
        }
    }

    /**
     * Counts manual exclusions across ALL candidate variants/branches of this assistant's
     * conversations (matching the exact clear scope of [clearManualReasoningScrubExclusionsForAssistant]),
     * while also reporting how many lie on currently selected branches.
     */
    suspend fun countManualReasoningScrubExclusionsForAssistant(assistantId: Uuid): ManualReasoningExclusionCounts {
        val rows = messageNodeDAO.getNodesContainingTextForAssistant(
            assistantId = assistantId.toString(),
            needle = REASONING_SCRUB_EXCLUDED_KEY,
        )
        var counts = ManualReasoningExclusionCounts()
        rows.forEach { row ->
            val messages = runCatching { JsonInstant.decodeFromString<List<UIMessage>>(row.messages) }.getOrNull() ?: return@forEach
            counts += countManualReasoningExclusionsInNode(messages, row.selectIndex)
        }
        return counts
    }

    /** Clears only the manual scrub metadata flag across this assistant's conversations; never alters reasoning text. */
    suspend fun clearManualReasoningScrubExclusionsForAssistant(assistantId: Uuid): Pair<Int, Set<Uuid>> = database.withTransaction {
        val rows = messageNodeDAO.getNodesContainingTextForAssistant(
            assistantId = assistantId.toString(),
            needle = REASONING_SCRUB_EXCLUDED_KEY,
        )
        var clearedMessages = 0
        val affectedConversations = linkedSetOf<Uuid>()
        rows.forEach { row ->
            val messages = runCatching { JsonInstant.decodeFromString<List<UIMessage>>(row.messages) }.getOrNull() ?: return@forEach
            var rowChanged = false
            val updatedMessages = messages.map { msg ->
                val cleaned = msg.withManualReasoningScrubExcluded(false)
                if (cleaned !== msg) {
                    rowChanged = true
                    clearedMessages++
                    cleaned
                } else {
                    msg
                }
            }
            if (rowChanged) {
                messageNodeDAO.updateMessages(row.conversationId, row.id, encodeMessageNodeMessages(updatedMessages))
                runCatching { Uuid.parse(row.conversationId) }.getOrNull()?.let(affectedConversations::add)
            }
        }
        clearedMessages to affectedConversations
    }

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10, includeConsultations: Boolean = false): List<Conversation> {
        return (if (includeConsultations) conversationDAO.getRecentAssistantContext(assistantId.toString(), limit)
        else conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit
        )).map { entity ->
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        }
    }

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> {
        return conversationDAO
            .getConversationsOfAssistant(assistantId.toString())
            .map { flow ->
                flow.map { entity ->
                    // 列表视图不需要完整的 nodes，使用空列表
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(folderId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfFolderPaging(folderId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString()),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        } else null
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    /** Human presentation guard; the normal assistant engine still reads the full conversation. */
    suspend fun isConsultationConversation(uuid: Uuid): Boolean =
        conversationDAO.getConversationById(uuid.toString())?.consultationBinding?.isNotEmpty() == true

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    suspend fun insertConversation(conversation: Conversation) {
        database.withTransaction {
            conversationDAO.insert(
                conversationToConversationEntity(conversation)
            )
            saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
            messageFtsManager.indexConversationInTransaction(conversation)
        }
    }

    /** Additive import: all chat rows and search indexes commit together, never REPLACE a conversation. */
    suspend fun insertImportedConversations(conversations: List<Conversation>): Int = database.withTransaction {
        var inserted = 0
        conversations.forEach { conversation ->
            if (!conversationDAO.existsById(conversation.id.toString())) {
                conversationDAO.insert(conversationToConversationEntity(conversation))
                saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
                messageFtsManager.indexConversationInTransaction(conversation)
                inserted++
            }
        }
        inserted
    }

    suspend fun updateConversation(conversation: Conversation, requireExistingOwner: Uuid? = null) {
        database.withTransaction {
            // Dedicated prompt edits own this column. Other full-state callers can hold an old
            // Conversation snapshot (for example title/assistant changes or queued messages).
            val stored = conversationDAO.getConversationById(conversation.id.toString())
            if (stored != null) me.rerere.rikkahub.data.model.requireCompactionEpoch(
                conversation.compactionEpoch, stored.compactionEpoch,
            )
            if (requireExistingOwner != null) {
                check(stored != null && stored.assistantId == requireExistingOwner.toString()) { "event_target_missing_or_changed" }
            }
            if (conversation.isConsultation || stored?.consultationBinding?.isNotEmpty() == true) {
                check(stored != null && stored.assistantId == conversation.assistantId.toString() &&
                    stored.consultationBinding == conversationToConversationEntity(conversation).consultationBinding) {
                    "consultation_target_missing_or_changed"
                }
            }
            // A streaming/full-state snapshot can predate a committed card read/fold edit.
            // Merge only its flags, for the exact event identity AND unchanged payload.
            val nodes = conversation.messageNodes.map { node ->
                val metadata = messageNodeDAO.getNodeStorageMetadata(node.id.toString())
                check(metadata == null || metadata.conversationId == conversation.id.toString()) { "message_node_owner_changed" }
                if (metadata != null && metadata.messagesBytes > MessageNodeBudget.MAX_NODE_BYTES) {
                    // An old oversized cell must not enter a CursorWindow merely to prove it is
                    // unchanged. Bound the candidate encoding too; SQL compares the raw bytes.
                    if (metadata.messagesBytes > MAX_LEGACY_NODE_COMPARISON_BYTES)
                        throw MessageNodeCapacityException("legacy_message_node_comparison_limit")
                    val candidate = MessageNodeBudget.encodeNode(node.messages, MAX_LEGACY_NODE_COMPARISON_BYTES)
                    if (!messageNodeDAO.hasExactMessages(conversation.id.toString(), node.id.toString(), candidate))
                        throw MessageNodeCapacityException("legacy_message_node_changed")
                    node
                } else if (stored?.assistantId == conversation.assistantId.toString()) {
                    val previous = messageNodeDAO.getBoundedNodeOfConversation(conversation.id.toString(), node.id.toString())
                    if (previous != null) {
                        val committedNode = MessageNode(
                        id = Uuid.parse(previous.id),
                        messages = JsonInstant.decodeFromString<List<UIMessage>>(previous.messages),
                        selectIndex = previous.selectIndex,
                        )
                        preserveEventPresentation(
                            preserveToolRecordEdits(
                                preserveHistoricalReasoningEdits(node, committedNode),
                                committedNode,
                            ),
                            committedNode,
                        )
                    } else node
                } else node
            }
            conversationDAO.update(
                conversationToConversationEntity(conversation).let { incoming ->
                    if (stored != null) incoming.copy(isPinned = stored.isPinned, orbisPrompt = stored.orbisPrompt,
                        modeInjectionIds = stored.modeInjectionIds, lorebookIds = stored.lorebookIds) else incoming
                }
            )
            // Preserve byte-identical historical rows instead of deleting and rebinding them.
            saveMessageNodes(conversation.id.toString(), nodes,
                cacheRemovals = stored?.assistantId == conversation.assistantId.toString())
            // The search index shares the page transaction: a delayed pre-compaction index update
            // must never re-expose the old page after the compacted page has committed.
            messageFtsManager.indexConversationInTransaction(conversation.copy(messageNodes = nodes))
        }
    }

    /** Save extension selection without reading/rewriting messages or waiting for recovery. */
    suspend fun saveInjectionSelection(snapshot: Conversation,
        edit: me.rerere.rikkahub.data.model.ConversationInjectionEdit,
    ): me.rerere.rikkahub.data.model.ConversationInjectionSelection = database.withTransaction {
        val stored = conversationDAO.getConversationById(snapshot.id.toString())
        val current = stored?.let { conversationEntityToConversation(it, emptyList()) } ?: snapshot
        val selection = edit.applyTo(current)
        if (stored == null) {
            check(snapshot.newConversation) {
                "原会话已不存在，请重新打开聊天。"
            }
            conversationDAO.insert(conversationToConversationEntity(selection.applyTo(snapshot)))
            saveMessageNodes(snapshot.id.toString(), snapshot.messageNodes)
        } else {
            check(conversationDAO.updateInjectionSelection(snapshot.id.toString(), snapshot.assistantId.toString(),
                JsonInstant.encodeToString(selection.modeIds), JsonInstant.encodeToString(selection.lorebookIds)) == 1)
        }
        selection
    }

    /** Optional persistence for the independent human lane. Compare and append in ONE Room
     * transaction, preserving current metadata. A conflict returns null, never blocks sending.
     * No generation checkpoint is deleted or acknowledged by this operation.
     */
    suspend fun commitHumanContinuation(expected: Conversation, updated: Conversation): Conversation? = database.withTransaction {
        check(expected.id == updated.id && expected.assistantId == updated.assistantId &&
            expected.compactionEpoch == updated.compactionEpoch && expected.consultation == updated.consultation)
        val entity = conversationDAO.getConversationById(expected.id.toString()) ?: return@withTransaction null
        val current = conversationEntityToConversation(entity, loadMessageNodes(entity.id))
        if (current.assistantId != expected.assistantId || current.compactionEpoch != expected.compactionEpoch ||
            current.consultation != expected.consultation || current.messageNodes.size != expected.messageNodes.size ||
            current.messageNodes.zip(expected.messageNodes).any { (a, b) ->
                a.id != b.id || a.selectIndex != b.selectIndex || a.messages != b.messages
            }) return@withTransaction null
        val candidate = current.copy(messageNodes = updated.messageNodes, chatSuggestions = emptyList(), updateAt = Instant.now())
        updateConversation(candidate, requireExistingOwner = expected.assistantId)
        getConversationById(expected.id)
    }

    /**
     * Transactional compare-and-append for sentinel silent PAT. Never inserts/resurrects a deleted
     * conversation, never crosses owners or consultations, and never overwrites concurrent edits.
     * Re-checks cancellation and [verifyBeforeCommit] AFTER acquiring the Room SQLite transaction
     * and BEFORE writing, so rule/master disable or timeout during DB transaction queuing aborts
     * with zero writes.
     */
    suspend fun appendSentinelSilentPatIfUnchanged(
        expected: Conversation,
        patNode: MessageNode,
        verifyBeforeCommit: () -> String? = { null },
    ): SentinelSilentPatCommitResult = database.withTransaction {
        executeSentinelPatTransaction(
            expected = expected,
            patNode = patNode,
            verifyBeforeCommit = verifyBeforeCommit,
            loadCurrent = {
                conversationDAO.getConversationById(expected.id.toString())?.let { entity ->
                    conversationEntityToConversation(entity, loadMessageNodes(entity.id))
                }
            },
            writeCandidate = { candidate ->
                // Preserve updateAt so silent pat never reorders the conversation list.
                updateConversation(candidate, requireExistingOwner = expected.assistantId)
                checkNotNull(getConversationById(expected.id))
            },
        )
    }

    /** The session edit mutex serializes live writers; the session owns message contents. */
    suspend fun commitLiveConversation(updated: Conversation): Conversation = database.withTransaction {
        val entity = checkNotNull(conversationDAO.getConversationById(updated.id.toString())) { "聊天已不存在" }
        val current = conversationEntityToConversation(entity, loadMessageNodes(entity.id))
        check(current.assistantId == updated.assistantId && current.consultation == updated.consultation) { "聊天归属已变化" }
        me.rerere.rikkahub.data.model.requireCompactionEpoch(updated.compactionEpoch, current.compactionEpoch)
        val candidate = current.copy(messageNodes = updated.messageNodes, chatSuggestions = updated.chatSuggestions, updateAt = updated.updateAt)
        updateConversation(candidate, requireExistingOwner = updated.assistantId)
        checkNotNull(getConversationById(updated.id))
    }

    /** Called only after the independent call archive has been durably verified. */
    suspend fun commitVoiceCallArchive(
        expected: Conversation, callId: String, archived: List<MessageNode>, summary: UIMessage,
    ): Conversation = database.withTransaction {
        val stored = checkNotNull(conversationDAO.getConversationById(expected.id.toString())) {
            "通话所属聊天已不存在；归档仍在通话记录库。"
        }
        check(stored.assistantId == expected.assistantId.toString()) { "通话所属 AI 已变更，未修改聊天。" }
        me.rerere.rikkahub.data.model.requireCompactionEpoch(expected.compactionEpoch, stored.compactionEpoch)
        val current = conversationEntityToConversation(stored, loadMessageNodes(stored.id))
        val nodes = me.rerere.rikkahub.data.orbis.voice.collapseVoiceCallNodes(current.messageNodes, callId, archived, summary)
        if (nodes == current.messageNodes) return@withTransaction current
        val next = current.copy(messageNodes = nodes, compactionEpoch = current.compactionEpoch + 1,
            chatSuggestions = emptyList(), updateAt = Instant.now())
        conversationDAO.update(conversationToConversationEntity(next))
        saveMessageNodes(stored.id, nodes, cacheRemovals = false)
        messageFtsManager.indexConversationInTransaction(next)
        next
    }

    /** Existing-row, metadata-only update. Text, ordering, alternatives and FTS are untouched. */
    suspend fun saveOrbisEventPresentation(
        conversationId: Uuid,
        expectedOwner: Uuid,
        edit: OrbisEventPresentationEdit,
    ) {
        database.withTransaction {
            val stored = conversationDAO.getConversationById(conversationId.toString())
            check(stored != null && stored.assistantId == expectedOwner.toString()) { "event_target_missing_or_changed" }
            val node = boundedNodeForEdit(conversationId.toString(), edit.nodeId.toString())
                ?: error("event_message_missing_or_changed")
            val messages = JsonInstant.decodeFromString<List<UIMessage>>(node.messages)
            val target = messages.singleOrNull { it.id == edit.messageId }
                ?: error("event_message_missing_or_changed")
            val updated = target.withEventPresentation(edit)
            val serialized = encodeMessageNodeMessages(messages.map { if (it.id == target.id) updated else it })
            check(messageNodeDAO.updateMessages(conversationId.toString(), node.id, serialized) == 1) {
                "event_message_missing_or_changed"
            }
        }
    }

    suspend fun saveMessageRecall(expected: Conversation, messageId: Uuid, role: me.rerere.ai.core.MessageRole): UIMessage = database.withTransaction {
        val stored = conversationDAO.getConversationById(expected.id.toString())
        check(stored != null && stored.assistantId == expected.assistantId.toString()) { "recall_owner_changed" }
        me.rerere.rikkahub.data.model.requireCompactionEpoch(expected.compactionEpoch, stored.compactionEpoch)
        val current = conversationEntityToConversation(stored, loadMessageNodes(stored.id))
        val before = current.currentMessages.singleOrNull { it.id == messageId } ?: error("recall_message_missing")
        check(before.role == role && expected.currentMessages.any { it.id == messageId && it.parts == before.parts }) { "recall_message_changed" }
        val recalled = current.withMessageRecall(messageId, role)
        recalled.messageNodes.zip(current.messageNodes).forEach { (next, old) ->
            if (next != old) check(messageNodeDAO.updateMessages(stored.id, old.id.toString(), encodeMessageNodeMessages(next.messages)) == 1)
        }
        messageFtsManager.indexConversationInTransaction(recalled)
        recalled.currentMessages.single { it.id == messageId }
    }

    /** Atomically transforms a completed historical assistant message's reasoning in a single node row. */
    suspend fun saveHistoricalReasoningEdit(
        conversationId: Uuid,
        expectedOwner: Uuid,
        messageId: Uuid,
        transform: (UIMessage) -> UIMessage,
    ): UIMessage = database.withTransaction {
        val stored = conversationDAO.getConversationById(conversationId.toString())
        check(stored != null && stored.assistantId == expectedOwner.toString() && stored.consultationBinding.isNullOrEmpty()) {
            "reasoning_edit_owner_changed"
        }
        val nodes = loadMessageNodes(stored.id)
        val targetNode = nodes.singleOrNull { it.currentMessage.id == messageId }
            ?: error("reasoning_edit_message_missing")
        val row = boundedNodeForEdit(stored.id, targetNode.id.toString())
            ?: error("reasoning_edit_node_missing")
        val messages = JsonInstant.decodeFromString<List<UIMessage>>(row.messages)
        val target = messages.getOrNull(row.selectIndex)
        check(target != null && target.id == messageId) { "reasoning_edit_branch_changed" }
        val updated = transform(target)
        val nextMessages = messages.map { if (it.id == target.id) updated else it }
        check(messageNodeDAO.updateMessages(stored.id, row.id, encodeMessageNodeMessages(nextMessages)) == 1) {
            "reasoning_edit_commit_failed"
        }
        updated
    }

    /** Existing chats get a single-column update; their message tree and attachments are untouched. */
    suspend fun saveToolRecordEdit(
        expected: Conversation,
        edit: OrbisToolRecordEdit,
        now: kotlinx.datetime.LocalDateTime,
    ): UIMessage = database.withTransaction {
        val stored = conversationDAO.getConversationById(expected.id.toString())
        check(stored != null && stored.assistantId == expected.assistantId.toString()) {
            "工具记录所属聊天已变更，未修改对话。"
        }
        me.rerere.rikkahub.data.model.requireCompactionEpoch(expected.compactionEpoch, stored.compactionEpoch)
        val expectedNode = expected.messageNodes.singleOrNull { it.currentMessage.id == edit.messageId }
            ?: error("这条回复已切换或不存在，请刷新后再操作。")
        val row = boundedNodeForEdit(stored.id, expectedNode.id.toString())
            ?: error("工具记录所属回复不存在。")
        val messages = JsonInstant.decodeFromString<List<UIMessage>>(row.messages)
        val target = messages.getOrNull(row.selectIndex)
        check(target != null && target.id == edit.messageId && target.parts == expectedNode.currentMessage.parts &&
            target.toolRecordRevision == expectedNode.currentMessage.toolRecordRevision &&
            target.deletedToolRecords == expectedNode.currentMessage.deletedToolRecords) {
            "回复或工具记录已变更，请刷新后再操作。"
        }
        val edited = target.withToolRecordEdit(edit, now)
        check(messageNodeDAO.updateMessages(stored.id, row.id, encodeMessageNodeMessages(messages.map {
            if (it.id == edit.messageId) edited else it
        })) == 1) { "工具记录所属回复不存在。" }
        // Normal FTS sees prose only; still commit its refresh with the edited page, never later.
        val current = conversationEntityToConversation(stored, loadMessageNodes(stored.id))
        messageFtsManager.indexConversationInTransaction(current)
        edited
    }

    /** Atomically delete or restore all eligible executed tool records on the current branch. */
    suspend fun saveBatchToolRecordEdit(
        expected: Conversation,
        restoreAll: Boolean,
        now: kotlinx.datetime.LocalDateTime,
    ): me.rerere.rikkahub.data.model.OrbisBatchToolRecordEditResult = database.withTransaction {
        val stored = conversationDAO.getConversationById(expected.id.toString())
        check(stored != null && stored.assistantId == expected.assistantId.toString()) {
            "工具记录所属聊天已变更，未修改对话。"
        }
        me.rerere.rikkahub.data.model.requireCompactionEpoch(expected.compactionEpoch, stored.compactionEpoch)
        val current = conversationEntityToConversation(stored, loadMessageNodes(stored.id))
        val result = if (restoreAll) {
            current.applyRestoreAllToolRecords(now)
        } else {
            current.applyClearAllToolRecords(now)
        }
        if (result.affectedMessages == 0) return@withTransaction result
        result.conversation.messageNodes.zip(current.messageNodes).forEach { (next, old) ->
            if (next != old) {
                check(messageNodeDAO.updateMessages(
                    stored.id,
                    old.id.toString(),
                    encodeMessageNodeMessages(next.messages),
                ) == 1) { "工具记录所属回复已变更，请刷新后再试。" }
            }
        }
        messageFtsManager.indexConversationInTransaction(result.conversation)
        result
    }

    /** Existing chats get a single-column update; their message tree and attachments are untouched. */
    suspend fun saveOrbisPrompt(conversation: Conversation, prompt: OrbisConversationPrompt) {
        database.withTransaction {
            if (conversationDAO.existsById(conversation.id.toString())) {
                check(conversationDAO.updateOrbisPrompt(
                    conversation.id.toString(), JsonInstant.encodeToString(prompt),
                ) == 1) { "会话已变更，请重新打开后再保存提示词" }
            } else {
                // Explicitly saved prompt settings also persist for a brand-new, empty chat.
                conversationDAO.insert(conversationToConversationEntity(conversation.copy(orbisPrompt = prompt)))
                saveMessageNodes(conversation.id.toString(), conversation.messageNodes)
            }
        }
    }

    suspend fun deleteConversation(conversation: Conversation) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        val archivedFiles = mutableSetOf<String>()
        var archiveOffset = 0
        while (true) {
            val page = database.orbisCompactionDao().getBackupNodes(conversation.id.toString(), 32, archiveOffset)
            if (page.isEmpty()) break
            page.forEach { node ->
                archivedFiles += JsonInstant.decodeFromString<List<UIMessage>>(node.messages).flatMap { it.partsWithToolUndoAttachments() }.localFileUrls()
            }
            archiveOffset += page.size
        }
        val deletedMessageCount = database.withTransaction {
            val stored = conversationDAO.getConversationById(conversation.id.toString())
            // Count the exact stored alternatives under the same transaction as
            // DELETE. A stale UI snapshot may still contain an already-deleted
            // message, or omit a newer one; it is only useful for file cleanup.
            var count = 0L
            if (stored != null && !decodeConversationEntity(stored, emptyList()).isConsultation) {
                var offset = 0
                while (true) {
                    val page = messageNodeDAO.getNodesOfConversationPaged(stored.id, 64, offset)
                    if (page.isEmpty()) break
                    page.forEach { node ->
                        count += me.rerere.rikkahub.data.orbis.observation.observedMessageCount(
                            JsonInstant.decodeFromString<List<UIMessage>>(node.messages))
                    }
                    offset += page.size
                }
            }
            database.openHelper.writableDatabase.execSQL("DELETE FROM message_fts WHERE conversation_id = ?",
                arrayOf(conversation.id.toString()))
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(conversation)
            )
            count
        }
        if (deletedMessageCount > 0L) runCatching { onMessagesDeleted(deletedMessageCount) }
        runCatching { onConversationDeleted(fullConversation.assistantId, fullConversation.id) }
        // Pass null candidate set so every note key stored for this assistant (<=256) is checked
        // against remaining live nodes, rollback slots, and original archives (catches unloaded/compacted nodes too).
        runCatching { onMessageIdsDeleted(fullConversation.assistantId, null) }
        val candidates = (fullConversation.files.map { it.toString() } + archivedFiles).distinct()
        filesManager.deleteChatFiles(candidates.filterNot { hasFileReference(it) }.map { android.net.Uri.parse(it) })
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        assistantId: Uuid? = null,
        includeConsultations: Boolean = false,
        timeFrom: Instant? = null,
        timeTo: Instant? = null,
        maxResults: Int = 50,
    ) = messageFtsManager.search(
        keyword = keyword,
        sort = sort,
        assistantId = assistantId?.toString(),
        includeConsultations = includeConsultations,
        timeFrom = timeFrom,
        timeTo = timeTo,
        maxResults = maxResults,
    )

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        messageFtsManager.deleteAll()
        val allIds = conversationDAO.getAllIds()
        val total = allIds.size
        allIds.forEachIndexed { index, id ->
            database.withTransaction {
                val entity = conversationDAO.getConversationById(id) ?: return@withTransaction
                val nodes = loadMessageNodes(entity.id)
                messageFtsManager.indexConversationInTransaction(conversationEntityToConversation(entity, nodes))
            }
            onProgress(index + 1, total)
        }
    }

    suspend fun deleteConversationOfAssistant(assistantId: Uuid) {
        getConversationsOfAssistant(assistantId).first().forEach { conversation ->
            deleteConversation(conversation)
        }
    }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity =
        encodeConversationEntity(conversation)

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation = decodeConversationEntity(conversationEntity, messageNodes)

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    // Pin/main-window choice is independent metadata. Read/toggle it atomically without
    // loading message history; stale chat/stream snapshots must never write this column.
    suspend fun togglePinStatus(conversationId: Uuid) = database.withTransaction {
        val stored = conversationDAO.getConversationById(conversationId.toString()) ?: return@withTransaction
        conversationDAO.updatePinStatus(id = stored.id, isPinned = !stored.isPinned)
    }

    /** Atomically sets pin state for multiple conversations without flipping already-matching rows. */
    suspend fun setPinStatus(conversationIds: Collection<Uuid>, isPinned: Boolean): Int {
        val ids = conversationIds.distinct()
        if (ids.isEmpty()) return 0
        return database.withTransaction {
            var updated = 0
            ids.forEach { id ->
                val stored = conversationDAO.getConversationById(id.toString())
                if (stored != null && stored.isPinned != isPinned) {
                    conversationDAO.updatePinStatus(id = stored.id, isPinned = isPinned)
                    updated += 1
                }
            }
            updated
        }
    }

    /** Title and FTS metadata only: does not load, replace or delete message/attachment rows. */
    suspend fun renameConversation(conversationId: Uuid, value: String): Boolean {
        val title = me.rerere.rikkahub.data.model.normalizeConversationTitle(value)
        return database.withTransaction {
            val updated = conversationDAO.updateTitle(conversationId.toString(), title) > 0
            if (updated) database.openHelper.writableDatabase.execSQL(
                "UPDATE message_fts SET title = ? WHERE conversation_id = ?",
                arrayOf(title, conversationId.toString()),
            )
            updated
        }
    }

    suspend fun getConversationSummaryOfAssistant(conversationId: Uuid, assistantId: Uuid): Conversation? =
        conversationDAO.getSummaryOfAssistant(conversationId.toString(), assistantId.toString())
            ?.let { conversationSummaryToConversation(it) }

    /** Human-requested ownership transfer: compare the OLD owner, touch metadata only. */
    suspend fun moveConversationToAssistant(conversationId: Uuid, expectedOwner: Uuid, targetOwner: Uuid) {
        database.withTransaction {
            check(conversationDAO.moveAssistantIfOwned(conversationId.toString(), expectedOwner.toString(),
                targetOwner.toString()) == 1) { "窗口已删除、归属已变化或不支持移动，请刷新后重试。" }
        }
    }

    /**
     * Atomically commits a conversation merge inside one Room WAL transaction:
     * preserves primary's id, settings, prompt, folder, pin and ST thread identity;
     * optionally inserts a pure-history backup window of primary; increments compactionEpoch;
     * updates message_node rows and FTS search index together.
     */
    suspend fun commitConversationMerge(
        primaryExpected: Conversation,
        mergedNodes: List<MessageNode>,
        mergedUpdateAt: Instant,
        primaryBackup: Conversation? = null,
    ): Conversation = database.withTransaction {
        val primaryId = primaryExpected.id.toString()
        val stored = conversationDAO.getConversationById(primaryId)
            ?: error("主窗口已不存在，未执行合并。")
        check(stored.assistantId == primaryExpected.assistantId.toString()) {
            "主窗口归属助手已变化，未执行合并。"
        }
        me.rerere.rikkahub.data.model.requireCompactionEpoch(primaryExpected.compactionEpoch, stored.compactionEpoch)
        check(!decodeConversationEntity(stored, emptyList()).isConsultation) {
            "咨询室窗口不支持合并。"
        }
        mergedNodes.map { it.id.toString() }.chunked(500).forEach { ids ->
            check(!messageNodeDAO.hasNodesOwnedByAnotherConversation(primaryId, ids)) {
                "merge_node_owned_by_another_conversation"
            }
        }
        if (primaryBackup != null) {
            val backupId = primaryBackup.id.toString()
            conversationDAO.insert(encodeConversationEntity(primaryBackup))
            primaryBackup.messageNodes.forEachIndexed { index, node ->
                val encoded = MessageNodeBudget.encodeNode(node.messages, MAX_LEGACY_NODE_COMPARISON_BYTES)
                messageNodeDAO.insert(
                    MessageNodeEntity(
                        id = node.id.toString(),
                        conversationId = backupId,
                        nodeIndex = index,
                        messages = encoded,
                        selectIndex = node.selectIndex,
                    )
                )
            }
            messageFtsManager.indexConversationInTransaction(primaryBackup)
        }
        val nextEpoch = Math.addExact(stored.compactionEpoch, 1L)
        database.orbisCompactionDao().deleteRollback(primaryId)
        historyCache.clearInTransaction(primaryId)
        val updated = decodeConversationEntity(stored, mergedNodes).copy(
            compactionEpoch = nextEpoch,
            chatSuggestions = emptyList(),
            updateAt = mergedUpdateAt,
        )
        conversationDAO.update(encodeConversationEntity(updated))
        saveMessageNodes(primaryId, mergedNodes, cacheRemovals = false)
        messageFtsManager.indexConversationInTransaction(updated)
        updated
    }

    /**
     * Atomically restores the primary window back to its pre-merge message nodes,
     * only if its persisted epoch and message tree still exactly match the post-merge state.
     */
    suspend fun rollbackConversationMerge(
        primaryExpected: Conversation,
        restoredNodes: List<MessageNode>,
        restoredUpdateAt: Instant,
    ): Conversation = database.withTransaction {
        val primaryId = primaryExpected.id.toString()
        val stored = conversationDAO.getConversationById(primaryId)
            ?: error("主窗口已不存在，无法撤回合并。")
        check(stored.assistantId == primaryExpected.assistantId.toString()) {
            "主窗口归属已变化，无法撤回合并。"
        }
        me.rerere.rikkahub.data.model.requireCompactionEpoch(primaryExpected.compactionEpoch, stored.compactionEpoch)
        val persistedNodes = buildList {
            var offset = 0
            while (true) {
                val page = messageNodeDAO.getNodesOfConversationPaged(primaryId, 32, offset)
                if (page.isEmpty()) break
                addAll(page.map {
                    MessageNode(
                        Uuid.parse(it.id),
                        JsonInstant.decodeFromString<List<UIMessage>>(it.messages),
                        it.selectIndex,
                    )
                })
                offset += page.size
            }
        }
        check(
            me.rerere.rikkahub.data.model.compactionNodeFingerprint(persistedNodes) ==
                me.rerere.rikkahub.data.model.compactionNodeFingerprint(primaryExpected.messageNodes)
        ) {
            "主窗在合并后已有新对话或改动，无法撤回本次合并。"
        }
        val nextEpoch = Math.addExact(stored.compactionEpoch, 1L)
        database.orbisCompactionDao().deleteRollback(primaryId)
        historyCache.clearInTransaction(primaryId)
        val restored = decodeConversationEntity(stored, restoredNodes).copy(
            compactionEpoch = nextEpoch,
            chatSuggestions = emptyList(),
            updateAt = restoredUpdateAt,
        )
        conversationDAO.update(encodeConversationEntity(restored))
        saveMessageNodes(primaryId, restoredNodes, cacheRemovals = false)
        messageFtsManager.indexConversationInTransaction(restored)
        restored
    }

    /** Atomic compare-and-set: a model request cannot overwrite a later manual title edit. */
    suspend fun applyGeneratedTitleIfUnchanged(conversationId: Uuid, assistantId: Uuid, expectedTitle: String, title: String): Boolean =
        database.withTransaction {
            val updated = conversationDAO.updateTitleIfUnchanged(conversationId.toString(), assistantId.toString(), expectedTitle, title) > 0
            if (updated) database.openHelper.writableDatabase.execSQL(
                "UPDATE message_fts SET title = ? WHERE conversation_id = ?", arrayOf(title, conversationId.toString()),
            )
            updated
        }

    /** Optional, field-only CAS. A delayed suggestion is discarded after ANY durable history
     * change, even one which retains the epoch/count/last message (for example an old branch edit).
     * Page comparisons and the single-column UPDATE share one transaction; no message/FTS writes.
     */
    suspend fun applyGeneratedSuggestionsIfUnchanged(expected: Conversation, suggestions: List<String>): Boolean =
        database.withTransaction {
            val id = expected.id.toString()
            val stored = conversationDAO.getConversationById(id) ?: return@withTransaction false
            if (stored.assistantId != expected.assistantId.toString() ||
                stored.compactionEpoch != expected.compactionEpoch ||
                stored.updateAt != expected.updateAt.toEpochMilli()) return@withTransaction false

            val rows = messageNodeDAO.getNodeStorageMetadataOfConversation(id)
            if (rows.size != expected.messageNodes.size) return@withTransaction false
            rows.forEachIndexed { index, row ->
                val node = expected.messageNodes[index]
                if (row.conversationId != id || row.nodeIndex != index ||
                    row.id != node.id.toString() || row.selectIndex != node.selectIndex) return@withTransaction false
                if (row.messagesBytes > MAX_LEGACY_NODE_COMPARISON_BYTES) return@withTransaction false
                val candidate = try {
                    MessageNodeBudget.encodeNode(node.messages, if (row.messagesBytes > MessageNodeBudget.MAX_NODE_BYTES)
                        MAX_LEGACY_NODE_COMPARISON_BYTES else MessageNodeBudget.MAX_NODE_BYTES)
                } catch (_: MessageNodeCapacityException) { return@withTransaction false }
                if (!messageNodeDAO.hasExactMessages(id, row.id, candidate)) return@withTransaction false
            }
            conversationDAO.updateSuggestionsIfUnchanged(id, expected.assistantId.toString(),
                expected.compactionEpoch, expected.updateAt.toEpochMilli(),
                JsonInstant.encodeToString(suggestions.take(10))) == 1
        }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        )
    }

    private suspend fun loadMessageNodes(conversationId: String): List<MessageNode> = try {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        database.withTransaction {
            val nodes = mutableListOf<MessageNode>()
            var offset = 0
            val pageSize = 64
            while (true) {
                // A partial history must never become a saveable Conversation. In particular,
                // skipping a failed cursor page would let a later full save delete unseen rows.
                val page = messageNodeDAO.getNodesOfConversationPaged(conversationId, pageSize, offset)
                if (page.isEmpty()) break
                page.forEach { entity ->
                    val messages = JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
                    check(messages.isNotEmpty() && entity.selectIndex in messages.indices)
                    val nodeId = Uuid.parse(entity.id)
                    nodes.add(
                        MessageNode(
                            id = nodeId,
                            messages = messages,
                            selectIndex = entity.selectIndex,
                            isFavorite = favoriteNodeIds.contains(nodeId)
                        )
                    )
                }
                offset += page.size
            }
            nodes
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Serializer/SQLite exception text can contain private message data. Do not retain the
        // cause, print it, return an empty history, or publish already-decoded pages.
        throw IllegalStateException("对话加载失败，原记录未改动。请返回，到「数据与本地备份 → 会话自助恢复」检查；不要清除数据或卸载。")
    }

    private suspend fun saveMessageNodes(conversationId: String, nodes: List<MessageNode>, cacheRemovals: Boolean = true) {
        val ids = nodes.map { it.id.toString() }.toSet()
        check(ids.size == nodes.size) { "duplicate_message_node" }
        val previous = messageNodeDAO.getNodeStorageMetadataOfConversation(conversationId).associateBy { it.id }
        val owner = conversationDAO.getConversationById(conversationId)
        val cacheEnabled = cacheRemovals && owner != null && owner.consultationBinding.isBlank()
        if (owner != null) historyCache.alignInTransaction(conversationId, owner.assistantId,
            owner.compactionEpoch, owner.consultationBinding.isNotBlank())
        val removed = mutableListOf<me.rerere.rikkahub.data.orbis.history.RemovedHistoryMessage>()
        suspend fun rememberRemoved(nodeId: String, remaining: Set<Uuid>) {
            if (!cacheEnabled) return
            val metadata = previous[nodeId] ?: return
            val json = if (metadata.messagesBytes <= MessageNodeBudget.MAX_NODE_BYTES) {
                boundedNodeForEdit(conversationId, nodeId)?.messages ?: return
            } else readLegacyHistoryNode(conversationId, nodeId, metadata.messagesBytes)
            val decoded = try {
                JsonInstant.decodeFromString<List<UIMessage>>(json)
            } catch (_: Exception) {
                // A malformed historical payload can be echoed in a decoder exception.
                // Keep the page unchanged and surface a fixed code without its private cause.
                error("history_cache_source_decode_failed")
            }
            decoded.filterNot { it.id in remaining }
                .forEach { removed += me.rerere.rikkahub.data.orbis.history.RemovedHistoryMessage(nodeId, it) }
        }
        // Encode and persist one bounded cell at a time, not an additional copy of the full page.
        nodes.forEachIndexed { index, node ->
            val old = previous[node.id.toString()]
            if (old != null && old.messagesBytes > MAX_LEGACY_NODE_COMPARISON_BYTES)
                throw MessageNodeCapacityException("legacy_message_node_comparison_limit")
            val encoded = MessageNodeBudget.encodeNode(node.messages, if (old != null && old.messagesBytes > MessageNodeBudget.MAX_NODE_BYTES)
                MAX_LEGACY_NODE_COMPARISON_BYTES else MessageNodeBudget.MAX_NODE_BYTES)
            if (old != null && messageNodeDAO.hasExactMessages(conversationId, old.id, encoded)) {
                if (old.nodeIndex != index || old.selectIndex != node.selectIndex) {
                    check(messageNodeDAO.updatePlacementIfExact(conversationId, old.id, encoded, index, node.selectIndex) == 1)
                }
                return@forEachIndexed
            }
            if (old != null && old.messagesBytes > MessageNodeBudget.MAX_NODE_BYTES)
                throw MessageNodeCapacityException("legacy_message_node_changed")
            if (old != null) rememberRemoved(old.id, node.messages.map { it.id }.toSet())
            messageNodeDAO.insert(MessageNodeEntity(
                id = node.id.toString(),
                conversationId = conversationId,
                nodeIndex = index,
                messages = encoded,
                selectIndex = node.selectIndex
            ))
        }
        previous.keys.filterNot { it in ids }.forEach {
            rememberRemoved(it, emptySet())
            messageNodeDAO.deleteById(it)
        }
        if (owner != null && removed.isNotEmpty()) historyCache.recordInTransaction(
            conversationId, owner.assistantId, owner.compactionEpoch, owner.compactionEpoch,
            previous.values.sortedBy { it.nodeIndex }.map { it.id }, removed)
    }

    /** Deleting a legacy node must not require loading its oversized cell into CursorWindow. */
    private fun readLegacyHistoryNode(conversationId: String, nodeId: String, size: Long): String {
        check(database.inTransaction())
        if (size !in 1..MAX_LEGACY_NODE_COMPARISON_BYTES.toLong())
            throw MessageNodeCapacityException("legacy_history_cache_limit")
        val bytes = ByteArray(size.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(64 * 1024, bytes.size - offset)
            database.openHelper.readableDatabase.query(
                "SELECT substr(CAST(messages AS BLOB), ?, ?) FROM message_node WHERE conversation_id=? AND id=?",
                arrayOf<Any>(offset + 1, count, conversationId, nodeId),
            ).use { cursor ->
                check(cursor.moveToFirst()) { "history_cache_source_missing" }
                val chunk = cursor.getBlob(0)
                check(chunk.size == count && !cursor.moveToNext()) { "history_cache_source_changed" }
                chunk.copyInto(bytes, offset)
            }
            offset += count
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private suspend fun boundedNodeForEdit(conversationId: String, nodeId: String): MessageNodeEntity? {
        val metadata = messageNodeDAO.getNodeStorageMetadata(nodeId) ?: return null
        if (metadata.conversationId != conversationId) return null
        if (metadata.messagesBytes > MessageNodeBudget.MAX_NODE_BYTES)
            throw MessageNodeCapacityException("legacy_message_node_edit_limit")
        return messageNodeDAO.getBoundedNodeOfConversation(conversationId, nodeId)
    }
}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val folderId: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)

/** Exact request-history identity for optional in-memory suggestion publication. */
internal fun matchesGeneratedSuggestionSnapshot(expected: Conversation, current: Conversation): Boolean =
    current.id == expected.id && current.assistantId == expected.assistantId &&
        current.compactionEpoch == expected.compactionEpoch && current.updateAt == expected.updateAt &&
        current.messageNodes == expected.messageNodes

sealed interface SentinelSilentPatCommitResult {
    data class Committed(val conversation: Conversation) : SentinelSilentPatCommitResult
    data class AlreadyPresent(val conversation: Conversation) : SentinelSilentPatCommitResult
    data class Refused(val code: String) : SentinelSilentPatCommitResult
}

/**
 * Strip stream-only transient presentation fields (`providerResponseStartIndex`,
 * `taggedReasoningTiming`) that never serialize to Room while retaining `isSynthetic` and every
 * persisted message/tool field.
 */
private fun UIMessage.normalizedForSentinelSnapshot(): UIMessage =
    if (providerResponseStartIndex == 0 && taggedReasoningTiming == null) this
    else copy(providerResponseStartIndex = 0, taggedReasoningTiming = null)

private fun matchesSentinelMessageList(expected: List<UIMessage>, current: List<UIMessage>): Boolean =
    current.size == expected.size &&
        current.zip(expected).all { (a, b) ->
            a.normalizedForSentinelSnapshot() == b.normalizedForSentinelSnapshot()
        }

/**
 * Persisted-semantic equality shared across sentinel fingerprint, pre/post checks, hot-session
 * validation, and transactional silent-PAT append.
 *
 * Allows pure display/UI/transient diffs (`isPinned`, `title`, `chatSuggestions`, `folderId`,
 * `newConversation`, `MessageNode.isFavorite`, stream-only `UIMessage.providerResponseStartIndex`
 * and `UIMessage.taggedReasoningTiming`, and sub-millisecond `Instant` truncation across Room
 * millisecond storage), while strictly protecting identity, ownership, consultation binding,
 * compaction epoch, millisecond `updateAt`, message nodes (`id`, `selectIndex`, persisted
 * `messages` including tool outputs and `isSynthetic`), and model-input settings
 * (`customSystemPrompt`, `orbisPrompt`, `modeInjectionIds`, `lorebookIds`, `workspaceCwd`).
 */
internal fun matchesSentinelPersistedSnapshot(expected: Conversation, current: Conversation): Boolean =
    current.id == expected.id &&
        current.assistantId == expected.assistantId &&
        current.consultation == expected.consultation &&
        current.compactionEpoch == expected.compactionEpoch &&
        current.updateAt.toEpochMilli() == expected.updateAt.toEpochMilli() &&
        (current.customSystemPrompt ?: "") == (expected.customSystemPrompt ?: "") &&
        current.orbisPrompt == expected.orbisPrompt &&
        current.modeInjectionIds == expected.modeInjectionIds &&
        current.lorebookIds == expected.lorebookIds &&
        (current.workspaceCwd ?: "") == (expected.workspaceCwd ?: "") &&
        current.messageNodes.size == expected.messageNodes.size &&
        current.messageNodes.zip(expected.messageNodes).all { (a, b) ->
            a.id == b.id && a.selectIndex == b.selectIndex && matchesSentinelMessageList(b.messages, a.messages)
        }

/**
 * Pure transaction body shared by [ConversationRepository.appendSentinelSilentPatIfUnchanged] and
 * unit tests simulating Room transaction-queue contention.
 */
internal suspend fun executeSentinelPatTransaction(
    expected: Conversation,
    patNode: MessageNode,
    verifyBeforeCommit: () -> String?,
    loadCurrent: suspend () -> Conversation?,
    writeCandidate: suspend (Conversation) -> Conversation,
): SentinelSilentPatCommitResult {
    currentCoroutineContext().ensureActive()
    verifyBeforeCommit()?.let { return SentinelSilentPatCommitResult.Refused(it) }
    val current = loadCurrent() ?: return SentinelSilentPatCommitResult.Refused("pat_target_deleted")
    val patId = patNode.currentMessage.orbisPat?.patId
    if (patId != null && current.id == expected.id && current.assistantId == expected.assistantId &&
        !current.isConsultation && !expected.isConsultation && current.consultation == expected.consultation &&
        current.messageNodes.any { it.currentMessage.orbisPat?.patId == patId }
    ) {
        return SentinelSilentPatCommitResult.AlreadyPresent(current)
    }
    validateSentinelPatTargetMatch(expected, current, patId)?.let { refusal ->
        return SentinelSilentPatCommitResult.Refused(refusal)
    }
    currentCoroutineContext().ensureActive()
    verifyBeforeCommit()?.let { return SentinelSilentPatCommitResult.Refused(it) }
    val candidate = current.copy(messageNodes = current.messageNodes + patNode)
    return SentinelSilentPatCommitResult.Committed(writeCandidate(candidate))
}

/**
 * Pure target validation for transactional sentinel silent PAT append.
 * Returns null if [current] exists, matches [expected] owner/consultation/persisted-semantic
 * snapshot (or already contains [patId]), or returns a sanitized refusal code without permitting
 * insert/overwrite.
 */
internal fun validateSentinelPatTargetMatch(
    expected: Conversation,
    current: Conversation?,
    patId: String?,
): String? = when {
    current == null -> "pat_target_deleted"
    current.id != expected.id || current.assistantId != expected.assistantId -> "pat_target_owner_changed"
    current.isConsultation || expected.isConsultation || current.consultation != expected.consultation -> "pat_target_owner_changed"
    patId != null && current.messageNodes.any { it.currentMessage.orbisPat?.patId == patId } -> null
    !matchesSentinelPersistedSnapshot(expected, current) -> "pat_target_concurrent_edit"
    else -> null
}
