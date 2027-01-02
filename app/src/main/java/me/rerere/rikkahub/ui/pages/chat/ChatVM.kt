package me.rerere.rikkahub.ui.pages.chat

import android.app.Application
import android.content.Context
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.ai.provider.Model
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Modality
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.HostToolFailure
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.orbis.OrbisDraftStore
import me.rerere.rikkahub.data.orbis.OrbisStickers
import me.rerere.rikkahub.data.model.orbisStickerImageParts
import me.rerere.rikkahub.data.model.OrbisStickerSendNotice
import me.rerere.rikkahub.data.model.isOrbisStickerTapDebounced
import me.rerere.rikkahub.data.model.orbisStickerSendUnavailableReason
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.NodeFavoriteTarget
import me.rerere.rikkahub.data.model.quoteMessage
import me.rerere.rikkahub.data.model.OrbisGenerationParameterEdit
import me.rerere.rikkahub.data.model.OrbisGenerationParameters
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FavoriteRepository
import me.rerere.rikkahub.service.ChatError
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.ui.hooks.writeStringPreference
import me.rerere.rikkahub.ui.hooks.ChatInputState
import me.rerere.rikkahub.ui.components.ai.SearchMode
import me.rerere.rikkahub.ui.pages.orbis.OrbisCompactionUiState
import me.rerere.rikkahub.utils.UiState
import me.rerere.rikkahub.utils.UpdateChecker
import java.util.Locale
import kotlin.uuid.Uuid

private const val TAG = "ChatVM"

class ChatVM(
    id: String,
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val chatService: ChatService,
    val updateChecker: UpdateChecker,
    private val filesManager: FilesManager,
    private val favoriteRepository: FavoriteRepository,
) : ViewModel() {
    private val _conversationId: Uuid = Uuid.parse(id)
    suspend fun requestBoundaryResume(revision: Long, text: String) = chatService.requestBoundaryResume(_conversationId, revision, text)
    val conversation: StateFlow<Conversation> = chatService.getDisplayedConversationFlow(_conversationId)
    val activeMergeRollback: StateFlow<me.rerere.rikkahub.data.orbis.ConversationMergeRollbackSummary?> =
        combine(conversation, chatService.mergeRollbackSummaries) { conv, summaries ->
            val summary = summaries[conv.id.toString()] ?: return@combine null
            if (me.rerere.rikkahub.data.orbis.OrbisConversationMergeStore.isEligibleForRollback(conv, summary)) {
                summary
            } else {
                null
            }
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val reasoningOptimizationState: StateFlow<me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState> =
        chatService.observeReasoningOptimization(_conversationId)
            .stateIn(
                viewModelScope,
                SharingStarted.WhileSubscribed(5000),
                me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(),
            )
    internal val manualSummary = ManualSummaryController(context, viewModelScope, chatService, _conversationId)
    val humanContinuationNotice = chatService.getHumanContinuationNotice(_conversationId)
    val humanContinuationPersistenceWarning = chatService.getHumanContinuationPersistenceWarning(_conversationId)
    val eventInbox = chatService.orbisEvents.inbox.state
    var chatListInitialized by mutableStateOf(false) // 聊天列表是否已经滚动到底部
    internal var initialLoadSettled by mutableStateOf(false)
        private set
    internal var initialLoadFailed by mutableStateOf(false)
        private set

    // 聊天输入状态 - 保存在 ViewModel 中避免 TransactionTooLargeException
    val inputState = ChatInputState()
    private val draftStore = OrbisDraftStore.get(context)
    private val draftKey = OrbisDraftStore.chatKey(_conversationId.toString())
    private val draftSaveLock = Any()
    private var draftRevision = 0L
    private val stickerSendMutex = Mutex()
    private val favoriteEditMutex = Mutex()
    private var lastStickerAcceptedAt: Long? = null

    internal var compactionUiState by mutableStateOf(OrbisCompactionUiState())
        private set

    private suspend fun readCompactionState() {
        val owner = conversation.value.assistantId
        val (history, rollback) = withContext(Dispatchers.IO) {
            chatService.getCompactionHistory(_conversationId) to chatService.getLatestCompactionRollback(_conversationId)
        }
        val (latest, projected) = rollback
        if (conversation.value.assistantId != owner) return
        compactionUiState = compactionUiState.copy(history = history, latestRollback = latest,
            projectedRollbackTokens = projected, loading = false, error = null)
        readPairedCompactionState()
    }

    private var pairedCompactionReadRevision = 0L
    private var pairedCompactionOwner: Uuid? = null

    private suspend fun readPairedCompactionState() {
        val owner = conversation.value.assistantId
        val revision = ++pairedCompactionReadRevision
        if (pairedCompactionOwner != owner) {
            pairedCompactionOwner = owner
            compactionUiState = compactionUiState.copy(pairedCompactionEnabled = null)
        }
        compactionUiState = compactionUiState.copy(pairedCompactionLoading = true, pairedCompactionError = null)
        try {
            val enabled = withContext(Dispatchers.IO) { chatService.getPairedCompactionEnabled(_conversationId) }
            if (revision == pairedCompactionReadRevision && conversation.value.assistantId == owner) {
                compactionUiState = compactionUiState.copy(pairedCompactionEnabled = enabled)
            }
        } catch (error: CancellationException) { throw error }
        catch (error: Exception) {
            if (revision == pairedCompactionReadRevision && conversation.value.assistantId == owner) {
                compactionUiState = compactionUiState.copy(pairedCompactionEnabled = null,
                    pairedCompactionError = error.message ?: "分段压缩设置读取失败，请重新打开面板。")
            }
        } finally {
            if (revision == pairedCompactionReadRevision) {
                compactionUiState = compactionUiState.copy(pairedCompactionLoading = false)
            }
        }
    }

    fun setPairedCompactionEnabled(enabled: Boolean) {
        if (compactionUiState.busy || compactionUiState.loading || compactionUiState.pairedCompactionLoading ||
            compactionUiState.pairedCompactionEnabled == null || conversationJob.value != null) return
        val owner = conversation.value.assistantId
        compactionUiState = compactionUiState.copy(busy = true, pairedCompactionActionError = null)
        viewModelScope.launch {
            try { chatService.setPairedCompactionEnabled(_conversationId, enabled) }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (conversation.value.assistantId == owner) compactionUiState = compactionUiState.copy(
                    pairedCompactionActionError = error.message ?: "分段压缩设置保存失败，请重试。")
            } finally {
                try { readPairedCompactionState() }
                finally { compactionUiState = compactionUiState.copy(busy = false) }
            }
        }
    }

    fun refreshPairedCompactionState() {
        if (pairedCompactionOwner != conversation.value.assistantId) {
            ++pairedCompactionReadRevision
            pairedCompactionOwner = conversation.value.assistantId
            compactionUiState = compactionUiState.copy(pairedCompactionEnabled = null,
                pairedCompactionLoading = false, pairedCompactionError = null, pairedCompactionActionError = null)
        }
        if (compactionUiState.busy) return
        viewModelScope.launch { readPairedCompactionState() }
    }

    fun refreshCompactionState() {
        if (compactionUiState.loading || compactionUiState.busy) return
        compactionUiState = compactionUiState.copy(loading = true, error = null)
        viewModelScope.launch {
            try { readCompactionState() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                compactionUiState = compactionUiState.copy(loading = false,
                    error = error.message ?: "暂时无法读取整理记录。")
            }
        }
    }

    private fun runCompactionUiAction(action: suspend () -> Unit) {
        if (compactionUiState.busy) return
        compactionUiState = compactionUiState.copy(busy = true, error = null)
        viewModelScope.launch {
            try { action(); readCompactionState() }
            catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                compactionUiState = compactionUiState.copy(error = error.message ?: "操作未完成，原对话保留。")
            } finally { compactionUiState = compactionUiState.copy(busy = false, loading = false) }
        }
    }

    private var thresholdSaveRevision = 0L
    fun saveCompactionThreshold(tokens: Int) {
        // Slider changes must not be dropped merely because the previous narrow save is in flight.
        val revision = ++thresholdSaveRevision
        val owner = conversation.value.assistantId
        viewModelScope.launch {
            try {
                settingsStore.updateCompactionThreshold(owner, tokens)
                if (revision == thresholdSaveRevision) compactionUiState = compactionUiState.copy(error = null)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                if (revision == thresholdSaveRevision) compactionUiState = compactionUiState.copy(
                    error = error.message ?: "阈值未保存，请重试。")
            }
        }
    }

    fun deleteCompactionEvent(eventId: Uuid) = runCompactionUiAction {
        chatService.deleteCompactionHistory(_conversationId, eventId).getOrThrow()
    }

    fun deleteCompactionEventsBatch(eventIds: List<Uuid>) = runCompactionUiAction {
        chatService.deleteCompactionHistoryBatch(_conversationId, eventIds).getOrThrow()
    }

    fun rollbackLatestCompaction() = runCompactionUiAction {
        chatService.rollbackLatestCompaction(_conversationId).getOrThrow()
    }

    // Large previews stay in the VM, never Android saved-state/Bundle or a provider request.
    internal var manualContextPreview by mutableStateOf<me.rerere.rikkahub.data.model.OrbisManualContextPreview?>(null)
        private set
    internal var manualContextBusy by mutableStateOf(false)
        private set
    internal var manualContextError by mutableStateOf<String?>(null)
        private set
    internal var manualContextArchiveId by mutableStateOf<Uuid?>(null)
        private set

    fun resetManualContext() {
        if (manualContextBusy) return
        invalidateManualContextPreview()
        manualContextArchiveId = null
    }

    /** The immutable VM window ID, not whichever conversation the UI later navigates to. */
    suspend fun previewMessageBatch(
        nodeIds: Set<Uuid>,
        operation: me.rerere.rikkahub.data.model.OrbisMessageBatchOperation,
    ): me.rerere.rikkahub.data.model.OrbisMessageBatchPreview =
        chatService.previewMessageBatch(_conversationId, nodeIds, operation)

    suspend fun applyMessageBatch(
        preview: me.rerere.rikkahub.data.model.OrbisMessageBatchPreview,
    ): me.rerere.rikkahub.data.model.OrbisMessageBatchResult {
        require(preview.conversationId == _conversationId) { "批量预览不属于当前窗口，请重新选择。" }
        return chatService.applyMessageBatch(_conversationId, preview)
    }

    fun invalidateManualContextPreview() {
        if (manualContextBusy) return
        manualContextPreview = null
        manualContextError = null
    }

    fun previewManualContext(archiveThroughCount: Int, summary: String) {
        if (manualContextBusy) return
        manualContextBusy = true
        manualContextPreview = null
        manualContextError = null
        manualContextArchiveId = null
        viewModelScope.launch {
            try {
                manualContextPreview = chatService.previewManualContext(_conversationId, archiveThroughCount, summary)
            } catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) {
                manualContextError = failure.message ?: "预览未完成，原对话未改变。"
            } finally { manualContextBusy = false }
        }
    }

    fun applyManualContext() {
        val preview = manualContextPreview ?: return
        if (manualContextBusy) return
        manualContextBusy = true
        manualContextError = null
        viewModelScope.launch {
            try {
                manualContextArchiveId = chatService.applyManualContext(_conversationId, preview)
                manualContextPreview = null
                // Refresh is ancillary: a failed metadata read must not turn a successful
                // durable commit into an apparent failure and invite a second compaction.
                runCatching { readCompactionState() }
            } catch (failure: CancellationException) { throw failure }
            catch (failure: Exception) {
                manualContextPreview = null
                manualContextError = failure.message ?: "整理未完成，请重新预览；原文保留。"
            } finally { manualContextBusy = false }
        }
    }

    val voiceRuntime = me.rerere.rikkahub.service.OrbisVoiceCallRuntime.get(context)
    val voiceSession get() = voiceRuntime.voiceSession
    val voiceCalls get() = chatService.voiceCalls

    // 异步任务 (从ChatService获取，响应式)
    val conversationJob: StateFlow<Job?> =
        chatService
            .getGenerationJobStateFlow(_conversationId)
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val processingStatus: StateFlow<String?> =
        chatService
            .getProcessingStatusFlow(_conversationId)

    val conversationJobs = chatService
        .getConversationJobs()
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    init {
        // 添加对话引用
        chatService.addConversationReference(_conversationId)

        // 初始化对话
        viewModelScope.launch {
            try {
                chatService.initializeConversation(_conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Keep the session uninitialized: never replace an unread history with empty.
                initialLoadFailed = true
                chatService.addError(
                    IllegalStateException("对话加载失败，原记录未改动。请返回后重试。"),
                    conversationId = _conversationId,
                    title = "无法完整打开对话",
                )
            }
            // Visual readiness only; cancelled loads remain unsettled, errors reveal the existing error UI.
            initialLoadSettled = true
        }

        // 记住对话ID, 方便下次启动恢复
        context.writeStringPreference("lastConversationId", _conversationId.toString())

        // 恢复该会话未发送草稿（不覆盖系统分享/跳转带入或正在编辑的旧消息）
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { draftStore.read(draftKey) }
            if (saved != null &&
                synchronized(draftSaveLock) { draftRevision == 0L } &&
                !inputState.isEditing() &&
                inputState.textContent.text.isEmpty() &&
                inputState.humanThoughtContent.text.isEmpty()
            ) {
                if (saved.text.isNotEmpty()) inputState.setMessageText(saved.text)
                if (saved.thought.isNotEmpty()) inputState.humanThoughtContent.setTextAndPlaceCursorAtEnd(saved.thought)
            }
        }
    }

    fun saveInputDraft(text: String, thought: String) {
        val rev = synchronized(draftSaveLock) { ++draftRevision }
        viewModelScope.launch(Dispatchers.IO) {
            synchronized(draftSaveLock) {
                if (rev != draftRevision) return@launch
                draftStore.save(draftKey, text, thought)
            }
        }
    }

    fun syncInputDraftNow() {
        if (inputState.isEditing()) return
        val text = inputState.textContent.text.toString()
        val thought = inputState.humanThoughtContent.text.toString()
        synchronized(draftSaveLock) {
            ++draftRevision
            draftStore.save(draftKey, text, thought)
        }
    }

    override fun onCleared() {
        syncInputDraftNow()
        super.onCleared()
        // 移除对话引用
        chatService.removeConversationReference(_conversationId)
    }

    // 用户设置
    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    // 网络搜索(每个助手独立)
    val enableWebSearch = combine(settings, conversation) { current, chat ->
        conversationComposerScope(current, chat.assistantId)?.assistant?.enableWebSearch ?: false
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // 当前模型
    val currentChatModel = combine(settings, conversation, chatService.boundaryHost.states) { current, chat, states ->
        val choice = states[chat.assistantId.toString()]
        val override = choice?.takeIf { "model" in it.grants }?.modelOverride
        (override?.let { runCatching { current.findModelById(Uuid.parse(it)) }.getOrNull() }
            ?: conversationComposerScope(current, chat.assistantId)?.model)?.takeIf {
                choice?.permits("model", it.id.toString()) != false
            }
    }.stateIn(viewModelScope, SharingStarted.Lazily, null)

    // 错误状态（仅展示当前会话与全局错误，避免后台或其它会话的报错串弹到主聊窗口）
    val errors: StateFlow<List<ChatError>> = chatService.errors
        .map { me.rerere.rikkahub.service.filterChatErrorsForConversation(it, _conversationId) }
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            me.rerere.rikkahub.service.filterChatErrorsForConversation(chatService.errors.value, _conversationId),
        )

    fun dismissError(id: Uuid) = chatService.dismissError(id)

    fun dismissOrbisNotification(event: me.rerere.rikkahub.data.orbis.OrbisInboxEvent) {
        val chat = conversation.value
        if (event.conversationId != chat.id.toString() || event.assistantId != chat.assistantId.toString()) return
        viewModelScope.launch(Dispatchers.IO) {
            // Local hide happens immediately; a disk failure cannot block the composer.
            runCatching { chatService.orbisEvents.inbox.dismissNotification(event.id,
                chat.assistantId.toString(), chat.id.toString()) }
        }
    }

    fun clearAllErrors() = chatService.clearErrorsForConversation(_conversationId)

    val messageQueue = combine(chatService.getMessageQueueFlow(_conversationId), humanContinuationNotice) { queue, notice ->
        // Retain manageable old entries without implying that new human input is blocked.
        if (notice != null) queue.copy(paused = false) else queue
    }.stateIn(viewModelScope, SharingStarted.Eagerly, chatService.getMessageQueueFlow(_conversationId).value)
    val gatewayStopNotice = chatService.gatewayStopNotice(_conversationId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
    val messageQueueRecovery = combine(chatService.messageQueueRecoveryState(_conversationId), humanContinuationNotice) { recovery, notice ->
        if (notice != null) me.rerere.rikkahub.service.QueueRecoveryState() else recovery
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000),
            me.rerere.rikkahub.service.QueueRecoveryState())

    fun dismissQueueRecoveryResult(expected: me.rerere.rikkahub.service.QueueRecoveryState) =
        chatService.dismissQueueRecoveryResult(_conversationId, expected)

    fun removeQueuedMessage(id: Uuid) = chatService.removeQueuedMessage(_conversationId, id)

    fun beginEditQueuedMessage(id: Uuid) = chatService.beginEditQueuedMessage(_conversationId, id)

    fun finishEditQueuedMessage(id: Uuid, parts: List<UIMessagePart>?) =
        chatService.finishEditQueuedMessage(_conversationId, id, parts)

    fun resumeMessageQueue() = chatService.resumeMessageQueue(_conversationId)

    fun dismissPauseAndContinueFreshInput() = chatService.dismissPauseAndContinueFreshInput(_conversationId)

    fun saveVoiceNotePlayed(edit: me.rerere.rikkahub.data.model.OrbisVoiceNotePlayedEdit) {
        viewModelScope.launch {
            try { chatService.saveVoiceNotePlayed(_conversationId, edit) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // Local SharedPreferences("orbis_voice_note_played") already persists the heard
                // mark immediately on playback start; Room sync is best-effort for export only and
                // must never pop an alarming ErrorCard when a turn or continuation holds the lock.
                android.util.Log.d(TAG, "Deferred voice note played Room sync: ${failure.javaClass.simpleName}")
            }
        }
    }

    // 生成完成与流式按句自动朗读
    val generationDoneFlow = chatService.generationDoneFlow
    val autoReadStreamFlow = chatService.autoReadStreamFlow

    fun isCurrentGenerationDone(event: me.rerere.rikkahub.service.ChatGenerationDone): Boolean =
        event.conversationId == _conversationId && chatService.isCurrentGenerationDone(event)

    // MCP管理器
    val mcpManager = chatService.mcpManager

    // 更新设置
    fun updateSettings(newSettings: Settings): Job {
        return viewModelScope.launch {
            val oldSettings = settings.value
            // 检查用户头像是否有变化，如果有则删除旧头像
            checkUserAvatarDelete(oldSettings, newSettings)
            settingsStore.update(newSettings)
        }
    }

    fun setOrbisChatDockHidden(hidden: Boolean) {
        viewModelScope.launch {
            try {
                check(settingsStore.update { current ->
                    if (current.init) current else current.copy(
                        displaySetting = current.displaySetting.copy(orbisChatDockHidden = hidden),
                    )
                }) { "导航栏显示设置未保存，请稍后再试。" }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                chatService.addError(IllegalStateException("导航栏显示设置未保存，请稍后再试。"), _conversationId)
            }
        }
    }

    // 检查用户头像删除
    private fun checkUserAvatarDelete(oldSettings: Settings, newSettings: Settings) {
        val oldAvatar = oldSettings.displaySetting.userAvatar
        val newAvatar = newSettings.displaySetting.userAvatar

        if (oldAvatar is Avatar.Image && oldAvatar != newAvatar) {
            filesManager.deleteChatFiles(listOf(oldAvatar.url.toUri()))
        }
    }

    // 设置聊天模型
    fun setChatModel(ownerId: Uuid, model: Model) {
        viewModelScope.launch {
            try {
                settingsStore.updateAssistantModel(ownerId, model.id) { current ->
                    conversation.value.assistantId == ownerId &&
                        conversationComposerCanSelectModel(current, ownerId, model.id)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                chatService.addError(failure, _conversationId, title = "聊天模型未能保存")
            }
        }
    }

    fun setConversationReasoning(ownerId: Uuid, expectedModelId: Uuid?, level: ReasoningLevel) {
        viewModelScope.launch {
            settingsStore.update { current ->
                if (conversation.value.assistantId != ownerId) current
                else conversationComposerWithReasoning(current, ownerId, expectedModelId, level)
            }
        }
    }

    fun setConversationSearchMode(ownerId: Uuid, expectedModelId: Uuid?, mode: SearchMode) {
        viewModelScope.launch {
            settingsStore.update { current ->
                if (conversation.value.assistantId != ownerId) current
                else conversationComposerWithSearch(current, ownerId, expectedModelId, mode)
            }
        }
    }

    fun setSearchService(index: Int) {
        viewModelScope.launch {
            settingsStore.update { current ->
                if (current.searchServices.getOrNull(index) == null) current
                else current.copy(searchServiceSelected = index)
            }
        }
    }

    // Update checker
    val updateState = settingsStore.settingsFlow
        .map { settings ->
            !settings.init &&
                settings.displaySetting.updateCheckDisabledUntilEpochMillis <= System.currentTimeMillis()
        }
        .distinctUntilChanged()
        .flatMapLatest { enabled ->
            if (enabled) updateChecker.updateState else flowOf(UiState.Loading)
        }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
            UiState.Loading,
        )

    /**
     * 处理消息发送
     *
     * @param content 消息内容
     * @param answer 是否触发消息生成，如果为false，则仅添加消息到消息列表中
     */
    fun handleMessageSend(content: List<UIMessagePart>, answer: Boolean = true,
        orbisQuote: me.rerere.ai.ui.OrbisMessageQuote? = null): Boolean {
        if (content.isEmptyInputMessage()) return false
        return try {
            chatService.sendMessage(_conversationId, content, answer, orbisQuote)
        } catch (error: Exception) {
            chatService.addError(error, _conversationId, title = "引用未发送，草稿保留")
            false
        }
    }

    fun prepareQuotedReply(node: MessageNode): me.rerere.ai.ui.OrbisMessageQuote {
        check(!inputState.isEditing()) { "请先完成或取消当前编辑，再引用回复。" }
        return conversation.value.quoteMessage(node.id, node.currentMessage.id)
    }

    private fun requireStickerInputIdle(isRecording: () -> Boolean) {
        orbisStickerSendUnavailableReason(
            generating = conversationJob.value != null,
            editing = inputState.isEditing(),
            voiceUnavailable = voiceSession.state.value.phase != VoicePhase.Off ||
                voiceRuntime.callState.value.isActive || voiceRuntime.callState.value.ending,
            recording = isRecording(),
        )?.let { throw OrbisStickerSendNotice(it) }
    }

    /** Explicit tap only. Plan A: sends real image when model supports IMAGE, otherwise "(表情包:stXXXXXX)". */
    internal suspend fun sendOrbisStickerOutcome(id: String, isRecording: () -> Boolean = { false }): me.rerere.rikkahub.data.model.OrbisStickerSendOutcome {
        if (isOrbisStickerTapDebounced(android.os.SystemClock.elapsedRealtime(), lastStickerAcceptedAt)) {
            return me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.IGNORED
        }
        if (!stickerSendMutex.tryLock()) return me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.IGNORED
        var attachment: android.net.Uri? = null
        var accepted = false
        try {
            requireStickerInputIdle(isRecording)
            val model = stickerChatModel()
                ?: throw OrbisStickerSendNotice("请先选择聊天模型，再点表情发送。")
            val includeGlobalTags = settingsStore.settingsFlow.value.displaySetting.orbisStickerSendTagsWithImage
            val sendMode = me.rerere.rikkahub.data.model.resolveOrbisStickerSendMode(Modality.IMAGE in model.inputModalities)
            if (sendMode == me.rerere.rikkahub.data.model.OrbisStickerSendMode.TEXT_REFERENCE) {
                val sticker = withContext(Dispatchers.IO) { OrbisStickers.open(context).stickerForReferenceSend(id) }
                currentCoroutineContext().ensureActive()
                requireStickerInputIdle(isRecording)
                if (stickerChatModel() != model) throw OrbisStickerSendNotice(
                    "聊天模型已切换，本次没有发送表情；请确认模型后重新点选。")
                val attachSnapshot = includeGlobalTags || sticker.sendNoteWithImage || sticker.aiNote.isNotBlank()
                accepted = chatService.trySendOrbisSticker(
                    _conversationId,
                    me.rerere.rikkahub.data.model.orbisStickerReferenceParts(
                        id = id,
                        tags = if (attachSnapshot) sticker.tags else null,
                        aiNote = if (attachSnapshot) sticker.aiNote else "",
                    ),
                )
                if (accepted) lastStickerAcceptedAt = android.os.SystemClock.elapsedRealtime()
                return if (accepted) me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.TEXT_REFERENCE_SENT
                    else me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.IGNORED
            }
            val image = withContext(Dispatchers.IO) { OrbisStickers.open(context).imageForSend(id) }
            // Never send the library object directly: deleting a chat attachment must not delete
            // the shared sticker or invalidate another conversation's history.
            val mime = "image/${image.sticker.format}"
            withContext(NonCancellable) {
                val file = filesManager.saveManagedFromBytes(FileFolders.UPLOAD, image.bytes,
                    "${image.sticker.id}.${image.sticker.format}", mime)
                attachment = filesManager.getFile(file).toUri()
            }
            currentCoroutineContext().ensureActive()
            // Recheck after IO; a voice turn, edit or model switch may have happened meanwhile.
            requireStickerInputIdle(isRecording)
            if (stickerChatModel() != model) throw OrbisStickerSendNotice(
                "聊天模型已切换，本次没有发送图片；请确认模型后重新点选。")
            val captionText = me.rerere.rikkahub.data.model.buildOrbisStickerCaptionText(
                sticker = image.sticker,
                includeGlobalTags = includeGlobalTags,
            )
            accepted = chatService.trySendOrbisSticker(
                _conversationId,
                orbisStickerImageParts(
                    imageUrl = attachment.toString(),
                    captionText = captionText,
                    stickerId = image.sticker.id,
                ),
            )
            if (accepted) lastStickerAcceptedAt = android.os.SystemClock.elapsedRealtime()
            return if (accepted) me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.IMAGE_SENT
                else me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.IGNORED
        } finally {
            try {
                if (!accepted) attachment?.let { filesManager.deleteChatFiles(listOf(it)) }
            } finally {
                stickerSendMutex.unlock()
            }
        }
    }

    /** Explicit tap only. The existing draft (including edits and attachments) is untouched. */
    suspend fun sendOrbisSticker(id: String, isRecording: () -> Boolean = { false }): Boolean =
        sendOrbisStickerOutcome(id, isRecording) != me.rerere.rikkahub.data.model.OrbisStickerSendOutcome.IGNORED

    /**
     * Attaches a local sticker to the current composer draft so it sends together with typed text
     * as one message: vision models attach an isolated upload image copy (+ optional hidden AI caption);
     * text-only models append a standalone validated "(表情包:stXXXXXX)" reference snippet.
     */
    internal suspend fun attachOrbisStickerToDraft(
        id: String,
    ): me.rerere.rikkahub.data.model.OrbisStickerDraftAttachOutcome {
        if (!stickerSendMutex.tryLock()) return me.rerere.rikkahub.data.model.OrbisStickerDraftAttachOutcome.IGNORED
        var attachment: android.net.Uri? = null
        var attached = false
        try {
            val model = stickerChatModel()
                ?: throw OrbisStickerSendNotice("请先选择聊天模型，再将表情加入输入框。")
            val includeGlobalTags = settingsStore.settingsFlow.value.displaySetting.orbisStickerSendTagsWithImage
            val sendMode = me.rerere.rikkahub.data.model.resolveOrbisStickerSendMode(Modality.IMAGE in model.inputModalities)
            if (sendMode == me.rerere.rikkahub.data.model.OrbisStickerSendMode.TEXT_REFERENCE) {
                val sticker = withContext(Dispatchers.IO) { OrbisStickers.open(context).stickerForReferenceSend(id) }
                currentCoroutineContext().ensureActive()
                if (stickerChatModel() != model) throw OrbisStickerSendNotice(
                    "聊天模型已切换，本次未加入表情；请确认模型后重试。",
                )
                val attachSnapshot = includeGlobalTags || sticker.sendNoteWithImage || sticker.aiNote.isNotBlank()
                val snippet = me.rerere.rikkahub.data.model.orbisStickerDraftSnippet(
                    id = id,
                    tags = if (attachSnapshot) sticker.tags else null,
                    aiNote = if (attachSnapshot) sticker.aiNote else "",
                )
                val updatedDraft = me.rerere.rikkahub.data.model.appendOrbisStickerDraftText(
                    existing = inputState.textContent.text.toString(),
                    stickerText = snippet,
                )
                inputState.setMessageText(updatedDraft)
                attached = true
                return me.rerere.rikkahub.data.model.OrbisStickerDraftAttachOutcome.TEXT_REFERENCE_ATTACHED
            }
            val image = withContext(Dispatchers.IO) { OrbisStickers.open(context).imageForSend(id) }
            val mime = "image/${image.sticker.format}"
            withContext(NonCancellable) {
                val file = filesManager.saveManagedFromBytes(
                    FileFolders.UPLOAD,
                    image.bytes,
                    "${image.sticker.id}.${image.sticker.format}",
                    mime,
                )
                attachment = filesManager.getFile(file).toUri()
            }
            currentCoroutineContext().ensureActive()
            if (stickerChatModel() != model) throw OrbisStickerSendNotice(
                "聊天模型已切换，本次未加入表情；请确认模型后重试。",
            )
            val captionText = me.rerere.rikkahub.data.model.buildOrbisStickerCaptionText(
                sticker = image.sticker,
                includeGlobalTags = includeGlobalTags,
            )
            val parts = orbisStickerImageParts(
                imageUrl = attachment.toString(),
                captionText = captionText,
                stickerId = image.sticker.id,
            )
            inputState.addStickerParts(parts)
            attached = true
            return me.rerere.rikkahub.data.model.OrbisStickerDraftAttachOutcome.IMAGE_ATTACHED
        } finally {
            try {
                if (!attached) attachment?.let { filesManager.deleteChatFiles(listOf(it)) }
            } finally {
                stickerSendMutex.unlock()
            }
        }
    }

    suspend fun clearStuckQueueAndTools(): ChatService.ConversationCleanupResult =
        chatService.clearStuckQueueAndTools(_conversationId)

    fun sendOrbisTextEmotion(text: String, isRecording: () -> Boolean = { false }): Boolean {
        if (isOrbisStickerTapDebounced(android.os.SystemClock.elapsedRealtime(), lastStickerAcceptedAt)) return false
        if (!stickerSendMutex.tryLock()) return false
        try {
            requireStickerInputIdle(isRecording)
            if (stickerChatModel() == null) throw OrbisStickerSendNotice("请先选择聊天模型，再点表情发送。")
            return chatService.trySendOrbisSticker(_conversationId, listOf(UIMessagePart.Text(text))).also {
                if (it) lastStickerAcceptedAt = android.os.SystemClock.elapsedRealtime()
            }
        } finally { stickerSendMutex.unlock() }
    }

    private fun stickerChatModel(): Model? = settings.value.let { current ->
        val assistant = current.getAssistantById(conversation.value.assistantId) ?: current.getCurrentAssistant()
        current.findModelById(assistant.chatModelId ?: current.chatModelId)
    }

    fun handleMessageEdit(parts: List<UIMessagePart>, messageId: Uuid) {
        if (parts.isEmptyInputMessage()) return

        viewModelScope.launch {
            try {
                chatService.editMessage(_conversationId, messageId, parts)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, _conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    fun handleCompressContext(additionalPrompt: String, targetTokens: Int, keepRecentMessages: Int): Job {
        return viewModelScope.launch {
            chatService.compressConversation(
                _conversationId,
                conversation.value,
                additionalPrompt,
                targetTokens,
                keepRecentMessages
            ).onFailure {
                chatService.addError(it, title = context.getString(R.string.error_title_compress_conversation))
            }
        }
    }

    suspend fun forkMessage(message: UIMessage): Conversation? = forkOrReportFailure(
        fork = { chatService.forkConversationAtMessage(_conversationId, message.id) },
        report = { error -> chatService.addError(error, _conversationId,
            title = context.getString(R.string.error_title_operation)) },
    )

    suspend fun recallMessage(message: UIMessage) {
        chatService.recallHumanMessage(_conversationId, message.id)
    }

    fun deleteMessage(message: UIMessage) {
        viewModelScope.launch {
            try {
                chatService.deleteMessage(_conversationId, message)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, _conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    fun selectMessageNode(nodeId: Uuid, selectIndex: Int) {
        viewModelScope.launch {
            try {
                chatService.selectMessageNode(_conversationId, nodeId, selectIndex)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, _conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    /** UI owns the snackbar/toast; errors stay visible rather than becoming silent success. */
    suspend fun deleteToolRecord(messageId: Uuid, toolCallId: String) {
        chatService.deleteToolRecord(_conversationId, messageId, toolCallId)
    }

    suspend fun restoreToolRecord(messageId: Uuid, toolCallId: String) {
        chatService.restoreToolRecord(_conversationId, messageId, toolCallId)
    }

    suspend fun inspectWindowHistoryCleanup(): ChatService.WindowHistoryCleanupStats =
        chatService.inspectWindowHistoryCleanup(_conversationId)

    suspend fun clearAllToolRecords(): me.rerere.rikkahub.data.model.OrbisBatchToolRecordEditResult =
        chatService.clearAllToolRecords(_conversationId)

    suspend fun restoreAllToolRecords(): me.rerere.rikkahub.data.model.OrbisBatchToolRecordEditResult =
        chatService.restoreAllToolRecords(_conversationId)

    suspend fun pruneWindowReasoningOnly(): Int =
        chatService.pruneWindowReasoningOnly(_conversationId)

    suspend fun restoreWindowReasoningBatches(): Int =
        chatService.restoreWindowReasoningBatches(_conversationId)

    suspend fun toggleReasoningScrubExclusion(messageId: Uuid): Boolean {
        return chatService.toggleReasoningScrubExclusion(_conversationId, messageId)
    }

    fun showDeleteBlockedWhileGeneratingError() {
        chatService.addError(
            error = IllegalStateException("请先停止生成再删除消息"),
            conversationId = _conversationId,
            title = context.getString(R.string.error_title_operation)
        )
    }

    fun regenerateAtMessage(
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ) {
        chatService.regenerateAtMessage(_conversationId, message, regenerateAssistantMsg)
    }

    fun handleToolApproval(
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        remember: Boolean = false,
    ) {
        chatService.handleToolApproval(_conversationId, toolCallId, approved, reason, remember = remember)
    }

    fun handleToolAnswer(
        toolCallId: String,
        answer: String,
    ) {
        chatService.handleToolApproval(_conversationId, toolCallId, approved = true, answer = answer)
    }

    fun stopGeneration() {
        chatService.interruptGenerationForHuman(_conversationId)
    }

    // An explicit technical recovery action must not be the composer's ordinary stop button.
    fun stopGatewayWait() {
        viewModelScope.launch {
            try {
                chatService.stopGeneration(_conversationId, HostToolFailure.USER_CANCELLED, stopGatewayWait = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                chatService.addError(IllegalStateException("停止或核对未完成，队列保持暂停；未自动重发消息或工具。"), _conversationId)
            }
        }
    }

    fun saveConversationAsync() {
        viewModelScope.launch {
            try { chatService.saveConversation(_conversationId, conversation.value) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { chatService.addError(failure, _conversationId) }
        }
    }

    suspend fun saveOrbisPrompt(prompt: me.rerere.rikkahub.data.model.OrbisConversationPrompt) {
        chatService.saveOrbisPrompt(_conversationId, prompt)
    }

    suspend fun saveOrbisEventPresentation(
        conversationId: Uuid,
        edit: me.rerere.rikkahub.data.model.OrbisEventPresentationEdit,
    ) {
        chatService.saveOrbisEventPresentation(conversationId, edit)
    }

    suspend fun saveOrbisGenerationParameters(edit: OrbisGenerationParameterEdit): OrbisGenerationParameters {
        check(conversation.value.assistantId == edit.assistantId) { "当前 AI 已变化，请重新打开对话设置。" }
        check(chatService.getGenerationJobStateFlow(_conversationId).first() == null) {
            "请等本次回复结束，或停止生成后再保存参数。"
        }
        return persistOrbisGenerationParameters(edit, settingsStore::update)
    }

    // Match the drawer's metadata-only path. The visible history may be paged,
    // compacted, or holding an interrupted generation; it is not a save snapshot.
    suspend fun updateTitle(title: String): Boolean =
        chatService.renameConversation(_conversationId, title)

    fun deleteConversation(conversation: Conversation): Job =
        viewModelScope.launch {
            conversationRepo.deleteConversation(conversation)
            chatService.clearMergeRollback(conversation.id)
        }

    internal suspend fun deleteConversationsBatch(
        conversations: List<Conversation>,
        generatingIds: Set<Uuid>,
        currentConversationId: Uuid,
    ): ConversationBatchDeleteResult {
        val plan = planBatchDelete(conversations, generatingIds)
        val deletedIds = mutableListOf<Uuid>()
        val failedIds = mutableListOf<Uuid>()
        for (conv in plan.deletable) {
            try {
                conversationRepo.deleteConversation(conv)
                chatService.clearMergeRollback(conv.id)
                deletedIds += conv.id
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failedIds += conv.id
            }
        }
        return ConversationBatchDeleteResult(
            deletedIds = deletedIds,
            skippedGeneratingIds = plan.skippedGenerating.map { it.id },
            failedIds = failedIds,
            deletedCurrentConversation = currentConversationId in deletedIds,
        )
    }

    fun updatePinnedStatus(conversation: Conversation) {
        viewModelScope.launch {
            conversationRepo.togglePinStatus(conversation.id)
        }
    }

    suspend fun setConversationsPinnedBatch(conversations: List<Conversation>, isPinned: Boolean): Int =
        conversationRepo.setPinStatus(conversations.map { it.id }, isPinned)

    internal suspend fun loadMergeCandidateConversations(
        assistantId: Uuid,
        excludeId: Uuid,
    ): List<Conversation> = withContext(Dispatchers.IO) {
        val result = mutableListOf<Conversation>()
        var offset = 0
        while (true) {
            val page = conversationRepo.getConversationsOfAssistantPage(assistantId, limit = 60, offset = offset)
            if (page.items.isEmpty()) break
            page.items.forEach { item ->
                if (item.id != excludeId && !item.isConsultation) {
                    result += item
                }
            }
            val next = page.nextOffset ?: break
            offset = next
        }
        result
    }

    internal suspend fun inspectConversationForMerge(conversation: Conversation): MergeWindowInspection =
        withContext(Dispatchers.IO) {
            val full = conversationRepo.getConversationById(conversation.id) ?: conversation
            val sentinelCount = chatService.enabledSentinelCountForConversation(full.assistantId, full.id)
            val hasSummary = full.messageNodes.any { it.currentMessage.isCompactionSummary() }
            MergeWindowInspection(
                conversationId = full.id,
                messageNodeCount = full.messageNodes.size,
                enabledSentinelCount = sentinelCount,
                hasCompactionSummary = hasSummary,
            )
        }

    internal suspend fun inspectSharedForkPrefixCount(
        primary: Conversation,
        secondary: Conversation,
    ): Int = withContext(Dispatchers.IO) {
        val fullPrimary = conversationRepo.getConversationById(primary.id) ?: primary
        val fullSecondary = conversationRepo.getConversationById(secondary.id) ?: secondary
        me.rerere.rikkahub.data.model.countSharedForkPrefixNodes(fullPrimary, fullSecondary)
    }

    internal suspend fun mergeConversations(
        primaryId: Uuid,
        secondaryId: Uuid,
        assistantId: Uuid,
        stopSecondarySentinels: Boolean,
        backupPrimaryHistoryOnly: Boolean,
        onlyNewBranchMessages: Boolean = false,
    ): Result<me.rerere.rikkahub.data.model.ConversationMergeResult> = chatService.mergeConversations(
        primaryId = primaryId,
        secondaryId = secondaryId,
        expectedAssistantId = assistantId,
        stopSecondarySentinels = stopSecondarySentinels,
        backupPrimaryHistoryOnly = backupPrimaryHistoryOnly,
        onlyNewBranchMessages = onlyNewBranchMessages,
    )

    internal suspend fun undoConversationMerge(
        primaryId: Uuid,
    ): Result<me.rerere.rikkahub.data.model.ConversationMergeUndoResult> = chatService.undoConversationMerge(primaryId)

    internal suspend fun humanPat(
        target: String,
        note: String? = null,
    ): Result<me.rerere.ai.ui.OrbisPatMetadata> = runCatching {
        val conv = conversation.value
        chatService.humanPat(conv.id, conv.assistantId, target, note)
    }

    internal fun updateHumanPatSuffix(suffix: String) {
        val cleaned = suffix.replace("\n", "").replace("\r", "").trim().take(16)
        viewModelScope.launch {
            settingsStore.update { cur ->
                cur.copy(displaySetting = cur.displaySetting.copy(orbisHumanPatSuffix = cleaned))
            }
        }
    }

    fun moveConversationToAssistant(conversation: Conversation, targetAssistantId: Uuid) {
        viewModelScope.launch {
            try {
                chatService.moveConversationToAssistant(conversation.id, conversation.assistantId, targetAssistantId)
                if (conversation.id == _conversationId) settingsStore.updateAssistant(targetAssistantId)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { chatService.addError(failure, _conversationId) }
        }
    }

    internal suspend fun moveConversationsToAssistantBatch(
        conversations: List<Conversation>,
        targetAssistantId: Uuid,
        currentConversationId: Uuid,
    ): ConversationBatchMoveAssistantResult {
        val deduped = conversations.distinctBy { it.id }
        val movedIds = mutableListOf<Uuid>()
        val failedIds = mutableListOf<Uuid>()
        var lastError: String? = null
        var movedCurrent = false
        for (conv in deduped) {
            try {
                chatService.moveConversationToAssistant(conv.id, conv.assistantId, targetAssistantId)
                movedIds += conv.id
                if (conv.id == currentConversationId && conv.assistantId != targetAssistantId) {
                    movedCurrent = true
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failedIds += conv.id
                lastError = failure.message ?: lastError
            }
        }
        if (movedCurrent) {
            settingsStore.updateAssistant(targetAssistantId)
        }
        return ConversationBatchMoveAssistantResult(
            movedIds = movedIds,
            failedIds = failedIds,
            lastError = lastError,
            movedCurrentConversation = movedCurrent,
        )
    }

    fun translateMessage(message: UIMessage, targetLanguage: Locale) {
        chatService.translateMessage(_conversationId, message, targetLanguage)
    }

    fun generateTitle(conversation: Conversation, force: Boolean = false) {
        viewModelScope.launch {
            val conversationFull = conversationRepo.getConversationById(conversation.id) ?: return@launch
            chatService.generateTitle(_conversationId, conversationFull, force)
        }
    }

    internal fun regenerateTitlesBatch(
        conversations: List<Conversation>,
        onFinished: (ConversationBatchRegenerateResult) -> Unit = {},
    ): Job = viewModelScope.launch {
        val currentSettings = settingsStore.settingsFlow.first()
        if (currentSettings.findModelById(currentSettings.fastModelId) == null) {
            onFinished(ConversationBatchRegenerateResult(attempted = 0, skippedMissing = 0, missingFastModel = true))
            return@launch
        }
        val deduped = conversations.distinctBy { it.id }
        var attempted = 0
        var skippedMissing = 0
        for (conv in deduped) {
            val full = conversationRepo.getConversationById(conv.id)
            if (full == null) {
                skippedMissing += 1
                continue
            }
            chatService.generateTitle(_conversationId, full, force = true)
            attempted += 1
        }
        onFinished(ConversationBatchRegenerateResult(attempted = attempted, skippedMissing = skippedMissing))
    }

    fun generateSuggestion(conversation: Conversation) {
        viewModelScope.launch {
            chatService.generateSuggestion(_conversationId, conversation)
        }
    }

    fun clearTranslationField(messageId: Uuid) {
        chatService.clearTranslationField(_conversationId, messageId)
    }

    fun updateConversation(newConversation: Conversation) {
        chatService.updateConversationState(_conversationId) {
            newConversation
        }
    }

    fun saveConversationConfiguration(before: Conversation, after: Conversation) {
        if (before.modeInjectionIds == after.modeInjectionIds && before.lorebookIds == after.lorebookIds) {
            updateConversation(after)
            saveConversationAsync()
            return
        }
        val edit = me.rerere.rikkahub.data.model.ConversationInjectionEdit.between(before, after)
        viewModelScope.launch {
            try { chatService.saveConversationInjections(edit) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                chatService.addError(IllegalStateException("扩展选择未保存，请重新打开面板后重试；聊天记录未改动。"), _conversationId)
            }
        }
    }

    fun toggleMessageFavorite(node: MessageNode) {
        viewModelScope.launch {
            favoriteEditMutex.withLock {
            try {
            val current = conversation.value
            check(!current.isConsultation && conversationJob.value == null) { "请等待当前回复结束再收藏。" }
            val selected = current.messageNodes.singleOrNull { it.id == node.id }
                ?: error("原消息已不存在。")
            check(selected.currentMessage.id == node.currentMessage.id) { "选中回答已改变，请重新收藏。" }
            val currentlyFavorited = favoriteRepository.isNodeFavorited(_conversationId, node.id)
            if (currentlyFavorited) {
                favoriteRepository.removeNodeFavorite(_conversationId, node.id)
            } else {
                favoriteRepository.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = _conversationId,
                        conversationTitle = current.title,
                        nodeId = node.id,
                        node = selected
                    )
                )
            }

            chatService.updateConversationState(_conversationId) { currentConversation ->
                currentConversation.copy(
                    messageNodes = currentConversation.messageNodes.map { existingNode ->
                        if (existingNode.id == node.id) {
                            existingNode.copy(isFavorite = !currentlyFavorited)
                        } else {
                            existingNode
                        }
                    }
                )
            }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                chatService.addError(error, _conversationId, title = "收藏未改变")
            }
            }
        }
    }

    suspend fun previewReasoningOptimization(
        scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
        includeAllHistory: Boolean = false,
        specificMessageIds: Collection<Uuid> = emptyList(),
        targetModelFilter: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS,
    ): me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizePlan =
        chatService.previewReasoningOptimization(
            conversationId = _conversationId,
            scope = scope,
            includeAllHistory = includeAllHistory,
            specificMessageIds = specificMessageIds,
            targetModelFilter = targetModelFilter,
        )

    fun startReasoningOptimization(
        scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
        includeAllHistory: Boolean = false,
        specificMessageIds: List<Uuid> = emptyList(),
        targetModelFilter: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS,
        contextMode: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT,
    ): Result<Unit> =
        chatService.startReasoningOptimization(
            conversationId = _conversationId,
            scope = scope,
            includeAllHistory = includeAllHistory,
            specificMessageIds = specificMessageIds,
            targetModelFilter = targetModelFilter,
            contextMode = contextMode,
        )

    fun cancelReasoningOptimization() {
        chatService.cancelReasoningOptimization(_conversationId)
    }

    suspend fun undoLastReasoningOptimization(): Result<Int> =
        chatService.undoLastReasoningOptimization(_conversationId)

    fun retryLastReasoningOptimization(): Result<Unit> =
        chatService.retryLastReasoningOptimization(_conversationId)

    fun resumeReasoningOptimization(): Result<Unit> =
        chatService.resumeReasoningOptimization(_conversationId)

    fun dismissReasoningOptimizationBanner() {
        chatService.dismissReasoningOptimizationBanner(_conversationId)
    }

    fun discardReasoningResumeCheckpoint() {
        chatService.discardReasoningResumeCheckpoint(_conversationId)
    }

    fun retryRestoreReasoningResumeCheckpoint() {
        chatService.retryRestoreReasoningResumeCheckpoint(_conversationId)
    }

    fun retryClearReasoningCheckpointFile() {
        chatService.retryClearReasoningCheckpointFile(_conversationId)
    }

    fun setSustainedReasoningOptimization(enabled: Boolean) {
        val ownerId = conversation.value.assistantId
        viewModelScope.launch {
            settingsStore.update { cur ->
                cur.copy(
                    assistants = cur.assistants.map { assistant ->
                        if (assistant.id == ownerId) {
                            assistant.copy(
                                deepSeekReasoningFilter = assistant.deepSeekReasoningFilter.withSustainedOptimization(enabled)
                            )
                        } else {
                            assistant
                        }
                    }
                )
            }
        }
    }

    suspend fun setReasoningScrubExclusionBatch(
        messageIds: Collection<Uuid>,
        excluded: Boolean,
    ): Int = chatService.setReasoningScrubExclusionBatch(_conversationId, messageIds, excluded)

    suspend fun deleteMessageNodesBatch(nodeIds: Set<Uuid>): Int =
        chatService.deleteMessageNodesBatch(_conversationId, nodeIds)

    suspend fun batchSetMessagesFavorite(
        nodes: List<MessageNode>,
        favorite: Boolean,
    ): Int = favoriteEditMutex.withLock {
        val current = conversation.value
        check(!current.isConsultation && conversationJob.value == null) { "请等待当前回复结束再操作收藏。" }
        val nodeById = current.messageNodes.associateBy { it.id }
        val targetIds = mutableSetOf<Uuid>()
        var changed = 0
        for (req in nodes) {
            val live = nodeById[req.id] ?: continue
            val isFav = favoriteRepository.isNodeFavorited(_conversationId, live.id)
            if (favorite && !isFav) {
                favoriteRepository.addNodeFavorite(
                    NodeFavoriteTarget(
                        conversationId = _conversationId,
                        conversationTitle = current.title,
                        nodeId = live.id,
                        node = live,
                    )
                )
                targetIds.add(live.id)
                changed++
            } else if (!favorite && isFav) {
                favoriteRepository.removeNodeFavorite(_conversationId, live.id)
                targetIds.add(live.id)
                changed++
            }
        }
        if (targetIds.isNotEmpty()) {
            chatService.updateConversationState(_conversationId) { conv ->
                conv.copy(
                    messageNodes = conv.messageNodes.map { existing ->
                        if (existing.id in targetIds) existing.copy(isFavorite = favorite) else existing
                    }
                )
            }
        }
        changed
    }

}
