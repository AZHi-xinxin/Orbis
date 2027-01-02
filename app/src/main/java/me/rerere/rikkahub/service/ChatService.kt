package me.rerere.rikkahub.service

import me.rerere.ai.provider.providers.openai.canToggleManualReasoningScrub
import me.rerere.ai.provider.providers.openai.hasManualReasoningScrubExclusion
import me.rerere.ai.provider.providers.openai.withManualReasoningScrubExcluded
import me.rerere.rikkahub.data.model.ChatAudioRoute
import me.rerere.rikkahub.data.model.chatAudioRoute
import me.rerere.rikkahub.data.model.callAudioAnalysisEnabled
import me.rerere.rikkahub.data.model.callNativeAudioActive

import me.rerere.rikkahub.data.model.withMessageRecall
import me.rerere.rikkahub.data.orbis.boundary.BoundaryWakePermit
import me.rerere.rikkahub.data.orbis.isReceiptPruneDue
import me.rerere.rikkahub.data.model.recallableAiReplies
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendRequest
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendResult
import me.rerere.rikkahub.data.orbis.external.ExternalAssistantAppendException

import android.app.Application
import android.util.Log
import android.util.AtomicFile
import me.rerere.rikkahub.data.ai.approval.ToolApprovalStore
import me.rerere.rikkahub.data.ai.approval.matchesHostApproval
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.completeWith
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Mutex
import kotlinx.datetime.toLocalDateTime
import me.rerere.rikkahub.data.model.reanchorDeletedToolRecords
import me.rerere.rikkahub.data.model.withCommittedVoiceNotePlayed
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.toInstant
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.util.OrbisGatewayRequestLedger
import me.rerere.ai.util.OrbisGatewayRequest
import me.rerere.ai.util.OrbisGatewayTerminalReason
import me.rerere.ai.util.OrbisGatewayTurnControl
import me.rerere.ai.util.OrbisGatewayThreadControl
import me.rerere.ai.util.OrbisGatewayThreadState
import me.rerere.ai.util.orbisThreadRecoveryCustomizationsSafe
import me.rerere.ai.util.orbisThreadRecoveryUnsafeCustomFields
import me.rerere.ai.util.OrbisGatewayState
import me.rerere.ai.util.OrbisGatewayStopResult
import me.rerere.ai.util.OrbisGatewayStopPermit
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.rikkahub.data.orbis.OrbisEventStore
import me.rerere.rikkahub.data.orbis.voice.*
import me.rerere.rikkahub.data.orbis.consultation.*
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomAutomaticSpeechText
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomPublicReplyText
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomPublicSummaryInput
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import me.rerere.rikkahub.data.model.ConsultationConversationBinding
import me.rerere.ai.provider.CustomHeader
import me.rerere.rikkahub.data.orbis.OrbisEventBinding
import me.rerere.rikkahub.data.orbis.OrbisIncomingEvent
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import me.rerere.rikkahub.data.orbis.OrbisQueuePauseStore
import me.rerere.rikkahub.data.orbis.QueuePauseStatus
import me.rerere.rikkahub.data.orbis.FreshHumanInputRecoveryStore
import me.rerere.rikkahub.data.orbis.FreshHumanRecoveryStatus
import me.rerere.rikkahub.data.ai.reasoning.canOptimizeHistoricalReasoning
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeStore
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeStatus
import me.rerere.rikkahub.data.orbis.GatewayRecoveryScopeSummary
import me.rerere.rikkahub.data.orbis.orbisEventCompletionState
import me.rerere.rikkahub.data.orbis.owningOrbisEventRecordId
import me.rerere.rikkahub.data.orbis.reconcileStalePendingToolInboxEvents
import me.rerere.rikkahub.data.ai.transformers.OrbisEventTransformer
import me.rerere.ai.ui.canResumeToolExecution
import me.rerere.ai.ui.finishReasoning
import me.rerere.ai.ui.limitContext
import me.rerere.ai.ui.isEmptyInputMessage
import me.rerere.common.android.Logging
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.BuildConfig
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationTerminalEvidence
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.GenerationDurabilityException
import me.rerere.rikkahub.data.ai.OutputGenerationScope
import me.rerere.rikkahub.data.ai.frozenOutputPrefixCount
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.checkpoint.*
import me.rerere.rikkahub.data.model.mapPreservingIdentity
import me.rerere.rikkahub.data.ai.compaction.AppliedCompaction
import me.rerere.rikkahub.data.ai.compaction.ConversationCompactionControl
import me.rerere.rikkahub.data.ai.compaction.estimateCompactionTokens
import me.rerere.rikkahub.data.ai.compaction.estimateCompactionTextTokens
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.model.OrbisCompactionEvent
import me.rerere.rikkahub.data.model.OrbisCompactionMetadata
import me.rerere.rikkahub.data.model.requireCompactionEpoch
import me.rerere.rikkahub.data.repository.OrbisCompactionRepository
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.ai.HostToolFailure
import me.rerere.rikkahub.data.model.OrbisBatchToolRecordEditResult
import me.rerere.rikkahub.data.model.countWindowToolRecords
import me.rerere.rikkahub.data.model.projectDeletedToolBriefReceipts
import me.rerere.rikkahub.data.ai.clearStaleUnexecutedTools
import me.rerere.rikkahub.data.ai.unavailableApprovalFailure
import me.rerere.rikkahub.data.ai.hostToolFailure
import me.rerere.rikkahub.data.ai.finishInterruptedHostTools
import me.rerere.rikkahub.data.ai.TranslationHandler
import me.rerere.rikkahub.data.ai.mcp.McpManager
import me.rerere.rikkahub.data.ai.tools.ChatToolFactory
import me.rerere.rikkahub.data.ai.tools.InvalidMcpServerNamesException
import me.rerere.rikkahub.data.ai.tools.shouldUseExternalWebSearch
import me.rerere.rikkahub.data.ai.transformers.Base64ImageToLocalFileTransformer
import me.rerere.rikkahub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkahub.data.ai.transformers.OcrTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.RegexOutputTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.event.AppEvent
import me.rerere.rikkahub.data.event.AppEventBus
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.datastore.getCurrentAssistant
import me.rerere.rikkahub.data.datastore.getCurrentChatModel
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.withManualTitle
import me.rerere.rikkahub.data.model.withGeneratedTitleIfUnchanged
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.requireCurrentQuote
import me.rerere.rikkahub.data.model.AssistantAffectScope
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.OrbisConversationPrompt
import me.rerere.rikkahub.data.model.localFileUrls
import me.rerere.rikkahub.data.model.replaceRegexes
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FolderRepository
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.web.BadRequestException
import me.rerere.rikkahub.web.NotFoundException
import me.rerere.rikkahub.utils.applyPlaceholders
import java.time.Instant
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

private const val TAG = "ChatService"

internal const val ORBIS_COMPRESSION_UNAVAILABLE_MESSAGE =
    "可撤销上下文整理尚未接通，本次未修改原文。"

internal fun requireLegacyCompressionAvailable(isOrbisDebug: Boolean) {
    check(!isOrbisDebug) { ORBIS_COMPRESSION_UNAVAILABLE_MESSAGE }
}

/** An empty loading/error placeholder must never overwrite an existing history. */
internal fun requireWholeConversationSaveReady(exists: Boolean, initialized: Boolean) {
    check(!exists || initialized) { "对话尚未完整加载，本次未保存。请返回后重试。" }
}

internal fun backgroundTextGenerationParams(
    model: Model,
    reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
): TextGenerationParams = TextGenerationParams(
    model = model,
    reasoningLevel = reasoningLevel,
    customHeaders = model.customHeaders,
    customBody = model.customBodies,
)

/** A keep_recent=0 compaction may archive the real trigger; do not mislabel its own reply unknown. */
internal fun compactionAwareEventCompletionMessages(
    current: Conversation,
    turnStart: Conversation,
    eventId: String,
): List<UIMessage> {
    if (current.compactionEpoch <= turnStart.compactionEpoch ||
        current.currentMessages.any { it.orbisEvent?.recordId == eventId }) return current.currentMessages
    val realTrigger = turnStart.currentMessages.firstOrNull { it.orbisEvent?.recordId == eventId }
        ?: return current.currentMessages
    // Used only for completion accounting; neither the saved page nor outgoing input is changed.
    return listOf(realTrigger) + current.currentMessages
}

internal fun createForkConversation(
    source: Conversation,
    messageNodes: List<MessageNode>,
): Conversation = Conversation(
    id = Uuid.random(),
    assistantId = source.assistantId,
    messageNodes = messageNodes,
    customSystemPrompt = source.customSystemPrompt,
    orbisPrompt = source.orbisPrompt,
    modeInjectionIds = source.modeInjectionIds,
    lorebookIds = source.lorebookIds,
    workspaceCwd = source.workspaceCwd,
    folderId = source.folderId,
)

data class ChatError(
    val id: Uuid = Uuid.random(),
    val title: String? = null,
    val error: Throwable,
    val conversationId: Uuid? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val solution: ChatErrorSolution? = null,
)

internal data class VoiceToolContinuationBinding(val callId: String?, val kind: String?,
    val allowAmbientCallBinding: Boolean = false)

/** Resume the tool's own message, never whichever call happens to be active at approval time. */
internal fun voiceToolContinuationBinding(messages: List<UIMessage>, toolCallId: String): VoiceToolContinuationBinding? =
    messages.firstOrNull { message -> message.getTools().any { it.toolCallId == toolCallId && it.isPending } }
        ?.let { VoiceToolContinuationBinding(it.orbisVoiceCallId, it.orbisVoiceCallKind) }

enum class ChatErrorSolution {
    CheckFastModelSettings,
}

private val inputTransformers by lazy {
    me.rerere.rikkahub.data.ai.transformers.conversationInputTransformers()
}

private val outputTransformers by lazy {
    listOf(
        ThinkTagTransformer,
        Base64ImageToLocalFileTransformer,
        RegexOutputTransformer,
        me.rerere.rikkahub.data.ai.transformers.OrbisInternalMetadataOutputTransformer,
    )
}

/** Preserve the session's exact generation identity across provider-admission withContext scopes. */
private class ChatGenerationOwner(val job: Job) : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<ChatGenerationOwner>
}

class ChatService(
    private val context: Application,
    private val appScope: AppScope,
    private val appEventBus: AppEventBus,
    private val settingsStore: SettingsStore,
    private val conversationRepo: ConversationRepository,
    private val memoryRepository: MemoryRepository,
    private val generationLoop: GenerationLoop,
    private val translationHandler: TranslationHandler,
    private val templateTransformer: TemplateTransformer,
    private val providerManager: ProviderManager,
    private val chatToolFactory: ChatToolFactory,
    val mcpManager: McpManager,
    private val filesManager: FilesManager,
    private val workspaceRepository: WorkspaceRepository,
    private val folderRepository: FolderRepository,
    private val compactionRepository: OrbisCompactionRepository,
    private val httpClient: okhttp3.OkHttpClient,
    private val bodyStatus: me.rerere.rikkahub.data.orbis.body.BodyStatusRuntime? = null,
) {
    private val gatewayRequests = OrbisGatewayRequestLedger()
    @Volatile private var callNativeAudioSweepJob: Job? = null

    private fun scheduleCallNativeAudioCleanupSweep(deleteAllNow: Boolean = false) {
        val previous = callNativeAudioSweepJob
        callNativeAudioSweepJob = appScope.launch(Dispatchers.IO) {
            previous?.cancel()
            runCatching { me.rerere.rikkahub.data.model.cleanupCallNativeAudioCache(context, deleteAll = deleteAllNow) }
            while (isActive) {
                val nextDelay = runCatching {
                    me.rerere.rikkahub.data.model.nextCallNativeAudioExpiryDelayMs(context)
                }.getOrNull() ?: break
                delay(nextDelay + 500L)
                runCatching { me.rerere.rikkahub.data.model.cleanupCallNativeAudioCache(context) }
            }
        }
    }

    init {
        scheduleCallNativeAudioCleanupSweep()
    }
    private val gatewayInvocations = GatewayInvocationTracker<OrbisGatewayRequest>(key = { it.requestId })
    private val gatewayTurnControl by lazy { OrbisGatewayTurnControl(httpClient) }
    private val gatewayThreadControl by lazy { OrbisGatewayThreadControl(httpClient) }
    private val gatewayStopInFlight = ConcurrentHashMap.newKeySet<Uuid>()
    private val queueControls = InterruptibleQueueControl<Uuid>()
    private val gatewayStopNotices = MutableStateFlow<Map<Uuid, String>>(emptyMap())
    fun gatewayStopNotice(conversationId: Uuid): Flow<String?> = gatewayStopNotices.map { it[conversationId] }
    private val queueRecoveries = MutableStateFlow<Map<Uuid, QueueRecoveryState>>(emptyMap())
    fun messageQueueRecoveryState(conversationId: Uuid): Flow<QueueRecoveryState> =
        queueRecoveries.map { it[conversationId] ?: QueueRecoveryState() }

    private val reasoningOptimizationStates =
        MutableStateFlow<Map<Uuid, me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState>>(emptyMap())
    private val reasoningOptimizationCoordinator =
        me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationCoordinator()
    private val reasoningCommitSequences =
        java.util.concurrent.ConcurrentHashMap<Uuid, java.util.concurrent.atomic.AtomicLong>()

    fun reasoningOptimizationCommitSequence(conversationId: Uuid): Long =
        reasoningCommitSequences[conversationId]?.get() ?: 0L

    private fun recordReasoningOptimizationCommit(conversationId: Uuid) {
        reasoningCommitSequences
            .computeIfAbsent(conversationId) { java.util.concurrent.atomic.AtomicLong(0L) }
            .incrementAndGet()
    }

    internal fun liveReasoningInvariantConversation(conversationId: Uuid, assistantId: Uuid): Conversation? {
        val session = sessions[conversationId] ?: return null
        return synchronized(session) {
            if (sessions[conversationId] !== session || !session.isInitialized) return@synchronized null
            val base = session.state.value
            if (base.id == conversationId && base.assistantId == assistantId && !base.isConsultation) base else null
        }
    }
    private val reasoningResumeStore by lazy {
        val file = AtomicFile(File(context.noBackupFilesDir, me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningResumeCheckpointStore.FILE_NAME))
        me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningResumeCheckpointStore(
            read = {
                if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists())
                    file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
                else null
            },
            write = { text ->
                val output = file.startWrite()
                try {
                    output.write(text.toByteArray(Charsets.UTF_8))
                    file.finishWrite(output)
                } catch (failure: Throwable) {
                    file.failWrite(output)
                    throw failure
                }
            },
        )
    }
    private val reasoningOptimizationRunner by lazy {
        me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationRunner(
            context = context,
            generationLoop = generationLoop,
            json = JsonInstant,
            memoryRepo = memoryRepository,
            workspaceRepo = workspaceRepository,
            templateTransformer = templateTransformer,
        )
    }

    fun observeReasoningOptimization(
        conversationId: Uuid,
    ): Flow<me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState> =
        reasoningOptimizationStates.map {
            it[conversationId] ?: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState()
        }

    fun isReasoningOptimizationRunning(conversationId: Uuid): Boolean =
        reasoningOptimizationCoordinator.isActive(conversationId) ||
            reasoningOptimizationStates.value[conversationId]?.isRunning == true

    /**
     * Atomically verifies no reasoning optimization/undo is active and clears prior undo/resume
     * state under [OrbisReasoningOptimizationCoordinator.runIfIdle] so send admission and
     * generation bump can never race a concurrent optimization start.
     * Returns true if idle (and cleared), false if optimization/undo is currently active.
     */
    private fun tryClearReasoningOptimizationOnNewChat(conversationId: Uuid): Boolean {
        val convIdStr = conversationId.toString()
        val clearedGen = reasoningOptimizationCoordinator.runIfIdle(conversationId) {
            val curState = reasoningOptimizationStates.value[conversationId]
            if (curState?.isRunning == true) return@runIfIdle null
            val gen = reasoningResumeStore.bumpGeneration(convIdStr)
            reasoningOptimizationStates.update { map ->
                val cur = map[conversationId] ?: return@update map
                if (cur.isRunning || (cur.lastBatch == null && cur.errorMessage == null && cur.resumeCheckpoint == null && cur.checkpointPersistenceWarning == null && !cur.checkpointReadFailed && !cur.checkpointDiskCleanupFailed)) map
                else map - conversationId
            }
            gen
        } ?: return false
        appScope.launch(Dispatchers.IO) {
            runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, clearedGen) }
        }
        return true
    }

    fun retryRestoreReasoningResumeCheckpoint(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        val snapshot = synchronized(session) {
            if (sessions[conversationId] === session && session.isInitialized) session.state.value else null
        } ?: return
        restoreReasoningResumeCheckpointAsync(snapshot)
    }

    private fun restoreReasoningResumeCheckpointAsync(conversation: Conversation) {
        if (conversation.isConsultation || isReasoningOptimizationRunning(conversation.id)) return
        val convIdStr = conversation.id.toString()
        val gen = reasoningResumeStore.currentGeneration(convIdStr)
        appScope.launch(Dispatchers.IO) {
            if (isReasoningOptimizationRunning(conversation.id)) return@launch
            val lookup = reasoningResumeStore.lookupIfGeneration(
                conversationId = convIdStr,
                expectedGeneration = gen,
                expectedAssistantId = conversation.assistantId.toString(),
            )
            val rawCheckpoint = when (lookup) {
                is me.rerere.rikkahub.data.ai.reasoning.ReasoningCheckpointLookupResult.Found -> lookup.checkpoint
                me.rerere.rikkahub.data.ai.reasoning.ReasoningCheckpointLookupResult.GenerationMismatch -> return@launch
                me.rerere.rikkahub.data.ai.reasoning.ReasoningCheckpointLookupResult.Missing -> {
                    reasoningOptimizationStates.update { map ->
                        me.rerere.rikkahub.data.ai.reasoning.applyColdRestoreCheckpointState(
                            currentMap = map,
                            conversationId = conversation.id,
                            generationMatches = reasoningResumeStore.currentGeneration(convIdStr) == gen,
                            isRunning = isReasoningOptimizationRunning(conversation.id),
                            decision = me.rerere.rikkahub.data.ai.reasoning.ColdRestoreStateDecision.ClearReadFailure,
                        )
                    }
                    return@launch
                }
                me.rerere.rikkahub.data.ai.reasoning.ReasoningCheckpointLookupResult.InvalidOrStale -> {
                    runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, gen) }
                    reasoningOptimizationStates.update { map ->
                        me.rerere.rikkahub.data.ai.reasoning.applyColdRestoreCheckpointState(
                            currentMap = map,
                            conversationId = conversation.id,
                            generationMatches = reasoningResumeStore.currentGeneration(convIdStr) == gen,
                            isRunning = isReasoningOptimizationRunning(conversation.id),
                            decision = me.rerere.rikkahub.data.ai.reasoning.ColdRestoreStateDecision.ClearReadFailure,
                        )
                    }
                    return@launch
                }
                is me.rerere.rikkahub.data.ai.reasoning.ReasoningCheckpointLookupResult.ReadFailed -> {
                    // Never delete the checkpoint file on transient I/O or decode failure; surface
                    // a recoverable warning so retrying or reopening the chat can recover the intact file.
                    reasoningOptimizationStates.update { map ->
                        me.rerere.rikkahub.data.ai.reasoning.applyColdRestoreCheckpointState(
                            currentMap = map,
                            conversationId = conversation.id,
                            generationMatches = reasoningResumeStore.currentGeneration(convIdStr) == gen,
                            isRunning = isReasoningOptimizationRunning(conversation.id),
                            decision = me.rerere.rikkahub.data.ai.reasoning.ColdRestoreStateDecision.MarkReadFailed,
                        )
                    }
                    return@launch
                }
            }
            val currentSettings = settingsStore.settingsFlow.value
            val assistant = currentSettings.assistants.singleOrNull { it.id == conversation.assistantId }
            val activeModelId = assistant?.let {
                currentSettings.findModelById(it.chatModelId ?: currentSettings.chatModelId)?.modelId
            }
            val modelIdMap = currentSettings.providers.flatMap { it.models }.associate { it.id to it.modelId }
            val excludedArchived = if (rawCheckpoint.scope == me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES) {
                emptySet()
            } else {
                reasoningOptimizationRunner.resolveArchivedExcludedMessageIds(conversation)
            }
            val reconciled = me.rerere.rikkahub.data.ai.reasoning.reconcileReasoningResumeCheckpoint(
                checkpoint = rawCheckpoint,
                conversation = conversation,
                activeModelId = activeModelId,
                modelIdLookup = modelIdMap::get,
                excludedMessageIds = excludedArchived,
            )
            if (reconciled == null) {
                runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, gen) }
                reasoningOptimizationStates.update { map ->
                    me.rerere.rikkahub.data.ai.reasoning.applyColdRestoreCheckpointState(
                        currentMap = map,
                        conversationId = conversation.id,
                        generationMatches = reasoningResumeStore.currentGeneration(convIdStr) == gen,
                        isRunning = isReasoningOptimizationRunning(conversation.id),
                        decision = me.rerere.rikkahub.data.ai.reasoning.ColdRestoreStateDecision.ClearReadFailure,
                    )
                }
                return@launch
            }
            if (reconciled != rawCheckpoint) {
                runCatching { reasoningResumeStore.saveIfGeneration(reconciled, gen) }
            }
            reasoningOptimizationStates.update { map ->
                me.rerere.rikkahub.data.ai.reasoning.applyColdRestoreCheckpointState(
                    currentMap = map,
                    conversationId = conversation.id,
                    generationMatches = reasoningResumeStore.currentGeneration(convIdStr) == gen,
                    isRunning = isReasoningOptimizationRunning(conversation.id),
                    decision = me.rerere.rikkahub.data.ai.reasoning.ColdRestoreStateDecision.Restored(reconciled),
                )
            }
        }
    }

    private fun pokeDeferredWakesAfterReasoningOptimization() {
        appScope.launch(Dispatchers.Main.immediate) {
            runCatching { startIndependentEventDispatcher() }
        }
        appScope.launch(Dispatchers.IO) {
            runCatching { nativeSentinels.tick() }
        }
    }

    /** Acknowledge only the exact displayed result, without changing any live or durable hold. */
    fun dismissQueueRecoveryResult(conversationId: Uuid, expected: QueueRecoveryState) {
        queueRecoveries.update { consumeQueueRecoveryNotice(it, conversationId, expected) }
    }

    // These request handles contain private transport identity and MUST remain RAM-only.
    // A durable metadata-only hold below fails closed if the process loses the exact evidence.
    private class EndedGatewayRecovery(
        val session: ConversationSession,
        val assistantId: Uuid,
        val model: Model,
        val provider: ProviderSetting?,
        val requests: List<OrbisGatewayRequest>,
        val reason: OrbisGatewayTerminalReason?,
        val localOnly: Boolean,
        @Volatile var unconfirmed: List<OrbisGatewayRequest> = requests,
        @Volatile var remotelyConfirmed: Boolean = false,
        @Volatile var locallyConfirmed: Boolean = false,
    ) {
        val settled: Boolean get() = remotelyConfirmed || locallyConfirmed
    }
    private val endedGatewayRecoveries = ConcurrentHashMap<Uuid, List<EndedGatewayRecovery>>()
    private fun hasUnsettledEndedGateway(conversationId: Uuid): Boolean =
        endedGatewayRecoveries[conversationId].orEmpty().any { !it.settled }

    private val freshHumanInputGates = ConcurrentHashMap<Uuid, FreshHumanInputGate>()
    private fun freshHumanStatus(session: ConversationSession): FreshHumanRecoveryStatus =
        freshHumanRecoveryStore.status(session.id.toString(), session.state.value.assistantId.toString())

    private fun derivedModelRequestsAllowed(conversation: Conversation): Boolean =
        freshHumanModeAllowsDerivedRequests(freshHumanRecoveryStore.status(
            conversation.id.toString(), conversation.assistantId.toString()))

    private fun threadRecoveryFingerprint(conversationId: Uuid, assistant: Assistant?,
        model: Model?, provider: ProviderSetting?): String? {
        if (assistant == null || model == null || provider == null ||
            !orbisThreadRecoveryCustomizationsSafe(assistant.customHeaders, assistant.customBodies)) return null
        return OrbisGatewayThreadControl.scopeFingerprint(provider, model,
            conversationId.toString(), assistant.id.toString())
    }

    private fun freshHumanScope(session: ConversationSession): FreshHumanInputScope? {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(session.state.value.assistantId) ?: return null
        val model = settings.findModelById(boundaryModelId(assistant, settings.chatModelId)) ?: return null
        fun snapshot(source: Model) = source.copy(providerOverwrite = source.providerOverwrite?.copyProvider(models = emptyList()))
        return FreshHumanInputScope(session.id, snapshot(model),
            settings.providers.map { it.copyProvider(models = it.models.map(::snapshot)) })
    }

    private fun freshHumanPermitted(session: ConversationSession, input: QueuedMessage?): Boolean =
        input != null && freshHumanStatus(session) == FreshHumanRecoveryStatus.ACTIVE &&
            freshHumanScope(session)?.let { scope ->
                freshHumanInputGates[session.id]?.permits(input, session.state.value.assistantId, scope)
            } == true

    private fun gatewaySubmissionBlocked(id: Uuid, input: QueuedMessage? = null): Boolean {
        if (gatewayStopInFlight.contains(id) || queueControls.isResetting(id)) return true
        val session = sessions[id] ?: return false
        if (session.humanContinuation.value != null) return true // Human lane has its own admission.
        // A newly claimed sentinel input has its own request identity. Old remote/tool failure
        // evidence remains intact, but cannot veto every later notification/model attempt.
        if (independentEventPermitted(session, input)) return false
        val status = freshHumanStatus(session)
        // An explicit local detach is not a remote-idle receipt. Old evidence remains, but
        // may no longer veto a NEW human turn, its new approvals, or a newly connected call.
        if (status == FreshHumanRecoveryStatus.DETACHED) return false
        return (session.gatewayRecoveryBlocked || status.requiresFreshPermit()) &&
            !freshHumanPermitted(session, input)
    }

    /** Readiness for a future human action, not a permit for any old/synthetic queued item. */
    private fun freshHumanReady(session: ConversationSession): Boolean =
        !gatewayStopInFlight.contains(session.id) && !queueControls.isResetting(session.id) &&
            freshHumanStatus(session) == FreshHumanRecoveryStatus.ACTIVE &&
            session.isInitialized && !session.generationRecoveryBlocked && !session.hasUnfinishedJobs() &&
            session.submittingMessage == null && !session.manualContextWriteInProgress &&
            session.state.value.currentMessages.none { it.getTools().any { tool -> !tool.isExecuted } }

    /** Called only at an explicit human acceptance boundary, before any suspend/queue wait. */
    private fun issueFreshHumanPermit(session: ConversationSession, messageId: Uuid,
        callId: String? = null, kind: String? = null): FreshHumanInputPermit? {
        if (!freshHumanStatus(session).requiresFreshPermit()) return null
        check(freshHumanReady(session)) { "新消息输入尚未就绪，请等待当前回复结束或再次检查恢复。" }
        val scope = checkNotNull(freshHumanScope(session)) { "当前模型设置不可用，未发送消息。" }
        val gate = freshHumanInputGates.compute(session.id) { _, previous ->
            previous?.takeIf { it.assistantId == session.state.value.assistantId && it.scope == scope }
                ?: FreshHumanInputGate(session.state.value.assistantId, scope)
        }!!
        return gate.issue(messageId, callId, kind)
    }

    private fun prepareExplicitFreshInput(session: ConversationSession) {
        session.messageQueue.prepareExplicitFreshInput()
    }
    private val generationJournal by lazy {
        GenerationCheckpointJournal(AndroidGenerationCheckpointStore.create(context.noBackupFilesDir))
    }
    private val humanContinuationJournal by lazy {
        me.rerere.rikkahub.data.ai.checkpoint.HumanContinuationJournal(
            AndroidGenerationCheckpointStore.createHumanContinuation(context.noBackupFilesDir))
    }
    val voiceCalls = OrbisVoiceCallRepository(context)
    private val consultationStore by lazy { ConsultationRuntimeStore.open(context) }
    private val consultationIngressMutex = Mutex()
    private data class ConsultationActiveJob(val turn: ConsultationConversationTurn, val job: Job)
    private val consultationJobs = ConcurrentHashMap<Uuid, ConsultationActiveJob>()
    private val voiceArchiveJobs = ConcurrentHashMap<String, Job>()
    private val voiceIngressMutex = Mutex()
    private class VoiceReplyBinding(val conversationId: Uuid, val callId: String, val messageId: Uuid,
        val ingressEpoch: Long) {
        @Volatile var cancelled = false
        val stream = me.rerere.rikkahub.data.orbis.voice.VoiceStreamingReplyChannel()
    }
    private val voiceIngressEpochs = ConcurrentHashMap<Uuid, Long>()
    private fun newVoiceReplyBinding(conversationId: Uuid, callId: String) =
        VoiceReplyBinding(conversationId, callId, Uuid.random(), voiceIngressEpochs[conversationId] ?: 0L)
            .also { it.cancelled = queueControls.isResetting(conversationId) }
    private fun voiceBindingCurrent(binding: VoiceReplyBinding): Boolean = !binding.cancelled &&
        binding.ingressEpoch == (voiceIngressEpochs[binding.conversationId] ?: 0L) &&
        !queueControls.isResetting(binding.conversationId)
    private val voiceReplyBindings = ConcurrentHashMap<Deferred<String?>, VoiceReplyBinding>()
    private val voiceReplyStreams = ConcurrentHashMap<Uuid, me.rerere.rikkahub.data.orbis.voice.VoiceStreamingReplyChannel>()
    private val voiceGenerationJobs = ConcurrentHashMap<Uuid, Job>()

    fun voiceReplyStream(reply: Deferred<String?>): me.rerere.rikkahub.data.orbis.voice.VoiceStreamingReplyChannel? =
        voiceReplyBindings[reply]?.stream
    // Bound before capture starts; new speech must not wait on the archive's disk mutex.
    private val liveVoiceContexts = ConcurrentHashMap<String, OrbisVoiceCallRecord>()
    // RAM-only scope for calls created after dismissal (empty means no new call yet).
    // Old calls never inherit it;
    // process restart independently interrupts call runtime rather than restoring capture.
    private val detachedNewCalls = ConcurrentHashMap<Uuid, String>()
    private val voiceRecovery = appScope.launch {
        runCatching {
            if (!me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings.get(context).state.value.autoSummarize) voiceCalls.retainUnarchivedWakes()
            voiceCalls.recoverInterrupted().forEach { record ->
                val id = Uuid.parse(record.conversationId)
                // Read source only: no session initialization, queue, tool, model or journal acknowledgement.
                val stored = conversationRepo.getConversationById(id) ?: return@forEach
                if (stored.assistantId.toString() != record.assistantId) return@forEach
                val recovered = runCatching { withContext(Dispatchers.IO) { generationJournal.recover(stored)?.conversation } }
                    .getOrNull() ?: stored
                voiceCalls.update(record.id) { captureVoiceCallSource(it, recovered, finished = true,
                    capturedAtMs = System.currentTimeMillis(), authoritativeLiveSnapshot = false) }
            }
        }.onFailure { Log.w(TAG, "Voice call recovery failed; original history retained", it) }
    }

    suspend fun prepareVoiceCall(conversationId: Uuid, video: Boolean = false): OrbisVoiceCallRecord {
        voiceRecovery.join()
        initializeConversation(conversationId, selectAssistant = false)
        val c = getConversationFlow(conversationId).value
        boundaryHost.requireInput(c.assistantId.toString(), conversationId.toString())
        val settings = settingsStore.settingsFlow.first()
        val assistant = checkNotNull(settings.getAssistantById(c.assistantId)) { "当前 AI 不存在" }
        val record = voiceCalls.create(OrbisVoiceCallRecord(
            id = Uuid.random().toString(), conversationId = conversationId.toString(),
            assistantId = c.assistantId.toString(), startedAtMs = System.currentTimeMillis(),
            modelId = boundaryModelId(assistant, settings.chatModelId)?.toString(),
            video = video,
        ))
        liveVoiceContexts[record.id] = record
        if ((freshHumanStatus(getOrCreateSession(conversationId)) == FreshHumanRecoveryStatus.DETACHED ||
            detachedNewCalls.containsKey(conversationId)) && !queueControls.isResetting(conversationId)) {
            detachedNewCalls[conversationId] = record.id
        }
        return record
    }

    suspend fun connectVoiceCall(callId: String, connectedAt: Long, freshHumanCall: Boolean = false,
        onPersisted: suspend () -> Unit = {}) {
        val record = voiceCalls.update(callId) { it.copy(status = OrbisVoiceCallStatus.ACTIVE, connectedAtMs = connectedAt) }
        liveVoiceContexts[callId] = record
        // Incoming-call tool execution owns this chat's queue until its result is returned.
        // Acknowledge the durable connected archive BEFORE waiting for the queued begin marker.
        onPersisted()
        // A new call may follow an interrupted text turn. Its begin marker must not wait on
        // that turn's held queue. It is context only, never an extra greeting request.
        val session = getOrCreateSession(Uuid.parse(record.conversationId))
        val begin = OrbisVoiceCallProtocol.begin(callId, video = record.video)
        val continued = synchronized(session) {
            // Incoming calls may still be owned by the live calling tool. Only an explicit
            // outbound human call may detach that producer; answering must return its receipt.
            if (session.humanContinuation.value != null || session.messageQueue.state.value.paused ||
                (freshHumanCall && needsHumanContinuation(session))) {
                startHumanContinuation(session, QueuedMessage(parts = listOf(UIMessagePart.Text(begin)),
                    voiceCallId = callId, voiceCallKind = "begin", answer = false), record)
                true
            } else false
        }
        if (!continued) enqueueCallMessage(session.id, callId, begin, "begin", answer = false).await()
    }

    fun enqueueCallMessage(conversationId: Uuid, callId: String, text: String,
        kind: String = "turn", answer: Boolean = true, messageId: Uuid = Uuid.random(),
        shouldEnqueue: () -> Boolean = { true },
        orbisUserMessageTime: me.rerere.ai.ui.OrbisUserMessageTime? = null,
        freshHumanInputPermit: FreshHumanInputPermit? = null,
        originalAudio: me.rerere.rikkahub.data.orbis.voice.VoiceUtteranceAudio? = null): Deferred<String?> {
        require(kind !in setOf("archive", "restore")) { "归档只能使用独立记录整理入口，不能进入聊天队列。" }
        val session = getOrCreateSession(conversationId)
        val reply = CompletableDeferred<String?>()
        boundaryHost.requireInput(session.state.value.assistantId.toString(), conversationId.toString())
        synchronized(session) {
            if (!shouldEnqueue()) { reply.complete(null); return reply }
            val input = QueuedMessage(id = messageId, parts = listOf(UIMessagePart.Text(text)),
                voiceCallId = callId, voiceCallKind = kind, freshHumanInputPermit = freshHumanInputPermit)
            check(!gatewaySubmissionBlocked(conversationId, input)) { "旧轮仍保留，仅允许恢复后重新说出的新消息。" }
            if (freshHumanInputPermit != null) prepareExplicitFreshInput(session)
            check(!session.messageQueue.state.value.paused) {
                "聊天队列已暂停，通话原文仍保留；恢复队列后可重试。"
            }
            session.messageQueue.enqueue(listOf(UIMessagePart.Text(if (kind == "turn") voiceTurnForModel(callId, text) else text)),
                answer = answer, reply = reply, id = messageId, voiceCallId = callId, voiceCallKind = kind,
                orbisUserMessageTime = if (kind == "turn") orbisUserMessageTime else null,
                freshHumanInputPermit = freshHumanInputPermit,
                audioAnalysisConfig = originalAudio?.config,
                originalVoiceAudio = originalAudio)
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    /** A periodic camera update is not a human utterance; only a scoped marker is durable. */
    fun mayAcceptPeriodicVideoFrame(conversationId: Uuid, callId: String? = null): Boolean {
        val session = sessions[conversationId] ?: return false
        val status = freshHumanStatus(session)
        val scopedCall = detachedNewCalls[conversationId]
        return (status == FreshHumanRecoveryStatus.NONE && (scopedCall == null || callId == scopedCall) ||
            status == FreshHumanRecoveryStatus.DETACHED && callId != null && scopedCall == callId) &&
            !gatewaySubmissionBlocked(conversationId)
    }

    fun enqueueVideoCallFrame(conversationId: Uuid, callId: String, frameId: String): Deferred<String?> {
        require(runCatching { Uuid.parse(frameId) }.isSuccess)
        if (!mayAcceptPeriodicVideoFrame(conversationId, callId)) {
            OrbisVideoCallRuntime.get(context).cameraFailure("旧通话的自动画面未恢复；可以重新说话或发起新通话。")
            return CompletableDeferred<String?>().apply { complete(null) }
        }
        val expectedGeneration = OrbisVideoCallRuntime.get(context).state.value.cameraGeneration
        val binding = newVoiceReplyBinding(conversationId, callId)
        fun current(): Boolean {
            val video = OrbisVideoCallRuntime.get(context)
            val videoState = video.state.value
            return voiceBindingCurrent(binding) && mayAcceptPeriodicVideoFrame(conversationId, callId) &&
                videoState.cameraGeneration == expectedGeneration &&
                videoState.cameraEnabled && videoState.foreground &&
                video.permitsLiveRequest(
                    getConversationFlow(conversationId).value.assistantId.toString(),
                    conversationId.toString(),
                    callId,
                )
        }
        val observer = appScope.async(start = CoroutineStart.LAZY) {
            val queued = voiceIngressMutex.withLock {
                if (!current()) return@async null
                enqueueCallMessage(conversationId, callId,
                    "[视频画面已更新，frame_id=$frameId。这是周期画面，不是人类口述；仅有必要时用短句回应。]",
                    kind = "visual", messageId = binding.messageId, shouldEnqueue = ::current)
            }
            queued.await()
        }
        voiceReplyBindings[observer] = binding
        voiceReplyStreams[binding.messageId] = binding.stream
        observer.invokeOnCompletion {
            voiceReplyBindings.remove(observer, binding)
            voiceReplyStreams.remove(binding.messageId, binding.stream)
            if (it != null) binding.stream.abort() else binding.stream.finish()
        }
        observer.start()
        return observer
    }

    /** Human speech is accepted in memory immediately; archive saving never gates the next turn. */
    fun enqueueVoiceCallUtterance(conversationId: Uuid, callId: String, text: String,
        originalTranscript: String? = null,
        originalAudio: me.rerere.rikkahub.data.orbis.voice.VoiceUtteranceAudio? = null): Deferred<String?> {
        val binding = newVoiceReplyBinding(conversationId, callId)
        val acceptingSession = getOrCreateSession(conversationId)
        binding.cancelled = false // A queue reset is not a lock on a new human utterance.
        val acceptedAt = System.currentTimeMillis()
        val capturedTime = captureHumanMessageTime(getOrCreateSession(conversationId), acceptedAt)
        val record = liveVoiceContexts[callId]
        check(record != null && record.conversationId == conversationId.toString() &&
            record.assistantId == acceptingSession.state.value.assistantId.toString() &&
            record.status == OrbisVoiceCallStatus.ACTIVE) { "通话所属窗口或状态已改变，未发送给其他 AI。" }
        check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
        val scopedAudio = originalAudio?.takeIf { it.callId == callId &&
            it.assistantId == record.assistantId }
        val reply = synchronized(acceptingSession) {
            if (needsHumanContinuation(acceptingSession)) {
                val result = CompletableDeferred<String?>()
                startHumanContinuation(acceptingSession, QueuedMessage(
                    id = binding.messageId, parts = listOf(UIMessagePart.Text(voiceTurnForModel(callId, text))),
                    voiceCallId = callId, voiceCallKind = "turn", reply = result, orbisUserMessageTime = capturedTime,
                    audioAnalysisConfig = scopedAudio?.config, originalVoiceAudio = scopedAudio), record)
                result
            } else enqueueCallMessage(conversationId, callId, text, messageId = binding.messageId,
                orbisUserMessageTime = capturedTime, originalAudio = scopedAudio)
        }
        voiceReplyBindings[reply] = binding
        voiceReplyStreams[binding.messageId] = binding.stream
        reply.invokeOnCompletion {
            voiceReplyBindings.remove(reply, binding)
            voiceReplyStreams.remove(binding.messageId, binding.stream)
            if (it != null) binding.stream.abort() else binding.stream.finish()
        }
        // Archive observer is separate from inference and cancellation; preserve the same ID.
        appScope.launch(Dispatchers.IO) {
            runCatching { voiceCalls.update(callId) { old ->
                if (old.transcript.any { it.messageId == binding.messageId.toString() }) old else
                    old.copy(transcript = old.transcript + OrbisVoiceTranscriptEntry(binding.messageId.toString(),
                        "USER", text, acceptedAt, binding.messageId.toString(), originalTranscript = originalTranscript?.takeIf { it != text }))
            } }
        }
        return reply
    }

    /** Accept the opening durably, then return without waiting for the model or the current tool. */
    suspend fun enqueueIncomingOpening(conversationId: Uuid, callId: String, reason: String): Deferred<String?>? {
        require(reason.length <= 2000) { "来电原因过长。" }
        val conversation = checkNotNull(conversationRepo.getConversationById(conversationId)) { "来电窗口已不存在。" }
        val binding = newVoiceReplyBinding(conversationId, callId)
        val claimed = voiceCalls.claimIncomingOpening(callId, conversationId.toString(),
            conversation.assistantId.toString(), binding.messageId.toString(), reason) ?: return null
        val observer = appScope.async(start = CoroutineStart.LAZY) {
            try {
                val queued = voiceIngressMutex.withLock {
                    if (!voiceBindingCurrent(binding)) {
                        voiceCalls.update(callId) { it.copy(openingStatus = OrbisVoiceOpeningStatus.CANCELLED) }
                        return@async null
                    }
                    val live = checkNotNull(voiceCalls.get(callId))
                    check(live.status == OrbisVoiceCallStatus.ACTIVE && live.openingRequestId == claimed.openingRequestId &&
                        live.assistantId == conversation.assistantId.toString() && live.conversationId == conversationId.toString()) {
                        "这通来电已结束或所属窗口变更，未发送开场。"
                    }
                    enqueueCallMessage(conversationId, callId, incomingVoiceOpeningForModel(callId, reason),
                        kind = "opening", messageId = binding.messageId, shouldEnqueue = { voiceBindingCurrent(binding) })
                }
                val reply = queued.await()
                voiceCalls.update(callId) { old ->
                    if (old.openingStatus in setOf(OrbisVoiceOpeningStatus.CLAIMED, OrbisVoiceOpeningStatus.GENERATING))
                        old.copy(openingStatus = if (reply == null || binding.cancelled) OrbisVoiceOpeningStatus.CANCELLED
                            else OrbisVoiceOpeningStatus.COMPLETED)
                    else old
                }
                reply
            } catch (error: Exception) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    sessions[conversationId]?.messageQueue?.let { queue ->
                        queue.state.value.messages.firstOrNull { it.id == binding.messageId &&
                            it.voiceCallId == callId && it.voiceCallKind == "opening" }?.let { queue.remove(it.id) }
                    }
                    runCatching { voiceCalls.update(callId) { old ->
                        if (old.openingStatus in setOf(OrbisVoiceOpeningStatus.CLAIMED, OrbisVoiceOpeningStatus.GENERATING))
                            old.copy(openingStatus = if (binding.cancelled) OrbisVoiceOpeningStatus.CANCELLED else OrbisVoiceOpeningStatus.UNKNOWN,
                                openingError = "开场请求未完成或结果未确认；不会自动补发。") else old
                    } }
                }
                throw error
            }
        }
        voiceReplyBindings[observer] = binding
        voiceReplyStreams[binding.messageId] = binding.stream
        observer.invokeOnCompletion {
            voiceReplyBindings.remove(observer, binding)
            voiceReplyStreams.remove(binding.messageId, binding.stream)
            if (it != null) binding.stream.abort() else binding.stream.finish()
        }
        observer.start()
        return observer
    }

    /** Never cancel another call, a tool-approval continuation, an archive or ordinary text work. */
    fun cancelVoiceCallReply(conversationId: Uuid, callId: String, reply: Deferred<String?>) {
        val binding = voiceReplyBindings[reply]?.takeIf { it.conversationId == conversationId && it.callId == callId } ?: return
        binding.cancelled = true
        binding.stream.abort()
        val session = sessions[conversationId] ?: return
        synchronized(session) {
            val exactJob = voiceGenerationJobs[binding.messageId]
            if (exactJob != null && session.humanContinuation.value?.job?.value === exactJob) {
                session.humanContinuation.value?.stop()
            } else if (exactJob != null && session.getJob() === exactJob) {
                exactJob.cancel(VoiceBargeInCancellation(binding.messageId, callId))
            } else {
                session.messageQueue.state.value.messages.firstOrNull {
                    it.id == binding.messageId && it.voiceCallId == callId && it.voiceCallKind in setOf("turn", "opening", "visual")
                }?.let { session.messageQueue.remove(it.id) }
            }
        }
    }

    /** Snapshot only: no model call, queue dispatch, recovery mutation or session creation. */
    private fun screenShareChatAdmission(conversationId: Uuid, assistantId: Uuid): ScreenShareChatAdmission {
        val session = sessions[conversationId] ?: return ScreenShareChatAdmission(ready = false)
        return synchronized(session) {
            ScreenShareChatAdmission(
                ready = session.isInitialized && sessions[conversationId] === session,
                ownerMatches = session.state.value.assistantId == assistantId &&
                    settingsStore.settingsFlow.value.assistantId == assistantId,
                busy = session.hasUnfinishedJobs() || session.submittingMessage != null ||
                    gatewayStopInFlight.contains(conversationId) || queueControls.isResetting(conversationId),
                saving = session.manualContextWriteInProgress,
                queuePaused = session.messageQueue.state.value.paused,
                pendingTools = session.state.value.currentMessages.hasUnfinishedVoiceReplyTools(),
                recoveryBlocked = session.generationRecoveryBlocked,
                gatewayBlocked = gatewaySubmissionBlocked(conversationId) && !freshHumanReady(session),
            )
        }
    }

    internal fun screenShareChatBlockReason(conversationId: Uuid, assistantId: Uuid): String? = try {
        screenShareChatAdmission(conversationId, assistantId).blockReason
    } catch (_: Exception) { "unavailable" }

    /** Human tapped the overlay retry. Never uses legacy recovery that dispatches old backlog. */
    internal suspend fun resumeScreenShareNewInput(conversationId: Uuid, assistantId: Uuid): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val before = try { screenShareChatAdmission(conversationId, assistantId) }
                catch (_: Exception) { return@withContext false }
            if (before.blockReason == null) return@withContext true
            if (!before.mayDismissForFreshInput) return@withContext false
            dismissPauseAndContinueFreshInput(conversationId).join()
            screenShareChatBlockReason(conversationId, assistantId) == null
        }

    /** The call UI checks readiness explicitly; this never dispatches or acknowledges old input. */
    suspend fun canResumeVoiceCallReplies(conversationId: Uuid, callId: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val session = sessions[conversationId] ?: return@withContext false
            // Do not wait for a generation's long-held persistence lock just to report "busy".
            if (session.hasUnfinishedJobs() || session.submittingMessage != null ||
                session.manualContextWriteInProgress ||
                gatewaySubmissionBlocked(conversationId) && !freshHumanReady(session)) return@withContext false
            session.orbisPromptEditMutex.withLock {
                try {
                    val record = voiceCalls.get(callId) ?: return@withLock false
                    val resumeSettings = settingsStore.settingsFlow.value
                    val resumeAssistant = resumeSettings.getAssistantById(session.state.value.assistantId)
                    val resumeModel = resumeSettings.findModelById(resumeAssistant?.chatModelId ?: resumeSettings.chatModelId)
                    val resumeProvider = resumeModel?.findProvider(resumeSettings.providers)
                    val hasJournal = withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(conversationId) }
                    synchronized(session) {
                        val liveSettings = settingsStore.settingsFlow.value
                        val liveAssistant = liveSettings.getAssistantById(session.state.value.assistantId)
                        val liveModel = liveSettings.findModelById(liveAssistant?.chatModelId ?: liveSettings.chatModelId)
                        val queue = session.messageQueue.state.value
                        VoiceReplyResumeSnapshot(
                            activeCallMatches = record.status == OrbisVoiceCallStatus.ACTIVE &&
                                record.connectedAtMs != null && record.conversationId == conversationId.toString() &&
                                record.assistantId == session.state.value.assistantId.toString() &&
                                resumeModel != null && record.modelId == resumeModel.id.toString() &&
                                liveModel == resumeModel && liveModel.findProvider(liveSettings.providers) == resumeProvider,
                            sessionReady = sessions[conversationId] === session && session.isInitialized,
                            queuePaused = queue.paused,
                            queuedInputs = queue.messages.count { it.recoveryHeldReason == null },
                            automaticInputs = if (automaticWakeAllowed(session)) session.automaticWakeQueue.pending.size else 0,
                            generating = session.hasUnfinishedJobs() ||
                                gatewaySubmissionBlocked(conversationId) && !freshHumanReady(session),
                            submitting = session.submittingMessage != null,
                            recoveryBlocked = session.generationRecoveryBlocked,
                            manualWrite = session.manualContextWriteInProgress,
                            pendingTool = session.state.value.currentMessages.hasUnfinishedVoiceReplyTools(),
                            checkpointExists = hasJournal,
                        ).ready
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false // A failed read is not evidence that recording may resume.
                }
            }
        }

    suspend fun endVoiceCall(callId: String, end: OrbisVoiceCallEnd) {
        liveVoiceContexts.remove(callId)
        val noOtherLiveCalls = liveVoiceContexts.isEmpty()
        scheduleCallNativeAudioCleanupSweep(deleteAllNow = noOtherLiveCalls)
        val record = voiceCalls.update(callId) { old -> old.copy(
            status = if (end.reason in setOf(OrbisVoiceCallEndReason.USER, OrbisVoiceCallEndReason.AI_END))
                OrbisVoiceCallStatus.ENDED else OrbisVoiceCallStatus.INTERRUPTED,
            endedAtMs = end.endedAtMillis.coerceAtLeast(old.connectedAtMs ?: old.startedAtMs),
            durationMs = end.durationMillis?.takeIf { old.connectedAtMs != null },
            endReason = end.reason.name, endReasonText = end.endReasonText, endError = end.error,
        ) }
        if (record.connectedAtMs == null) {
            voiceCalls.update(callId) { it.copy(archiveStatus = OrbisVoiceArchiveStatus.FAILED,
                archiveError = "通话未接通，没有请求 AI 生成摘要。") }
            return
        }
        voiceIngressMutex.withLock { launchVoiceSummaryWake(record.id, explicitRetry = false) }
    }

    /** Human recovery is a direct model request, independent of the original chat's queue. */
    fun retryVoiceCallArchive(callId: String) {
        synchronized(voiceArchiveJobs) {
            voiceArchiveJobs.remove(callId)?.cancel() // Do not wait for a stuck older task.
            val job = appScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val record = checkNotNull(voiceCalls.get(callId))
                    val id = Uuid.parse(record.conversationId)
                    val saved = try { sessions[id]?.displayedSnapshot() ?: conversationRepo.getConversationById(id) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                    if (saved != null && saved.assistantId.toString() == record.assistantId) {
                        // Include already-visible replies when available; the separate saved transcript
                        // still works if the window was removed or a historical node cannot be read.
                        try { voiceCalls.update(callId) { captureVoiceCallSource(it, saved, true, System.currentTimeMillis()) } }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { }
                    }
                    me.rerere.rikkahub.data.orbis.voice.restoreVoiceArchiveDirectly(voiceCalls, callId,
                        settingsStore.settingsFlow.value, System.currentTimeMillis()) { request ->
                        providerManager.getProviderByType(request.provider).generateText(request.provider,
                            request.messages, request.params).message.toText()
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { addError(error, title = "手动总结未完成") }
            }
            voiceArchiveJobs[callId] = job
            job.start()
        }
    }

    internal suspend fun tabletopWindowExists(id: Uuid) = conversationRepo.existsConversationById(id)

    internal suspend fun readConversationForArchive(conversationId: Uuid): Conversation? =
        sessions[conversationId]?.displayedSnapshot() ?: conversationRepo.getConversationById(conversationId)

    /** One independent read-only summary request for recovering a stuck ended tabletop archive. */
    internal suspend fun generateTabletopRecoverySummary(assistantId: String, transcript: String, game: String): String {
        val request = me.rerere.rikkahub.data.orbis.tabletop.prepareTabletopRecoverySummaryRequest(
            assistantId = assistantId,
            transcript = transcript,
            game = game,
            settings = settingsStore.settingsFlow.value,
            discoverDirectory = { openAiProvider ->
                me.rerere.rikkahub.data.orbis.tabletop.readTabletopRecoveryModelDirectory(httpClient, openAiProvider)
            },
        )
        val result = providerManager.getProviderByType(request.provider).generateText(
            providerSetting = request.provider,
            messages = request.messages,
            params = request.params,
        )
        return result.message.toText().trim()
    }

    private fun notifyTabletopEventSettled(event: OrbisInboxEvent) {
        if ((me.rerere.rikkahub.data.orbis.isTabletopEventSource(event.source) ||
                me.rerere.rikkahub.data.orbis.isEncounterEventSource(event.source)) &&
            ":ended:" in event.eventId
        ) {
            me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost.get(context).onEventCompleted(this, event)
        }
    }

    private val microphoneWakeBatchMutex = Mutex()

    /** All microphone turns in a window share a durable record until a manual message arrives. */
    suspend fun acceptMicrophoneWake(binding: me.rerere.rikkahub.data.orbis.wake.VoiceWakeBinding,
        text: String, locked: Boolean, originalTranscript: String? = null): Pair<OrbisVoiceCallRecord, OrbisInboxEvent> =
        microphoneWakeBatchMutex.withLock {
        voiceRecovery.join()
        require(text.isNotBlank() && text.length <= 8000 && (originalTranscript?.length ?: 0) <= 8000)
        check(me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings.get(context).state.value.bindings.contains(binding))
        val target = checkNotNull(conversationRepo.getConversationById(Uuid.parse(binding.conversationId)))
        check(target.assistantId.toString() == binding.assistantId && !target.isConsultation)
        val now = System.currentTimeMillis()
        val eventId = Uuid.random().toString()
        val entry = OrbisVoiceTranscriptEntry(Uuid.random().toString(), "USER", text, now,
            originalTranscript = originalTranscript?.takeIf { it != text })
        val turn = me.rerere.rikkahub.data.orbis.voice.OrbisWakeTurn(eventId, binding.phrase, locked, entry.id)
        val previous = voiceCalls.openWakeBatches(binding.conversationId, binding.assistantId).firstOrNull()
        val record = if (previous == null) voiceCalls.create(OrbisVoiceCallRecord(id = Uuid.random().toString(),
            conversationId = binding.conversationId, assistantId = binding.assistantId, startedAtMs = now,
            connectedAtMs = now, status = OrbisVoiceCallStatus.ACTIVE, wakePhrase = binding.phrase,
            wakeLocked = locked, wakeEventId = eventId, wakeUntilManualMessage = true, wakeTurns = listOf(turn),
            wakeAutoSummarize = me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings.get(context).state.value.autoSummarize,
            transcript = listOf(entry))) else voiceCalls.update(previous.id) {
                check(it.wakeBoundaryMessageId == null && it.archiveStatus != OrbisVoiceArchiveStatus.READY)
                it.copy(transcript = it.transcript + entry, wakeTurns = it.wakeTurns + turn)
            }
        val source = "voice_wake.${record.id}"
        try {
            VoiceWakeRuntime.get(context).claim(record)
            bindOrbisEvents(setOf(source), OrbisEventBinding(record.assistantId, record.conversationId))
            val receipt = acceptOrbisEvent(OrbisIncomingEvent(eventId, source,
                me.rerere.rikkahub.data.orbis.wake.voiceWakePrompt(record), occurred_at = now)).first
            record to receipt
        } catch (failure: Exception) {
            withContext(kotlinx.coroutines.NonCancellable) {
                VoiceWakeRuntime.get(context).release(record.id)
            }
            throw failure
        }
    }

    suspend fun setMicrophoneWakeSummaryEnabled(enabled: Boolean) = microphoneWakeBatchMutex.withLock {
        val store = me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings.get(context)
        withContext(Dispatchers.IO) { store.save(store.state.value.copy(autoSummarize = enabled)) }
        if (!enabled) {
            val retained = voiceCalls.retainUnarchivedWakes()
            synchronized(voiceArchiveJobs) { retained.forEach { voiceArchiveJobs[it]?.cancel() } }
        }
    }

    suspend fun finishMicrophoneWake(id: String, success: Boolean) = microphoneWakeBatchMutex.withLock {
        val before = checkNotNull(voiceCalls.get(id))
        check(before.wakePhrase != null)
        val saved = checkNotNull(conversationRepo.getConversationById(Uuid.parse(before.conversationId)))
        voiceCalls.update(id) { current ->
            val now = System.currentTimeMillis()
            val captured = captureVoiceCallSource(current, saved, true, now)
            if (current.wakeUntilManualMessage) captured.copy(wakeLastFinishedAtMs = now)
            else captured.copy(status = if (success) OrbisVoiceCallStatus.ENDED else OrbisVoiceCallStatus.INTERRUPTED,
                endedAtMs = current.endedAtMs ?: now, durationMs = current.durationMs ?: (now - current.startedAtMs).coerceAtLeast(0))
        }
        // No per-utterance summary, original-window sentinel or model request here.
    }

    /** Called only after a real manual input was durably saved; excludes ASR calls and all sentinels. */
    private suspend fun closeMicrophoneWakeBatches(conversation: Conversation, manual: UIMessage) {
        if (!me.rerere.rikkahub.data.orbis.wake.isManualWakeBoundary(manual)) return
        val closed = microphoneWakeBatchMutex.withLock {
            me.rerere.rikkahub.data.orbis.wake.closeSavedVoiceWakeBatches(voiceCalls, conversation, manual,
                me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings.get(context).state.value.autoSummarize,
                System.currentTimeMillis())
        }
        closed.forEach { launchVoiceSummaryWake(it.id, explicitRetry = false) }
    }

    private suspend fun microphoneWakeEventRecord(event: OrbisInboxEvent): OrbisVoiceCallRecord? {
        if (!me.rerere.rikkahub.data.orbis.isVoiceWakeEventSource(event.source)) return null
        return checkNotNull(voiceCalls.get(event.source.removePrefix("voice_wake."))).also {
            check(it.wakePhrase != null && (it.wakeTurns.lastOrNull()?.eventId ?: it.wakeEventId) == event.eventId && it.assistantId == event.assistantId &&
                it.conversationId == event.conversationId && VoiceWakeRuntime.get(context).owns(it.id)) { "voice_wake_not_active" }
        }
    }

    private suspend fun voiceSummaryEventRecord(event: OrbisInboxEvent): OrbisVoiceCallRecord? {
        if (!me.rerere.rikkahub.data.orbis.isVoiceArchiveEventSource(event.source)) return null
        val record = checkNotNull(voiceCalls.get(event.source.removePrefix("voice_archive.")))
        check(record.wakePhrase == null && record.summaryWakeId == event.eventId && record.assistantId == event.assistantId &&
            record.conversationId == event.conversationId && record.connectedAtMs != null &&
            record.status in setOf(OrbisVoiceCallStatus.ENDED, OrbisVoiceCallStatus.INTERRUPTED) &&
            record.archiveStatus != OrbisVoiceArchiveStatus.READY) { "voice_summary_wake_changed" }
        return record
    }

    private fun launchVoiceSummaryWake(callId: String, explicitRetry: Boolean) {
        synchronized(voiceArchiveJobs) {
            if (voiceArchiveJobs[callId]?.isCompleted == false) return
            val job = appScope.launch(start = CoroutineStart.LAZY) {
                var preparing: OrbisVoiceCallRecord? = null
                try {
                    voiceRecovery.join()
                    var record = checkNotNull(voiceCalls.get(callId))
                    if (record.wakePhrase != null && (!record.wakeAutoSummarize ||
                        !me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings.get(context).state.value.autoSummarize)) return@launch
                    if (record.archiveStatus == OrbisVoiceArchiveStatus.READY) {
                        if (!explicitRetry) return@launch
                        val id = Uuid.parse(record.conversationId)
                        while (sessions[id]?.let { it.hasUnfinishedJobs() || it.humanContinuation.value != null ||
                                it.submittingMessage != null || it.manualContextWriteInProgress } == true) delay(250)
                        val saved = checkNotNull(conversationRepo.getConversationById(id))
                        // Repair only proven late source. A still-complete old summary remains immutable.
                        record = voiceCalls.update(callId) { captureVoiceCallSource(it, saved, finished = true,
                            capturedAtMs = System.currentTimeMillis()) }
                        if (record.archiveStatus == OrbisVoiceArchiveStatus.READY) return@launch
                    }
                    preparing = record
                    if (record.wakePhrase != null) {
                        if (record.awaitingManualWakeMessage) return@launch
                        if (!explicitRetry && record.archiveRequestCount > 0) return@launch
                        val saved = checkNotNull(conversationRepo.getConversationById(Uuid.parse(record.conversationId)))
                        archiveVoiceCallWithConfiguredFallback(record, saved)
                        return@launch
                    }
                    val source = "voice_archive.$callId"
                    val previous = orbisEvents.inbox.state.value.events.firstOrNull {
                        it.source == source && it.eventId == record.summaryWakeId }
                    if (record.summaryWakeId != null && (!explicitRetry || previous?.state in
                            setOf("accepted", "queued", "displayed", "generating", "pending_tool"))) return@launch
                    val saved = checkNotNull(conversationRepo.getConversationById(Uuid.parse(record.conversationId)))
                    val captured = voiceCalls.update(callId) { captureVoiceCallSource(it, saved,
                        finished = true, capturedAtMs = System.currentTimeMillis(), authoritativeLiveSnapshot = false)
                        .copy(summaryWakeId = Uuid.random().toString(), archiveStatus = OrbisVoiceArchiveStatus.PENDING,
                            archiveError = null, archiveFailureCode = null) }
                    if (captured.archiveStatus == OrbisVoiceArchiveStatus.NOT_NEEDED) return@launch
                    bindOrbisEvents(setOf(source), OrbisEventBinding(captured.assistantId, captured.conversationId))
                    acceptOrbisEvent(OrbisIncomingEvent(event_id = checkNotNull(captured.summaryWakeId), source = source,
                        text = voiceArchiveRequest(captured, OrbisVoiceArchiveAuthor.ASSISTANT),
                        occurred_at = captured.endedAtMs))
                } catch (e: Exception) {
                    preparing?.let { recordVoiceArchivePreparationFailure(it,
                        if (e is CancellationException) "archive_interrupted" else "archive_preparation_failed") }
                    if (e is CancellationException) throw e
                }
            }
            voiceArchiveJobs[callId] = job
            job.start()
        }
    }

    /** A preparation failure cannot overwrite a tool-submitted summary or someone else's attempt. */
    private suspend fun recordVoiceArchivePreparationFailure(record: OrbisVoiceCallRecord, code: String) {
        withContext(kotlinx.coroutines.NonCancellable) {
            runCatching { voiceCalls.update(record.id) { live ->
                if (live.wakePhrase != null && !live.wakeAutoSummarize || live.archiveStatus in setOf(OrbisVoiceArchiveStatus.READY, OrbisVoiceArchiveStatus.GENERATING) ||
                    live.archiveAttemptId != record.archiveAttemptId ||
                    live.archiveRequestCount != record.archiveRequestCount) live
                else live.copy(archiveStatus = OrbisVoiceArchiveStatus.FAILED,
                    archiveFailureCode = code, archiveError = voiceArchiveFailureMessage(code))
            } }
        }
    }

    private suspend fun archiveVoiceCallWithConfiguredFallback(record: OrbisVoiceCallRecord, savedConversation: Conversation) {
        if (record.archiveStatus in setOf(OrbisVoiceArchiveStatus.READY, OrbisVoiceArchiveStatus.NOT_NEEDED)) return
        var activeAttempt: VoiceArchiveAttempt? = null
        try {
            val archiveSettings = settingsStore.settingsFlow.first { !it.init }
            suspend fun validateDispatch(attempt: VoiceArchiveAttempt) {
                try {
                    if (record.wakePhrase != null && (!me.rerere.rikkahub.data.orbis.wake.VoiceWakeSettings.get(context).state.value.autoSummarize ||
                        voiceCalls.get(record.id)?.wakeAutoSummarize != true)) throw VoiceArchiveFailure("archive_configuration_changed")
                    val liveConversation = conversationRepo.getConversationById(savedConversation.id)
                    if (liveConversation?.assistantId?.toString() != record.assistantId)
                        throw VoiceArchiveFailure("archive_configuration_changed")
                    requireVoiceArchiveDispatchStillAllowed(record, savedConversation, archiveSettings,
                        settingsStore.settingsFlow.first { !it.init }, attempt)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // An unreadable local permission/owner state is not an upstream model failure.
                    throw VoiceArchiveFailure("archive_configuration_changed")
                }
            }
            val result = runVoiceArchiveSequence(record, savedConversation,
                archiveSettings,
                beforeRequest = { attempt ->
                    // Revoking/changing the fallback while the assistant is working takes effect now.
                    validateDispatch(attempt)
                    // Assign before the durable claim: a write whose read-back fails is still invalidated.
                    activeAttempt = attempt
                    voiceCalls.claimArchiveAttempt(record.id, record.assistantId, attempt.sourceDigest,
                        attempt.attemptId, attempt.author, attempt.modelId.toString(), attempt.supersedesAttemptId)
                        ?: throw VoiceArchiveFailure("archive_source_changed")
                },
                onAttemptFailed = { attempt, code ->
                    val failed = voiceCalls.failArchiveAttempt(record.id, record.assistantId,
                        attempt.sourceDigest, attempt.attemptId, code)
                        ?: throw VoiceArchiveFailure("archive_source_changed")
                    if (failed.archiveFailureCode == "archive_source_changed")
                        throw VoiceArchiveFailure("archive_source_changed")
                    // No fallback is dispatched until the old attempt is durably invalidated.
                },
                request = { request ->
                    // Claim/persistence can suspend; recheck authorization at the network boundary.
                    validateDispatch(checkNotNull(activeAttempt))
                    providerManager.getProviderByType(request.provider, boundaryHost.requestContext(record.assistantId, record.conversationId).check).streamText(
                        providerSetting = request.provider, messages = request.messages, params = request.params)
                }, includeOriginalAssistant = false)
            suspend fun publishSummary() {
                validateDispatch(result.attempt)
                voiceCalls.completeArchiveAttempt(record.id, record.assistantId, result.attempt.sourceDigest,
                    result.attempt.attemptId, result.archive)
                    ?: throw VoiceArchiveFailure("archive_source_changed")
            }
            if (record.isVoiceWake) microphoneWakeBatchMutex.withLock { publishSummary() } else publishSummary()
        } catch (e: Exception) {
            val code = (e as? VoiceArchiveFailure)?.safeCode ?: if (e is CancellationException)
                "archive_interrupted" else "archive_persistence_failed"
            val attempt = activeAttempt
            if (attempt == null) recordVoiceArchivePreparationFailure(record, code)
            else withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { voiceCalls.failArchiveAttempt(record.id, record.assistantId,
                    attempt.sourceDigest, attempt.attemptId, code) }
            }
            throw e
        }
        // The chat list folds by call ownership and reads this archive directly. Summary success
        // must not remove raw nodes, rewrite model history, resume a queue or depend on a page commit.
    }

    private suspend fun snapshotVoiceCall(callId: String, conversationId: Uuid,
        finished: Boolean = true): OrbisVoiceCallRecord {
        val conversation = getConversationFlow(conversationId).value
        return voiceCalls.update(callId) { captureVoiceCallSource(it, conversation, finished, System.currentTimeMillis()) }
    }

    private suspend fun collapseArchivedVoiceCall(record: OrbisVoiceCallRecord, session: ConversationSession) {
        check(record.conversationId == session.id.toString() &&
            record.assistantId == session.state.value.assistantId.toString()) {
            "通话所属 AI 已变更，原文与摘要留在原记录库，未修改其他 AI 的聊天。"
        }
        val nodes = JsonInstant.decodeFromString<List<MessageNode>>(checkNotNull(record.sourceNodesJson))
        val summary = UIMessage.assistant(OrbisVoiceCallProtocol.summary(record)).copy(
            orbisVoiceCallId = record.id, orbisVoiceCallKind = "summary",
        )
        withContext(kotlinx.coroutines.NonCancellable) {
            val next = conversationRepo.commitVoiceCallArchive(session.state.value, record.id, nodes, summary)
            session.state.value = next
            session.isInitialized = true
            mergeRollbackStore.invalidateIfChanged(next)
            voiceCalls.update(record.id) { it.copy(chatCommitted = true, archiveError = null) }
        }
    }

    val orbisEvents = OrbisEventStore(context)
    val externalChat by lazy {
        me.rerere.rikkahub.data.orbis.external.ExternalChatHost(context, orbisEvents.inbox, appScope,
            filesManager, conversationRepo,
            bind = { source, binding -> bindOrbisEvents(setOf(source), binding) },
            accept = { acceptOrbisEvent(it) },
            messages = { id ->
                val uuid = Uuid.parse(id)
                sessions[uuid]?.takeIf { it.isInitialized }?.displayedSnapshot()?.currentMessages
                    ?: conversationRepo.getConversationById(uuid)?.currentMessages.orEmpty()
            })
    }
    private val nativeSentinels by lazy {
        me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels.open(context).also { host ->
            orbisEvents.inbox.addStatusListener { event -> host.finalizeAutoCleanForEvent(event) }
            val activeIds = orbisEvents.inbox.state.value.events
                .filter { me.rerere.rikkahub.data.orbis.isNativeSentinelSource(it.source) &&
                    it.state in setOf("accepted", "queued", "generating", "pending_tool") }
                .map { it.eventId }
                .toSet()
            runCatching { host.rules.pruneCompletedAutoClean(activeIds) }
        }
    }
    private val mergeRollbackStore by lazy { me.rerere.rikkahub.data.orbis.OrbisConversationMergeStore.open(context) }
    val mergeRollbackSummaries: StateFlow<Map<String, me.rerere.rikkahub.data.orbis.ConversationMergeRollbackSummary>>
        get() = mergeRollbackStore.summaries

    suspend fun acceptOrbisTouch(eventId: String, occurredAtMs: Long) = nativeSentinels.acceptTouch(eventId, occurredAtMs)
    fun orbisTouchReceipt(eventId: String) = nativeSentinels.touchReceipt(eventId)
    fun latestOrbisTouchReceipt() = nativeSentinels.latestTouchReceipt()
    fun orbisTouchStatus(): Pair<Boolean, Int> = nativeSentinels.rules.refresh().let { state ->
        state.enabled to state.rules.count { it.enabled && it.type == me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelType.TOUCH }
    }
    private val orbisEventDispatchMutex = Mutex()
    private val orbisEventsAtStartup = orbisEvents.inbox.state.value.events.toList()
    private var independentEventDispatcher: Job? = null

    private fun independentEventPermitted(session: ConversationSession, input: QueuedMessage?): Boolean {
        val event = input?.orbisEventId?.let(orbisEvents.inbox::get) ?: return false
        return permitsIndependentEvent(event, input.id.toString(), session.id.toString(),
            session.state.value.assistantId.toString(), orbisEvents.inbox.targetStillMatches(event),
            nativeSentinels.mayDeliver(event))
    }

    /** Human approval may continue only this new event's tool, never an old failed turn. */
    private fun independentEventApprovalInput(session: ConversationSession, toolCallId: String): QueuedMessage? {
        val messages = session.state.value.currentMessages
        val userIndex = messages.indexOfLast { it.role == MessageRole.USER }
        val user = messages.getOrNull(userIndex) ?: return null
        val event = user.orbisEvent?.recordId?.let(orbisEvents.inbox::get) ?: return null
        if (!event.independentDelivery || event.state != "pending_tool" ||
            messages.drop(userIndex + 1).none { it.getTools().any { tool -> tool.toolCallId == toolCallId && tool.isPending } }) return null
        return QueuedMessage(id = user.id, parts = user.parts, orbisEventId = event.id,
            acknowledgeSafetyHold = false).takeIf { independentEventPermitted(session, it) }
    }

    /** Only local serialization waits. No old human pause, gateway hold or recovery button is
     * a prerequisite. Different conversations progress independently; a failed claim is not retried.
     */
    private fun startIndependentEventDispatcher() {
        if (independentEventDispatcher?.isActive == true) return
        independentEventDispatcher = appScope.launch(Dispatchers.Main.immediate) {
            while (true) {
                val pending = orbisEvents.inbox.state.value.events.filter {
                    it.independentDelivery && !it.attemptStarted && it.state == "accepted"
                }
                if (pending.isEmpty()) break
                for (event in pending) {
                    try { orbisEventDispatchMutex.withLock { queueOrbisEvent(event) } }
                    catch (cancel: CancellationException) { throw cancel }
                    catch (_: Exception) {
                        // The accepted notification stays visible, even if this single model
                        // preflight fails. A failure receipt never gates other event identities.
                        withContext(Dispatchers.IO) {
                            orbisEvents.inbox.mark(event.id, "failed", "wake_preflight_failed")
                        }
                    }
                }
                delay(1_000)
            }
        }
    }
    private val queuePauseStore by lazy { openPauseStore(OrbisQueuePauseStore.FILE_NAME) }
    // Separate hard holds: an ordinary human stop / provider failure must not disable future wakes.
    private val automaticWakeHoldStore by lazy { openPauseStore("orbis-automatic-wake-holds-v1.json") }
    // A failed future-only acknowledgement must stay closed across partial writes and restarts.
    private val futureAutomaticWakeRecoveryGuard by lazy { openPauseStore("orbis-future-wake-recovery-v1.json") }
    private val gatewayRecoveryHoldStore by lazy { openPauseStore("orbis-gateway-recovery-holds-v1.json") }
    private val freshHumanRecoveryStorage by lazy { openPauseStore(FreshHumanInputRecoveryStore.FILE_NAME) }
    private val freshHumanRecoveryStore by lazy { FreshHumanInputRecoveryStore(freshHumanRecoveryStorage) }
    private val gatewayRecoveryScopeStore by lazy { GatewayRecoveryScopeStore(openPauseStore(GatewayRecoveryScopeStore.FILE_NAME)) }
    // PAUSED here means "legacy migration complete", never a live dispatch/pause decision.
    // Separate from active holds so a durable human ACK cannot be undone by old host markers.
    private val automaticWakeMigrationStore by lazy { openPauseStore("orbis-automatic-wake-legacy-migrations-v1.json") }
    private fun openPauseStore(name: String): OrbisQueuePauseStore {
        val file = AtomicFile(File(context.noBackupFilesDir, name))
        return OrbisQueuePauseStore(
            read = {
                if (file.baseFile.exists() || File(file.baseFile.path + ".bak").exists())
                    file.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
                else null
            },
            write = { text ->
                val output = file.startWrite()
                try {
                    output.write(text.toByteArray(Charsets.UTF_8))
                    file.finishWrite(output)
                } catch (failure: Throwable) {
                    file.failWrite(output)
                    throw failure
                }
            },
        )
    }
    @Volatile private var queuePauseRecoveryReady = false

    private fun automaticWakeRestriction(session: ConversationSession): String? {
        if (session.humanContinuation.value != null) return "human_continuation_old_turn_held"
        val id = session.id.toString()
        return AutomaticWakeReadiness(
            resetting = queueControls.isResetting(session.id) || gatewayStopInFlight.contains(session.id),
            localRecoveryBlocked = session.generationRecoveryBlocked,
            gatewayRecoveryBlocked = session.gatewayRecoveryBlocked,
            freshStatus = freshHumanStatus(session),
            pauseStorageReady = ensureQueuePauseRecovery(),
            queueStatus = queuePauseStore.status(id),
            recoveryGuard = futureAutomaticWakeRecoveryGuard.status(id),
            automaticHold = automaticWakeHoldStore.status(id),
            automaticHoldReason = runCatching { automaticWakeHoldStore.pauseReason(id) }.getOrNull(),
        ).restriction()
    }

    private fun automaticWakeAllowed(session: ConversationSession): Boolean = automaticWakeRestriction(session) == null

    /** Body drives follow the same current snapshot as a fresh human message. Reading it
     * never initializes/resumes the held old writer or clears any recovery receipt. */
    suspend fun bodyDriveDecisionConversation(conversationId: Uuid, assistantId: Uuid): Conversation? {
        val session = sessions[conversationId]
        val snapshot = if (session != null) {
            if (!session.isInitialized) return null
            session.displayedSnapshot()
        } else conversationRepo.getConversationById(conversationId)
        return snapshot?.takeIf { it.id == conversationId && it.assistantId == assistantId && !it.isConsultation }
    }

    fun mayRunBodyDriveDecision(
        conversationId: Uuid,
        assistantId: Uuid,
        snapshot: Conversation,
        ignoreReasoningOptimization: Boolean = false,
    ): Boolean {
        val reasoningBusy = !ignoreReasoningOptimization && isReasoningOptimizationRunning(conversationId)
        if (reasoningBusy ||
            snapshot.id != conversationId || snapshot.assistantId != assistantId || snapshot.isConsultation ||
            settingsStore.settingsFlow.value.init || settingsStore.settingsFlow.value.getAssistantById(assistantId) == null ||
            queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId) ||
            snapshot.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted || tool.isPending } }) return false
        val session = sessions[conversationId]
            ?: return sessions[conversationId] == null
        return synchronized(session) {
            if ((!ignoreReasoningOptimization && isReasoningOptimizationRunning(conversationId)) ||
                sessions[conversationId] !== session || !session.isInitialized ||
                session.displayedSnapshot() != snapshot || session.manualContextWriteInProgress ||
                queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId)) false
            else session.humanContinuation.value?.communityIdleAndSaved()
                // Fresh independent work must not inherit an old reply's pause, including
                // after an idle continuation has handed its saved history back to the page.
                ?: (!session.hasUnfinishedJobs() && session.submittingMessage == null &&
                    session.processingStatus.value == null)
        }
    }

    /**
     * Atomically verifies non-reasoning body-drive readiness AND live invariant digest inside a
     * single `synchronized(session)` block so rapid consecutive historical reasoning commits can
     * never race between reading `displayedSnapshot()` and validating admission.
     * Returns the verified live snapshot, or `null` if any real protection or non-reasoning edit exists.
     */
    internal fun mayRunBodyDriveDecisionIgnoringReasoningDiff(
        conversationId: Uuid,
        assistantId: Uuid,
        expectedInvariantDigest: String,
    ): Conversation? {
        if (settingsStore.settingsFlow.value.init ||
            settingsStore.settingsFlow.value.getAssistantById(assistantId) == null ||
            queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId)
        ) return null
        val session = sessions[conversationId] ?: return null
        return synchronized(session) {
            if (sessions[conversationId] !== session || !session.isInitialized ||
                session.manualContextWriteInProgress ||
                queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId)
            ) return@synchronized null
            val idle = session.humanContinuation.value?.communityIdleAndSaved()
                ?: (!session.hasUnfinishedJobs() && session.submittingMessage == null &&
                    session.processingStatus.value == null)
            if (!idle) return@synchronized null
            val displayed = session.displayedSnapshot()
            if (displayed.id != conversationId || displayed.assistantId != assistantId || displayed.isConsultation ||
                displayed.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted || tool.isPending } }
            ) return@synchronized null
            if (me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(displayed) != expectedInvariantDigest) {
                return@synchronized null
            }
            displayed
        }
    }

    /** Read-only admission for an opted-in background decision. Never initializes or resumes a chat. */
    fun mayRunProactiveDecision(
        conversationId: Uuid,
        assistantId: Uuid,
        persistedSnapshot: Conversation? = null,
        ignoreReasoningOptimization: Boolean = false,
    ): Boolean = try {
        val session = sessions[conversationId]
        val snapshot = session?.state?.value ?: persistedSnapshot
        val reasoningBusy = !ignoreReasoningOptimization && isReasoningOptimizationRunning(conversationId)
        if (reasoningBusy ||
            !queuePauseRecoveryReady || snapshot == null || snapshot.id != conversationId || snapshot.assistantId != assistantId ||
            snapshot.isConsultation || session?.isInitialized == false ||
            settingsStore.settingsFlow.value.getAssistantById(assistantId) == null || generationJournal.hasCheckpoint(conversationId)) false
        else if (session == null) {
            // Scheduler supplied a read-only repository snapshot. Idle chats need not stay in RAM.
            val id = conversationId.toString()
            sessions[conversationId] == null &&
                queuePauseStore.status(id) == QueuePauseStatus.UNPAUSED &&
                gatewayRecoveryHoldStore.status(id) == QueuePauseStatus.UNPAUSED &&
                gatewayRecoveryScopeStore.hasUnresolvedScope(id) == false &&
                endedGatewayRecoveries[conversationId].orEmpty().all { it.settled } &&
                AutomaticWakeReadiness(
                    resetting = queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId),
                    freshStatus = freshHumanRecoveryStore.status(id, assistantId.toString()),
                    pauseStorageReady = queuePauseRecoveryReady,
                    queueStatus = queuePauseStore.status(id),
                    recoveryGuard = futureAutomaticWakeRecoveryGuard.status(id),
                    automaticHold = automaticWakeHoldStore.status(id),
                    automaticHoldReason = automaticWakeHoldStore.pauseReason(id),
                ).restriction() == null &&
                snapshot.currentMessages.none { it.getTools().any { tool -> !tool.isExecuted } }
        } else synchronized(session) {
            val id = conversationId.toString()
            sessions[conversationId] === session && session.state.value.assistantId == assistantId &&
                !session.messageQueue.state.value.paused &&
                queuePauseStore.status(id) == QueuePauseStatus.UNPAUSED &&
                session.messageQueue.state.value.messages.isEmpty() &&
                session.automaticWakeQueue.pending.isEmpty() &&
                gatewayRecoveryHoldStore.status(id) == QueuePauseStatus.UNPAUSED &&
                gatewayRecoveryScopeStore.hasUnresolvedScope(id) == false &&
                endedGatewayRecoveries[conversationId].orEmpty().all { it.settled } &&
                automaticWakeAdmissionReason(
                    restriction = AutomaticWakeReadiness(
                        resetting = queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId),
                        localRecoveryBlocked = session.generationRecoveryBlocked,
                        gatewayRecoveryBlocked = session.gatewayRecoveryBlocked,
                        freshStatus = freshHumanStatus(session),
                        pauseStorageReady = queuePauseRecoveryReady,
                        queueStatus = queuePauseStore.status(id),
                        recoveryGuard = futureAutomaticWakeRecoveryGuard.status(id),
                        automaticHold = automaticWakeHoldStore.status(id),
                        automaticHoldReason = automaticWakeHoldStore.pauseReason(id),
                    ).restriction(),
                    busy = session.hasUnfinishedJobs() || session.submittingMessage != null ||
                        session.processingStatus.value != null || reasoningBusy,
                    saving = session.manualContextWriteInProgress,
                    pendingApproval = session.state.value.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } },
                    readyHumanInput = false,
                ) == null
        }
    } catch (_: Exception) { false }

    /**
     * Strict read-only admission for a NEW refusable-sentinel judgment (agreement / screen_unlock).
     * Never writes to disk (never calls [ensureQueuePauseRecovery]), never clears holds, and never
     * replays prior turns. Fails closed on storage uncertainty, mixed/manual/in-memory pauses,
     * multi-target gateway conflicts, unconfirmed gateways, automatic holds, DETACHED/ACTIVE/owner
     * restrictions, pending tools, checkpoints, and original-session live state even when a
     * continuation lane appears idle.
     */
    fun refusableSentinelDecisionRestriction(
        conversationId: Uuid,
        assistantId: Uuid,
        persistedSnapshot: Conversation? = null,
        ignoreReasoningOptimization: Boolean = false,
        expectedReasoningInvariantDigest: String? = null,
    ): String? = try {
        val id = conversationId.toString()
        val assistantIdStr = assistantId.toString()
        val pauseStorageReady = queuePauseRecoveryReady
        val reasoningBusy = !ignoreReasoningOptimization && isReasoningOptimizationRunning(conversationId)
        val session = sessions[conversationId]
        if (session == null) {
            val initialSettings = settingsStore.settingsFlow.value
            if (persistedSnapshot == null || persistedSnapshot.id != conversationId ||
                persistedSnapshot.assistantId != assistantId || persistedSnapshot.isConsultation ||
                initialSettings.init || initialSettings.getAssistantById(assistantId) == null ||
                (expectedReasoningInvariantDigest != null &&
                    me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(persistedSnapshot) != expectedReasoningInvariantDigest)
            ) {
                "decision_target_invalid"
            } else {
                evaluateIndependentDecisionStores(
                    conversationId = id,
                    assistantId = assistantIdStr,
                    storageReady = pauseStorageReady,
                    queuePauseStore = queuePauseStore,
                    gatewayRecoveryHoldStore = gatewayRecoveryHoldStore,
                    gatewayRecoveryScopeStore = gatewayRecoveryScopeStore,
                    automaticWakeHoldStore = automaticWakeHoldStore,
                    futureAutomaticWakeRecoveryGuard = futureAutomaticWakeRecoveryGuard,
                    freshHumanRecoveryStore = freshHumanRecoveryStore,
                    coldPendingOrUnexecutedTools = persistedSnapshot.currentMessages.any {
                        it.getTools().any { tool -> !tool.isExecuted || tool.isPending }
                    },
                    coldBusy = reasoningBusy,
                    readSessionState = null,
                    readHasUnsettledCheckpoint = { generationJournal.hasCheckpoint(conversationId) },
                    readHasUnsettledEndedGateway = { hasUnsettledEndedGateway(conversationId) },
                    readResettingOrStoppingGateway = {
                        queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId)
                    },
                    readOwnerStillValid = {
                        val latestSettings = settingsStore.settingsFlow.value
                        sessions[conversationId] == null &&
                            !latestSettings.init &&
                            latestSettings.getAssistantById(assistantId) != null &&
                            persistedSnapshot.id == conversationId &&
                            persistedSnapshot.assistantId == assistantId &&
                            !persistedSnapshot.isConsultation
                    },
                )
            }
        } else synchronized(session) {
            evaluateIndependentDecisionStores(
                conversationId = id,
                assistantId = assistantIdStr,
                storageReady = pauseStorageReady,
                queuePauseStore = queuePauseStore,
                gatewayRecoveryHoldStore = gatewayRecoveryHoldStore,
                gatewayRecoveryScopeStore = gatewayRecoveryScopeStore,
                automaticWakeHoldStore = automaticWakeHoldStore,
                futureAutomaticWakeRecoveryGuard = futureAutomaticWakeRecoveryGuard,
                freshHumanRecoveryStore = freshHumanRecoveryStore,
                readSessionState = {
                    val displayed = session.displayedSnapshot()
                    val baseState = session.state.value
                    val lane = session.humanContinuation.value
                    DecisionSessionSnapshot(
                        memoryQueuePaused = session.messageQueue.state.value.paused,
                        gatewayRecoveryBlocked = session.gatewayRecoveryBlocked,
                        // Even when a continuation lane is idle, keep checking the original session's local recovery & writers.
                        localRecoveryBlocked = session.generationRecoveryBlocked,
                        continuationBusy = lane != null && !lane.communityIdleAndSaved(),
                        busy = session.hasUnfinishedJobs() ||
                            session.submittingMessage != null ||
                            session.processingStatus.value != null ||
                            reasoningBusy,
                        saving = session.manualContextWriteInProgress,
                        pendingOrUnexecutedTools = displayed.currentMessages.any {
                            it.getTools().any { tool -> !tool.isExecuted || tool.isPending }
                        } || baseState.currentMessages.any {
                            it.getTools().any { tool -> !tool.isExecuted || tool.isPending }
                        },
                        activeQueuedHumanInput = session.messageQueue.state.value.blocksExplicitImmediateInput(),
                        pendingLegacyAutomaticWake = session.automaticWakeQueue.pending.isNotEmpty(),
                    )
                },
                readHasUnsettledCheckpoint = { generationJournal.hasCheckpoint(conversationId) },
                readHasUnsettledEndedGateway = { hasUnsettledEndedGateway(conversationId) },
                readResettingOrStoppingGateway = {
                    queueControls.isResetting(conversationId) || gatewayStopInFlight.contains(conversationId)
                },
                readOwnerStillValid = {
                    val latestSettings = settingsStore.settingsFlow.value
                    val latestDisplayed = session.displayedSnapshot()
                    val latestBase = session.state.value
                    sessions[conversationId] === session &&
                        session.isInitialized &&
                        !latestSettings.init &&
                        latestSettings.getAssistantById(assistantId) != null &&
                        latestBase.id == conversationId &&
                        latestBase.assistantId == assistantId &&
                        !latestBase.isConsultation &&
                        latestDisplayed.id == conversationId &&
                        latestDisplayed.assistantId == assistantId &&
                        !latestDisplayed.isConsultation &&
                        (persistedSnapshot == null || (
                            me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(persistedSnapshot, latestDisplayed) &&
                                me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(persistedSnapshot, latestBase)
                        )) &&
                        (expectedReasoningInvariantDigest == null || (
                            me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(latestDisplayed) == expectedReasoningInvariantDigest &&
                                me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(latestBase) == expectedReasoningInvariantDigest
                        ))
                },
            )
        }
    } catch (_: Exception) { "decision_admission_check_failed" }

    fun mayRunRefusableSentinelDecision(
        conversationId: Uuid,
        assistantId: Uuid,
        persistedSnapshot: Conversation? = null,
    ): Boolean = refusableSentinelDecisionRestriction(conversationId, assistantId, persistedSnapshot) == null

    internal sealed interface SentinelDecisionConversationLookup {
        data class Ready(val conversation: Conversation) : SentinelDecisionConversationLookup
        data object Missing : SentinelDecisionConversationLookup
        data object DivergedOrUninitialized : SentinelDecisionConversationLookup
        data object ReasoningOptimizationBusy : SentinelDecisionConversationLookup
    }

    /**
     * Persisted-verified read-only lookup for refusable-sentinel judgments.
     * Always reads Room so externally deleted conversations (e.g. Web DELETE) or reassigned owners
     * are never served from a stale RAM session; on a hot session, compares via persisted-semantic
     * snapshot equality so pure display/transient diffs (pin/title/newConversation/sub-ms nanos)
     * never false-block or misreport `missing`, while real divergence returns [DivergedOrUninitialized].
     * When ONLY a racing historical reasoning optimization causes a Room/RAM mismatch between reads,
     * re-reads once (or returns [ReasoningOptimizationBusy] while still running) instead of falsely
     * retiring the event.
     */
    internal suspend fun lookupRefusableSentinelDecisionConversation(
        conversationId: Uuid,
        assistantId: Uuid,
    ): SentinelDecisionConversationLookup {
        var lastOnlyReasoningRace = false
        repeat(3) { attempt ->
            val seqBeforeRead = reasoningOptimizationCommitSequence(conversationId)
            val persisted = withContext(Dispatchers.IO) { conversationRepo.getConversationById(conversationId) }
                ?: return SentinelDecisionConversationLookup.Missing
            if (persisted.id != conversationId || persisted.assistantId != assistantId || persisted.isConsultation) {
                return SentinelDecisionConversationLookup.Missing
            }
            val session = sessions[conversationId] ?: return SentinelDecisionConversationLookup.Ready(persisted)
            var retryForReasoningRace = false
            val outcome = synchronized(session) {
                if (sessions[conversationId] !== session || !session.isInitialized) {
                    lastOnlyReasoningRace = false
                    SentinelDecisionConversationLookup.DivergedOrUninitialized
                } else {
                    val displayed = session.displayedSnapshot()
                    val base = session.state.value
                    if (me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(persisted, displayed) &&
                        me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(persisted, base) &&
                        displayed.assistantId == assistantId &&
                        !displayed.isConsultation
                    ) {
                        lastOnlyReasoningRace = false
                        SentinelDecisionConversationLookup.Ready(persisted)
                    } else {
                        val optRunning = isReasoningOptimizationRunning(conversationId)
                        val optCommitted = reasoningOptimizationCommitSequence(conversationId) != seqBeforeRead
                        val onlyReasoningDiff = (optRunning || optCommitted) &&
                            displayed.assistantId == assistantId && !displayed.isConsultation &&
                            base.assistantId == assistantId && !base.isConsultation &&
                            me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(persisted) ==
                                me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(displayed) &&
                            me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(persisted) ==
                                me.rerere.rikkahub.data.orbis.sentinel.sentinelReasoningInvariantDigest(base)
                        lastOnlyReasoningRace = onlyReasoningDiff
                        when {
                            onlyReasoningDiff && attempt < 2 -> {
                                retryForReasoningRace = true
                                null
                            }
                            onlyReasoningDiff -> SentinelDecisionConversationLookup.ReasoningOptimizationBusy
                            else -> SentinelDecisionConversationLookup.DivergedOrUninitialized
                        }
                    }
                }
            }
            if (!retryForReasoningRace && outcome != null) return outcome
        }
        return if (lastOnlyReasoningRace || isReasoningOptimizationRunning(conversationId)) {
            SentinelDecisionConversationLookup.ReasoningOptimizationBusy
        } else {
            SentinelDecisionConversationLookup.DivergedOrUninitialized
        }
    }

    suspend fun refusableSentinelDecisionConversation(conversationId: Uuid, assistantId: Uuid): Conversation? =
        (lookupRefusableSentinelDecisionConversation(conversationId, assistantId) as? SentinelDecisionConversationLookup.Ready)?.conversation

    /**
     * Transactional sentinel PAT commit: acquires any live session's edit lock in a cancellable
     * context, re-verifies caller job/event/rule/master state + strict admission BEFORE entering
     * [NonCancellable], and appends ONLY to an existing, semantically unchanged Room row matching
     * [expected] (never calling insertConversation to resurrect deleted chats).
     * Returns null on commit/idempotent match, or a sanitized refusal code without mutating state.
     * Leaves manual [appendSilentPatMessage] untouched.
     */
    suspend fun appendSentinelSilentPat(
        expected: Conversation,
        assistantId: Uuid,
        pat: me.rerere.ai.ui.OrbisPatMetadata,
        verifyCallerActive: () -> String? = { null },
        reasoningCommitBaseline: Long? = null,
    ): String? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (expected.assistantId != assistantId || expected.isConsultation) return@withContext "pat_target_owner_changed"
        val settings = settingsStore.settingsFlow.value
        val humanLabel = settings.displaySetting.userNickname.trim()
            .ifBlank { me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress).human }
        val createdAtLocal = kotlinx.datetime.Instant.fromEpochMilliseconds(pat.createdAtMs)
            .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
        val patMsg = UIMessage(
            role = if (pat.actor == "human") MessageRole.USER else MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(me.rerere.ai.ui.formatPatModelContextLine(pat, humanLabel))),
            createdAt = createdAtLocal,
            orbisPat = pat,
        )
        val patNode = MessageNode(messages = listOf(patMsg), selectIndex = 0)
        val liveSession = sessions[expected.id]
        reconcileAndCommitSentinelPat(
            expected = expected,
            assistantId = assistantId,
            reasoningCommitBaseline = reasoningCommitBaseline,
            editMutex = liveSession?.orbisPromptEditMutex,
            verifyCallerActive = verifyCallerActive,
            checkSessionLiveness = {
                val currentSession = sessions[expected.id]
                when {
                    liveSession == null && currentSession != null -> "proactive_session_not_synced"
                    liveSession != null && currentSession !== liveSession -> "decision_owner_changed"
                    else -> null
                }
            },
            isReasoningOptimizationRunning = { isReasoningOptimizationRunning(expected.id) },
            readReasoningCommitSequence = { reasoningOptimizationCommitSequence(expected.id) },
            checkNonReasoningRestriction = { snapshot ->
                refusableSentinelDecisionRestriction(
                    expected.id, assistantId, persistedSnapshot = snapshot, ignoreReasoningOptimization = true
                )
            },
            readLiveConversation = { liveReasoningInvariantConversation(expected.id, assistantId) },
            readPersistedConversation = { conversationRepo.getConversationById(expected.id) },
            commitOnce = { targetExpected, verifyBeforeWrite ->
                conversationRepo.appendSentinelSilentPatIfUnchanged(targetExpected, patNode, verifyBeforeWrite)
            },
            onCommitted = { committedAgainst ->
                val mirrorTarget = liveSession ?: sessions[expected.id]
                mirrorTarget?.let { target ->
                    synchronized(target) {
                        if (sessions[expected.id] === target && target.isInitialized &&
                            me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(committedAgainst, target.state.value)
                        ) {
                            target.state.update { latest ->
                                if (latest.messageNodes.any { it.currentMessage.orbisPat?.patId == pat.patId }) latest
                                else latest.copy(messageNodes = latest.messageNodes + patNode)
                            }
                        }
                    }
                }
            },
        )
    }

    /**
     * Transactional body-drive silent PAT commit: mirrors [appendSentinelSilentPat] using
     * [reconcileAndCommitSentinelPat] + [ConversationRepository.appendSentinelSilentPatIfUnchanged].
     * Never calls `insertConversation` (cannot resurrect a deleted chat), never silently succeeds
     * when the target conversation was deleted/reassigned/concurrently edited, and returns `null`
     * ONLY on confirmed transactional commit or idempotent `patId` match.
     */
    suspend fun appendBodyDriveSilentPat(
        expected: Conversation,
        assistantId: Uuid,
        pat: me.rerere.ai.ui.OrbisPatMetadata,
        verifyCallerActive: () -> String? = { null },
        reasoningCommitBaseline: Long? = null,
    ): String? = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        if (expected.assistantId != assistantId || expected.isConsultation) return@withContext "pat_target_owner_changed"
        val settings = settingsStore.settingsFlow.value
        val humanLabel = settings.displaySetting.userNickname.trim()
            .ifBlank { me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress).human }
        val createdAtLocal = kotlinx.datetime.Instant.fromEpochMilliseconds(pat.createdAtMs)
            .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
        val patMsg = UIMessage(
            role = if (pat.actor == "human") MessageRole.USER else MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text(me.rerere.ai.ui.formatPatModelContextLine(pat, humanLabel))),
            createdAt = createdAtLocal,
            orbisPat = pat,
        )
        val patNode = MessageNode(messages = listOf(patMsg), selectIndex = 0)
        val liveSession = sessions[expected.id]
        reconcileAndCommitSentinelPat(
            expected = expected,
            assistantId = assistantId,
            reasoningCommitBaseline = reasoningCommitBaseline,
            editMutex = liveSession?.orbisPromptEditMutex,
            verifyCallerActive = verifyCallerActive,
            checkSessionLiveness = {
                val currentSession = sessions[expected.id]
                when {
                    liveSession == null && currentSession != null -> "proactive_session_not_synced"
                    liveSession != null && currentSession !== liveSession -> "decision_owner_changed"
                    liveSession != null && synchronized(liveSession) { liveSession.humanContinuation.value != null } ->
                        "body_drive_changed"
                    else -> null
                }
            },
            isReasoningOptimizationRunning = { isReasoningOptimizationRunning(expected.id) },
            readReasoningCommitSequence = { reasoningOptimizationCommitSequence(expected.id) },
            checkNonReasoningRestriction = { snapshot ->
                when {
                    snapshot == null -> {
                        val live = liveReasoningInvariantConversation(expected.id, assistantId)
                        val probe = live ?: expected
                        if (mayRunBodyDriveDecision(expected.id, assistantId, probe, ignoreReasoningOptimization = true)) null
                        else "body_drive_changed"
                    }
                    liveSession != null -> {
                        val matchesLive = synchronized(liveSession) {
                            sessions[expected.id] === liveSession && liveSession.isInitialized &&
                                me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(snapshot, liveSession.state.value)
                        }
                        if (!matchesLive) "decision_target_invalid"
                        else if (mayRunBodyDriveDecision(expected.id, assistantId, snapshot, ignoreReasoningOptimization = true)) null
                        else "body_drive_changed"
                    }
                    else -> {
                        if (mayRunBodyDriveDecision(expected.id, assistantId, snapshot, ignoreReasoningOptimization = true)) null
                        else "body_drive_changed"
                    }
                }
            },
            readLiveConversation = { liveReasoningInvariantConversation(expected.id, assistantId) },
            readPersistedConversation = { conversationRepo.getConversationById(expected.id) },
            commitOnce = { targetExpected, verifyBeforeWrite ->
                conversationRepo.appendSentinelSilentPatIfUnchanged(targetExpected, patNode, verifyBeforeWrite)
            },
            onCommitted = { committedAgainst ->
                val mirrorTarget = liveSession ?: sessions[expected.id]
                mirrorTarget?.let { target ->
                    synchronized(target) {
                        if (sessions[expected.id] === target && target.isInitialized &&
                            me.rerere.rikkahub.data.repository.matchesSentinelPersistedSnapshot(committedAgainst, target.state.value)
                        ) {
                            target.state.update { latest ->
                                if (latest.messageNodes.any { it.currentMessage.orbisPat?.patId == pat.patId }) latest
                                else latest.copy(messageNodes = latest.messageNodes + patNode)
                            }
                        }
                    }
                }
            },
        )
    }

    private fun automaticWakeAdmissionReason(session: ConversationSession): String? = automaticWakeAdmissionReason(
        restriction = automaticWakeRestriction(session),
        busy = session.hasUnfinishedJobs() || session.submittingMessage != null || isReasoningOptimizationRunning(session.id),
        saving = session.manualContextWriteInProgress,
        pendingApproval = session.state.value.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } },
        readyHumanInput = !session.messageQueue.state.value.paused && session.messageQueue.state.value.messages
            .firstOrNull { it.recoveryHeldReason == null }?.isEditing == false,
    )

    private fun holdAutomaticWakes(session: ConversationSession, reason: String): Boolean =
        try {
            automaticWakeHoldStore.pause(session.id.toString(), reason)
            true
        } catch (_: Exception) {
            session.generationRecoveryBlocked = true
            false
        }

    private fun recordAutomaticReceiptSafely(session: ConversationSession, persistReceipt: () -> Unit) {
        if (!persistAutomaticReceiptOrHold(
                persistReceipt = persistReceipt,
                persistHold = { holdAutomaticWakes(session, "event_receipt_not_saved") },
                blockOnHoldFailure = { session.generationRecoveryBlocked = true },
            )) {
            addError(IllegalStateException("自动唤醒的执行回执未能可靠保存，已暂停自动处理；请先核对结果，不会自动重试。"), session.id)
        }
    }

    private fun acknowledgeAutomaticHold(session: ConversationSession) {
        // Called only by an explicit human action, never a restored event / automatic callback.
        if (session.generationRecoveryBlocked) return
        try {
            automaticWakeHoldStore.resume(session.id.toString())
        } catch (_: Exception) {
            addError(IllegalStateException("自动唤醒的保护状态未能保存，唤醒仍暂停，原记录保留。"), session.id)
        }
    }

    /** Run before constructing any queue, including an event arriving during startup. */
    private fun ensureQueuePauseRecovery(): Boolean = synchronized(queuePauseStore) {
        if (!queuePauseRecoveryReady) {
            try {
                queuePauseStore.migrateLegacy(orbisEventsAtStartup)
                orbisEventsAtStartup.filter { it.state == "generating" }
                    .map { it.conversationId }.distinct().forEach {
                        queuePauseStore.pause(it, "interrupted_generation")
                    }
                queuePauseRecoveryReady = true
            } catch (failure: Exception) {
                Log.w(TAG, "Queue pause recovery unavailable (${failure.javaClass.simpleName}); no automatic dispatch")
            }
        }
        queuePauseRecoveryReady
    }

    private fun persistQueuePause(conversationId: Uuid, paused: Boolean): Boolean = try {
        check(ensureQueuePauseRecovery()) { "queue_pause_recovery_unavailable" }
        if (paused) queuePauseStore.pause(conversationId.toString())
        else queuePauseStore.resume(conversationId.toString())
        true
    } catch (failure: Exception) {
        addError(IllegalStateException("队列暂停状态未能保存，已保留暂停；请检查手机存储后再继续发送。"), conversationId)
        false
    }

    /** Explicit binding; never follow another AI merely because it is visible in the UI. */
    suspend fun previewOrbisHistory(keepDays: Int) = orbisEventDispatchMutex.withLock {
        withContext(Dispatchers.IO) { me.rerere.rikkahub.data.orbis.previewOrbisHistory(
            orbisEvents.inbox, nativeSentinels.rules, System.currentTimeMillis(), keepDays) }
    }

    suspend fun cleanOrbisHistory(keepDays: Int, operationId: String = java.util.UUID.randomUUID().toString()) =
        withContext(kotlinx.coroutines.NonCancellable) { orbisEventDispatchMutex.withLock {
            withContext(Dispatchers.IO) { me.rerere.rikkahub.data.orbis.cleanOrbisHistory(
                orbisEvents.inbox, nativeSentinels.rules, System.currentTimeMillis(), keepDays, operationId) }
        } }

    /** Runs only after human opt-in; it creates no timer, network call, or model wake. */
    suspend fun cleanOrbisHistoryIfDue() = withContext(Dispatchers.IO) {
        orbisEventDispatchMutex.withLock {
            val now = System.currentTimeMillis()
            val retention = nativeSentinels.rules.refresh().historyRetention
            if (retention.automatic && (retention.lastAttemptAt == null ||
                    now >= retention.lastAttemptAt && now - retention.lastAttemptAt >= 86_400_000L)) {
                nativeSentinels.rules.markHistoryAttempt(now)
                me.rerere.rikkahub.data.orbis.cleanOrbisHistory(orbisEvents.inbox, nativeSentinels.rules,
                    now, retention.keepDays, java.util.UUID.randomUUID().toString())
            }
        }
    }

    /** Automatically prunes archived history receipts older than 30 days at most once per day. */
    suspend fun pruneExpiredOrbisHistoryReceiptsIfDue() = withContext(Dispatchers.IO) {
        orbisEventDispatchMutex.withLock {
            val now = System.currentTimeMillis()
            val retention = nativeSentinels.rules.refresh().historyRetention
            if (retention.isReceiptPruneDue(now)) {
                me.rerere.rikkahub.data.orbis.pruneExpiredOrbisHistoryReceipts(
                    orbisEvents.inbox, nativeSentinels.rules, now
                )
            }
        }
    }

    fun hasActiveEncounterWake(source: String): Boolean =
        orbisEvents.inbox.state.value.events.any { event ->
            event.source == source &&
                ":wake:" in event.eventId &&
                !event.historyCommitted &&
                event.state in setOf("accepted", "queued", "displayed", "generating", "pending_tool")
        }

    fun isConversationBusyForEncounterWake(conversationId: String): Boolean =
        runCatching { Uuid.parse(conversationId) }.getOrNull()?.let { id ->
            val session = sessions[id]
            session != null && (
                session.hasUnfinishedJobs() ||
                    session.submittingMessage != null ||
                    session.humanContinuation.value != null ||
                    session.messageQueue.state.value.messages.isNotEmpty()
                )
        } == true

    fun latestHumanMessageAtMs(conversationId: String): Long =
        runCatching { Uuid.parse(conversationId) }.getOrNull()?.let { id ->
            val session = sessions[id] ?: return@let 0L
            val visible = session.humanContinuation.value?.state?.value ?: session.state.value
            visible.currentMessages.lastOrNull {
                it.role == MessageRole.USER && it.orbisEvent == null
            }?.createdAt?.toInstant(kotlinx.datetime.TimeZone.currentSystemDefault())?.toEpochMilliseconds() ?: 0L
        } ?: 0L

    suspend fun suppressSupersededEncounterWakes(source: String, observedAtMs: Long): Int =
        withContext(Dispatchers.IO) {
            if (observedAtMs <= 0L) return@withContext 0
            var cleared = 0
            orbisEvents.inbox.state.value.events.forEach { event ->
                val eventTs = event.occurredAt ?: event.receivedAt
                if (event.source == source &&
                    ":wake:" in event.eventId &&
                    !event.attemptStarted &&
                    event.state in setOf("accepted", "queued") &&
                    eventTs > 0L &&
                    eventTs <= observedAtMs
                ) {
                    orbisEvents.inbox.mark(event.id, "suppressed", "encounter_observed_by_tool")
                    cleared++
                }
            }
            cleared
        }

    suspend fun bindOrbisEvents(sources: Set<String>, binding: OrbisEventBinding) = orbisEventDispatchMutex.withLock {
        val target = conversationRepo.getConversationById(Uuid.parse(binding.conversationId))
        require(target != null && target.assistantId.toString() == binding.assistantId) { "event_target_invalid" }
        require(settingsStore.settingsFlow.first { !it.init }.assistants.any { it.id.toString() == binding.assistantId }) { "event_assistant_missing" }
        withContext(Dispatchers.IO) { orbisEvents.inbox.bind(sources, binding) }
    }

    suspend fun acceptOrbisEvent(
        input: OrbisIncomingEvent,
        expectedSentinelGeneration: Long? = null,
        beforeCommitNew: (((String, String) -> OrbisInboxEvent?) -> Boolean)? = null,
    ): Pair<OrbisInboxEvent, Boolean> = withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main.immediate) {
      orbisEventDispatchMutex.withLock {
        val binding = orbisEvents.inbox.binding(input.source) ?: error("event_source_not_bound")
        if (me.rerere.rikkahub.data.orbis.isDeviceEventSource(input.source)) require(
            orbisEvents.devices.permits(input.source, binding, input.wake)
        ) { "device_connection_unavailable" }
        if (me.rerere.rikkahub.data.orbis.isBodyDriveEventSource(input.source)) require(
            me.rerere.rikkahub.data.orbis.body.BodyDriveHost.get(context).accepts(input, binding)
        ) { "body_drive_not_owned" }
        if (me.rerere.rikkahub.data.orbis.isVoiceWakeEventSource(input.source)) {
            val wake = checkNotNull(voiceCalls.get(input.source.removePrefix("voice_wake.")))
            require(wake.wakePhrase != null && VoiceWakeRuntime.get(context).owns(wake.id) &&
                (wake.wakeTurns.lastOrNull()?.eventId ?: wake.wakeEventId) == input.event_id && wake.assistantId == binding.assistantId &&
                wake.conversationId == binding.conversationId && input.text == me.rerere.rikkahub.data.orbis.wake.voiceWakePrompt(wake)) {
                "voice_wake_not_owned"
            }
        }
        if (me.rerere.rikkahub.data.orbis.isVoiceArchiveEventSource(input.source)) {
            val call = checkNotNull(voiceCalls.get(input.source.removePrefix("voice_archive.")))
            require(call.summaryWakeId == input.event_id && call.assistantId == binding.assistantId &&
                call.conversationId == binding.conversationId && (input.text == voiceArchiveRequest(call, OrbisVoiceArchiveAuthor.ASSISTANT) ||
                    input.text == legacyVoiceArchiveRequest(call, OrbisVoiceArchiveAuthor.ASSISTANT))) {
                "voice_summary_wake_not_owned"
            }
        }
        if (me.rerere.rikkahub.data.orbis.isGatheringEventSource(input.source)) require(
            me.rerere.rikkahub.data.orbis.community.GatheringDelivery.accepts(context,input,binding.assistantId,binding.conversationId)
        ) { "gathering_receipt_missing_or_changed" }
        if (me.rerere.rikkahub.data.orbis.isMarketEventSource(input.source)) require(
            me.rerere.rikkahub.data.orbis.market.MarketDeliveries(context).accepts(input, binding.assistantId, binding.conversationId)
        ) { "market_confirmation_missing_or_changed" }
        if (me.rerere.rikkahub.data.orbis.isImageWorkshopSource(input.source)) require(
            me.rerere.rikkahub.data.orbis.workshop.ImageWorkshop.open(context).acceptsResultEvent(
                input.source, binding.assistantId, binding.conversationId, input.workshopImages)
        ) { "workshop_result_private_or_deleted" }
        val target = conversationRepo.getConversationById(Uuid.parse(binding.conversationId))
        require(target != null && target.assistantId.toString() == binding.assistantId) { "event_target_invalid" }
        require(settingsStore.settingsFlow.first { !it.init }.assistants.any { it.id.toString() == binding.assistantId }) { "event_assistant_missing" }
        val accepted = withContext(Dispatchers.IO) { orbisEvents.inbox.accept(input, binding, System.currentTimeMillis(),
            expectedSentinelGeneration ?: nativeSentinels.rules.refresh().masterGeneration,
            independentDelivery = true,
            beforeCommitNew = beforeCommitNew) }
        if (accepted.first.independentDelivery) {
            if (!nativeSentinels.mayDeliver(accepted.first)) withContext(Dispatchers.IO) {
                orbisEvents.inbox.mark(accepted.first.id, "suppressed", "sentinel_paused_no_replay")
            }
            startIndependentEventDispatcher()
        }
        if (!accepted.first.independentDelivery && !accepted.second && accepted.first.state == "accepted") {
            try { queueOrbisEvent(accepted.first) }
            catch (error: Exception) {
                // Durable acceptance is not undone by a queue failure. Return its receipt.
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    orbisEvents.inbox.mark(accepted.first.id, "unknown", "accepted_queue_unavailable")
                }
                if (error is CancellationException) throw error
            }
        }
        (orbisEvents.inbox.get(accepted.first.id) ?: accepted.first) to accepted.second
      }
    }

    /** Old automatic inputs expire on restart; neither undispatched nor uncertain work replays. */
    suspend fun restoreOrbisEvents() = withContext(Dispatchers.Main.immediate) {
      me.rerere.rikkahub.data.orbis.community.GatheringDelivery.start(context,appScope,this@ChatService)
      appScope.launch {
        while (isActive) {
          try {
            me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost.get(context).restore(this@ChatService,conversationRepo)
            break
          } catch(cancel:CancellationException) { throw cancel }
          catch(_:Exception) { delay(15_000) }
        }
      }
      orbisEventDispatchMutex.withLock {
        settingsStore.settingsFlow.first { !it.init }
        withContext(Dispatchers.IO) { ensureQueuePauseRecovery() }
        orbisEventsAtStartup.forEach { event ->
            if (!event.historyCommitted && me.rerere.rikkahub.data.orbis.isImageWorkshopSource(event.source) &&
                !me.rerere.rikkahub.data.orbis.workshop.ImageWorkshop.open(context).acceptsResultEvent(
                    event.source, event.assistantId, event.conversationId, event.workshopImages)) {
                withContext(Dispatchers.IO) {
                    orbisEvents.inbox.mark(event.id, "suppressed", "workshop_result_private_or_deleted")
                    orbisEvents.inbox.dismissNotification(event.id, event.assistantId, event.conversationId)
                }
            } else if (event.state == "generating") {
                withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "unknown", "interrupted_generation_no_auto_retry") }
            } else if (event.independentDelivery && event.attemptStarted && event.state == "queued") {
                withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "unknown", "interrupted_before_dispatch_no_auto_retry") }
            } else if (!event.independentDelivery && event.state in setOf("accepted", "queued")) {
                // Re-read: an event may already have been reconciled after startup.
                if (orbisEvents.inbox.get(event.id)?.state in setOf("accepted", "queued")) {
                    withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "skipped", "wake_restart_no_replay") }
                }
            }
        }
        startIndependentEventDispatcher()
      }
    }

    private fun eventMessageParts(event: OrbisInboxEvent): List<UIMessagePart> =
        event.externalChat?.parts ?: buildList {
            add(UIMessagePart.Text(event.text))
            event.localImage?.let { name ->
                val image = nativeSentinels.imageFile(name)
                check(image.isFile) { "event_image_missing" }
                add(UIMessagePart.Image(android.net.Uri.fromFile(image).toString()))
            }
            event.workshopImages.forEach { name ->
                val image = me.rerere.rikkahub.data.orbis.workshop.ImageWorkshop.open(context)
                    .assetFileForEvent(event.source, event.assistantId, event.conversationId, name)
                add(UIMessagePart.Image(android.net.Uri.fromFile(image).toString()))
            }
        }

    private suspend fun queueOrbisEvent(event: OrbisInboxEvent) {
        if (orbisEvents.inbox.get(event.id)?.state !in setOf("accepted", "queued")) return
        if (me.rerere.rikkahub.data.orbis.isImageWorkshopSource(event.source) &&
            !me.rerere.rikkahub.data.orbis.workshop.ImageWorkshop.open(context).acceptsResultEvent(
                event.source, event.assistantId, event.conversationId, event.workshopImages)) {
            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "suppressed", "workshop_result_private_or_deleted") }
            return
        }
        if (!nativeSentinels.mayDeliver(event)) {
            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "suppressed", "sentinel_paused_no_replay") }
            return
        }
        if (me.rerere.rikkahub.data.orbis.isVoiceWakeEventSource(event.source) &&
            !VoiceWakeRuntime.get(context).accepts(event.source.removePrefix("voice_wake."), event.assistantId, event.conversationId)) {
            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "suppressed", "voice_wake_stopped_no_replay") }
            return
        }
        val summaryCall = voiceSummaryEventRecord(event)
        val microphoneWake = microphoneWakeEventRecord(event)
        val id = Uuid.parse(event.conversationId)
        val target = conversationRepo.getConversationById(id)
        if (!orbisEvents.inbox.targetStillMatches(event) || target?.assistantId.toString() != event.assistantId) {
            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "target_invalid", "target_changed_before_queue") }
            return
        }
        // Defer background sentinel / body-drive / workshop wakes while this window is polishing
        // historical reasoning; independent events stay accepted in inbox and drain once done.
        if (isReasoningOptimizationRunning(id)) return
        sessions[id]?.let { existing -> existing.humanContinuation.value?.let { lane ->
            // Wait for the live continuation's normal durable handoff; never summarize a stale baseline.
            if (summaryCall != null || microphoneWake != null) return
            if (me.rerere.rikkahub.data.orbis.isImageWorkshopSource(event.source)) {
                queueContinuationWorkshopResult(existing, lane, event)
                return
            }
            if (event.independentDelivery) {
                queueContinuationSentinel(existing, lane, event)
                return
            }
        } }
        initializeConversation(id, selectAssistant = false)
        val session = getOrCreateSession(id)
        // Initialization may suspend while a human opens the continuation lane.
        // Re-check before claiming a notification; that lane owns the current snapshot.
        session.humanContinuation.value?.let { lane ->
            if (summaryCall != null || microphoneWake != null) return
            if (me.rerere.rikkahub.data.orbis.isImageWorkshopSource(event.source)) {
                queueContinuationWorkshopResult(session, lane, event)
                return
            }
            if (event.independentDelivery) {
                queueContinuationSentinel(session, lane, event)
                return
            }
        }
        val messageId = Uuid.parse(event.id)
        if (session.state.value.messageNodes.any { node -> node.messages.any { it.id == messageId } }) {
            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "displayed", "recovered_message_no_auto_reply") }
            return
        }
        if (session.submittingMessage?.id == messageId) return
        if (event.independentDelivery) {
            synchronized(session) {
                // The card is already durably delivered. Wait only for an active local writer,
                // not for the previous reply to succeed or its historical hold to be cleared.
                if (session.humanContinuation.value != null ||
                    session.hasUnfinishedJobs() || session.submittingMessage != null ||
                    session.manualContextWriteInProgress || queueControls.isResetting(id) ||
                    gatewayStopInFlight.contains(id) ||
                    isReasoningOptimizationRunning(id)) return
                // Encounter companion wakes strictly yield to any queued human chat message.
                if (me.rerere.rikkahub.data.orbis.isEncounterEventSource(event.source) &&
                    ":wake:" in event.eventId &&
                    session.messageQueue.state.value.messages.isNotEmpty()
                ) return
                val parts = eventMessageParts(event)
                if (!orbisEvents.inbox.claimIndependentDispatch(event.id)) return
                val input = QueuedMessage(id = messageId, parts = parts, answer = event.wake,
                    orbisEventId = event.id, acknowledgeSafetyHold = false,
                    voiceCallId = summaryCall?.id ?: microphoneWake?.id,
                    voiceCallKind = summaryCall?.let { "summary_wake" } ?: microphoneWake?.let { "wake" })
                session.submittingMessage = input
                sendQueuedMessage(session, input, requireImageInput = parts.any { it is UIMessagePart.Image } &&
                    !me.rerere.rikkahub.data.orbis.isImageWorkshopSource(event.source))
            }
            return
        }
        // A stale transport hold may outlive a failed turn even though the same gateway is now
        // idle. A bounded read-only probe may reconcile it; never stop or retry remote work.
        if (session.gatewayRecoveryBlocked && queueControls.beginLocalResetIfIdle(id)) {
            try { refreshIdleGatewayForAutomaticWake(session, explicitHuman = false) }
            finally { queueControls.endLocalReset(id) }
        }
        synchronized(session) {
            val eventParts = eventMessageParts(event)
            dispatchAutomaticWakeOnce(automaticWakeAdmissionReason(session), skip = { reason ->
                recordAutomaticReceiptSafely(session) { orbisEvents.inbox.mark(event.id, "skipped", reason) }
            }, dispatch = {
                // Reserve exactly this fresh input. There is no automatic backlog to strand or replay.
                val input = QueuedMessage(id = messageId, parts = eventParts, answer = event.wake,
                    orbisEventId = event.id, acknowledgeSafetyHold = false)
                session.submittingMessage = input
                sendQueuedMessage(session, input, requireImageInput = eventParts.any { it is UIMessagePart.Image } &&
                    !me.rerere.rikkahub.data.orbis.isImageWorkshopSource(event.source))
            })
        }
    }

    private suspend fun currentTabletopWake(event: OrbisInboxEvent): Boolean {
        if (!me.rerere.rikkahub.data.orbis.isTabletopEventSource(event.source)) return true
        if (me.rerere.rikkahub.data.orbis.tabletop.TabletopConversationHost.get(context).prepareWake(event)) return true
        withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "skipped", "tabletop_turn_changed_before_dispatch") }
        return false
    }

    /** New sentinel work uses the same isolated snapshot as the next human send, not the blocked old writer. */
    private suspend fun queueContinuationSentinel(session: ConversationSession,
        lane: HumanContinuationLane, event: OrbisInboxEvent) {
        if (!currentTabletopWake(event)) return
        val reservation = lane.reserveSentinel(event,
            targetMatches = sessions[session.id] === session && session.humanContinuation.value === lane,
            deliveryAllowed = nativeSentinels.mayDeliver(event),
            resetting = queueControls.isResetting(session.id) || gatewayStopInFlight.contains(session.id)) ?: return
        var claimed = false
        var started = false
        try {
            claimed = withContext(Dispatchers.IO) { orbisEvents.inbox.claimIndependentDispatch(event.id) }
            if (!claimed) return
            val input = withContext(Dispatchers.IO) {
                check(nativeSentinels.mayDeliver(event)) { "sentinel_wake_paused" }
                check(orbisEvents.inbox.targetStillMatches(event) &&
                    conversationRepo.getConversationById(session.id)?.assistantId?.toString() == event.assistantId) {
                    "sentinel_target_changed"
                }
                UIMessage(id = Uuid.parse(event.id), role = MessageRole.USER,
                    parts = eventMessageParts(event), orbisEvent = OrbisEventMetadata(event.id, event.source, event.eventId, event.receivedAt,
                        occurredAt = event.occurredAt))
            }
            started = lane.sendSentinel(reservation, input,
                claimConfirmed = sessions[session.id] === session && session.humanContinuation.value === lane) {
                snapshot, owner, publish ->
                var status = "unknown"
                try {
                    withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, if (event.wake) "generating" else "displayed") }
                    if (event.wake) {
                        generateHumanContinuation(session, lane, snapshot, owner, publish,
                            continuationEvent = event, requireImageInput = input.parts.any { it is UIMessagePart.Image })
                        if (lane.isCurrent(owner)) status = orbisEventCompletionState(
                            lane.state.value.currentMessages, event.id, false)
                    } else status = "displayed"
                } finally {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        runCatching { orbisEvents.inbox.mark(event.id, status) }
                    }
                    notifyTabletopEventSettled(event)
                }
            } != null
        } finally {
            lane.releaseSentinel(reservation)
            if (claimed && !started) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                runCatching { orbisEvents.inbox.mark(event.id, "skipped", "sentinel_not_started_no_replay") }
            }
        }
    }

    /** A new lane-created workshop job may return once to its exact origin. No old hold is cleared. */
    private suspend fun queueContinuationWorkshopResult(session: ConversationSession,
        lane: HumanContinuationLane, event: OrbisInboxEvent) {
        val workshop = me.rerere.rikkahub.data.orbis.workshop.ImageWorkshop.open(context)
        val completed = withContext(Dispatchers.IO) {
            workshop.ledger.get(event.source.removePrefix("image_workshop."))
        }
        if (completed == null || !lane.matchesWorkshopReturn(event, completed)) {
            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "skipped", "workshop_not_created_in_current_lane") }
            return
        }
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(lane.baseline.assistantId)
        val model = assistant?.let { settings.findModelById(it.chatModelId ?: settings.chatModelId) }
        if (model == null) {
            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "failed", "workshop_result_requires_image_model") }
            return
        }
        val reservation = lane.reserveWorkshopReturn(event, completed,
            targetMatches = sessions[session.id] === session && session.humanContinuation.value === lane,
            deliveryAllowed = me.rerere.rikkahub.data.orbis.sentinel.sentinelMayDeliver(nativeSentinels.rules.state.value, event),
            imageInputSupported = me.rerere.ai.provider.Modality.IMAGE in model.inputModalities,
            allowOcrFallback = true,
            resetting = queueControls.isResetting(session.id) || gatewayStopInFlight.contains(session.id)) ?: return
        try {
            // No session/lane lock spans storage. Human sends invalidate the reservation immediately.
            val claimed = withContext(Dispatchers.IO) { orbisEvents.inbox.claimIndependentDispatch(event.id) }
            if (!claimed) return
            val input = withContext(Dispatchers.IO) {
                check(nativeSentinels.mayDeliver(event)) { "workshop_wake_paused" }
                check(orbisEvents.inbox.targetStillMatches(event) &&
                    conversationRepo.getConversationById(session.id)?.assistantId?.toString() == event.assistantId) {
                    "workshop_result_target_changed"
                }
                UIMessage(id = Uuid.parse(event.id), role = MessageRole.USER,
                    parts = listOf(UIMessagePart.Text(event.text)) + event.workshopImages.map { name ->
                        UIMessagePart.Image(android.net.Uri.fromFile(workshop.assetFileForEvent(
                            event.source, event.assistantId, event.conversationId, name)).toString())
                    }, orbisEvent = OrbisEventMetadata(event.id, event.source, event.eventId, event.receivedAt,
                        occurredAt = event.occurredAt))
            }
            val generation = lane.sendWorkshopReturn(reservation, input,
                claimConfirmed = sessions[session.id] === session && session.humanContinuation.value === lane) {
                snapshot, owner, publish ->
                var status = "unknown"
                try {
                    withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, if (event.wake) "generating" else "displayed") }
                    if (event.wake) {
                        generateHumanContinuation(session, lane, snapshot, owner, publish,
                            requireFreshToolApproval = true, continuationEvent = event,
                            requireImageInput = false)
                        if (lane.isCurrent(owner)) status = orbisEventCompletionState(
                            lane.state.value.currentMessages, event.id, false)
                    } else status = "displayed"
                } finally {
                    // Receipt failure never joins the human send path or retries this model/tool turn.
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        runCatching { orbisEvents.inbox.mark(event.id, status) }
                    }
                    notifyTabletopEventSettled(event)
                }
            }
            if (generation == null) withContext(Dispatchers.IO) {
                orbisEvents.inbox.mark(event.id, "skipped", "human_input_preempted_workshop_wake")
            }
        } finally { lane.releaseWorkshopReturn(reservation) }
    }
    /** Revoke only unsent topic reminders. Already generating replies are not interrupted. */
    suspend fun cancelStaleTopicReminders(assistant:String) = withContext(Dispatchers.Main.immediate) {
        orbisEventDispatchMutex.withLock {
            val source="native_sentinel."+me.rerere.rikkahub.data.orbis.sentinel.topicReminderId(assistant)
            val host=me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels.open(context)
            val stale=orbisEvents.inbox.state.value.events.filter {
                it.source==source && it.assistantId==assistant && it.state in setOf("accepted","queued") && !host.mayDeliver(it)
            }.map {it.id}.toSet()
            sessions.values.forEach {session->session.automaticWakeQueue.pending.filter {it.orbisEventId in stale}.forEach {session.automaticWakeQueue.remove(it.id)}}
            withContext(Dispatchers.IO) {stale.forEach {orbisEvents.inbox.mark(it,"suppressed","topic_reminder_settings_changed")}}
        }
    }
    /** A human stop applies to legacy and native events, never to a human-authored conversation. */
    suspend fun pauseOrbisAutomaticWakes(pausedGeneration: Long) = withContext(Dispatchers.Main.immediate) {
        orbisEventDispatchMutex.withLock {
            fun affected(event: OrbisInboxEvent) =
                event.externalChat == null && me.rerere.rikkahub.data.orbis.sentinel.sentinelBelongsToPause(event, pausedGeneration)
            sessions.forEach { (conversationId, session) ->
                session.automaticWakeQueue.pending.filter {
                    it.orbisEventId?.let(orbisEvents.inbox::get)?.let(::affected) == true
                }.forEach { queued ->
                    session.automaticWakeQueue.remove(queued.id)
                    withContext(Dispatchers.IO) { orbisEvents.inbox.mark(checkNotNull(queued.orbisEventId), "suppressed", "human_master_paused") }
                }
                val visible = session.humanContinuation.value?.state?.value ?: session.state.value
                val active = visible.currentMessages.lastOrNull { it.role == MessageRole.USER }?.orbisEvent
                    ?.recordId?.let { orbisEvents.inbox.get(it) }
                if (active?.state == "generating" && affected(active)) {
                    val humanWasPaused = session.messageQueue.state.value.paused
                    stopGeneration(conversationId)
                    withContext(Dispatchers.IO) { orbisEvents.inbox.mark(active.id, "suppressed", "human_master_stopped_generation") }
                    // The master controls automatic wakeups, not the human's pending messages.
                    if (!humanWasPaused) session.messageQueue.resume()
                    dispatchNextQueuedMessage(conversationId)
                }
            }
            orbisEvents.inbox.state.value.events.filter { it.state in setOf("accepted", "queued") && affected(it) }.forEach {
                withContext(Dispatchers.IO) { orbisEvents.inbox.mark(it.id, "suppressed", "human_master_paused") }
            }
        }
    }
    // workspace 系统提示注入 (依赖 workspaceRepository, 故在类内构造)
    private val workspaceReminderTransformer = WorkspaceReminderTransformer(workspaceRepository)

    // 统一会话管理
    private val sessions = ConcurrentHashMap<Uuid, ConversationSession>()
    /** A background snapshot may defer itself, but never acquires a conversation's queue/lock. */
    fun hasActiveGeneration(): Boolean = sessions.values.any { it.isGenerating || it.getJob() != null }
    /** A voluntary community visit cannot overtake private persistence or an independent human lane. */
    internal fun communityMayVisit(conversation: String, assistant: String): Boolean {
        val own = runCatching { sessions[Uuid.parse(conversation)] }.getOrNull() ?: return false
        if (own.displayedSnapshot().assistantId.toString() != assistant) return false
        if (sessions.values.any { it.isGenerating || it.getJob() != null || it.submittingMessage != null ||
            it.manualContextWriteInProgress || it.humanContinuation.value?.communityIdleAndSaved() == false }) return false
        return own.humanContinuation.value?.communityIdleAndSaved() ?: (!own.generationRecoveryBlocked && !own.gatewayRecoveryBlocked)
    }
    // Lock order: folder mutation, then session prompt edit. A manual archive inherits its
    // source folder, so folder deletion/moves cannot interleave with archive publication.
    private val folderMutationMutex = Mutex()
    private val _sessionsVersion = MutableStateFlow(0L)
    private val boundaryObserver = appScope.launch {
        boundaryHost.states.collect {
            sessions.values.filter { it.isInitialized && (boundaryPaused(it) || boundaryModelDisabled(it)) }.forEach { session ->
                session.messageQueue.holdAllInputsForFreshRecovery()
                val call = OrbisVoiceCallRuntime.get(context).callState.value
                if (call.conversationId == session.id && call.callId != null) withContext(Dispatchers.Main.immediate) {
                    OrbisVoiceCallRuntime.get(context).endFromAssistant(call.callId, session.id.toString(), if (boundaryPaused(session)) "对方已暂停这段对话" else "当前模型已由 AI 停用")
                }
            }
        }
    }


    // 错误状态
    private val _errors = MutableStateFlow<List<ChatError>>(emptyList())
    val errors: StateFlow<List<ChatError>> = _errors.asStateFlow()
    private val previousTurnErrors = me.rerere.rikkahub.data.orbis.diagnostics.PreviousTurnErrorReceiptStore()

    fun addError(
        error: Throwable,
        conversationId: Uuid? = null,
        title: String? = null,
        solution: ChatErrorSolution? = null,
    ) {
        if (error is CancellationException) return
        if (BuildConfig.ORBIS_ENABLED && conversationId != null) {
            sessions[conversationId]?.state?.value?.assistantId?.toString()?.let { owner ->
                me.rerere.rikkahub.data.orbis.diagnostics.DiagnosticJournal.recordFailure(context, owner, error)
            }
        }
        _errors.update {
            it + ChatError(title = title, error = error, conversationId = conversationId, solution = solution)
        }
    }

    fun dismissError(id: Uuid) {
        _errors.update { list -> list.filter { it.id != id } }
    }

    fun clearErrorsForConversation(conversationId: Uuid) {
        _errors.update { list ->
            list.filter { it.conversationId != null && it.conversationId != conversationId }
        }
    }

    fun clearAllErrors() {
        _errors.value = emptyList()
    }

    // 生成完成流与普通聊天流式按句朗读流
    private val _generationDoneFlow = MutableSharedFlow<ChatGenerationDone>()
    val generationDoneFlow: SharedFlow<ChatGenerationDone> = _generationDoneFlow.asSharedFlow()
    private val _autoReadStreamFlow = MutableSharedFlow<ChatAutoReadStreamEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val autoReadStreamFlow: SharedFlow<ChatAutoReadStreamEvent> = _autoReadStreamFlow.asSharedFlow()
    private val lastAutoReadStreamedTurns = java.util.concurrent.ConcurrentHashMap<Uuid, Pair<Uuid, Set<Uuid>>>()

    private suspend fun notifyGenerationDone(session: ConversationSession, completed: Boolean) {
        currentCoroutineContext().ensureActive()
        val snapshot = session.humanContinuation.value?.state?.value ?: session.state.value
        val streamed = lastAutoReadStreamedTurns.remove(snapshot.id)
        val reply = completedSpeechReply(snapshot, completed) ?: return
        val matchingTurnId = streamed?.takeIf { (_, messageIds) -> reply.messageId in messageIds }?.first
        _generationDoneFlow.emit(reply.copy(streamedTurnId = matchingTurnId))
    }

    fun isCurrentGenerationDone(event: ChatGenerationDone): Boolean {
        val session = sessions[event.conversationId] ?: return false
        return event.matches(session.humanContinuation.value?.state?.value ?: session.state.value)
    }

    fun cleanup() = runCatching {
        sessions.values.forEach { it.humanContinuation.value?.stop() }
        sessions.values.forEach { it.cleanup() }
        sessions.clear()
        lastAutoReadStreamedTurns.clear()
    }

    // ---- Session 管理 ----

    private fun getOrCreateSession(conversationId: Uuid): ConversationSession {
        return sessions.computeIfAbsent(conversationId) { id ->
            val settings = settingsStore.settingsFlow.value
            val pauseStorageReady = ensureQueuePauseRecovery()
            val pauseStatus = if (pauseStorageReady) queuePauseStore.status(id.toString()) else QueuePauseStatus.UNAVAILABLE
            if (pauseStatus == QueuePauseStatus.UNAVAILABLE ||
                automaticWakeHoldStore.status(id.toString()) == QueuePauseStatus.UNAVAILABLE) {
                addError(IllegalStateException("队列保护记录暂时不可用，自动消息已暂停，原记录未被清空。"), id)
            }
            ConversationSession(
                id = id,
                initial = Conversation.ofId(
                    id = id,
                    assistantId = settings.getCurrentAssistant().id
                ),
                scope = appScope,
                onIdle = { removeSession(it) },
                onGenerationFinished = { id, cause ->
                    val session = sessions[id]
                    if(cause==null && BuildConfig.ORBIS_ENABLED) session?.state?.value?.let {conversation ->
                        if(!conversation.isConsultation) conversation.currentMessages.lastOrNull()?.takeIf {it.role==MessageRole.ASSISTANT && !it.orbisBodyDriveReply}?.let {message ->
                            appScope.launch(Dispatchers.IO) {runCatching {
                                me.rerere.rikkahub.data.orbis.plugins.emitPluginMessage(context,conversation.assistantId.toString(),id.toString(),"message.assistant",message)
                            }}
                        }
                    }
                    if (cause != null && !cause.isSavedVoiceInterruption()) session?.messageQueue?.pause()
                    if (session?.state?.value?.currentMessages?.any { message ->
                            message.parts.any { it is UIMessagePart.Tool && it.isPending }
                        } == true) {
                        session.messageQueue.failReplyWaiters(context.getString(R.string.chat_page_voice_tool_approval))
                    }
                    appScope.launch { dispatchNextQueuedMessage(id) }
                },
                messageQueue = MessageQueue(
                    initiallyPaused = pauseStatus != QueuePauseStatus.UNPAUSED,
                    onPauseChanged = { paused -> persistQueuePause(id, paused) },
                ),
            ).also {
                it.gatewayRecoveryBlocked = try {
                    !mayRecoverWithoutGatewayOwner(false, gatewayRecoveryHoldStore.status(id.toString()), false,
                        automaticWakeHoldStore.pauseReason(id.toString()))
                } catch (_: Exception) { true }
                _sessionsVersion.value++
                Log.i(TAG, "createSession: $id (total: ${sessions.size + 1})")
            }
        }
    }

    private fun removeSession(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        // Idle eviction would replace the exact owner required for a later gateway IDLE check.
        if (session.isInUse || endedGatewayRecoveries[conversationId].orEmpty().any { owner ->
                retainGatewaySessionForRecovery(session, session.state.value.assistantId,
                    owner.session, owner.assistantId, owner.settled)
            }) {
            Log.d(TAG, "removeSession: skipped $conversationId (still in use)")
            return
        }
        if (sessions.remove(conversationId, session)) {
            session.cleanup()
            _sessionsVersion.value++
            Log.i(TAG, "removeSession: $conversationId (remaining: ${sessions.size})")
        }
    }

    // ---- 引用管理 ----

    fun addConversationReference(conversationId: Uuid) {
        getOrCreateSession(conversationId).acquire()
    }

    fun removeConversationReference(conversationId: Uuid) {
        sessions[conversationId]?.release()
    }

    private fun launchWithConversationReference(
        conversationId: Uuid,
        block: suspend () -> Unit
    ): Job = appScope.launch {
        addConversationReference(conversationId)
        try {
            block()
        } finally {
            removeConversationReference(conversationId)
        }
    }

    // ---- 对话状态访问 ----

    fun getConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).state
    }

    /** UI sees the independent lane; old producers only see their original session state. */
    fun getDisplayedConversationFlow(conversationId: Uuid): StateFlow<Conversation> {
        return getOrCreateSession(conversationId).displayedState
    }

    fun getDisplayedConversationSnapshot(conversationId: Uuid): Conversation =
        getOrCreateSession(conversationId).displayedSnapshot()

    /** A read-only Web subscription must not queue behind an old disk finalizer
     * when the phone already has an initialized, live conversation to display. */
    suspend fun initializeDisplayedConversation(conversationId: Uuid) {
        if (sessions[conversationId]?.isInitialized != true)
            initializeConversation(conversationId, selectAssistant = false)
    }

    fun getHumanContinuationNotice(conversationId: Uuid): Flow<String?> =
        getOrCreateSession(conversationId).humanContinuation.flatMapLatest { lane ->
            if (lane == null) flowOf(null) else combine(lane.notice, lane.contextNotice) { save, context -> "$save\n$context" }
        }

    /** Only an unsuccessful save needs a brief UI warning, never ordinary recovery status. */
    fun getHumanContinuationPersistenceWarning(conversationId: Uuid): Flow<String?> =
        getOrCreateSession(conversationId).humanContinuation.flatMapLatest { lane ->
            lane?.persistenceWarning ?: flowOf(null)
        }

    fun getGenerationJobStateFlow(conversationId: Uuid): Flow<Job?> {
        val session = sessions[conversationId] ?: return flowOf(null)
        return session.displayedGenerationJob
    }

    /** Returns true while [conversationId] has any in-flight generation, tool continuation, or pending submission. */
    fun isConversationTurnBusy(conversationId: Uuid): Boolean {
        val session = sessions[conversationId] ?: return false
        return synchronized(session) {
            session.hasUnfinishedJobs() ||
                session.submittingMessage != null ||
                session.displayedJobSnapshot()?.isCompleted == false ||
                session.humanContinuation.value?.job?.value?.isCompleted == false ||
                session.externalAssistantAppendInProgress ||
                session.manualContextWriteInProgress ||
                queueControls.isResetting(session.id)
        }
    }

    /** Non-mutating check of whether an automated co-play turn is blocked by preserved user state (editing, pending tool approval, pause/recovery). */
    internal fun peekAutomatedCoPlayBlockReason(conversationId: Uuid): String? {
        if (isReasoningOptimizationRunning(conversationId)) {
            return "思考链整理中，棋步暂未发送，请整理完再试。"
        }
        val session = sessions[conversationId] ?: return null
        val admission = synchronized(session) { evaluateSessionCoPlayAdmissionLocked(session) }
        return (admission as? me.rerere.rikkahub.data.orbis.AutomatedCoPlayAdmission.Blocked)?.reason
    }

    /** Ensures [conversationId] has finished loading history from storage before automated co-play admission checks. */
    suspend fun ensureConversationInitializedForCoPlay(conversationId: Uuid) {
        val session = getOrCreateSession(conversationId)
        if (!session.isInitialized) {
            runCatching { initializeDisplayedConversation(conversationId) }
        }
    }

    private fun evaluateSessionCoPlayAdmissionLocked(
        session: ConversationSession,
    ): me.rerere.rikkahub.data.orbis.AutomatedCoPlayAdmission {
        val queueState = session.messageQueue.state.value
        val lane = session.humanContinuation.value
        val hasLane = lane != null
        val displayedMessages = lane?.state?.value?.currentMessages
        val hasPendingApproval = session.state.value.currentMessages.any {
            it.getTools().any { tool -> !tool.isExecuted }
        } || (displayedMessages != null && displayedMessages.any {
            it.getTools().any { tool -> !tool.isExecuted }
        })
        return me.rerere.rikkahub.data.orbis.evaluateAutomatedCoPlayAdmission(
            sessionInitialized = session.isInitialized,
            reasoningOptimizing = isReasoningOptimizationRunning(session.id),
            hasActiveTurnOrWrite = session.hasUnfinishedJobs() ||
                session.submittingMessage != null ||
                session.displayedJobSnapshot()?.isCompleted == false ||
                lane?.job?.value?.isCompleted == false ||
                session.externalAssistantAppendInProgress ||
                session.manualContextWriteInProgress ||
                queueControls.isResetting(session.id),
            hasPendingToolApproval = hasPendingApproval,
            hasEditingQueuedMessage = queueState.messages.any { it.isEditing },
            queuePaused = queueState.paused,
            hasUnheldQueuedMessages = queueState.messages.any { it.recoveryHeldReason == null },
            boundaryBlocked = boundaryPaused(session) || boundaryModelDisabled(session),
            recoveryBlockedWithoutLane = session.generationRecoveryBlocked && !hasLane,
            gatewayBlockedWithoutLane = gatewaySubmissionBlocked(session.id) && !hasLane,
            automaticWakeHoldBlocked = automaticWakeHoldStore.status(session.id.toString()) != QueuePauseStatus.UNPAUSED,
        )
    }

    /**
     * Atomically verifies idle state & dispatches an automated co-play turn inside [session]'s lock.
     * - Never preempts an active generation / continuation / manual chat (returns BusyRetryLater).
     * - Never enqueues behind an editing or paused MessageQueue head or cancels pending tool approvals (returns Blocked).
     * - Returns Dispatched(job) tracking this exact run so callers never rely on timeout guesses.
     */
    internal fun submitAutomatedCoPlayTurnIfIdle(
        conversationId: Uuid,
        content: List<UIMessagePart>,
    ): me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission {
        if (content.isEmptyInputMessage()) {
            return me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission.Blocked("棋步内容为空，未发送。")
        }
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            when (val admission = evaluateSessionCoPlayAdmissionLocked(session)) {
                me.rerere.rikkahub.data.orbis.AutomatedCoPlayAdmission.BusyRetryLater ->
                    return me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission.BusyRetryLater
                is me.rerere.rikkahub.data.orbis.AutomatedCoPlayAdmission.Blocked ->
                    return me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission.Blocked(admission.reason)
                me.rerere.rikkahub.data.orbis.AutomatedCoPlayAdmission.Ready -> Unit
            }
            if (!tryClearReasoningOptimizationOnNewChat(conversationId)) {
                return me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission.BusyRetryLater
            }
            if (session.humanContinuation.value != null) {
                val job = startHumanContinuation(
                    session,
                    QueuedMessage(
                        parts = content.toList(),
                        answer = true,
                        orbisUserMessageTime = captureHumanMessageTime(session),
                        audioAnalysisConfig = captureAudioAnalysisConfig(session, content),
                    ),
                )
                return me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission.Dispatched(job)
            }
            val messageId = Uuid.random()
            val freshPermit = issueFreshHumanPermit(session, messageId)
            session.messageQueue.enqueue(
                parts = content,
                answer = true,
                id = messageId,
                orbisUserMessageTime = captureHumanMessageTime(session),
                freshHumanInputPermit = freshPermit,
                audioAnalysisConfig = captureAudioAnalysisConfig(session, content),
                automatedCoPlayTurn = true,
            )
            val job = dispatchNextQueuedMessage(conversationId)
            if (job == null) {
                // Fail-closed rollback inside the same session lock: never leave a zombie game move in MessageQueue.
                session.messageQueue.remove(messageId)
                return me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission.Blocked(
                    "聊天窗口当前无法立即派发棋步，已保留原队列状态。"
                )
            }
            return me.rerere.rikkahub.data.orbis.OrbisCoPlayTurnSubmission.Dispatched(job)
        }
    }

    /**
     * Suspends until all currently running generation / continuation jobs for [conversationId]
     * finish cleanly, so automated same-conversation game turns never overlap an active tool
     * continuation on upstream gateways. Manual human chat keeps normal interruption semantics.
     */
    suspend fun awaitConversationTurnIdle(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        while (true) {
            val jobs = synchronized(session) {
                buildList<Job> {
                    session.displayedJobSnapshot()?.takeIf { !it.isCompleted }?.let(::add)
                    session.humanContinuation.value?.job?.value?.takeIf { !it.isCompleted }?.let(::add)
                    session.unfinishedJobsSnapshot().forEach(::add)
                }.distinct()
            }
            if (jobs.isNotEmpty()) {
                jobs.forEach { it.join() }
                continue
            }
            val stillBusy = synchronized(session) {
                session.submittingMessage != null ||
                    session.externalAssistantAppendInProgress ||
                    session.manualContextWriteInProgress ||
                    queueControls.isResetting(session.id)
            }
            if (!stillBusy) break
            kotlinx.coroutines.delay(50L)
        }
    }

    fun getProcessingStatusFlow(conversationId: Uuid): StateFlow<String?> {
        return getOrCreateSession(conversationId).processingStatus
    }

    fun getGenerationStartedAtFlow(conversationId: Uuid): StateFlow<Long?> {
        return getOrCreateSession(conversationId).generationStartedAt.asStateFlow()
    }

    fun getConversationJobs(): Flow<Map<Uuid, Job?>> {
        return _sessionsVersion.flatMapLatest {
            val currentSessions = sessions.values.toList()
            if (currentSessions.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(currentSessions.map { s ->
                    s.displayedGenerationJob.map { job -> s.id to job }
                }) { pairs ->
                    pairs.filter { it.second != null }.toMap()
                }
            }
        }
    }

    val boundaryHost get() = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.get(context)
    suspend fun requestBoundaryResume(conversationId: Uuid, revision: Long, text: String): String =
        withContext(Dispatchers.Main.immediate) {
            val requestText = text.trim()
            require(requestText.isNotEmpty() && requestText.length <= 20_000) { "请填写继续申请（最多 20000 字）。" }
            val session = getOrCreateSession(conversationId)
            session.withRefSuspend {
                if (!session.isInitialized) initializeConversation(conversationId, selectAssistant = false)
                val reply = CompletableDeferred<String?>()
                var requestJob: Job? = null
                suspend fun submit(current: ConversationSession, independent: Boolean): QueuedMessage {
                    val conversation = current.displayedSnapshot()
                    val owner = conversation.assistantId.toString()
                    val settings = settingsStore.settingsFlow.value
                    val assistant = settings.getAssistantById(conversation.assistantId) ?: error("当前 AI 不存在")
                    val modelId = boundaryModelId(assistant, settings.chatModelId)
                    val model = settings.findModelById(modelId) ?: error("暂无可用模型处理申请")
                    check(boundaryHost.permits(owner, "model", model.id.toString())) { "暂无可用模型处理申请" }
                    check(model.findProvider(settings.providers) != null) { "暂无可用模型处理申请" }
                    check(conversationRepo.getConversationById(conversationId)?.assistantId == conversation.assistantId) {
                        "继续申请所属 AI 已变化，本次未发送。"
                    }
                    if (!independent) check(!gatewaySubmissionBlocked(conversationId)) { "旧轮仍在核对，暂未提交申请。" }
                    // Claims only this new request; it does not resume ordinary input, old queues or tools.
                    boundaryHost.claimRecovery(owner, conversationId.toString(), revision)
                    return QueuedMessage(parts = listOf(UIMessagePart.Text("【申请继续】\n$requestText")),
                        reply = reply, acknowledgeSafetyHold = false,
                        orbisUserMessageTime = captureHumanMessageTime(current), boundaryRecoveryRevision = revision,
                        boundaryRecoveryAssistantId = conversation.assistantId)
                        .also { queued ->
                            try {
                                if (independent) {
                                    requestJob = startHumanContinuation(current, queued).also { job ->
                                        job.invokeOnCompletion {
                                            runCatching { boundaryHost.finishRecovery(owner, conversationId.toString(), revision) }
                                                .onFailure { Log.w(TAG, "Could not release completed boundary request claim", it) }
                                        }
                                    }
                                } else {
                                    current.submittingMessage = queued
                                    requestJob = sendQueuedMessage(current, queued)
                                }
                            }
                            catch (failure: Throwable) {
                                if (current.submittingMessage?.id == queued.id) current.submittingMessage = null
                                boundaryHost.finishRecovery(owner, conversationId.toString(), revision)
                                throw failure
                            }
                        }
                }
                // A continue request is new human input in the displayed conversation. It must
                // not retire the independent lane or wait for its unrelated old history writer.
                val input = if (needsHumanContinuation(session, freshHumanInput = true)) submit(session, independent = true)
                    else withWritableHistory(conversationId) { submit(it, independent = false) }
                reply.await()
                requestJob?.join()
                me.rerere.rikkahub.data.orbis.boundary.boundaryRecoveryResult(
                    session.displayedSnapshot().currentMessages, input.id,
                    boundaryHost.pause(input.boundaryRecoveryAssistantId.toString(), conversationId.toString()))
            }
        }
    private fun boundaryPaused(session: ConversationSession): Boolean = boundaryHost.pause(
        session.state.value.assistantId.toString(), session.id.toString()) != null
    private fun boundaryModelDisabled(session: ConversationSession): Boolean {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(session.state.value.assistantId) ?: return false
        val id = boundaryModelId(assistant, settings.chatModelId) ?: return false
        return !boundaryHost.permits(assistant.id.toString(), "model", id.toString())
    }
    private fun boundaryModelId(assistant: Assistant, fallback: Uuid?): Uuid? =
        boundaryHost.state(assistant.id.toString()).takeIf { "model" in it.grants }?.modelOverride
            ?.let { runCatching { Uuid.parse(it) }.getOrNull() } ?: assistant.chatModelId ?: fallback

    private fun launchGenerationJob(
        conversationId: Uuid,
        keepAliveInBackground: Boolean = true,
        freshHumanInput: QueuedMessage? = null,
        block: suspend () -> Unit,
    ): Job {
        val current = getOrCreateSession(conversationId)
        return appScope.launch(current.writeFence.context(), start = CoroutineStart.LAZY) {
            current.writeFence.requireCurrent()
            val generationOwner = ChatGenerationOwner(checkNotNull(kotlin.coroutines.coroutineContext[Job]))
            if (!current.isInitialized) initializeConversation(conversationId, selectAssistant = false)
            // Only the durable notification receipt may grant this single job a pause exemption.
            val event = freshHumanInput?.orbisEventId?.let { orbisEvents.inbox.get(it) }
            val wake = event?.takeIf { it.wake && it.attemptStarted && nativeSentinels.mayDeliver(it) &&
                orbisEvents.inbox.targetStillMatches(it) && it.conversationId == conversationId.toString() &&
                it.assistantId == current.state.value.assistantId.toString() &&
                conversationRepo.getConversationById(conversationId)?.assistantId?.toString() == it.assistantId
            }?.let { BoundaryWakePermit.capture(boundaryHost.state(it.assistantId), it.assistantId, it.conversationId, System.currentTimeMillis()) }
            withContext(generationOwner + (wake ?: kotlin.coroutines.EmptyCoroutineContext) +
                boundaryHost.requestContext(current.state.value.assistantId.toString(), conversationId.toString(),
                    freshHumanInput?.boundaryRecoveryRevision, wake)) {
            withGatewayInputAdmission(freshHumanInput,
                awaitHistory = { getOrCreateSession(conversationId).orbisPromptEditMutex.withLock { Unit } },
                isBlocked = { gatewaySubmissionBlocked(conversationId, it) }) {
                if (!keepAliveInBackground) block() else {
                    val generationId = Uuid.random()
                    val foregroundStarted = ChatGenerationForegroundService.acquire(
                        context = context, generationId = generationId, conversationId = conversationId)
                    try { block() } finally {
                        if (foregroundStarted) ChatGenerationForegroundService.release(context, generationId)
                    }
                }
            }
            }
        }
    }

    // ---- 初始化对话 ----

    /** Human-only rescue entry, usable before a malformed conversation can initialize.
     * New generation jobs wait on this same edit mutex. Nothing here resumes a queue/tool. */
    suspend fun <T> withEmergencyRecoveryLock(
        conversationId: Uuid,
        prepareWrite: Boolean = false,
        action: suspend () -> T,
    ): T = withContext(Dispatchers.Main.immediate) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            session.orbisPromptEditMutex.withLock {
                check(sessions.values.none { it.isGenerating || it.getJob() != null } &&
                    !OrbisVoiceCallRuntime.get(context).callState.value.isActive) {
                    "请先结束所有回复生成和通话，再检查或修复；当前未改动聊天。"
                }
                if (prepareWrite) {
                    session.messageQueue.pause()
                    session.generationRecoveryBlocked = true
                    // A stale initialized page must not save over the exact repaired row.
                    session.isInitialized = false
                }
                val result = action()
                if (prepareWrite) {
                    val committed = checkNotNull(conversationRepo.getConversationById(conversationId))
                    // Do not run normal attachment cleanup or any broader save in rescue.
                    session.state.update { committed }
                    // Leave uninitialized: next normal open validates/settles the retained
                    // checkpoint and its safety hold, without re-running external tools.
                }
                result
            }
        }
    }

    suspend fun initializeConversation(conversationId: Uuid, selectAssistant: Boolean = true) {
        val session = getOrCreateSession(conversationId)
        session.orbisPromptEditMutex.withLock {
            // Read after obtaining the lock. A delayed initializer cannot replace a newer commit.
            if (session.isInitialized) {
                if (selectAssistant) settingsStore.updateAssistant(session.state.value.assistantId)
                if (reasoningOptimizationStates.value[conversationId]?.checkpointReadFailed == true) {
                    restoreReasoningResumeCheckpointAsync(session.state.value)
                }
                return@withLock
            }
            val conversation = conversationRepo.getConversationById(conversationId)?.let { stored ->
                try {
                    withContext(Dispatchers.IO) {
                        repairCompactionVoiceMetadata(stored, humanContinuationJournal,
                            read = { conversationRepo.getConversationById(conversationId) },
                            commit = conversationRepo::commitHumanContinuation)
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    addError(failure, conversationId)
                    // A CAS may have committed before its acknowledgement/cleanup failed.
                    // Always reload Room; never publish the pre-repair or old journal tail.
                    conversationRepo.getConversationById(conversationId)
                }
            }
            if (conversation != null) {
                val continuation = try {
                    withContext(Dispatchers.IO) {
                        val result = humanContinuationJournal.recoverForSession(conversation,
                            generationJournal::provesInFlightBaseline,
                            mayPreserveConflict = { session.humanContinuation.value == null &&
                                !session.hasUnfinishedJobs() && session.submittingMessage == null },
                            beforeRetireConflict = {
                                requireAutomaticRecoveryHold { holdAutomaticWakes(session, "continuation_conflict_preserved") }
                            })
                        if (result.conflictPreserved) addError(IllegalStateException(
                            "旧续聊副本与当前历史不一致，已单独保留并纳入备份，未覆盖或自动合并聊天。新消息将重新核对保存。"), conversationId)
                        result.recovery?.let { original ->
                            try {
                                val localized = localizeUnstoredContinuationImages(original, conversation,
                                    filesManager::localizeInlineImages)
                                if (localized != original) humanContinuationJournal.checkpoint(
                                    localized.runId, localized.baseline, localized.snapshot)
                                localized
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (failure: Exception) {
                                // Keep displaying the validated original tail if file persistence fails.
                                addError(failure, conversationId)
                                original
                            }
                        }
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    addError(failure, conversationId)
                    null
                }
                if (continuation != null) {
                    // The independent human tail is newer than the old generation checkpoint.
                    // Restore it without executing anything, and leave Room/old receipts intact.
                    updateConversation(conversationId, conversation, restoreCommittedPrompt = true)
                    session.isInitialized = true
                    val laneBusy = synchronized(session) {
                        val lane = humanContinuationFor(session, continuation)
                        lane.requestSave()
                        session.hasUnfinishedJobs() || session.submittingMessage != null || lane.job.value?.isActive == true
                    }
                    reconcilePendingToolInboxEventsForConversation(
                        conversationId, continuation.snapshot.currentMessages, laneBusy, "stale_pending_tool_reconciled",
                    )
                    restoreReasoningResumeCheckpointAsync(conversation)
                    if (selectAssistant) settingsStore.updateAssistant(conversation.assistantId)
                    return@withLock
                }
                val recovered = recoverGenerationCheckpoint(session, conversation)
                updateConversation(conversationId, recovered, restoreCommittedPrompt = true)
                session.isInitialized = true
                val busy = synchronized(session) {
                    session.hasUnfinishedJobs() || session.submittingMessage != null ||
                        session.humanContinuation.value?.job?.value?.isActive == true
                }
                reconcilePendingToolInboxEventsForConversation(
                    conversationId, recovered.currentMessages, busy, "stale_pending_tool_reconciled",
                )
                restoreReasoningResumeCheckpointAsync(recovered)
                if (selectAssistant) settingsStore.updateAssistant(conversation.assistantId)
            } else {
                check(selectAssistant) { "event_target_missing" }
                // 新建对话, 并添加预设消息
                val currentSettings = settingsStore.settingsFlowRaw.first()
                val assistant = currentSettings.getCurrentAssistant()
                val newConversation = Conversation.ofId(
                    id = conversationId,
                    assistantId = assistant.id,
                    newConversation = true
                ).updateCurrentMessages(assistant.presetMessages)
                updateConversation(conversationId, newConversation, restoreCommittedPrompt = true)
                session.isInitialized = true
            }
        }
    }

    /** Caller holds the session edit mutex. Restore receipts only, never launch tools or a model. */
    private suspend fun recoverGenerationCheckpoint(
        session: ConversationSession,
        persisted: Conversation,
        voiceInterruption: VoiceBargeInCancellation? = null,
        preserveUnpausedQueueOnSafeFailure: Boolean = false,
        explicitFreshInput: Boolean = false,
    ): Conversation {
        // A public build may retain an internal build's Room rows; loading is not permission to recover them.
        if (persisted.isConsultation && !consultationFeature.enabled) return persisted
        return try {
            // Old releases may already have cleared the recovery journal. Preserve their
            // host-marked unknown tool outcome before treating a missing journal as clean.
            if (!session.isInitialized) {
                val migrationStatus = automaticWakeMigrationStore.status(persisted.id.toString())
                check(migrationStatus != QueuePauseStatus.UNAVAILABLE) { "automatic_legacy_migration_unavailable" }
                migrateLegacyAutomaticToolHoldOnce(
                    migrationDone = migrationStatus == QueuePauseStatus.PAUSED,
                    humanPaused = session.messageQueue.state.value.paused,
                    messages = persisted.currentMessages,
                    persistHold = { holdAutomaticWakes(session, "legacy_unknown_tool_result") },
                    persistMigrationDone = { automaticWakeMigrationStore.pause(persisted.id.toString(), "legacy_checked") },
                )
            }
            if (!withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(persisted.id) }) {
                if (voiceInterruption != null && canAcknowledgeVoiceInterruption(true, session.messageQueue.state.value.paused,
                        session.generationRecoveryBlocked, emptySet()))
                    voiceInterruption.partialSafelySaved = true
                return persisted
            }
            if (voiceInterruption == null && !preserveUnpausedQueueOnSafeFailure) session.messageQueue.pause()
            val recovery = withContext(Dispatchers.IO) {
                generationJournal.discardSupersededByDurableEpoch(persisted)
                // An interrupted baseline may already be wholly saved before independent
                // human replies were appended. Acknowledge it without merging or replaying.
                generationJournal.clearContainedInDurableContinuation(persisted)
                try {
                    generationJournal.recover(persisted, allowAlreadyCommittedTail = explicitFreshInput)
                } catch (failure: me.rerere.rikkahub.data.ai.checkpoint.GenerationCheckpointException) {
                    if (!preserveGenerationConflict(session, persisted)) throw failure
                    null
                }
            }
            if (recovery == null) {
                session.generationRecoveryBlocked = false
                if (voiceInterruption != null && canAcknowledgeVoiceInterruption(true, session.messageQueue.state.value.paused,
                        session.generationRecoveryBlocked, emptySet())) voiceInterruption.partialSafelySaved = true
                return persisted
            }
            if (recovery.unknownToolIds.isNotEmpty()) {
                session.messageQueue.pause()
                // Never erase the only durable unknown-tool evidence until its independent
                // automatic safety hold is verified on disk (RAM uncertainty does not survive death).
                requireAutomaticRecoveryHold {
                    holdAutomaticWakes(session, "unknown_tool_result")
                }
            }
            if (recovery.changed) {
                conversationRepo.updateConversation(recovery.conversation,
                    requireExistingOwner = persisted.assistantId)
            }
            val stored = checkNotNull(conversationRepo.getConversationById(persisted.id))
            withContext(Dispatchers.IO) {
                generationJournal.clearAfterDurableCommit(recovery.handle, stored,
                    allowAlreadyCommittedTail = explicitFreshInput)
            }
            session.generationRecoveryBlocked = false
            if (voiceInterruption != null && canAcknowledgeVoiceInterruption(true, session.messageQueue.state.value.paused,
                    session.generationRecoveryBlocked, recovery.unknownToolIds)) {
                voiceInterruption.partialSafelySaved = true
                return stored
            }
            if (preserveUnpausedQueueOnSafeFailure && recovery.unknownToolIds.isEmpty()) return stored
            addError(IllegalStateException(if (recovery.unknownToolIds.isEmpty())
                "已恢复上次中断时保存的回复；旧生成和队列没有自动继续。"
            else "已恢复上次回复和已保存的工具结果；部分工具外部结果未知，请先核对，未自动重试。"), persisted.id)
            stored
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            session.messageQueue.pause()
            session.generationRecoveryBlocked = true
            holdAutomaticWakes(session, "recovery_conflict")
            addError(IllegalStateException("上次回复恢复记录与当前聊天暂不能安全合并，已保留两份记录并暂停生成，请勿清除数据。"), persisted.id)
            Log.w(TAG, "Generation recovery refused (${failure.javaClass.simpleName}; " +
                "code=${me.rerere.rikkahub.data.ai.checkpoint.checkpointDiagnostic(failure)}); private data withheld")
            persisted
        }
    }

    /** Called only after the previous generation has ended, before mutating its conversation. */
    private fun preserveGenerationConflict(session: ConversationSession, persisted: Conversation): Boolean {
        val preserved = generationJournal.preserveIncompatible(persisted,
            mayRetire = { !session.hasUnfinishedJobs() && session.submittingMessage == null &&
                !session.manualContextWriteInProgress && !gatewayStopInFlight.contains(session.id) },
            beforeRetire = {
                requireAutomaticRecoveryHold { holdAutomaticWakes(session, "generation_conflict_preserved") }
            })
        if (preserved) addError(IllegalStateException(
            "旧回复恢复副本与当前历史不一致，已单独保留并纳入备份；当前聊天未被覆盖，旧工具不会自动重跑。"), persisted.id)
        return preserved
    }

    private fun retireGenerationAfterContinuation(session: ConversationSession, persisted: Conversation) {
        generationJournal.preserveAfterDurableContinuation(persisted,
            mayRetire = { (session.humanContinuation.value != null || !session.hasUnfinishedJobs()) &&
                session.submittingMessage == null && !session.manualContextWriteInProgress },
            beforeRetire = { requireAutomaticRecoveryHold {
                holdAutomaticWakes(session, "interrupted_continuation_saved")
            } })
    }

    /** Called only after the previous generation has ended, before mutating its conversation. */
    private suspend fun settlePreviousGeneration(session: ConversationSession, explicitFreshInput: Boolean = false) {
        session.orbisPromptEditMutex.withLock {
            if (withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(session.id) }) {
                val persisted = checkNotNull(conversationRepo.getConversationById(session.id))
                val recovered = recoverGenerationCheckpoint(session, persisted, explicitFreshInput = explicitFreshInput)
                updateConversation(session.id, recovered, restoreCommittedPrompt = true)
            } else if (explicitFreshInput && session.generationRecoveryBlocked) {
                // Absence of a file alone does not prove a saved reply. This explicit reset
                // has joined all producers; prove Room matches before releasing the RAM latch.
                check(queueControls.isResetting(session.id) && !session.hasUnfinishedJobs() &&
                    session.submittingMessage == null && !session.manualContextWriteInProgress)
                val persisted = checkNotNull(conversationRepo.getConversationById(session.id))
                check(sameDurableGenerationSnapshot(session.state.value, persisted)) {
                    "可见回复与已保存记录仍不一致，未丢弃未保存内容。"
                }
                check(gatewayRecoveryHoldStore.status(session.id.toString()) != QueuePauseStatus.UNAVAILABLE)
                // Preserve uncertainty about old external effects, even if its earlier hold
                // write failed. Fresh human input must not reactivate old automatic work.
                requireAutomaticRecoveryHold { holdAutomaticWakes(session, "local_recovery_rechecked") }
                check(!withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(session.id) })
                updateConversation(session.id, persisted, restoreCommittedPrompt = true)
                session.generationRecoveryBlocked = false
            }
            check(!session.generationRecoveryBlocked) {
                "回复恢复记录待核对，暂不开始新请求；原聊天与恢复文件均保留。"
            }
        }
    }

    // ---- 发送消息 ----

    fun getMessageQueueFlow(conversationId: Uuid): StateFlow<MessageQueueState> =
        getOrCreateSession(conversationId).messageQueue.state

    fun removeQueuedMessage(conversationId: Uuid, messageId: Uuid) {
        sessions[conversationId]?.messageQueue?.remove(messageId)?.let { removed ->
            cleanupQueuedAttachments(removed)
            removed.orbisEventId?.let { id -> appScope.launch(Dispatchers.IO) {
                orbisEvents.inbox.mark(id, "failed", "withdrawn_by_user")
            } }
        }
        dispatchNextQueuedMessage(conversationId)
    }

    fun beginEditQueuedMessage(conversationId: Uuid, messageId: Uuid): QueuedMessage? =
        sessions[conversationId]?.messageQueue?.beginEdit(messageId)

    fun finishEditQueuedMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>? = null
    ) {
        val session = sessions[conversationId] ?: return
        synchronized(session) {
            val permit = if (parts != null && freshHumanStatus(session).requiresFreshPermit()) {
                if (!freshHumanReady(session)) return
                issueFreshHumanPermit(session, messageId)
            } else null
            session.messageQueue.finishEdit(messageId, parts, permit,
                audioAnalysisConfig = parts?.let { captureAudioAnalysisConfig(session, it) })?.let(::cleanupQueuedAttachments)
            if (permit != null) session.messageQueue.resume()
        }
        dispatchNextQueuedMessage(conversationId)
    }

    private fun cleanupQueuedAttachments(previous: QueuedMessage) {
        val candidates = previous.parts.localFileUrls()
        if (candidates.isEmpty()) return
        appScope.launch {
            try {
                // 未打开的会话及未选中的分支也可能引用同一附件。
                val persistedReferences =
                    candidates.filter { conversationRepo.hasFileReference(it) }.toSet()
                // 数据库查询挂起期间队列可能已推进，删除前重新读取内存引用。
                val currentSessions = sessions.values.toList()
                val unusedFiles = unreferencedQueuedAttachmentUrls(
                    previous = previous,
                    conversations = currentSessions.flatMap { listOfNotNull(it.state.value, it.humanContinuation.value?.state?.value) },
                    pendingMessages = currentSessions.flatMap {
                        it.messageQueue.state.value.messages + it.automaticWakeQueue.pending + listOfNotNull(it.submittingMessage)
                    },
                ) - persistedReferences
                if (unusedFiles.isNotEmpty()) {
                    filesManager.deleteChatFiles(unusedFiles.map { it.toUri() })
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                // 无法确认引用时保留文件，避免误删。
                Log.w(TAG, "Failed to clean queued attachments", e)
            }
        }
    }

    fun resumeMessageQueue(conversationId: Uuid) {
        // Legacy callers share the same safety path; a plain unpause is no longer an escape hatch.
        appScope.launch { recoverMessageQueue(conversationId) }
    }

    internal data class FutureAutomaticWakeRecoveryInspection(
        val needed: Boolean,
        val reasonLabels: List<String>,
        val explicitLocalHoldReason: String? = null,
        val hasTransportHold: Boolean = false,
    )

    private fun futureWakeGatewayProtection(conversationId: Uuid): FutureWakeGatewayProtection {
        val id = conversationId.toString()
        return FutureWakeGatewayProtection(
            hold = gatewayRecoveryHoldStore.status(id),
            scope = gatewayRecoveryScopeStore.summary(id),
            sessionBlocked = sessions[conversationId]?.gatewayRecoveryBlocked == true,
            hasUnsettledEndedGateway = hasUnsettledEndedGateway(conversationId),
        )
    }

    /** Presentation only. Read-only inspection of why a conversation requires recovery review. */
    internal fun inspectFutureAutomaticWakeRecovery(conversationId: Uuid): FutureAutomaticWakeRecoveryInspection = try {
        val id = conversationId.toString()
        val labels = mutableListOf<String>()
        val freshReason = freshHumanRecoveryStorage.pauseReason(id)
        val autoEvidence = automaticWakeHoldStore.readStrictEvidence(id)
        val guardStatus = futureAutomaticWakeRecoveryGuard.status(id)
        val gateway = futureWakeGatewayProtection(conversationId)
        val hasTransportHold = gateway.needsReview
        gateway.reasonLabel?.let { labels += it }
        val explicitLocalHoldReason = when (autoEvidence) {
            StrictPauseEvidence.Clear -> null
            StrictPauseEvidence.UncertainOrUnavailable -> {
                labels += "自动唤醒保护记录暂时不可读"
                null
            }
            is StrictPauseEvidence.Held -> {
                if (autoEvidence.reason != "gateway_terminal_unconfirmed" || !hasTransportHold) {
                    automaticWakeHoldReasonLabel(autoEvidence.reason)?.let { labels += it }
                }
                autoEvidence.reason.takeIf(::isExplicitLocalAutomaticHoldReason)
            }
        }
        if (freshReason != null && !hasTransportHold && explicitLocalHoldReason == null) {
            labels += "旧轮分离态保护尚未解除（可点恢复检查）"
        }
        if (guardStatus != QueuePauseStatus.UNPAUSED) {
            labels += "上次恢复记录尚未确认落盘"
        }
        val needed = freshReason != null ||
            autoEvidence !is StrictPauseEvidence.Clear ||
            guardStatus != QueuePauseStatus.UNPAUSED ||
            hasTransportHold
        FutureAutomaticWakeRecoveryInspection(
            needed = needed,
            reasonLabels = labels.distinct(),
            explicitLocalHoldReason = explicitLocalHoldReason,
            hasTransportHold = hasTransportHold,
        )
    } catch (_: Exception) {
        FutureAutomaticWakeRecoveryInspection(
            needed = true,
            reasonLabels = listOf("保护记录暂时不可读，请检查本机存储"),
        )
    }

    /** Presentation only. Do not create an uninitialized session with the current UI's assistant. */
    fun futureAutomaticWakeRecoveryNeeded(conversationId: Uuid): Boolean =
        inspectFutureAutomaticWakeRecovery(conversationId).needed

    /** Caller owns a local admission barrier. Only fresh authenticated IDLE evidence is accepted.
     * No legacy queue recovery, stop endpoint, human queue resume, model or tool is called here.
     */
    private suspend fun refreshIdleGatewayForAutomaticWake(
        session: ConversationSession, explicitHuman: Boolean, review: GatewayConflictReview? = null,
        onReviewFailure: ((String) -> Unit)? = null,
        onSingleLaneFailure: ((String) -> Unit)? = null,
        onUnsupportedRoutesDetected: ((List<UnsupportedGatewayRoute>) -> Unit)? = null,
        acknowledgedLocalHoldReason: String? = null,
        acknowledgedUnsupportedFingerprints: Set<String> = emptySet(),
    ): Boolean {
        val id = session.id.toString()
        fun reportSingleLaneFailure(
            failure: SingleGatewayRecoveryFailure,
            routeLabel: String? = null,
            automaticHoldReason: String? = null,
            unsafeCustomFields: List<String> = emptyList(),
        ) {
            val notice = gatewaySingleLaneRecoveryNotice(failure, routeLabel, automaticHoldReason, unsafeCustomFields)
            if (review == null && onSingleLaneFailure != null) {
                onSingleLaneFailure(notice)
            } else if (review != null && onReviewFailure != null) {
                onReviewFailure(notice)
            }
        }
        if (review == null && onSingleLaneFailure != null) {
            val scopeSummary = gatewayRecoveryScopeStore.summary(id)
            if (scopeSummary == GatewayRecoveryScopeSummary.UNAVAILABLE ||
                gatewayRecoveryHoldStore.status(id) == QueuePauseStatus.UNAVAILABLE ||
                queuePauseStore.status(id) == QueuePauseStatus.UNAVAILABLE ||
                automaticWakeHoldStore.status(id) == QueuePauseStatus.UNAVAILABLE ||
                futureAutomaticWakeRecoveryGuard.status(id) == QueuePauseStatus.UNAVAILABLE
            ) {
                reportSingleLaneFailure(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE)
                return false
            }
            if (scopeSummary == GatewayRecoveryScopeSummary.CONFLICT) {
                reportSingleLaneFailure(SingleGatewayRecoveryFailure.CONFLICT)
                return false
            }
        }
        val before = session.state.value
        val settingsBefore = settingsStore.settingsFlow.value
        val assistant = settingsBefore.getAssistantById(before.assistantId) ?: run {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.ASSISTANT_OR_MODEL_MISSING)
            return false
        }
        val model = settingsBefore.findModelById(assistant.chatModelId ?: settingsBefore.chatModelId) ?: run {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.ASSISTANT_OR_MODEL_MISSING)
            return false
        }
        val provider = model.findProvider(settingsBefore.providers)?.copyProvider(models = emptyList()) ?: run {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.ASSISTANT_OR_MODEL_MISSING)
            return false
        }
        val routeLabel = ReviewRoute(provider, model).label()
        val fingerprint = threadRecoveryFingerprint(session.id, assistant, model, provider) ?: run {
            val unsafeFields = (
                orbisThreadRecoveryUnsafeCustomFields(assistant.customHeaders, assistant.customBodies) +
                    orbisThreadRecoveryUnsafeCustomFields(model.customHeaders, model.customBodies)
                ).distinct()
            val failure = if (unsafeFields.isNotEmpty()) {
                SingleGatewayRecoveryFailure.CUSTOM_OPTIONS_UNSAFE
            } else {
                SingleGatewayRecoveryFailure.ROUTE_UNAVAILABLE
            }
            reportSingleLaneFailure(failure, routeLabel, unsafeCustomFields = unsafeFields)
            return false
        }
        val scopeBefore = gatewayRecoveryScopeStore.status(id, fingerprint)
        val freshBefore = freshHumanRecoveryStore.status(id, before.assistantId.toString())
        val reviewedRoutes = if (review == null) null else {
            if (!explicitHuman || review.conversationId != session.id || review.assistantId != before.assistantId) {
                onReviewFailure?.invoke("原会话或助手归属已变化，请关闭弹窗刷新状态后重新核对。")
                return false
            }
            if (fingerprint != review.current) {
                onReviewFailure?.invoke("弹窗打开后当前模型或连接配置已变化，请关闭弹窗后重新核对。")
                return false
            }
            val liveHoldReason = runCatching { gatewayRecoveryHoldStore.pauseReason(id) }.getOrElse {
                reportSingleLaneFailure(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE)
                return false
            }
            if (!review.snapshot.isSingleScope && liveHoldReason != "gateway_terminal_unconfirmed") {
                onReviewFailure?.invoke("旧连接冲突保护标记已变更或已解除，请关闭弹窗刷新状态。")
                return false
            }
            val latest = if (review.snapshot.isSingleScope) {
                gatewayRecoveryScopeStore.singleSnapshot(id)
            } else {
                gatewayRecoveryScopeStore.conflict(id)
            } ?: run {
                onReviewFailure?.invoke("旧连接保护记录已清空或发生变化，请关闭弹窗刷新状态。")
                return false
            }
            val resolved = withContext(Dispatchers.Default) {
                resolveGatewayReview(latest, before.assistantId, settingsBefore, freshBefore)
            }
            if (resolved.check != review) {
                onReviewFailure?.invoke("核对期间旧连接列表或配置已发生变化，请关闭弹窗重新打开核对。")
                return false
            }
            resolved.routes
        }
        val gatewayBefore = gatewayRecoveryHoldStore.status(id)
        val automaticBefore = runCatching { automaticWakeHoldStore.pauseReason(id) }.getOrElse {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE)
            return false
        }
        val guardBefore = futureAutomaticWakeRecoveryGuard.status(id)
        val endedBefore = endedGatewayRecoveries[session.id]
        // A session kept alive for a pending check may since have been deleted or moved.
        val checkStoredOwner = explicitHuman && endedBefore.orEmpty().any { !it.settled }
        suspend fun storedOwnerMatches(): Boolean {
            if (!checkStoredOwner) return true
            return try {
                conversationRepo.getConversationSummaryOfAssistant(session.id, before.assistantId) != null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
        }
        val humanBefore = session.messageQueue.state.value
        val voiceRevision = voiceCalls.revision.value
        val calls = voiceCalls.list(conversationId = id, limit = 1000)
        fun capturedOwnersMatch(): Boolean = if (review != null) {
            endedBefore.orEmpty().all { old ->
                old.session === session && old.assistantId == before.assistantId &&
                    (old.settled || threadRecoveryFingerprint(session.id, assistant, old.model, old.provider)
                        ?.let { it in review.known || it == review.current } == true)
            }
        } else gatewayRecoveryOwnersMatch(
            currentSession = session, currentAssistantId = before.assistantId,
            expectedModel = model, currentModel = model,
            expectedProvider = provider, currentProvider = provider,
            capturedOwners = endedBefore.orEmpty().map { ended ->
                GatewayRecoveryCapturedOwner(ended.session, ended.assistantId,
                    ended.model, ended.provider, ended.settled)
            },
        )
        fun localReady(): Boolean = sessions[session.id] === session && session.isInitialized &&
            !before.isConsultation && capturedOwnersMatch() &&
            queueControls.isResetting(session.id) && !gatewayStopInFlight.contains(session.id) &&
            !session.hasUnfinishedJobs() && session.submittingMessage == null && !session.manualContextWriteInProgress &&
            !session.generationRecoveryBlocked && voiceRecovery.isCompleted &&
            calls.size < 1000 && calls.none { it.status in setOf(OrbisVoiceCallStatus.CONNECTING, OrbisVoiceCallStatus.ACTIVE) ||
                it.archiveStatus == OrbisVoiceArchiveStatus.GENERATING } && voiceCalls.revision.value == voiceRevision &&
            before.currentMessages.none { it.getTools().any { tool -> !tool.isExecuted } } &&
            gatewayBefore != QueuePauseStatus.UNAVAILABLE && guardBefore == QueuePauseStatus.UNPAUSED &&
            queuePauseStore.status(id) != QueuePauseStatus.UNAVAILABLE
        fun stillOwner(): Boolean = localReady() && session.state.value == before &&
            settingsStore.settingsFlow.value == settingsBefore && session.messageQueue.state.value == humanBefore &&
            gatewayRecoveryScopeStore.status(id, fingerprint) == scopeBefore &&
            (review == null || (
                (if (review.snapshot.isSingleScope) gatewayRecoveryScopeStore.singleSnapshot(id) else gatewayRecoveryScopeStore.conflict(id)) == review.snapshot &&
                    (review.snapshot.isSingleScope || runCatching { gatewayRecoveryHoldStore.pauseReason(id) }.getOrElse { return false } == "gateway_terminal_unconfirmed")
                )) &&
            freshHumanStatus(session) == freshBefore && gatewayRecoveryHoldStore.status(id) == gatewayBefore &&
            runCatching { automaticWakeHoldStore.pauseReason(id) }.getOrElse { return false } == automaticBefore &&
            futureAutomaticWakeRecoveryGuard.status(id) == guardBefore && endedGatewayRecoveries[session.id] === endedBefore
        val ready = if (review == null) {
            mayRefreshAutomaticWakeTransport(
                scope = scopeBefore,
                explicitHuman = explicitHuman,
                localReady = localReady(),
                freshStatus = freshBefore,
                automaticReason = automaticBefore,
                acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
            )
        } else {
            localReady() && freshBefore in setOf(FreshHumanRecoveryStatus.NONE, FreshHumanRecoveryStatus.ACTIVE,
                FreshHumanRecoveryStatus.DETACHED) && (if (acknowledgedLocalHoldReason != null) {
                explicitHuman && automaticHoldMatchesConfirmation(
                    automaticReason = automaticBefore,
                    acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
                    allowGatewayUnconfirmed = true,
                )
            } else {
                automaticHoldMatchesConfirmation(
                    automaticReason = automaticBefore,
                    acknowledgedLocalHoldReason = null,
                    allowGatewayUnconfirmed = true,
                )
            })
        }
        if (!ready) {
            if (review != null && onReviewFailure != null) {
                onReviewFailure(
                    classifyReviewedGatewayPreProbeFailure(
                        gatewayHoldStatus = gatewayBefore,
                        queuePauseStatus = queuePauseStore.status(id),
                        guardStatus = guardBefore,
                        freshStatus = freshBefore,
                        automaticHoldReason = automaticBefore,
                        acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
                        sessionInitialized = session.isInitialized,
                        voiceRecoveryCompleted = voiceRecovery.isCompleted,
                        generationRecoveryBlocked = session.generationRecoveryBlocked,
                        hasActiveLocalWork = session.hasUnfinishedJobs() || session.submittingMessage != null ||
                            session.manualContextWriteInProgress,
                        hasPendingTools = before.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } },
                        hasActiveCall = calls.size >= 1000 || calls.any {
                            it.status in setOf(OrbisVoiceCallStatus.CONNECTING, OrbisVoiceCallStatus.ACTIVE) ||
                                it.archiveStatus == OrbisVoiceArchiveStatus.GENERATING
                        },
                        capturedOwnersMatch = capturedOwnersMatch(),
                        routeLabel = routeLabel,
                    )
                )
            }
            if (review == null && onSingleLaneFailure != null) {
                reportSingleLaneFailure(
                    classifySingleGatewayPreProbeFailure(
                        scopeStatus = scopeBefore,
                        scopeSummary = gatewayRecoveryScopeStore.summary(id),
                        gatewayHoldStatus = gatewayBefore,
                        queuePauseStatus = queuePauseStore.status(id),
                        guardStatus = guardBefore,
                        freshStatus = freshBefore,
                        automaticHoldReason = automaticBefore,
                        generationRecoveryBlocked = session.generationRecoveryBlocked,
                        hasActiveLocalWork = session.hasUnfinishedJobs() || session.submittingMessage != null ||
                            session.manualContextWriteInProgress,
                        hasPendingTools = before.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } },
                        hasActiveCall = calls.size >= 1000 || calls.any {
                            it.status in setOf(OrbisVoiceCallStatus.CONNECTING, OrbisVoiceCallStatus.ACTIVE) ||
                                it.archiveStatus == OrbisVoiceArchiveStatus.GENERATING
                        },
                        capturedOwnersMatch = capturedOwnersMatch(),
                    ),
                    routeLabel,
                    automaticBefore,
                )
            }
            return false
        }
        if (!stillOwner()) {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.STATE_CHANGED, routeLabel)
            return false
        }
        if (withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(session.id) }) {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.UNFINISHED_CHECKPOINT, routeLabel)
            return false
        }
        if (!storedOwnerMatches() || !stillOwner()) {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.STATE_CHANGED, routeLabel)
            return false
        }
        val effectiveAckUnsupported = if (explicitHuman) acknowledgedUnsupportedFingerprints else emptySet()
        val idle = try {
            if (review != null && reviewedRoutes != null) {
                val labels = reviewedRoutes.mapValues { it.value.label() } + (fingerprint to ReviewRoute(provider, model).label())
                val outcome = reviewedGatewaysProbeOutcome(
                    review = review,
                    labels = labels,
                    stillOwner = ::stillOwner,
                    acknowledgedUnsupportedFingerprints = effectiveAckUnsupported,
                ) { fp ->
                    if (fp == fingerprint) gatewayThreadControl.probe(provider, model, id).state
                    else reviewedRoutes.getValue(fp).let { gatewayThreadControl.probe(it.provider, it.model, id).state }
                }
                when (outcome) {
                    ReviewedGatewayProbeOutcome.AllIdle -> true
                    is ReviewedGatewayProbeOutcome.UnsupportedRoutes -> {
                        onUnsupportedRoutesDetected?.invoke(outcome.routes)
                        onReviewFailure?.invoke(reviewedGatewayFailureNotice(outcome))
                        false
                    }
                    else -> {
                        onReviewFailure?.invoke(reviewedGatewayFailureNotice(outcome))
                        false
                    }
                }
            } else {
                val state = kotlinx.coroutines.withTimeoutOrNull(5_000) {
                    gatewayThreadControl.probe(provider, model, id).state
                }
                when {
                    state == OrbisGatewayThreadState.IDLE -> true
                    state == OrbisGatewayThreadState.UNSUPPORTED &&
                        explicitHuman &&
                        fingerprint in effectiveAckUnsupported &&
                        stillOwner() -> true
                    else -> {
                        if (state == OrbisGatewayThreadState.UNSUPPORTED && explicitHuman && stillOwner()) {
                            onUnsupportedRoutesDetected?.invoke(
                                listOf(
                                    UnsupportedGatewayRoute(
                                        fingerprint = fingerprint,
                                        label = routeLabel,
                                        isCurrent = true,
                                    )
                                )
                            )
                        }
                        if (onSingleLaneFailure != null) {
                            reportSingleLaneFailure(resolveSingleGatewayProbeFailure(state, stillOwner()), routeLabel)
                        }
                        false
                    }
                }
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            if (review == null && onSingleLaneFailure != null) {
                reportSingleLaneFailure(resolveSingleGatewayProbeFailure(null, stillOwner()), routeLabel)
            }
            false
        }
        if (!idle) return false
        if (!stillOwner()) {
            reportSingleLaneFailure(SingleGatewayRecoveryFailure.STATE_CHANGED, routeLabel)
            return false
        }
        return session.orbisPromptEditMutex.withLock {
            if (withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(session.id) }) {
                reportSingleLaneFailure(SingleGatewayRecoveryFailure.UNFINISHED_CHECKPOINT, routeLabel)
                return@withLock false
            }
            if (!storedOwnerMatches()) {
                reportSingleLaneFailure(SingleGatewayRecoveryFailure.STATE_CHANGED, routeLabel)
                return@withLock false
            }
            val committed = synchronized(session) {
                commitRecoveredGatewayLane(stillOwner = ::stillOwner,
                    establishTransportGuard = {
                        session.gatewayRecoveryBlocked = true
                        gatewayRecoveryHoldStore.pause(id, "gateway_terminal_unconfirmed")
                        check(gatewayRecoveryHoldStore.status(id) == QueuePauseStatus.PAUSED)
                    }, preservePreviousInputs = {
                        session.messageQueue.holdAllInputsForFreshRecovery()
                        session.automaticWakeQueue.holdAllForRecovery()
                    }, reconcileAutomaticHold = {
                        automaticWakeHoldStore.resumeIfReason(id, "gateway_terminal_unconfirmed")
                        if (explicitHuman && acknowledgedLocalHoldReason != null &&
                            acknowledgedLocalHoldReason == automaticBefore &&
                            isExplicitLocalAutomaticHoldReason(automaticBefore)
                        ) {
                            automaticWakeHoldStore.resumeIfReason(id, automaticBefore)
                        }
                    }, clearScope = {
                        when {
                            review == null -> gatewayRecoveryScopeStore.clearAfterConfirmedIdle(id, fingerprint)
                            review.snapshot.isSingleScope -> gatewayRecoveryScopeStore.clearAfterConfirmedIdle(id, review.snapshot.fingerprints.single())
                            else -> gatewayRecoveryScopeStore.clearReviewedConflict(review.snapshot)
                        }
                    },
                    clearFreshRestriction = { freshHumanRecoveryStore.clearAfterConfirmedIdle(id, before.assistantId.toString()) },
                    resumeHumanQueue = {}, // A sentinel must never start old human backlog.
                    clearTransportGuard = {
                        gatewayRecoveryHoldStore.resume(id)
                        check(gatewayRecoveryHoldStore.status(id) == QueuePauseStatus.UNPAUSED)
                    }, releaseMemory = {
                        session.gatewayRecoveryBlocked = false
                        freshHumanInputGates.remove(session.id)
                        if (endedBefore != null) endedGatewayRecoveries.remove(session.id, endedBefore)
                    })
            }
            if (!committed) reportSingleLaneFailure(SingleGatewayRecoveryFailure.STATE_CHANGED, routeLabel)
            committed
        }
    }

    /**
     * Explicit future-only acknowledgement. Never calls the legacy queue recovery (which may
     * send human backlog), remote stop, a model, or a tool. Unknown old tool receipts stay unknown.
     */
    internal suspend fun gatewayConflictReview(conversationId: Uuid): GatewayReviewCheck =
        withContext(Dispatchers.IO) {
            val id = conversationId.toString()
            val settings = settingsStore.settingsFlow.value
            val conflict = gatewayRecoveryScopeStore.conflict(id)
            if (conflict != null) {
                val assistantId = conversationRepo.getConversationById(conversationId)?.assistantId
                val freshStatus = assistantId?.let { freshHumanRecoveryStore.status(id, it.toString()) }
                    ?: FreshHumanRecoveryStatus.NONE
                return@withContext resolveGatewayReview(conflict, assistantId, settings, freshStatus).check
            }
            val single = gatewayRecoveryScopeStore.singleSnapshot(id)
                ?: return@withContext GatewayReviewCheck.NoConflict
            val assistantId = conversationRepo.getConversationById(conversationId)?.assistantId
            val freshStatus = assistantId?.let { freshHumanRecoveryStore.status(id, it.toString()) }
                ?: FreshHumanRecoveryStatus.NONE
            val assistant = assistantId?.let { settings.getAssistantById(it) }
            val model = assistant?.let { settings.findModelById(it.chatModelId ?: settings.chatModelId) }
            val provider = model?.findProvider(settings.providers)?.copyProvider(models = emptyList())
            val currentFp = if (assistant != null && model != null && provider != null) {
                threadRecoveryFingerprint(conversationId, assistant, model, provider)
            } else null
            // Same route stays on the ordinary single-lane path (including unsafe-option diagnostics).
            if (currentFp == null || currentFp == single.fingerprints.single()) {
                return@withContext GatewayReviewCheck.NoConflict
            }
            resolveGatewayReview(single, assistantId, settings, freshStatus).check
        }

    internal suspend fun recoverReviewedGatewayConflict(
        review: GatewayConflictReview, checked: Set<Int>,
        acknowledgedLocalHoldReason: String? = null,
        acknowledgedUnsupportedFingerprints: Set<String> = emptySet(),
    ): QueueRecoveryResult {
        if (!review.fullyChecked(checked))
            return QueueRecoveryState(QueueRecoveryPhase.PENDING, "请逐条核对旧连接。")
        return recoverFutureAutomaticWakes(
            conversationId = review.conversationId,
            review = review,
            acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
            acknowledgedUnsupportedFingerprints = acknowledgedUnsupportedFingerprints,
        )
    }

    suspend fun recoverFutureAutomaticWakes(
        conversationId: Uuid,
        acknowledgedLocalHoldReason: String? = null,
        acknowledgedUnsupportedFingerprints: Set<String> = emptySet(),
    ): QueueRecoveryResult =
        recoverFutureAutomaticWakes(
            conversationId = conversationId,
            review = null,
            acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
            acknowledgedUnsupportedFingerprints = acknowledgedUnsupportedFingerprints,
        )

    /**
     * Explicit human-confirmed cleanup for residual protection holds belonging to a conversation
     * that has already been permanently deleted from local storage and has no active sentinel rules.
     * Refuses to clear living conversations, active sessions, active voice calls, or active rules.
     */
    suspend fun clearDeletedConversationProtectionRecords(conversationId: Uuid): QueueRecoveryResult =
        withContext(Dispatchers.Main.immediate) {
            fun result(phase: QueueRecoveryPhase, text: String) = QueueRecoveryState(phase, text)
            val id = conversationId.toString()
            if (gatewayStopInFlight.contains(conversationId) || !queueControls.beginLocalResetIfIdle(conversationId)) {
                return@withContext result(QueueRecoveryPhase.PENDING, "当前仍有核对或收尾在进行，请稍后再试。")
            }
            try {
                val existingSession = sessions[conversationId]
                if (existingSession != null && (existingSession.hasUnfinishedJobs() ||
                        existingSession.submittingMessage != null || existingSession.manualContextWriteInProgress)
                ) {
                    return@withContext result(QueueRecoveryPhase.PENDING, "该会话仍有未完成的操作，暂不能清理。")
                }
                val stillInDb = withContext(Dispatchers.IO) {
                    conversationRepo.getConversationById(conversationId) != null
                }
                if (stillInDb) {
                    return@withContext result(
                        QueueRecoveryPhase.PENDING,
                        "该会话仍存在于聊天列表中，未执行残留清理；请使用「恢复后续哨兵」按正常流程核对。",
                    )
                }
                val hasEnabledRule = withContext(Dispatchers.IO) {
                    runCatching {
                        me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinels.open(context).rules.state.value.rules
                            .any { it.enabled && it.conversationId == id }
                    }.getOrDefault(true)
                }
                if (hasEnabledRule) {
                    return@withContext result(
                        QueueRecoveryPhase.PENDING,
                        "该已删除会话下仍有启用中的哨兵规则，请先迁移或停用相关规则后再清理残留记录。",
                    )
                }
                val calls = withContext(Dispatchers.IO) { voiceCalls.list(conversationId = id, limit = 1000) }
                if (calls.size == 1000 || calls.any {
                        it.status in setOf(OrbisVoiceCallStatus.CONNECTING, OrbisVoiceCallStatus.ACTIVE) ||
                            it.archiveStatus == OrbisVoiceArchiveStatus.GENERATING
                    }
                ) {
                    return@withContext result(QueueRecoveryPhase.PENDING, "该会话关联通话尚未结束，暂不能清理。")
                }
                withContext(NonCancellable + Dispatchers.IO) {
                    gatewayRecoveryHoldStore.resume(id)
                    gatewayRecoveryScopeStore.clearDeletedConversationScope(id)
                    automaticWakeHoldStore.resume(id)
                    futureAutomaticWakeRecoveryGuard.resume(id)
                    freshHumanRecoveryStorage.resume(id)
                    queuePauseStore.resume(id)
                }
                endedGatewayRecoveries.remove(conversationId)
                existingSession?.let { sess ->
                    synchronized(sess) {
                        sess.gatewayRecoveryBlocked = false
                        sess.generationRecoveryBlocked = false
                    }
                }
                result(QueueRecoveryPhase.SUCCESS, "已清理该已删除会话的历史保护残留记录；未补发旧提醒，也不影响现有聊天。")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                result(QueueRecoveryPhase.PENDING, "清理未确认完成，请检查本机存储后重试。")
            } finally {
                queueControls.endLocalReset(conversationId)
            }
        }

    private suspend fun recoverFutureAutomaticWakes(
        conversationId: Uuid,
        review: GatewayConflictReview?,
        acknowledgedLocalHoldReason: String? = null,
        acknowledgedUnsupportedFingerprints: Set<String> = emptySet(),
    ): QueueRecoveryResult = withContext(Dispatchers.Main.immediate) {
            fun result(
                phase: QueueRecoveryPhase,
                text: String,
                unsupportedRoutes: List<UnsupportedGatewayRoute> = emptyList(),
            ) = QueueRecoveryState(
                phase = phase,
                message = text,
                unsupportedGatewayRoutes = unsupportedRoutes,
            )
            if (gatewayStopInFlight.contains(conversationId) || !queueControls.beginLocalResetIfIdle(conversationId))
                return@withContext result(QueueRecoveryPhase.PENDING,
                    "已有连接核对或回复收尾正在进行，请稍后再试；没有中断它或补发旧消息。")
            var acquiredSession: ConversationSession? = null
            try {
                val session = getOrCreateSession(conversationId)
                session.acquire()
                acquiredSession = session
                // Do not cancel a live reply or call just because the recovery button was tapped.
                if (session.hasUnfinishedJobs() || session.submittingMessage != null || session.manualContextWriteInProgress)
                    return@withContext result(QueueRecoveryPhase.PENDING, "请等待当前回复或保存结束，再恢复今后的哨兵。")
                queueControls.awaitInterrupted(conversationId)
                voiceRecovery.join()
                initializeConversation(conversationId, selectAssistant = false)
                if (acknowledgedLocalHoldReason != null) {
                    val liveEvidence = automaticWakeHoldStore.readStrictEvidence(conversationId.toString())
                    val liveReason = (liveEvidence as? StrictPauseEvidence.Held)?.reason
                    if (liveEvidence is StrictPauseEvidence.UncertainOrUnavailable) {
                        return@withContext result(
                            QueueRecoveryPhase.PENDING,
                            gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE),
                        )
                    }
                    if (!isExplicitLocalAutomaticHoldReason(acknowledgedLocalHoldReason) || liveReason != acknowledgedLocalHoldReason) {
                        return@withContext result(
                            QueueRecoveryPhase.PENDING,
                            "窗口的本地保护状态已变化，请重新检查保护原因后再确认恢复。",
                        )
                    }
                }
                if (review != null) {
                    var failureNotice: String? = null
                    var unsupportedRoutes: List<UnsupportedGatewayRoute> = emptyList()
                    val restored = refreshIdleGatewayForAutomaticWake(
                        session,
                        explicitHuman = true,
                        review = review,
                        onReviewFailure = { failureNotice = it },
                        onUnsupportedRoutesDetected = { unsupportedRoutes = it },
                        acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
                        acknowledgedUnsupportedFingerprints = acknowledgedUnsupportedFingerprints,
                    )
                    return@withContext if (restored) reviewedConflictResult(
                        session.messageQueue.state.value.paused ||
                            queuePauseStore.status(conversationId.toString()) != QueuePauseStatus.UNPAUSED,
                        automaticWakeHoldStore.status(conversationId.toString()) != QueuePauseStatus.UNPAUSED,
                    )
                    else result(
                        QueueRecoveryPhase.PENDING,
                        failureNotice ?: "连接或窗口状态有变化，或仍有连接未确认空闲。请结束正在进行的任务，检查网关后重新核对。",
                        unsupportedRoutes = unsupportedRoutes,
                    )
                }
                var transportFailureNotice: String? = null
                var singleUnsupportedRoutes: List<UnsupportedGatewayRoute> = emptyList()
                val transportRefreshed = if (futureWakeGatewayProtection(conversationId).needsIdleCheck) {
                    refreshIdleGatewayForAutomaticWake(
                        session,
                        explicitHuman = true,
                        onSingleLaneFailure = { transportFailureNotice = it },
                        onUnsupportedRoutesDetected = { singleUnsupportedRoutes = it },
                        acknowledgedLocalHoldReason = acknowledgedLocalHoldReason,
                        acknowledgedUnsupportedFingerprints = acknowledgedUnsupportedFingerprints,
                    )
                } else false
                val id = conversationId.toString()
                val before = session.state.value
                val settingsBefore = settingsStore.settingsFlow.value
                val assistant = settingsBefore.getAssistantById(before.assistantId)
                if (before.isConsultation)
                    return@withContext result(QueueRecoveryPhase.PENDING, "咨询会话不支持此恢复操作，未改变哨兵保护。")
                if (assistant == null || freshHumanScope(session) == null) {
                    val notice = resolveUnavailableModelOrScopeRecoveryNotice(
                        scopeSummary = gatewayRecoveryScopeStore.summary(id),
                        gatewayHoldStatus = gatewayRecoveryHoldStore.status(id),
                        transportFailureNotice = transportFailureNotice,
                        queuePauseStatus = queuePauseStore.status(id),
                        automaticHoldStatus = automaticWakeHoldStore.status(id),
                        guardStatus = futureAutomaticWakeRecoveryGuard.status(id),
                        freshStatus = freshHumanStatus(session),
                    )
                    return@withContext result(
                        QueueRecoveryPhase.PENDING,
                        notice,
                        unsupportedRoutes = singleUnsupportedRoutes,
                    )
                }
                val freshBefore = freshHumanStatus(session)
                if (freshBefore == FreshHumanRecoveryStatus.UNAVAILABLE)
                    return@withContext result(
                        QueueRecoveryPhase.PENDING,
                        gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE),
                    )
                val automaticBefore = when (val evidence = automaticWakeHoldStore.readStrictEvidence(id)) {
                    StrictPauseEvidence.UncertainOrUnavailable ->
                        return@withContext result(
                            QueueRecoveryPhase.PENDING,
                            gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE),
                        )
                    StrictPauseEvidence.Clear -> null
                    is StrictPauseEvidence.Held -> evidence.reason
                }
                val guardReason = "future_wake_" + before.assistantId.toString().replace("-", "")
                val guardBefore = when (val evidence = futureAutomaticWakeRecoveryGuard.readStrictEvidence(id)) {
                    StrictPauseEvidence.UncertainOrUnavailable ->
                        return@withContext result(
                            QueueRecoveryPhase.PENDING,
                            gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE),
                        )
                    StrictPauseEvidence.Clear -> null
                    is StrictPauseEvidence.Held -> evidence.reason
                }
                if (guardBefore != null && guardBefore != guardReason)
                    return@withContext result(QueueRecoveryPhase.PENDING, "恢复记录属于其他助手，未解除保护。")
                val voiceRevision = voiceCalls.revision.value
                val calls = voiceCalls.list(conversationId = id, limit = 1000)
                val activeCall = calls.size == 1000 || calls.any {
                    it.status in setOf(OrbisVoiceCallStatus.CONNECTING, OrbisVoiceCallStatus.ACTIVE) ||
                        it.archiveStatus == OrbisVoiceArchiveStatus.GENERATING
                }
                if (activeCall) return@withContext result(QueueRecoveryPhase.PENDING,
                    if (calls.size == 1000) "通话记录超出本次安全核对范围，未解除保护，请联系技术支持。"
                    else "请先结束当前通话，并等待通话整理完成；本次没有挂断或重做通话。")
                if (before.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } })
                    return@withContext result(QueueRecoveryPhase.PENDING,
                        "有工具仍待审批或执行中，请先处理当前工具；本次没有批准或重做工具。")
                if (queuePauseStore.status(id) == QueuePauseStatus.UNAVAILABLE)
                    return@withContext result(QueueRecoveryPhase.PENDING,
                        "本地队列保护记录暂时不可读，未解除保护；请检查存储，勿清除数据。")
                var expectedHumanQueue = session.messageQueue.state.value
                var expectedFresh = freshBefore
                var expectedAutomatic = automaticBefore
                var expectedGuard = guardBefore
                fun transportClear(): Boolean = !futureWakeGatewayProtection(conversationId).needsReview
                if (!transportClear()) {
                    val scopeSummary = gatewayRecoveryScopeStore.summary(id)
                    val gatewayHoldStatus = gatewayRecoveryHoldStore.status(id)
                    val notice = when {
                        scopeSummary == GatewayRecoveryScopeSummary.UNAVAILABLE ||
                            gatewayHoldStatus == QueuePauseStatus.UNAVAILABLE ->
                            gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STORAGE_UNAVAILABLE)
                        scopeSummary == GatewayRecoveryScopeSummary.CONFLICT ->
                            GATEWAY_SCOPE_CONFLICT_GUIDANCE
                        transportFailureNotice != null -> transportFailureNotice!!
                        hasUnsettledEndedGateway(conversationId) ->
                            gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.STATE_CHANGED)
                        else -> gatewayWakeRecoveryNotice(scopeSummary)
                    }
                    return@withContext result(
                        QueueRecoveryPhase.PENDING,
                        notice,
                        unsupportedRoutes = singleUnsupportedRoutes,
                    )
                }
                fun stillOwner(): Boolean =
                    sessions[conversationId] === session && session.isInitialized &&
                        session.state.value == before && settingsStore.settingsFlow.value == settingsBefore &&
                        session.messageQueue.state.value == expectedHumanQueue &&
                        voiceCalls.revision.value == voiceRevision && !activeCall &&
                        queueControls.isResetting(conversationId) && !gatewayStopInFlight.contains(conversationId) &&
                        !session.hasUnfinishedJobs() && session.submittingMessage == null &&
                        !session.manualContextWriteInProgress && !session.generationRecoveryBlocked &&
                        before.currentMessages.none { it.getTools().any { tool -> !tool.isExecuted } } &&
                        freshHumanStatus(session) == expectedFresh &&
                        runCatching { automaticWakeHoldStore.pauseReason(id) }.getOrElse { return false } == expectedAutomatic &&
                        runCatching { futureAutomaticWakeRecoveryGuard.pauseReason(id) }.getOrElse { return false } == expectedGuard &&
                        queuePauseStore.status(id) != QueuePauseStatus.UNAVAILABLE && transportClear()
                if (!mayRecoverFutureAutomaticWakes(freshBefore, automaticBefore,
                        localReady = stillOwner(), transportClear = transportClear(), activeCall = activeCall,
                        acknowledgedLocalHoldReason = acknowledgedLocalHoldReason))
                    return@withContext result(QueueRecoveryPhase.PENDING,
                        when {
                            session.generationRecoveryBlocked ->
                                gatewaySingleLaneRecoveryNotice(SingleGatewayRecoveryFailure.LOCAL_RECOVERY_BLOCKED)
                            freshBefore !in setOf(FreshHumanRecoveryStatus.NONE, FreshHumanRecoveryStatus.DETACHED) ->
                                "旧轮授权或助手归属尚待核对，不能只凭此按钮解除保护。"
                            automaticBefore !in setOf(null, "unknown_tool_result", "legacy_unknown_tool_result") &&
                                !(acknowledgedLocalHoldReason != null &&
                                    acknowledgedLocalHoldReason == automaticBefore &&
                                    isExplicitLocalAutomaticHoldReason(automaticBefore)) ->
                                automaticWakeHoldDetailNotice(automaticBefore)
                            else -> "会话、模型设置或本地保存状态已变化，请等待完成后再试；未解除保护。"
                        })
                fun humanQueueStillPaused(): Boolean =
                    session.messageQueue.state.value.paused || queuePauseStore.status(id) != QueuePauseStatus.UNPAUSED
                if (freshBefore == FreshHumanRecoveryStatus.NONE && automaticBefore == null && guardBefore == null)
                    return@withContext result(
                        QueueRecoveryPhase.SUCCESS,
                        futureAutomaticWakeSuccessNotice(
                            transportRefreshed = transportRefreshed,
                            localRecovered = false,
                            humanQueueStillPaused = humanQueueStillPaused(),
                        ),
                    )

                // This lock order matches event admission: inbox -> session history. Events arriving
                // after this boundary wait outside the transaction and retain their own identities.
                var checkpointPresent = false
                val restored = orbisEventDispatchMutex.withLock {
                    session.orbisPromptEditMutex.withLock history@{
                        checkpointPresent = withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(conversationId) }
                        if (checkpointPresent) return@history false
                        synchronized(session) {
                            val previousIds = orbisEvents.inbox.state.value.events.filter {
                                !it.independentDelivery && it.conversationId == id && it.state in setOf("accepted", "queued")
                            }.map { it.id }.toSet()
                            commitFutureAutomaticWakeRecovery(
                                stillOwner = ::stillOwner,
                                establishGuard = {
                                    futureAutomaticWakeRecoveryGuard.pause(id, guardReason)
                                    check(futureAutomaticWakeRecoveryGuard.pauseReason(id) == guardReason)
                                    expectedGuard = guardReason
                                },
                                preservePreviousInputs = {
                                    session.messageQueue.holdAllInputsForFreshRecovery()
                                    expectedHumanQueue = session.messageQueue.state.value
                                    session.automaticWakeQueue.holdAllForRecovery()
                                },
                                suppressPreviousEvents = { previousIds.forEach {
                                    orbisEvents.inbox.mark(it, "suppressed", "held_by_future_wake_recovery")
                                } },
                                verifyPreviousEvents = { orbisEvents.inbox.verifySuppressed(id, previousIds) },
                                clearFreshRestriction = {
                                    check(stillOwner())
                                    // No unresolved transport exists on this deliberately local-only path.
                                    freshHumanRecoveryStore.clearAfterConfirmedIdle(id, before.assistantId.toString())
                                    expectedFresh = FreshHumanRecoveryStatus.NONE
                                },
                                acknowledgeAutomaticHold = {
                                    check(stillOwner())
                                    if (automaticBefore != null) check(automaticWakeHoldStore.resumeIfReason(id, automaticBefore))
                                    expectedAutomatic = null
                                    check(automaticWakeHoldStore.status(id) == QueuePauseStatus.UNPAUSED)
                                },
                                releaseGuard = {
                                    check(stillOwner())
                                    check(futureAutomaticWakeRecoveryGuard.resumeIfReason(id, guardReason))
                                    check(futureAutomaticWakeRecoveryGuard.status(id) == QueuePauseStatus.UNPAUSED)
                                },
                            )
                        }
                    }
                }
                if (!restored) return@withContext result(QueueRecoveryPhase.PENDING,
                    if (checkpointPresent) "本地回复恢复记录仍在收尾，保护保留；请等待保存完成后重试。"
                    else "核对期间会话或配置有变化，保护保留，请稍后再试。")
                freshHumanInputGates.remove(conversationId)
                result(
                    QueueRecoveryPhase.SUCCESS,
                    futureAutomaticWakeSuccessNotice(
                        transportRefreshed = transportRefreshed,
                        localRecovered = true,
                        humanQueueStillPaused = humanQueueStillPaused(),
                    ),
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The durable guard, once established, is intentionally not cleared here.
                // Its final removal might already have committed before a read-back failure.
                result(QueueRecoveryPhase.FAILURE, "恢复保存结果尚未确认，未补发旧消息；请重新检查投递状态，勿清除数据。")
            } finally {
                queueControls.endLocalReset(conversationId)
                acquiredSession?.release()
                // No dispatch: only a subsequently accepted event may wake the automatic lane.
            }
        }

    /** Dismissing a failed-turn notice permits NEW input, not a replay or a remote-idle claim. */
    fun dismissPauseAndContinueFreshInput(conversationId: Uuid) = appScope.launch(Dispatchers.Main.immediate) {
        val session = getOrCreateSession(conversationId)
        // A stale close event must not interrupt a healthy successor.
        if (!session.messageQueue.state.value.paused || !queueControls.beginLocalReset(conversationId)) return@launch
        session.acquire()
        val assistantId = session.state.value.assistantId
        val oldAutomaticEventIds = orbisEvents.inbox.state.value.events.filter {
            !it.independentDelivery && it.conversationId == conversationId.toString() && it.state in setOf("accepted", "queued")
        }.map { it.id }.toSet()
        queueRecoveries.update { it + (conversationId to QueueRecoveryState(
            QueueRecoveryPhase.RUNNING, "正在保存已完成内容；不会重发旧消息。")) }
        try {
            val jobs = synchronized(session) {
                session.messageQueue.pause()
                session.messageQueue.holdAllInputsForFreshRecovery()
                session.automaticWakeQueue.holdAllForRecovery()
                freshHumanInputGates.remove(conversationId)
                voiceIngressEpochs.compute(conversationId) { _, old -> (old ?: 0L) + 1L }
                voiceReplyBindings.values.filter { it.conversationId == conversationId }.forEach { it.cancelled = true }
                detachedNewCalls[conversationId] = ""
                session.cancelJobs()
            }
            // Cancel remote housekeeping, then wait only for local producers/checkpoint writes.
            // Never detach: their NonCancellable finalizers must finish before new history writes.
            queueControls.awaitInterrupted(conversationId)
            jobs.forEach { it.join() }
            initializeConversation(conversationId, selectAssistant = false)
            settlePreviousGeneration(session, explicitFreshInput = true)
            finishInterruptedPendingTools(conversationId, HostToolFailure.USER_CANCELLED,
                stoppedSession = session, stoppedAssistantId = assistantId)
            // Only old envelopes are suppressed durably. New events created after dismissal
            // must not disappear, and a restart must not resurrect the abandoned old queue.
            orbisEventDispatchMutex.withLock {
                val oldEvents = orbisEvents.inbox.state.value.events.filter {
                    it.id in oldAutomaticEventIds && it.conversationId == conversationId.toString() &&
                        it.state in setOf("accepted", "queued")
                }
                withContext(Dispatchers.IO) { oldEvents.forEach {
                    orbisEvents.inbox.mark(it.id, "suppressed", "held_by_explicit_notice_dismissal")
                } }
            }
            synchronized(session) {
                check(QueueRecoveryAdmission(
                    sessionMatches = sessions[conversationId] === session,
                    ownerMatches = session.state.value.assistantId == assistantId,
                    unfinishedJobs = session.hasUnfinishedJobs(),
                    submitting = session.submittingMessage != null,
                    manualWrite = session.manualContextWriteInProgress,
                    checkpointBlocked = session.generationRecoveryBlocked,
                    pendingTools = session.state.value.currentMessages.any { m -> m.getTools().any { !it.isExecuted } },
                ).ready) { "local_fresh_input_not_ready" }
                // Detach only the LOCAL admission barrier. Preserve remote and unknown-tool
                // evidence and stop old automatic work; normal new turns/approvals remain usable.
                val needsDetach = session.gatewayRecoveryBlocked ||
                    freshHumanStatus(session) != FreshHumanRecoveryStatus.NONE ||
                    gatewayRecoveryHoldStore.status(conversationId.toString()) != QueuePauseStatus.UNPAUSED ||
                    automaticWakeHoldStore.status(conversationId.toString()) != QueuePauseStatus.UNPAUSED ||
                    endedGatewayRecoveries[conversationId].orEmpty().any { !it.settled }
                commitDismissedPauseForFreshInput(session.messageQueue,
                    authorizeFreshInput = {
                        if (needsDetach) freshHumanRecoveryStore.detachPreviousTurn(
                            conversationId.toString(), assistantId.toString())
                    },
                    replaceGate = { freshHumanInputGates.remove(conversationId) })
            }
            gatewayStopNotices.update { it - conversationId }
            queueRecoveries.update { it + (conversationId to QueueRecoveryState(
                QueueRecoveryPhase.SUCCESS, "可以发送新消息了；旧待发内容保留，未自动重发。",
                session.messageQueue.state.value.messages.size,
                session.messageQueue.state.value.messages.count { message -> message.recoveryHeldReason != null })) }
            // Intentionally no dispatch: closing a notice is not a model or tool request.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            session.messageQueue.pause()
            queueRecoveries.update { it + (conversationId to QueueRecoveryState(QueueRecoveryPhase.FAILURE,
                "聊天尚未恢复：本地记录还未确认保存。原聊天和待发内容均保留，请勿清除数据。")) }
            addError(IllegalStateException("本地记录未确认保存，暂未开始新回复；原内容仍保留。"), conversationId)
            Log.w(TAG, "Fresh input dismissal incomplete (${failure.javaClass.simpleName}); private data withheld")
        } finally {
            queueControls.endLocalReset(conversationId)
            session.release()
        }
    }

    /** Legacy explicit remote inspection; never required by notice dismissal or new human input. */
    suspend fun recoverMessageQueue(conversationId: Uuid, voiceCallId: String? = null): QueueRecoveryResult =
        queueControls.run(conversationId) { recoverMessageQueueChecked(conversationId, voiceCallId) }

    /** Reconcile an ended owner, not stop a live one or retry its model/tools. */
    private suspend fun recoverMessageQueueChecked(conversationId: Uuid, voiceCallId: String?): QueueRecoveryResult =
        withContext(Dispatchers.Main.immediate) {
            val session = getOrCreateSession(conversationId)
            fun publish(phase: QueueRecoveryPhase, message: String, needsReview: Boolean = false): QueueRecoveryResult {
                val queued = session.messageQueue.state.value.messages
                return QueueRecoveryState(phase, message, queued.size,
                    queued.count { it.recoveryHeldReason != null }, needsReview).also { result ->
                    queueRecoveries.update { it + (conversationId to result) }
                }
            }
            synchronized(session) {
                if (session.hasUnfinishedJobs() || session.submittingMessage != null || session.manualContextWriteInProgress)
                    return@withContext publish(QueueRecoveryPhase.PENDING, "回复或保存仍在进行，请稍后再检查；没有强行中断。")
                if (!gatewayStopInFlight.add(conversationId))
                    return@withContext queueRecoveries.value[conversationId]?.takeIf { it.isRunning }
                        ?: QueueRecoveryState(QueueRecoveryPhase.PENDING, "旧轮正在核对，请稍候。")
            }
            val oldAutomaticEventIds = orbisEvents.inbox.state.value.events.filter {
                !it.independentDelivery && it.conversationId == conversationId.toString() && it.state in setOf("accepted", "queued")
            }.map { it.id }.toSet()
            var dispatch = false
            session.acquire()
            try {
                publish(QueueRecoveryPhase.RUNNING, "正在检查当前消息队列…")
                // The barrier is already installed: no human/automatic successor can begin.
                initializeConversation(conversationId, selectAssistant = false)
                suspend fun matchingCall(): OrbisVoiceCallRecord? {
                    if (voiceCallId == null) return null
                    return voiceCalls.get(voiceCallId)?.takeIf {
                        it.status == OrbisVoiceCallStatus.ACTIVE && it.connectedAtMs != null &&
                            it.conversationId == conversationId.toString() &&
                            it.assistantId == session.state.value.assistantId.toString()
                    }
                }
                val call = matchingCall()
                if (voiceCallId != null && call == null)
                    return@withContext publish(QueueRecoveryPhase.PENDING, "这通电话已结束或归属已改变；未恢复旧通话输入。", true)
                session.messageQueue.pause()
                session.messageQueue.holdCallInputsForRecovery()
                settlePreviousGeneration(session)
                val recoveryConversation = session.state.value
                if (session.state.value.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } })
                    return@withContext publish(QueueRecoveryPhase.PENDING, "有工具结果仍待核对，原记录和待发文字已保留；没有重做操作。", true)

                val endedOwners = endedGatewayRecoveries[conversationId]
                // Dev65 already persisted transport holds in the automatic store. A normal
                // restored queue pause alone must not be upgraded into a new gateway hold.
                val gatewayHoldBefore = gatewayRecoveryHoldStore.status(conversationId.toString())
                val automaticHoldReasonBefore = automaticWakeHoldStore.pauseReason(conversationId.toString())
                val observedGatewayPeer = gatewayRequests.recent(conversationId.toString()).any { it.supportsAutomaticFinish }
                val recoverySettings = settingsStore.settingsFlow.value
                val recoveryAssistant = recoverySettings.getAssistantById(session.state.value.assistantId)
                val recoveryModel = recoverySettings.findModelById(call?.modelId?.let { Uuid.parse(it) }
                    ?: recoveryAssistant?.chatModelId ?: recoverySettings.chatModelId)
                val recoveryProvider = recoveryModel?.findProvider(recoverySettings.providers)?.copyProvider(models = emptyList())
                val freshStatusBefore = freshHumanStatus(session)
                fun ownerMatches(): Boolean {
                    val settings = settingsStore.settingsFlow.value
                    val assistant = settings.getAssistantById(session.state.value.assistantId) ?: return false
                    val selected = settings.findModelById(call?.modelId?.let { Uuid.parse(it) }
                        ?: assistant.chatModelId ?: settings.chatModelId)
                    val selectedProvider = selected?.findProvider(settings.providers)?.copyProvider(models = emptyList())
                    return gatewayRecoveryOwnersMatch(
                        currentSession = session,
                        currentAssistantId = session.state.value.assistantId,
                        expectedModel = recoveryModel,
                        expectedProvider = recoveryProvider,
                        currentModel = selected,
                        currentProvider = selectedProvider,
                        capturedOwners = endedOwners.orEmpty().map { ended ->
                            GatewayRecoveryCapturedOwner(ended.session, ended.assistantId,
                                ended.model, ended.provider, ended.settled)
                        },
                    )
                }
                if (shouldUseGatewayThreadRecovery(freshStatusBefore, gatewayHoldBefore, automaticHoldReasonBefore)) {
                    // A transport hold needs the CURRENT lane's proof whether old RAM handles
                    // survived or not. An empty/stale ended owner must not permanently divert
                    // recovery back to the unconfirmable old-request-only path.
                    if (!ownerMatches())
                        return@withContext publish(QueueRecoveryPhase.PENDING,
                            "旧轮所属的会话或模型设置已变化，无法安全确认；没有重发消息。", true)
                    val fingerprint = threadRecoveryFingerprint(conversationId, recoveryAssistant, recoveryModel, recoveryProvider)
                        ?: return@withContext publish(QueueRecoveryPhase.PENDING,
                            "当前连接配置不支持安全核对；请检查网关及模型配置。旧消息保留，未强行解锁。", true)
                    val scopeBefore = gatewayRecoveryScopeStore.status(conversationId.toString(), fingerprint)
                    if (scopeBefore !in setOf(GatewayRecoveryScopeStatus.MATCH, GatewayRecoveryScopeStatus.LEGACY))
                        return@withContext publish(QueueRecoveryPhase.PENDING,
                            "旧等待属于其他连接，或保护记录暂不可读；未用当前连接解除其他连接的保护。", true)
                    val routingBefore = freshHumanScope(session)
                    fun currentLaneOwner(): Boolean {
                        val settingsNow = settingsStore.settingsFlow.value
                        val assistantNow = settingsNow.getAssistantById(session.state.value.assistantId)
                        val modelNow = settingsNow.findModelById(call?.modelId?.let { Uuid.parse(it) }
                            ?: assistantNow?.chatModelId ?: settingsNow.chatModelId)
                        val providerNow = modelNow?.findProvider(settingsNow.providers)?.copyProvider(models = emptyList())
                        return QueueRecoveryAdmission(sessions[conversationId] === session,
                            ownerMatches() && session.state.value.assistantId == recoveryConversation.assistantId &&
                                session.state.value.messageNodes == recoveryConversation.messageNodes &&
                                session.state.value.compactionEpoch == recoveryConversation.compactionEpoch &&
                                settingsNow == recoverySettings && freshHumanScope(session) == routingBefore &&
                                threadRecoveryFingerprint(conversationId, assistantNow, modelNow, providerNow) == fingerprint &&
                                endedGatewayRecoveries[conversationId] === endedOwners &&
                                gatewayRecoveryHoldStore.status(conversationId.toString()) == gatewayHoldBefore &&
                                gatewayHoldBefore != QueuePauseStatus.UNAVAILABLE &&
                                automaticWakeHoldStore.pauseReason(conversationId.toString()) == automaticHoldReasonBefore &&
                                freshHumanStatus(session) == freshStatusBefore &&
                                gatewayRecoveryScopeStore.status(conversationId.toString(), fingerprint) == scopeBefore,
                            session.hasUnfinishedJobs(), session.submittingMessage != null,
                            session.manualContextWriteInProgress, session.generationRecoveryBlocked,
                            session.state.value.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } }).ready
                    }
                    if (withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(conversationId) })
                        return@withContext publish(QueueRecoveryPhase.PENDING, "本地回复记录仍在收尾，未解除保护。", true)
                    val exactPermits = mutableMapOf<OrbisGatewayRequest, OrbisGatewayStopPermit>()
                    val checked = recoverCurrentGatewayThread(
                        probeThread = {
                            val snapshot = gatewayThreadControl.probe(checkNotNull(recoveryProvider), checkNotNull(recoveryModel), conversationId.toString())
                            ThreadRecoveryProbe(when (snapshot.state) {
                                OrbisGatewayThreadState.IDLE -> ThreadRecoveryState.IDLE
                                OrbisGatewayThreadState.OWNED_BUSY -> ThreadRecoveryState.OWNED_BUSY
                                OrbisGatewayThreadState.BUSY -> ThreadRecoveryState.BUSY
                                OrbisGatewayThreadState.UNSUPPORTED -> ThreadRecoveryState.UNSUPPORTED
                                OrbisGatewayThreadState.UNCONFIRMED -> ThreadRecoveryState.UNCONFIRMED
                            }, snapshot.request)
                        }, probeRequest = { request ->
                            val status = gatewayTurnControl.status(request)
                            status.stopPermit?.let { exactPermits[request] = it }
                            when {
                                status.stopPermit != null -> GatewayStopProbe.CAN_STOP
                                status.state == OrbisGatewayState.NOT_CURRENT -> GatewayStopProbe.NOT_CURRENT
                                status.state == OrbisGatewayState.GENERATING -> GatewayStopProbe.GENERATING
                                status.state == OrbisGatewayState.UNSUPPORTED -> GatewayStopProbe.UNSUPPORTED
                                else -> GatewayStopProbe.CLEANUP_PENDING
                            }
                        }, stopRequest = { request ->
                            gatewayTurnControl.stop(checkNotNull(exactPermits.remove(request))) == OrbisGatewayStopResult.RETIRED
                        }, stillOwner = ::currentLaneOwner)
                    if (checked != ThreadRecoveryState.IDLE)
                        return@withContext publish(QueueRecoveryPhase.PENDING, when (checked) {
                            ThreadRecoveryState.BUSY, ThreadRecoveryState.OWNED_BUSY ->
                                "服务仍在生成或收尾，请稍后再恢复；没有中断其他请求，也没有重发消息。"
                            ThreadRecoveryState.UNSUPPORTED ->
                                "当前网关尚不支持重启后的连接核对，请先更新网关；旧消息保留。"
                            ThreadRecoveryState.OWNER_CHANGED -> "核对期间会话或模型设置发生变化，请重新检查；旧消息保留。"
                            else -> "连接结果尚未确认，请稍后再恢复；旧消息保留，未强行解除保护。"
                        }, true)
                    if (voiceCallId != null && matchingCall() == null)
                        return@withContext publish(QueueRecoveryPhase.PENDING, "这通电话已结束；请回聊天重新恢复。", true)
                    if (!currentLaneOwner())
                        return@withContext publish(QueueRecoveryPhase.PENDING, "当前记录已变化，请重新检查；旧消息保留。", true)
                    // Retain old automatic envelopes durably as suppressed, never replay them
                    // when a new human reply later wakes the restored scheduling lane.
                    orbisEventDispatchMutex.withLock {
                        val oldEvents = orbisEvents.inbox.state.value.events.filter {
                            it.id in oldAutomaticEventIds && it.conversationId == conversationId.toString() &&
                                it.state in setOf("accepted", "queued")
                        }
                        withContext(Dispatchers.IO) { oldEvents.forEach {
                            orbisEvents.inbox.mark(it.id, "suppressed", "held_by_explicit_gateway_recovery")
                        } }
                        session.automaticWakeQueue.holdAllForRecovery(oldAutomaticEventIds)
                    }
                    val unknownTools = session.state.value.currentMessages.any { message -> message.getTools().any {
                        it.hostToolFailure()?.executionPerformed == null && it.hostToolFailure() != null
                    } }
                    var restored = false
                    session.orbisPromptEditMutex.withLock {
                        if (withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(conversationId) }) return@withLock
                        synchronized(session) {
                            // The transport hold is cleared LAST: a failed preceding durable write
                            // cannot expose unrestricted new/automatic work after process death.
                            restored = commitRecoveredGatewayLane(stillOwner = ::currentLaneOwner,
                                establishTransportGuard = {
                                    session.gatewayRecoveryBlocked = true
                                    gatewayRecoveryHoldStore.pause(conversationId.toString(), "gateway_terminal_unconfirmed")
                                    check(gatewayRecoveryHoldStore.status(conversationId.toString()) == QueuePauseStatus.PAUSED)
                                }, preservePreviousInputs = { session.messageQueue.holdAllInputsForFreshRecovery() },
                                reconcileAutomaticHold = {
                                    // Historical unknown tool receipts remain unknown, but do not
                                    // invent a new global hold over unrelated future human actions.
                                    automaticWakeHoldStore.resumeIfReason(conversationId.toString(), "gateway_terminal_unconfirmed")
                                }, clearScope = { gatewayRecoveryScopeStore.clearAfterConfirmedIdle(conversationId.toString(), fingerprint) },
                                clearFreshRestriction = {
                                    freshHumanRecoveryStore.clearAfterConfirmedIdle(conversationId.toString(), recoveryConversation.assistantId.toString())
                                }, resumeHumanQueue = {
                                    session.messageQueue.resume()
                                    check(!session.messageQueue.state.value.paused) { "queue_resume_not_durable" }
                                }, clearTransportGuard = {
                                    gatewayRecoveryHoldStore.resume(conversationId.toString())
                                    check(gatewayRecoveryHoldStore.status(conversationId.toString()) == QueuePauseStatus.UNPAUSED)
                                }, releaseMemory = {
                                    session.gatewayRecoveryBlocked = false
                                    freshHumanInputGates.remove(conversationId)
                                    endedGatewayRecoveries.remove(conversationId)
                                })
                        }
                    }
                    if (!restored) return@withContext publish(QueueRecoveryPhase.PENDING,
                        "本地记录在核对期间发生变化，保护仍保留，请重新检查。", true)
                    gatewayStopNotices.update { it - conversationId }
                    return@withContext publish(QueueRecoveryPhase.SUCCESS,
                        "当前连接已恢复，可继续聊天和通话；旧待发信息保留，未重发。" +
                            (if (scopeBefore == GatewayRecoveryScopeStatus.LEGACY) "原连接归属未记录，本次只核对当前连接。" else "") +
                            (if (automaticWakeHoldStore.status(conversationId.toString()) != QueuePauseStatus.UNPAUSED)
                                "另有自动任务保护仍需核对。" else "自动画面及后续自动任务已恢复。") +
                            (if (unknownTools) "旧工具结果仍保留待核对，不会重做。" else ""),
                        needsReview = unknownTools || session.messageQueue.state.value.messages.isNotEmpty())
                }
                if (!ownerMatches()) {
                    holdGatewayRecovery(session)
                    return@withContext publish(QueueRecoveryPhase.PENDING, "旧轮所属的会话或模型设置已变化，无法安全确认；没有重发消息。", true)
                }
                if (endedOwners == null && !mayRecoverWithoutGatewayOwner(session.gatewayRecoveryBlocked,
                        gatewayHoldBefore, observedGatewayPeer, automaticHoldReasonBefore)) {
                    if (gatewayHoldBefore != QueuePauseStatus.UNAVAILABLE) holdGatewayRecovery(session)
                    return@withContext publish(QueueRecoveryPhase.PENDING, "旧轮的精确连接记录已不可用，暂不能确认恢复；历史与待发文字均保留。", true)
                }

                val deadline = System.nanoTime() + 15_000_000_000L
                var checkFailed = false
                var checkPending = false
                for (ended in endedOwners.orEmpty().filterNot { it.settled }) {
                    if (ended.localOnly) {
                        // Local readiness only: never claim an unobserved provider has released a wait.
                        ended.locallyConfirmed = true
                    } else if (ended.requests.isEmpty()) {
                        checkPending = true
                    } else {
                        val remainingMillis = (deadline - System.nanoTime()) / 1_000_000L
                        if (remainingMillis <= 0L) {
                            checkPending = true
                            break
                        }
                        val permits = mutableMapOf<String, OrbisGatewayStopPermit>()
                        val result = recoverEndedGatewayRequests(ended.unconfirmed,
                            advertised = { it.supportsAutomaticFinish },
                            sameScope = { request, evidence -> request.hasAutomaticControlScopeOf(evidence) },
                            capabilityEvidence = ended.requests,
                            timeoutMs = remainingMillis,
                            probe = { request ->
                                val status = gatewayTurnControl.status(request)
                                status.stopPermit?.let { permits[request.requestId] = it }
                                when {
                                    status.stopPermit != null -> GatewayStopProbe.CAN_STOP
                                    status.state == OrbisGatewayState.NOT_CURRENT -> GatewayStopProbe.NOT_CURRENT
                                    status.state == OrbisGatewayState.UNSUPPORTED -> GatewayStopProbe.UNSUPPORTED
                                    status.state == OrbisGatewayState.GENERATING -> GatewayStopProbe.GENERATING
                                    else -> GatewayStopProbe.CLEANUP_PENDING
                                }
                            }, finish = { request, evidence ->
                                val terminalReason = ended.reason
                                if (terminalReason != null) {
                                    gatewayTurnControl.finish(checkNotNull(permits.remove(request.requestId)),
                                        terminalReason, evidence) == OrbisGatewayStopResult.RETIRED
                                } else {
                                    gatewayTurnControl.stop(checkNotNull(permits.remove(request.requestId))) == OrbisGatewayStopResult.RETIRED
                                }
                            }, explicitProbeWithoutCapability = true, manualStop = { request ->
                                // The human's one-click action has the same exact-stop authority
                                // as the old manual check; absent headers never authorize finish.
                                gatewayTurnControl.stop(checkNotNull(permits.remove(request.requestId))) == OrbisGatewayStopResult.RETIRED
                            })
                        ended.unconfirmed = result.unconfirmed
                        if (!result.safe) {
                            checkFailed = checkFailed || result.disposition == GatewayRecoveryDisposition.FAILURE
                            checkPending = true
                        } else ended.remotelyConfirmed = true
                    }
                }
                if (checkPending) {
                    holdGatewayRecovery(session)
                    return@withContext publish(if (checkFailed) QueueRecoveryPhase.FAILURE else QueueRecoveryPhase.PENDING,
                        "连接尚未确认释放，消息已保留；可稍后再次一键恢复，不会重复执行工具。", true)
                }

                // Settings/call/session can change while an exact remote check is suspended.
                if (!ownerMatches() || voiceCallId != null && matchingCall() == null) {
                    holdGatewayRecovery(session)
                    return@withContext publish(QueueRecoveryPhase.PENDING, "检查期间通话或模型归属发生变化，队列仍保留。", true)
                }
                val unknownTools = session.state.value.currentMessages.any { message -> message.getTools().any {
                    it.hostToolFailure()?.let { failure -> failure.executionPerformed == null } == true
                } }
                synchronized(session) {
                    // Re-read protected metadata, not only RAM flags, before clearing any pause.
                    val gatewayHoldNow = gatewayRecoveryHoldStore.status(conversationId.toString())
                    val automaticHoldReasonNow = automaticWakeHoldStore.pauseReason(conversationId.toString())
                    if (!QueueRecoveryAdmission(sessions[conversationId] === session,
                            ownerMatches() && session.state.value.messageNodes == recoveryConversation.messageNodes &&
                                session.state.value.compactionEpoch == recoveryConversation.compactionEpoch &&
                                endedGatewayRecoveries[conversationId] == endedOwners &&
                                endedOwners.orEmpty().all { it.settled } && gatewayHoldNow == gatewayHoldBefore &&
                                gatewayHoldNow != QueuePauseStatus.UNAVAILABLE && automaticHoldReasonNow == automaticHoldReasonBefore &&
                                (endedOwners != null || mayRecoverWithoutGatewayOwner(session.gatewayRecoveryBlocked,
                                    gatewayHoldNow, observedGatewayPeer, automaticHoldReasonNow)),
                            session.hasUnfinishedJobs(), session.submittingMessage != null, session.manualContextWriteInProgress,
                            session.generationRecoveryBlocked,
                            session.state.value.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } }).ready)
                        return@withContext publish(QueueRecoveryPhase.PENDING, "队列状态已变化，待发内容已保留，请稍后再检查。", true)
                    // These writes must verify durability before any input can leave the queue.
                    threadRecoveryFingerprint(conversationId, recoveryAssistant, recoveryModel, recoveryProvider)?.let {
                        gatewayRecoveryScopeStore.clearAfterConfirmedIdle(conversationId.toString(), it)
                    }
                    gatewayRecoveryHoldStore.resume(conversationId.toString())
                    // Exact transport success is independent of historical unknown tool receipts.
                    // Keep those receipts and any OTHER hold reason, without inventing a new hold.
                    automaticWakeHoldStore.resumeIfReason(conversationId.toString(), "gateway_terminal_unconfirmed")
                    session.messageQueue.holdCallInputsForRecovery()
                    session.messageQueue.resume()
                    if (session.messageQueue.state.value.paused)
                        return@withContext publish(QueueRecoveryPhase.FAILURE, "恢复状态未能可靠保存，原消息仍保留，请稍后重试。", true)
                    session.gatewayRecoveryBlocked = false
                    dispatch = true
                }
                val held = session.messageQueue.state.value.messages.any { it.recoveryHeldReason != null }
                val localOnly = endedOwners == null || endedOwners.any { it.locallyConfirmed }
                // Only the live presentation is obsolete; durable receipts/history/logs remain intact.
                gatewayStopNotices.update { it - conversationId }
                publish(QueueRecoveryPhase.SUCCESS,
                    (if (localOnly) "本地队列已恢复，可继续发言。" else "队列已恢复，可继续发言。") +
                        if (held) "普通待发消息会继续发送；旧通话输入保留待核对，不会自动重发。"
                        else "普通待发消息会继续发送，没有重做旧操作。",
                    needsReview = held || unknownTools)
            } catch (cancelled: CancellationException) {
                publish(QueueRecoveryPhase.PENDING, "检查已中断，未确认的队列仍保留；可再次一键恢复。", true)
                throw cancelled
            } catch (_: Exception) {
                session.messageQueue.pause()
                publish(QueueRecoveryPhase.FAILURE, "暂时无法确认队列恢复，历史与待发文字均保留，请稍后重试。", true)
            } finally {
                gatewayStopInFlight.remove(conversationId)
                session.release()
                if (dispatch) dispatchNextQueuedMessage(conversationId)
            }
        }

    private fun holdGatewayRecovery(session: ConversationSession, model: Model? = null,
        provider: ProviderSetting? = null, assistantId: Uuid = session.state.value.assistantId) {
        session.gatewayRecoveryBlocked = true
        try {
            // Only a newly captured ended invocation may add origin metadata. Merely observing
            // a legacy hold must not relabel its unknown destination as the current connection.
            val assistant = settingsStore.settingsFlow.value.getAssistantById(assistantId)
            threadRecoveryFingerprint(session.id, assistant, model, provider)?.let {
                gatewayRecoveryScopeStore.record(session.id.toString(), it, assistantId.toString())
            }
        } catch (_: Exception) { session.generationRecoveryBlocked = true }
        try {
            gatewayRecoveryHoldStore.pause(session.id.toString(), "gateway_terminal_unconfirmed")
        }
        catch (_: Exception) { session.generationRecoveryBlocked = true }
        session.messageQueue.pause()
    }

    /** Claim/head replacement and local approvals share this lock. A pending continuation can
     * never accidentally write its result into a newer delivery's durable outbox. */
    internal suspend fun <T> withConsultationDispatchLock(block: suspend () -> T): T =
        consultationIngressMutex.withLock { block() }

    internal suspend fun recoverConsultationSession(sessionId: String) =
        withConsultationDispatchLock { recoverConsultationSessionLocked(sessionId) }

    /** Evidence recovery only, under dispatch lock. Normal journal recovery preserves unknown
     * tool receipts and clears its journal only after verified Room commit, never blindly. */
    internal suspend fun recoverConsultationSessionLocked(sessionId: String) = withContext(Dispatchers.Main.immediate) {
        consultationFeature.requireEnabled()
        val config = consultationStore.config()
        if (!config.enabled || config.subject.isBlank()) return@withContext
        val id = consultationConversationId(sessionId, config.subject)
        val head = consultationStore.conversationHead(id.toString()) ?: return@withContext
        val saved = checkNotNull(consultationStore.read(head))
        if (saved.state != "RUNNING" || saved.conversationTurn == null) return@withContext
        val turn = saved.conversationTurn
        check(turn.sessionId == sessionId && turn.subject == config.subject && turn.assistantId == config.assistantId &&
            turn.conversationId == id && turn.requestId == head)
        val existing = sessions[id]
        val hasJournal = withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(id) }
        if (!canRecoverAbandonedConsultation(saved, consultationRuntimeProcessId,
                existing?.getJob() != null || consultationJobs[id]?.job?.isCompleted == false, hasJournal)) return@withContext
        val persisted = checkNotNull(conversationRepo.getConversationById(id)) { "consultation_recovery_conversation_missing" }
        check(persisted.assistantId.toString() == config.assistantId &&
            persisted.consultation == ConsultationConversationBinding(sessionId, config.subject))
        initializeConversation(id, selectAssistant = false)
        val session = getOrCreateSession(id)
        session.withRefSuspend {
            check(session.getJob() == null)
            settlePreviousGeneration(session)
            check(!session.generationRecoveryBlocked)
            persistConsultationOutcome(id, succeeded = false)
            val recovered = requireConsultationCheckpoint(id)
            consultationStore.write(recovered.copy(failure = "process_interrupted_evidence_recovered_no_automatic_retry",
                failedAtMillis = System.currentTimeMillis()))
            session.messageQueue.pause()
        }
    }

    private fun registerConsultationJob(turn: ConsultationConversationTurn, job: Job) {
        val active = ConsultationActiveJob(turn, job)
        consultationJobs[turn.conversationId] = active
        job.invokeOnCompletion { consultationJobs.remove(turn.conversationId, active) }
    }

    /** Does not acquire dispatch lock: an active normal generation owns it. Only this registered
     * hidden conversation/request can be cancelled, never the assistant's ordinary main chat. */
    internal suspend fun cancelConsultationExecution(sessionId: String, requestId: String? = null,
        phase: String = "ACTIVE") = withContext(Dispatchers.Main.immediate) {
        val targets = consultationJobs.values.filter { consultationJobMatchesEnd(it.turn, sessionId, requestId, phase) }
        for (active in targets) {
            val session = sessions[active.turn.conversationId] ?: continue
            synchronized(session) {
                if (consultationJobs[session.id] === active && session.getJob() === active.job &&
                    session.state.value.assistantId.toString() == active.turn.assistantId &&
                    session.state.value.consultation == ConsultationConversationBinding(active.turn.sessionId, active.turn.subject))
                    active.job.cancel(CancellationException("consultation_session_ended_no_automatic_retry"))
            }
            active.job.join()
        }
    }

    internal suspend fun cancelConsultationExecutionsOutsideInbox(activePhases: Set<Pair<String, String>>) {
        consultationJobs.values.toList().filter { (it.turn.sessionId to it.turn.phase) !in activePhases }.forEach {
            cancelConsultationExecution(it.turn.sessionId, it.turn.requestId, it.turn.phase)
        }
    }

    /** Called under withConsultationDispatchLock. Remote deliveries never select the main
     * assistant, resume human queues or grant tools. */
    internal suspend fun runConsultationTurn(turn: ConsultationConversationTurn,
        seedMessages: List<UIMessage>, input: String): ConsultationTurnResult {
        consultationFeature.requireEnabled()
        val result = CompletableDeferred<ConsultationTurnResult>()
        var ownedJob: Job? = null
        withContext(Dispatchers.Main.immediate) {
            run {
                val checkpoint = requireConsultationCheckpoint(turn.conversationId)
                check(checkpoint.requestId == turn.requestId && checkpoint.state == "RUNNING")
                validateConsultationTurn(checkpoint)
                if (conversationRepo.getConversationById(turn.conversationId) == null) {
                    check(checkpoint.allowCreateConversation) { "consultation_conversation_missing" }
                    val assistant = settingsStore.settingsFlow.value.getAssistantById(Uuid.parse(turn.assistantId))
                        ?: error("consultation_assistant_missing")
                    conversationRepo.insertConversation(Conversation.ofId(turn.conversationId, assistant.id).copy(
                        title = "咨询室 · ${turn.sessionId.takeLast(8)}",
                        messageNodes = (assistant.presetMessages + seedMessages).map { it.toMessageNode() },
                        consultation = ConsultationConversationBinding(turn.sessionId, turn.subject)))
                }
                initializeConversation(turn.conversationId, selectAssistant = false)
                val session = getOrCreateSession(turn.conversationId)
                check(session.state.value.assistantId.toString() == turn.assistantId &&
                    session.state.value.consultation == ConsultationConversationBinding(turn.sessionId, turn.subject))
                checkpoint.retryOfRequestId?.let { oldId ->
                    val old = checkNotNull(consultationStore.read(oldId))
                    check(canManuallyRetryConsultation(old) && consultationStore.hasRetryConsent(old))
                    // Only this hidden queue resumes after recorded consent for a NEW delivery.
                    session.messageQueue.resume()
                }
                checkpoint.closedTurnRequestId?.let { oldId ->
                    check(turn.phase == "ARCHIVING")
                    val old = checkNotNull(consultationStore.read(oldId))
                    check(canArchiveStoppedConsultation(old))
                    validateConsultationTurn(checkpoint, checkRoom = true)
                    check(session.getJob() == null && !session.generationRecoveryBlocked)
                    val current = session.state.value
                    val stoppedMessages = current.currentMessages.filter { it.id.toString() in old.outputMessageIds }
                    check(stoppedMessages.all { message -> message.getTools().all { it.isExecuted || it.isPending } }) {
                        "consultation_tool_outcome_unresolved"
                    }
                    val settled = stoppedMessages.associate { it.id to denyStoppedConsultationPendingTools(it) }
                    val closed = current.copy(messageNodes = current.messageNodes.map { node ->
                        node.copy(messages = node.messages.map { message -> settled[message.id] ?: message })
                    })
                    saveConversation(turn.conversationId, closed)
                    consultationStore.write(old.copy(state = "STOPPED", messages = old.messages.map { settled[it.id] ?: it },
                        failure = "session_ended_archive_without_active_replay"))
                    // A NEW server-issued archive wake, never a retry of the stopped turn.
                    session.messageQueue.resume()
                }
                synchronized(session) {
                    check(session.getJob() == null && session.submittingMessage == null &&
                        session.messageQueue.state.value.messages.isEmpty() && session.automaticWakeQueue.pending.isEmpty()) {
                        "consultation_conversation_busy"
                    }
                    check(!session.generationRecoveryBlocked && !session.messageQueue.state.value.paused) {
                        "consultation_recovery_requires_confirmation"
                    }
                    check(session.state.value.currentMessages.none { it.getTools().any { tool -> tool.isPending } }) {
                        "consultation_tool_approval_pending"
                    }
                    val job = launchGenerationJob(turn.conversationId) {
                        try {
                            settlePreviousGeneration(session)
                            check(!session.generationRecoveryBlocked)
                            validateConsultationTurn(requireConsultationCheckpoint(turn.conversationId))
                            val before = session.state.value
                            check(before.messageNodes.none { node -> node.messages.any { it.id == turn.inputId } }) {
                                "consultation_input_already_committed_no_regeneration"
                            }
                            val baseline = before.messageNodes.flatMap { it.messages }.map { it.id.toString() }.toSet()
                            consultationStore.write(checkpoint.copy(baselineMessageIds = baseline))
                            val incoming = me.rerere.rikkahub.data.orbis.consultation.consultationNonHumanMessage(input, turn.inputId)
                            saveConversation(turn.conversationId, before.copy(messageNodes = before.messageNodes + incoming.toMessageNode()))
                            var terminalProof: Pair<String, GenerationTerminalEvidence>? = null
                            val succeeded = handleMessageComplete(turn.conversationId, realWake = true,
                                allowAmbientCallBinding = false,
                                onConsultationTerminal = { requestId, evidence -> terminalProof = requestId to evidence })
                            result.complete(persistConsultationOutcome(turn.conversationId, succeeded, terminalProof))
                        } catch (error: Throwable) {
                            withContext(kotlinx.coroutines.NonCancellable) {
                                runCatching { persistConsultationOutcome(turn.conversationId, false) }
                            }
                            result.completeExceptionally(error)
                            if (error is CancellationException) throw error
                        }
                    }
                    ownedJob = job
                    job.invokeOnCompletion { cause ->
                        if (!result.isCompleted) result.completeExceptionally(cause ?: IllegalStateException("consultation_generation_not_completed"))
                    }
                    registerConsultationJob(turn, job)
                    session.setJob(job)
                }
            }
        }
        return try { result.await().also { ownedJob?.join() } }
        catch (cancelled: CancellationException) {
            ownedJob?.cancel(cancelled)
            withContext(kotlinx.coroutines.NonCancellable) { ownedJob?.join() }
            throw cancelled
        }
    }

    private suspend fun requireConsultationCheckpoint(conversationId: Uuid): ConsultationCheckpoint {
        val head = checkNotNull(consultationStore.conversationHead(conversationId.toString())) { "consultation_request_missing" }
        return checkNotNull(consultationStore.read(head)).also {
            check(it.conversationTurn?.conversationId == conversationId && it.requestId == head)
        }
    }

    /** Explicit device-owner UI only. The relay/operator never supplies an approval decision. */
    internal suspend fun consultationPendingApprovals(sessionId: String): List<ConsultationPendingApproval> {
        consultationFeature.requireEnabled()
        val config = consultationStore.config()
        check(config.enabled && config.assistantId.isNotBlank() && config.subject.isNotBlank())
        val conversationId = consultationConversationId(sessionId, config.subject)
        if (consultationStore.conversationHead(conversationId.toString()) == null) return emptyList()
        val checkpoint = requireConsultationCheckpoint(conversationId)
        val turn = checkNotNull(checkpoint.conversationTurn)
        check(turn.sessionId == sessionId && turn.assistantId == config.assistantId && turn.subject == config.subject)
        if (checkpoint.state != "WAITING_APPROVAL") return emptyList()
        validateConsultationTurn(checkpoint)
        initializeConversation(conversationId, selectAssistant = false)
        val conversation = getOrCreateSession(conversationId).state.value
        check(conversation.assistantId.toString() == config.assistantId &&
            conversation.consultation == ConsultationConversationBinding(sessionId, config.subject))
        return conversation.currentMessages.filter { it.id.toString() in checkpoint.outputMessageIds }
            .flatMap { it.getTools() }.filter { it.isPending }.map {
                ConsultationPendingApproval(conversationId.toString(), checkpoint.requestId,
                    it.toolCallId, it.toolName, it.input, it.approvalInputFingerprint)
            }
    }

    internal suspend fun confirmConsultationTool(sessionId: String, expected: ConsultationPendingApproval,
        approved: Boolean, answer: String? = null) = withContext(Dispatchers.Main.immediate) {
        consultationFeature.requireEnabled()
        consultationIngressMutex.withLock {
        val pending = consultationPendingApprovals(sessionId).firstOrNull { it == expected }
            ?: error("consultation_tool_approval_changed")
        val id = Uuid.parse(pending.conversationId)
        val session = getOrCreateSession(id)
        session.withRefSuspend {
            check(session.getJob() == null) { "consultation_conversation_busy" }
            val checkpoint = requireConsultationCheckpoint(id)
            validateConsultationTurn(checkpoint, checkRoom = true)
            consultationStore.write(consultationApprovalIntent(checkpoint, consultationRuntimeProcessId))
            var approvalJob: Job? = null
            try {
                handleToolApproval(id, pending.toolCallId, approved,
                    reason = if (approved) "" else "本机用户拒绝本次工具操作。", answer = answer, remember = false)
                approvalJob = session.getJob()
                approvalJob?.let { registerConsultationJob(checkNotNull(checkpoint.conversationTurn), it) }
                approvalJob?.join()
                settleConsultationApprovalIntent(id)
            } catch (error: Throwable) {
                withContext(kotlinx.coroutines.NonCancellable) {
                    approvalJob?.cancel()
                    approvalJob?.join()
                    settleConsultationApprovalIntent(id)
                }
                throw error
            }
            check(session.state.value.currentMessages.none { message ->
                message.getTools().any { it.toolCallId == pending.toolCallId && it.isPending }
            }) { "consultation_tool_approval_not_committed" }
        }
        }
    }

    /** Approval preflight may fail or a lazy job may be cancelled before entering its body.
     * Inspect committed tools, never treat that as permission to run the model again. */
    private suspend fun settleConsultationApprovalIntent(conversationId: Uuid) {
        val latest = requireConsultationCheckpoint(conversationId)
        if (latest.state != "RUNNING") return
        val persisted = checkNotNull(conversationRepo.getConversationById(conversationId))
        val stillPending = latest.toolInFlight == null && persisted.currentMessages
            .filter { it.id.toString() in latest.outputMessageIds }.any { message -> message.getTools().any { it.isPending } }
        persistConsultationOutcome(conversationId, succeeded = stillPending)
    }

    private suspend fun validateConsultationTurn(checkpoint: ConsultationCheckpoint, checkRoom: Boolean = false) {
        consultationFeature.requireEnabled()
        val turn = checkNotNull(checkpoint.conversationTurn)
        check(checkpoint.state in setOf("RUNNING", "WAITING_APPROVAL")) { "consultation_request_not_running" }
        check(System.currentTimeMillis() < turn.expiresAtMillis) { "consultation_delivery_expired" }
        val live = consultationStore.config()
        check(live.enabled && live.revision == turn.configRevision && live.assistantId == turn.assistantId && live.subject == turn.subject) {
            "consultation_binding_changed"
        }
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(Uuid.parse(turn.assistantId)) ?: error("consultation_assistant_missing")
        val model = settings.findModelById(assistant.chatModelId, settings.chatModelId) ?: error("consultation_model_missing")
        check(consultationBindingDigest(live, assistant, model, settings) == checkpoint.bindingDigest) { "consultation_binding_changed" }
        if (checkRoom) {
            val permission = ConsultationRuntimeClient().call(live, "sessions/${turn.sessionId}/capability",
                kotlinx.serialization.json.buildJsonObject { put("capability", kotlinx.serialization.json.JsonPrimitive("execute_authorized_tools")) })
            check((permission["allowed"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true" &&
                (permission["session_state"] as? kotlinx.serialization.json.JsonPrimitive)?.content == turn.phase) {
                "consultation_session_not_active"
            }
        }
    }

    private suspend fun persistConsultationOutcome(conversationId: Uuid, succeeded: Boolean,
        terminalProof: Pair<String, GenerationTerminalEvidence>? = null): ConsultationTurnResult {
        val checkpoint = requireConsultationCheckpoint(conversationId)
        val turn = checkNotNull(checkpoint.conversationTurn)
        val conversation = checkNotNull(conversationRepo.getConversationById(conversationId))
        check(conversation.assistantId.toString() == turn.assistantId &&
            conversation.consultation == ConsultationConversationBinding(turn.sessionId, turn.subject))
        val messages = conversation.currentMessages
        val outputIds = checkpoint.outputMessageIds + messages.filter {
            it.id.toString() !in checkpoint.baselineMessageIds && it.id != turn.inputId && !it.isCompactionSummary()
        }.map { it.id.toString() }
        val evidence = terminalProof?.takeIf { it.first == checkpoint.requestId }?.second
        val assessment = consultationTerminalAssessment(messages, turn.inputId.toString(), succeeded, outputIds,
            terminalEvidence = evidence, contextEpoch = conversation.compactionEpoch, requireTerminalEvidence = true)
        val outcome = assessment.result
        val state = when (outcome) {
            is ConsultationTurnResult.Complete -> "COMPLETE"
            ConsultationTurnResult.WaitingApproval -> "WAITING_APPROVAL"
            ConsultationTurnResult.Unknown -> "UNKNOWN"
        }
        consultationStore.write(checkpoint.copy(state = state,
            messages = messages.filter { it.id == turn.inputId || it.id.toString() in outputIds },
            outputMessageIds = outputIds,
            finalText = (outcome as? ConsultationTurnResult.Complete)?.text.orEmpty(),
            finalMessageId = (outcome as? ConsultationTurnResult.Complete)?.messageId,
            toolInFlight = if (outcome is ConsultationTurnResult.Complete) null else checkpoint.toolInFlight,
            failure = assessment.failure?.code))
        return outcome
    }

    private fun captureHumanMessageTime(session: ConversationSession,
        epochMillis: Long = System.currentTimeMillis()): me.rerere.ai.ui.OrbisUserMessageTime? {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(session.state.value.assistantId) ?: return null
        return me.rerere.rikkahub.data.ai.transformers.captureOrbisUserMessageTime(assistant.enableUserMessageTime, epochMillis)
    }

    private fun captureAudioAnalysisConfig(session: ConversationSession, parts: List<UIMessagePart>):
        me.rerere.rikkahub.data.orbis.audioanalysis.AudioAnalysisConfig? {
        if (!BuildConfig.ORBIS_ENABLED || session.state.value.isConsultation ||
            parts.none { it is UIMessagePart.Audio }) return null
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(session.state.value.assistantId) ?: return null
        return me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis.captureConfig(settings, assistant)
    }

    /** Only the newly accepted input reaches this hook. Playback, retry and tool steps never do. */
    private suspend fun prepareHumanAudioInput(session: ConversationSession, input: QueuedMessage,
        message: UIMessage): UIMessage {
        if (!BuildConfig.ORBIS_ENABLED || message.role != MessageRole.USER || message.id != input.id ||
            input.orbisEventId != null || session.state.value.isConsultation ||
            input.voiceCallKind !in setOf(null, "turn")) return message

        // Live voice/video call native audio direct-passthrough path (#19):
        // attaches transient cache WAV only for the current call turn when the assistant enabled it
        // and the active chat model+provider support native audio. Skips redundant auxiliary analysis.
        val callPacket = input.originalVoiceAudio?.takeIf {
            input.voiceCallKind == "turn" && it.callId == input.voiceCallId &&
                it.assistantId == session.state.value.assistantId.toString()
        }
        if (callPacket != null) {
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.getAssistantById(session.state.value.assistantId)
            val model = assistant?.let { settings.findModelById(boundaryModelId(it, settings.chatModelId)) }
            val provider = model?.let { it.providerOverwrite ?: it.findProvider(settings.providers) }
            val isStRoute = me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient
                .isEligibleStOpenAiRoute(provider = provider, model = model)
            val stAudioEnabled = if (assistant != null && isStRoute &&
                assistant.callNativeAudioActive(model, provider, stAudioEnabled = true, isStRoute = false)
            ) {
                val httpClient = runCatching {
                    org.koin.java.KoinJavaComponent.getKoin().get<okhttp3.OkHttpClient>()
                }.getOrElse { okhttp3.OkHttpClient() }
                me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.resolveAudioEnabled(
                    client = httpClient,
                    provider = provider,
                    model = model,
                )
            } else null
            val callLive = liveVoiceContexts[callPacket.callId]
            if (assistant != null && callLive?.status == OrbisVoiceCallStatus.ACTIVE &&
                callLive.assistantId == assistant.id.toString() &&
                callLive.conversationId == session.id.toString() &&
                assistant.callNativeAudioActive(model, provider, stAudioEnabled = stAudioEnabled, isStRoute = isStRoute)
            ) {
                val transientAudio = withContext(Dispatchers.IO) {
                    runCatching {
                        val dir = java.io.File(context.cacheDir, me.rerere.rikkahub.data.model.CALL_NATIVE_AUDIO_DIR).apply { mkdirs() }
                        me.rerere.rikkahub.data.model.cleanupCallNativeAudioCache(context)
                        val safeCallId = callPacket.callId.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)
                        val safeCaptureId = callPacket.captureId.replace(Regex("[^A-Za-z0-9_-]"), "").take(24)
                        val file = java.io.File(dir, "$safeCallId-$safeCaptureId.wav")
                        file.writeBytes(callPacket.wavBytes)
                        scheduleCallNativeAudioCleanupSweep()
                        UIMessagePart.Audio(
                            url = file.toURI().toString(),
                            metadata = kotlinx.serialization.json.buildJsonObject {
                                put(me.rerere.rikkahub.data.model.ORBIS_CALL_NATIVE_AUDIO_KEY, kotlinx.serialization.json.JsonPrimitive(true))
                                put("call_id", kotlinx.serialization.json.JsonPrimitive(callPacket.callId))
                                put("duration_ms", kotlinx.serialization.json.JsonPrimitive(callPacket.durationMs))
                            },
                        )
                    }.getOrNull()
                }
                if (transientAudio != null) {
                    return message.copy(parts = message.parts + transientAudio)
                }
            }
        }

        val config = input.audioAnalysisConfig ?: return message
        if (config.assistantId != session.state.value.assistantId.toString()) return message
        // Re-evaluate at acceptance: the main model may have changed while this input was queued.
        // Keep the original opt-in and endpoint snapshot. Native mode never starts an observer job.
        if (input.voiceCallKind == null) {
            val settings = settingsStore.settingsFlow.value
            val assistant = settings.getAssistantById(session.state.value.assistantId) ?: return message
            val model = settings.findModelById(boundaryModelId(assistant, settings.chatModelId))
            val provider = model?.findProvider(settings.providers)
            val baseRoute = assistant.chatAudioRoute(model, provider)
            val stAudioEnabled = if (
                baseRoute == ChatAudioRoute.NATIVE &&
                message.parts.any { it is UIMessagePart.Audio } &&
                me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(
                    provider = provider,
                    model = model,
                )
            ) {
                val httpClient = runCatching {
                    org.koin.java.KoinJavaComponent.getKoin().get<okhttp3.OkHttpClient>()
                }.getOrElse { okhttp3.OkHttpClient() }
                me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.resolveAudioEnabled(
                    client = httpClient,
                    provider = provider,
                    model = model,
                )
            } else null
            if (assistant.chatAudioRoute(model, provider, stAudioEnabled = stAudioEnabled) != ChatAudioRoute.ANALYSIS) {
                return message
            }
        }
        val packet = input.originalVoiceAudio?.takeIf { it.callId == input.voiceCallId &&
            it.config === config && input.voiceCallKind == "turn" }
        if (packet == null && message.parts.none { it is UIMessagePart.Audio }) return message
        fun requireCurrent() {
            check(session.state.value.assistantId.toString() == config.assistantId) { "原声所属 AI 已变化" }
            if (packet != null) {
                val call = liveVoiceContexts[packet.callId]
                if (call?.status != OrbisVoiceCallStatus.ACTIVE || call.assistantId != config.assistantId ||
                    call.conversationId != session.id.toString()) throw CancellationException("通话已经结束")
                // Recheck both before dispatch and after the optional result. Disabling call
                // analysis must keep the accepted human words, not cancel their main reply.
                check(settingsStore.settingsFlow.value.callAudioAnalysisEnabled(config.assistantId)) {
                    "call_audio_analysis_disabled"
                }
            }
        }
        var newAudio: UIMessagePart.Audio? = null
        try {
            kotlin.coroutines.coroutineContext.ensureActive()
            requireCurrent()
            val source = if (packet == null) message else {
                val saved = me.rerere.rikkahub.data.orbis.voice.OrbisVoiceNotes(context, filesManager)
                    .save(packet.wavBytes, "wav", transcript = "", durationMs = packet.durationMs)
                newAudio = saved
                message.copy(parts = message.parts + saved.copy(metadata = kotlinx.serialization.json.JsonObject(
                    saved.metadata.orEmpty() + ("orbis_audio_observation_only" to kotlinx.serialization.json.JsonPrimitive(true)))))
            }
            requireCurrent()
            val prepared = withContext(me.rerere.ai.provider.ModelAccessContext { modelId ->
                requireCurrent()
                check(boundaryHost.permits(config.assistantId, "model", modelId)) { "原声分析模型已停用" }
            }) {
                me.rerere.rikkahub.data.orbis.audioanalysis.OrbisAudioAnalysis.prepare(
                    context, config, session.id, source)
            }
            kotlin.coroutines.coroutineContext.ensureActive()
            requireCurrent()
            return prepared
        } catch (cancelled: CancellationException) {
            newAudio?.let { saved ->
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { filesManager.deleteChatFiles(listOf(saved.url.toUri())) }
                }
            }
            throw cancelled
        } catch (_: Exception) {
            // Analysis is optional; neither a provider failure nor WAV persistence blocks speech.
            newAudio?.let { saved ->
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { filesManager.deleteChatFiles(listOf(saved.url.toUri())) }
                }
            }
            Log.w(TAG, "Audio preparation unavailable; original human input kept")
            return message
        }
    }

    fun sendMessage(conversationId: Uuid, content: List<UIMessagePart>, answer: Boolean = true,
        orbisQuote: me.rerere.ai.ui.OrbisMessageQuote? = null): Boolean {
        if (content.isEmptyInputMessage()) return false
        val session = getOrCreateSession(conversationId)
        if (boundaryPaused(session) || (answer && boundaryModelDisabled(session))) return false
        synchronized(session) {
            if (session.externalAssistantAppendInProgress) {
                addError(IllegalStateException("外部消息正在保存，请稍后重试；输入草稿仍保留。"),
                    conversationId, title = "消息未发送，草稿保留")
                return false
            }
            val queueInsteadOfInterrupt = shouldQueueHumanSendWhileGenerating(
                queueSendEnabled = settingsStore.settingsFlow.value.displaySetting.queueSendWhileGenerating,
                hasUnfinishedJobs = session.hasUnfinishedJobs(),
                hasSubmittingMessage = session.submittingMessage != null,
                humanContinuationActive = session.humanContinuation.value != null,
                manualContextWriteInProgress = session.manualContextWriteInProgress,
                generationRecoveryBlocked = session.generationRecoveryBlocked,
                queuePaused = session.messageQueue.state.value.paused,
                queueResetting = queueControls.isResetting(session.id),
                gatewayBlocked = gatewaySubmissionBlocked(session.id),
                hasUnexecutedTools = session.state.value.currentMessages.any {
                    it.getTools().any { tool -> !tool.isExecuted }
                },
            )
            if (orbisQuote != null && (!needsHumanContinuation(session, freshHumanInput = true) || queueInsteadOfInterrupt)) {
                check(session.isInitialized) { "聊天尚未读完，请稍后发送引用。" }
                session.state.value.requireCurrentQuote(orbisQuote)
            }
            if (!tryClearReasoningOptimizationOnNewChat(conversationId)) {
                addError(
                    IllegalStateException("正在整理当前窗口的思考链，请稍候完成后再发新消息（或先取消整理）；草稿仍保留。"),
                    conversationId,
                    title = "思考链整理中，消息未发送",
                )
                return false
            }
            if (needsHumanContinuation(session, freshHumanInput = true) && !queueInsteadOfInterrupt) {
                startHumanContinuation(session, QueuedMessage(parts = content.toList(), answer = answer,
                    orbisQuote = orbisQuote, orbisUserMessageTime = captureHumanMessageTime(session),
                    audioAnalysisConfig = captureAudioAnalysisConfig(session, content)))
                return true
            }
            val messageId = Uuid.random()
            val freshPermit = issueFreshHumanPermit(session, messageId)
            if (freshPermit != null || session.messageQueue.state.value.paused) prepareExplicitFreshInput(session)
            else if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(content, answer, id = messageId, orbisQuote = orbisQuote,
                orbisUserMessageTime = captureHumanMessageTime(session), freshHumanInputPermit = freshPermit,
                audioAnalysisConfig = captureAudioAnalysisConfig(session, content))
            dispatchNextQueuedMessage(conversationId)
        }
        return true
    }

    private fun needsHumanContinuation(session: ConversationSession, freshHumanInput: Boolean = false,
        explicitRegeneration: Boolean = false): Boolean =
        session.humanContinuation.value != null || session.manualContextWriteInProgress ||
            session.generationRecoveryBlocked || session.hasUnfinishedJobs() || session.submittingMessage != null ||
            (!freshHumanInput && !explicitRegeneration && session.messageQueue.state.value.paused) || queueControls.isResetting(session.id) ||
            (gatewaySubmissionBlocked(session.id) && !(freshHumanInput && freshHumanReady(session))) || session.state.value.currentMessages.any {
                it.getTools().any { tool -> !tool.isExecuted }
            }

    private fun humanContinuationFor(session: ConversationSession,
        recovered: me.rerere.rikkahub.data.ai.checkpoint.HumanContinuationJournal.Recovery? = null,
    ): HumanContinuationLane = synchronized(session) {
        check(!session.externalAssistantAppendInProgress) { "外部消息正在保存，请稍后重试；原输入未修改。" }
        session.humanContinuation.value ?: run {
            session.writeFence.revoke()
            val baseline = recovered?.baseline ?: session.state.value
            val ordinaryInput = if (recovered == null) session.ordinaryInputSaveHandoff?.takeIf {
                it.initialFor(baseline) != null
            } else null
            val initial = recovered?.snapshot ?: ordinaryInput?.initialFor(baseline) ?: baseline
            val checkpointId = recovered?.runId ?: Uuid.random()
            lateinit var created: HumanContinuationLane
            val storage = HumanContinuationContextStore(
                baseline = baseline, durableBaseline = recovered?.durableBaseline ?: baseline,
                runId = checkpointId, writeMutex = session.orbisPromptEditMutex, journal = humanContinuationJournal,
                read = { conversationRepo.getConversationById(session.id) },
                proveBaseline = { disk, expected ->
                    ordinaryInput?.provesCommittedInput(disk, expected) == true ||
                        generationJournal.provesInFlightBaseline(disk, expected)
                },
                commit = conversationRepo::commitHumanContinuation,
                saveLatest = { snapshot -> conversationRepo.commitLiveConversation(snapshot).also { stored ->
                    // Normalize committed metadata only while this exact visible state still
                    // owns the page. Never replace input/stream updates that arrived during IO.
                    session.state.compareAndSet(snapshot, stored)
                } },
                canWrite = { !queueControls.isResetting(session.id) && session.submittingMessage == null &&
                    !session.manualContextWriteInProgress },
                project = { created.projectContext(it) }, latest = { created.state.value },
                onStored = { /* Saving never replaces a newer visible state. */ }, onRebased = { before, after -> created.acceptCompaction(before, after) },
                reconcileStream = generationJournal::streamedContinuationEnrichment,
                onEnriched = { created.acceptStreamEnrichment(it) },
                retireOldJournal = { stored ->
                    if (generationJournal.hasCheckpoint(session.id)) {
                        val proof = stored.withCheckpointSelections(baseline)
                        retireGenerationAfterContinuation(session, proof)
                    }
                    check(!generationJournal.hasCheckpoint(session.id)) { "本次整理未提交，原消息保留。" }
                },
            )
            created = HumanContinuationLane(baseline, appScope, persist = { snapshot ->
                withContext(Dispatchers.IO) {
                    // This is already an independent, coalescing observer. A fixed 1.5 s
                    // deadline repeatedly cancelled valid long-history transactions and
                    // prevented savedRevision from settling. Keep parent cancellation and
                    // the transactional snapshot checks; never join this writer on send.
                    storage.save(snapshot)
                }
            }, onFailure = { failure ->
                addError(failure, session.id, title = "本轮未能完成，请查看下方原因")
            }, onSaveFailure = { failure ->
                // Background persistence errors stay storage notices and must never overwrite a
                // human turn's generation failure receipt (even if a delayed save throws after a
                // newer human turn starts).
                addError(failure, session.id, title = "本轮未能完成，请查看下方原因")
            }, onGenerationFailure = { turnSnapshot, turnInput, failure ->
                if (BuildConfig.ORBIS_ENABLED) {
                    me.rerere.rikkahub.data.ai.transformers.recordHumanContinuationGenerationFailureIfEligible(
                        store = previousTurnErrors,
                        turnSnapshot = turnSnapshot,
                        turnInput = turnInput,
                        failure = failure,
                    )
                }
                addError(failure, session.id, title = "本轮未能完成，请查看下方原因")
            }, onIdleSaved = { lane ->
                // Saving/producer completion only schedules a local handoff. Never replay an
                // input or clear a remote/automatic safety hold as a consequence of becoming idle.
                appScope.launch(Dispatchers.Main) {
                    session.orbisPromptEditMutex.withLock {
                        if (sessions[session.id] === session && session.humanContinuation.value === lane) {
                            try { requireWritableHistoryLocked(session) }
                            catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { /* A real writer/checkpoint still owns history. */ }
                        }
                    }
                }
            }, initial = initial, checkpointId = checkpointId, checkpoint = { snapshot ->
                // No old-job join, history mutex or Room operation may precede this write.
                withContext(Dispatchers.IO) {
                    storage.checkpoint(snapshot)
                }
            }, contextStore = storage, sharedState = session.state, onInputSaved = { stored, input ->
                if (me.rerere.rikkahub.data.orbis.wake.isManualWakeBoundary(input)) appScope.launch {
                    try { closeMicrophoneWakeBatches(stored, input) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { Log.w(TAG, "Wake archive boundary could not be saved; original records retained") }
                }
            })
            session.humanContinuation.value = created
            // Keep old queue entries and receipts for management; do not silently replay them.
            session.messageQueue.holdAllInputsForFreshRecovery()
            session.generationRecoveryBlocked = true
            session.cancelJobs().forEach { old -> old.invokeOnCompletion { created.requestSave() } }
            created
        }
    }

    /** Human interruption is normal conversation control, not a queue recovery operation.
     * Fence the displayed producer immediately. Its cleanup and old tools remain separate;
     * neither a remote-idle check nor a failed save may gate the human's next message.
     */
    fun interruptGenerationForHuman(conversationId: Uuid) {
        val session = sessions[conversationId] ?: return
        synchronized(session) {
            if (session.externalAssistantAppendInProgress) return
            humanContinuationFor(session).stop()
        }
    }

    /** Register before generation; accepting/saving input never waits for simulator disk I/O. */
    private fun recordBodyHuman(conversation: Conversation, message: UIMessage,
        voiceRecord: OrbisVoiceCallRecord? = null) {
        if (!BuildConfig.ORBIS_ENABLED || conversation.isConsultation) return
        appScope.launch(Dispatchers.IO) {runCatching {
            me.rerere.rikkahub.data.orbis.plugins.emitPluginMessage(context,conversation.assistantId.toString(),conversation.id.toString(),
                if(message.orbisVoiceCallKind=="wake") "voice.wake" else "message.human",message)
        }}
        appScope.launch(Dispatchers.IO) {
            runCatching { me.rerere.rikkahub.data.orbis.market.MarketShares(context).apply {
                human(conversation.assistantId.toString(), conversation.id.toString(), message)
            }.flush() }
        }
        if (message.orbisVoiceCallKind == "wake" && voiceRecord != null) {
            bodyStatus?.recordVoiceWake(conversation.assistantId.toString(), conversation.id.toString(), message, voiceRecord)
        } else bodyStatus?.recordHuman(conversation.assistantId.toString(), conversation.id.toString(), message)
    }

    /** Synchronous acceptance, no disk call, no old-job join, and no recovery permission gate. */
    private fun startHumanContinuation(session: ConversationSession, input: QueuedMessage,
        voiceRecord: OrbisVoiceCallRecord? = null, onInputPersisted: ((Boolean) -> Unit)? = null,
        expectedAssistantId: Uuid? = null): Job {
        val lane = humanContinuationFor(session)
        session.messageQueue.remove(input.id) // Only the exact accepted input, never the old queue.
        val userMessage = UIMessage(id = input.id, role = MessageRole.USER, parts = input.parts,
            orbisQuote = input.orbisQuote, orbisUserMessageTime = input.orbisUserMessageTime,
            orbisVoiceCallId = input.voiceCallId, orbisVoiceCallKind = input.voiceCallKind)
        recordBodyHuman(session.state.value, userMessage)
        val generation = lane.send(userMessage, input.answer, onInputPersisted,
            prepareInput = if (input.audioAnalysisConfig == null && input.originalVoiceAudio == null) null else ({ accepted ->
                prepareHumanAudioInput(session, input, accepted)
            })) { snapshot, owner, publish ->
            try {
                expectedAssistantId?.let { requireGardenQuickChatTarget(session.id, it) }
                input.boundaryRecoveryAssistantId?.let { expected ->
                    check(snapshot.assistantId == expected && conversationRepo.getConversationById(session.id)?.assistantId == expected) {
                        "继续申请所属 AI 已变化，本次未发送。"
                    }
                }
                input.boundaryRecoveryRevision?.let { revision ->
                    boundaryHost.requireInput(snapshot.assistantId.toString(), session.id.toString(), revision)
                }
                val voiceStream = input.voiceCallId?.takeIf { input.voiceCallKind in setOf("turn", "opening", "visual") }
                    ?.let { voiceReplyStreams[input.id] }
                val completed = generateHumanContinuation(session, lane, snapshot, owner, publish, voiceRecord,
                    boundaryRecoveryRevision = input.boundaryRecoveryRevision, voiceStream = voiceStream)
                if (lane.isCurrent(owner)) {
                    val previousIds = snapshot.currentMessages.map { it.id }.toSet()
                    val messages = lane.state.value.currentMessages.filter { it.id !in previousIds }
                    // Waiting for a decision is a normal suspended turn, not a failed reply.
                    val finalSpeechText = messages.filter { it.role == MessageRole.ASSISTANT }
                        .mapNotNull { it.privateRoomAutomaticSpeechText() }.joinToString("\n").ifBlank { null }
                    voiceStream?.finish()
                    input.reply?.complete(finalSpeechText)
                    if (input.reply == null && input.voiceCallId == null) notifyGenerationDone(session, completed)
                } else {
                    voiceStream?.abort()
                }
            } catch (error: Exception) {
                input.voiceCallId?.let { voiceReplyStreams[input.id]?.abort() }
                input.reply?.completeExceptionally(error)
                throw error
            }
        }
        generation.invokeOnCompletion { input.reply?.complete(null) }
        if (input.voiceCallId != null) {
            voiceGenerationJobs[input.id] = generation
            generation.invokeOnCompletion { voiceGenerationJobs.remove(input.id, generation) }
        }
        return generation
    }

    /** Optional tool/memory preparation must not lock out a human text request. */
    private suspend fun <T> freshContextOr(fallback: T, action: suspend () -> T): T {
        // Optional SDK/file preparation has a separate owner. Its cancellation cleanup cannot
        // hold up the caller's timeout or the next human request.
        val preparation = appScope.async(Dispatchers.IO) { action() }
        return try { kotlinx.coroutines.withTimeoutOrNull(2_000) { preparation.await() } ?: fallback }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { fallback }
        finally { preparation.cancel() }
    }

    private suspend fun generateHumanContinuation(session: ConversationSession, lane: HumanContinuationLane,
        snapshot: Conversation, owner: Long, publish: (Conversation) -> Unit,
        voiceRecord: OrbisVoiceCallRecord? = null,
        requireFreshToolApproval: Boolean = false,
        continuationEvent: OrbisInboxEvent? = null,
        requireImageInput: Boolean = false,
        allowCompaction: Boolean = true,
        boundaryRecoveryRevision: Long? = null,
        voiceStream: me.rerere.rikkahub.data.orbis.voice.VoiceStreamingReplyChannel? = null,
    ): Boolean {
        fun requireOwner() {
            if (!lane.isCurrent(owner)) throw CancellationException("已由新的人类消息接替")
            continuationEvent?.let { event ->
                val binding = orbisEvents.inbox.state.value.bindings[event.source]
                if (sessions[session.id] !== session || session.humanContinuation.value !== lane ||
                    binding?.enabled != true || binding.assistantId != event.assistantId ||
                    binding.conversationId != event.conversationId ||
                    !(if (me.rerere.rikkahub.data.orbis.isTabletopEventSource(event.source) ||
                        me.rerere.rikkahub.data.orbis.isEncounterEventSource(event.source) ||
                        me.rerere.rikkahub.data.orbis.isDeviceEventSource(event.source)) nativeSentinels.mayDeliver(event)
                    else me.rerere.rikkahub.data.orbis.sentinel.sentinelMayDeliver(nativeSentinels.rules.state.value, event)))
                    throw CancellationException("通知已暂停或原对话绑定改变")
            }
        }
        val settings = settingsStore.settingsFlow.value
        val configured = settings.getAssistantById(snapshot.assistantId) ?: error("当前 AI 已不存在，请重新选择。")
        val assistant = voiceRecord?.modelId?.let { configured.copy(chatModelId = Uuid.parse(it)) } ?: configured
        check(voiceRecord == null || voiceRecord.assistantId == assistant.id.toString()) { "通话所属 AI 已改变。" }
        val primaryModelId = boundaryModelId(assistant, settings.chatModelId)
        val effectiveModelId = if (voiceRecord == null && continuationEvent != null &&
            me.rerere.rikkahub.data.model.isBackgroundWakeEventSource(continuationEvent.source)
        ) {
            me.rerere.rikkahub.data.model.resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = assistant,
                primaryModelId = primaryModelId,
                isHiddenDecision = false,
                isBackgroundWakeEvent = true,
                requireImageInput = requireImageInput,
            )
        } else {
            primaryModelId
        }
        val model = settings.findModelById(effectiveModelId)
            ?: error("请先选择可用的聊天模型。")
        return withHumanGatewayInvocation(gatewayInvocations, snapshot.id.toString(),
            gatewayApprovalBatch(snapshot, model.id.toString()),
            settle = { requests, reason ->
                settleTerminatedGatewayInvocation(session, snapshot.assistantId, model,
                    model.findProvider(settings.providers), requests, reason)
            }) { rememberGatewayRequest ->
            check(!requireImageInput || me.rerere.ai.provider.Modality.IMAGE in model.inputModalities) {
                "当前模型不支持查看通知中的图片，原图已保留，没有降级成纯文字。"
            }
            check(voiceRecord?.video != true || me.rerere.ai.provider.Modality.IMAGE in model.inputModalities) {
                "当前通话模型不支持图片，未将视频通话静默降级。"
            }
            val sustainedOpt = assistant.deepSeekReasoningFilter.isSustainedOptimizationEnabled
            val compactionCatalog = ConversationCompactionControl(
                thresholdTokens = assistant.compactionThresholdTokens,
                pairedSummaryEnabled = snapshot.orbisPrompt.pairedCompactionEnabled || sustainedOpt,
                captureLocalMemory = false,
                enhancedCompactionGuidance = sustainedOpt,
                readMessages = { lane.state.value.currentMessages },
                readGameArchives = { val c=lane.state.value
                    me.rerere.rikkahub.data.orbis.tabletop.gameArchiveContextReport(context,c.assistantId.toString(),c.id.toString(),c.currentMessages,orbisEvents.inbox.state.value,::tabletopWindowExists)
                },
                readHistory = { JsonInstant.encodeToString(compactionRepository.listHistory(snapshot.assistantId)) },
                commit = { before, replacement ->
                    val storage = checkNotNull(lane.contextStore)
                    val saved = withContext(Dispatchers.IO) {
                        storage.compact(capture = { lane.captureCompaction(owner, before) }) { source, durable ->
                            commitCompactionSnapshot(source, durable, replacement.copy(
                                messages = lane.enrichMessages(replacement.messages, source.compactionEpoch)), captureLocalMemory = false)
                        }
                    }
                    AppliedCompaction(saved.currentMessages, saved.compactionEpoch)
                },
            )
            val compaction = compactionCatalog.takeIf { allowCompaction }
            val normalTools = me.rerere.rikkahub.data.ai.tools.conversationToolSet(
                snapshot.currentMessages, compactionCatalog,
                address = me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress),
            ) { sourceIds ->
                withContext(Dispatchers.IO) {
                    chatToolFactory.createTools(settings, assistant, model, snapshot.workspaceCwd,
                        snapshot.id.toString(), voiceCallId = voiceRecord?.id, allowAmbientCallBinding = false,
                        imageSourceMessageIds = sourceIds,
                        expectedTurnEvent = snapshot.currentMessages.lastOrNull { it.role == MessageRole.USER }?.orbisEvent,
                        atlasTurnInputMessages = snapshot.currentMessages,
                        boundaryPauseAllowed = { boundaryRecoveryRevision != null &&
                            boundaryHost.recoveryPending(assistant.id.toString(), snapshot.id.toString(), boundaryRecoveryRevision) },
                        readActiveConversation = { requireOwner(); lane.state.value },
                        recallOwnMessage = { requireOwner(); recallAiMessage(snapshot.id, assistant.id, it) },
                        editHistoricalReasoning = { targetConvId, targetMsgId, transform ->
                            requireOwner()
                            editHistoricalReasoningFromTool(
                                callerConversationId = snapshot.id,
                                targetConversationId = targetConvId,
                                assistantId = assistant.id,
                                messageId = targetMsgId,
                                transform = transform,
                            )
                        },
                        optimizeHistoricalReasoning = { scope, includeAll, recentCount, ids ->
                            requireOwner()
                            runReasoningOptimizationFromTool(
                                conversationId = snapshot.id,
                                assistantId = assistant.id,
                                scope = scope,
                                includeAllHistory = includeAll,
                                recentCount = recentCount,
                                specificMessageIds = ids,
                            )
                        },
                        updateConversationPrompt = { edit -> requireOwner(); updateOrbisPromptFromTool(snapshot.id, assistant.id, edit) },
                        onWorkshopAccepted = { accepted -> lane.registerWorkshopReturn(owner, accepted) })
                }
            }
            val recoveryTools = if (boundaryRecoveryRevision == null) normalTools else normalTools.filterNot {
                it.name == me.rerere.rikkahub.data.orbis.boundary.BOUNDARY_TOOL
            } + me.rerere.rikkahub.data.ai.tools.createBoundaryRecoveryTool(
                boundaryHost, assistant.id.toString(), snapshot.id.toString(), boundaryRecoveryRevision,
                bindingCurrent = { lane.isCurrent(owner) && lane.state.value.assistantId == assistant.id },
                verifyConversation = { conversationRepo.getConversationById(snapshot.id)?.assistantId == assistant.id },
                address = me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress))
            val preparedTools = recoveryTools.map { definition -> definition.copy(execute = { arguments ->
                requireOwner()
                definition.execute(arguments)
            }) }
            val memories = freshContextOr(emptyList<me.rerere.rikkahub.data.model.AssistantMemory>()) {
                if (!me.rerere.rikkahub.data.ai.legacyMemoryEnabled(assistant.enableMemory)) emptyList()
                else if (assistant.useGlobalMemory) memoryRepository.getGlobalMemories()
                else memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
            }
            // Honour the already-saved request projection even in the isolated lane. Reading it
            // is bounded and does not rewrite history; a failed read must not resend pruned parts.
            val pruning = if (BuildConfig.ORBIS_ENABLED) checkNotNull(
                freshContextOr<me.rerere.rikkahub.data.ai.contextpruning.ContextPruningState?>(null) {
                    me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning
                        .open(context, assistant.id, snapshot.id).snapshot()
                }
            ) { "上下文整理设置暂未读完，本轮未发送；聊天已保留，可以稍后重试。" } else null
            val continuationInputs = buildList<me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer> {
                if (pruning != null) add(object : me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer {
                    override suspend fun transform(ctx: me.rerere.rikkahub.data.ai.transformers.TransformerContext,
                        messages: List<UIMessage>): List<UIMessage> =
                        me.rerere.rikkahub.data.ai.contextpruning.projectContextPruningForRequest(messages, pruning)
                            .projectDeletedToolBriefReceipts()
                })
                // The active call does not require the old call-archive writer to finish.
                addAll(me.rerere.rikkahub.data.ai.transformers.conversationInputTransformers(
                    includeVoiceArchive = false, includeVideoCall = voiceRecord != null))
                add(templateTransformer)
                add(workspaceReminderTransformer)
                add(me.rerere.rikkahub.data.ai.transformers.OrbisQuotedReplyTransformer)
                add(me.rerere.rikkahub.data.ai.transformers.OrbisUserMessageTimeTransformer)
            }
            val continuationTargetMessageId = if (BuildConfig.ORBIS_ENABLED && !snapshot.isConsultation) {
                me.rerere.rikkahub.data.ai.transformers.resolveEligiblePreviousTurnErrorTargetMessageId(snapshot.currentMessages)
            } else null
            val isEligibleHumanContinuationTurn = continuationTargetMessageId != null
            val capturedContinuationError = if (isEligibleHumanContinuationTurn) {
                previousTurnErrors.peek(assistant.id, snapshot.id)
            } else null
            val continuationReceiptTransformer = if (capturedContinuationError != null && continuationTargetMessageId != null) {
                me.rerere.rikkahub.data.ai.transformers.PreviousTurnErrorReceiptTransformer(
                    receipt = capturedContinuationError,
                    targetMessageId = continuationTargetMessageId,
                    projectedAtMs = System.currentTimeMillis(),
                )
            } else null
            val continuationInputsWithReceipt = if (continuationReceiptTransformer != null) {
                continuationInputs + continuationReceiptTransformer
            } else continuationInputs
            requireOwner()
            var current = snapshot
            var generationPrefixCount = snapshot.messageNodes.lastIndex.coerceAtLeast(0)
            val baselineMessageIds = snapshot.currentMessages.map { it.id }.toSet()
            fun projectContinuationOutput(base: Conversation, messages: List<UIMessage>): Conversation {
                val projected = me.rerere.rikkahub.data.model.projectMessagesPreservingMidTurnSilentPats(
                    current = base,
                    messages = messages,
                    initialMessageIds = baselineMessageIds,
                ) { message ->
                    generationVoiceOwnership(message, baselineMessageIds, voiceRecord?.id, "turn")
                }
                return me.rerere.rikkahub.data.model.withCommittedHistoricalReasoningEdits(projected, lane.state.value)
            }
            suspend fun admitContinuationOutput(messages: List<UIMessage>): Boolean {
                requireOwner()
                val visible = lane.state.value
                requireCompactionEpoch(current.compactionEpoch, visible.compactionEpoch)
                // Regeneration's request can omit the old reply. Project onto the complete
                // visible page so that its alternative branches still count toward the row.
                val projected = projectContinuationOutput(visible, messages)
                val softReached = withContext(Dispatchers.IO) {
                    me.rerere.rikkahub.data.ai.admitGenerationConversation(projected, generationPrefixCount)
                }
                requireOwner()
                return softReached
            }
            var completed = false
            var stopped: OrbisGatewayTerminalReason? = null
            var stoppedByHistoryBudget = false
            var stoppedByToolSteps = false
            val notifyChat = voiceRecord == null && !snapshot.isConsultation
            val senderName = assistant.name.ifBlank { model.displayName }
            var notificationEnded = false
            val generationId = Uuid.random()
            val foregroundStarted = runCatching { ChatGenerationForegroundService.acquire(context,
                generationId, session.id) }.getOrDefault(false)
            var contAutoReadDriver: NormalChatAutoReadDriver? = null
            try {
                val contVoicePreviousIds = snapshot.currentMessages.map { it.id }.toSet()
                val contVoiceChunker = voiceStream?.let {
                    me.rerere.rikkahub.data.orbis.voice.VoiceStreamingSentenceChunker(
                        onlyReadQuoted = settings.displaySetting.ttsOnlyReadQuoted,
                        onlyReadOutsideBrackets = settings.displaySetting.ttsOnlyReadOutsideBrackets,
                    )
                }
                contAutoReadDriver = if (
                    voiceStream == null &&
                    notifyChat &&
                    !snapshot.isConsultation &&
                    settingsStore.settingsFlow.value.displaySetting.autoPlayTTSAfterGeneration
                ) {
                    NormalChatAutoReadDriver(
                        conversationId = snapshot.id,
                        previousMessageIds = contVoicePreviousIds,
                        onlyReadQuoted = settings.displaySetting.ttsOnlyReadQuoted,
                        onlyReadOutsideBrackets = settings.displaySetting.ttsOnlyReadOutsideBrackets,
                        emitEvent = { _autoReadStreamFlow.tryEmit(it) },
                    )
                } else null
                generationLoop.generateText(
                    settings = settings.copy(networkSetting = settings.networkSetting.copy(enableAutoRetry = false)),
                    model = model, assistant = assistant, messages = snapshot.currentMessages,
                    memories = memories, tools = reviewUncertainContinuationTools(preparedTools, snapshot.currentMessages,
                        requireFreshApproval = requireFreshToolApproval, hasCurrentGrant = { tool ->
                            val approvals = ToolApprovalStore.get(context)
                            tool.isApprovalCurrent() && (approvals.allowsAll(assistant.id.toString()) ||
                                tool.hostApproval?.let { approvals.permits(assistant.id.toString(), it) } == true)
                        }),
                    conversationId = snapshot.id, conversationSystemPrompt = snapshot.customSystemPrompt,
                    boundaryRecoveryRevision = boundaryRecoveryRevision,
                    orbisPrompt = snapshot.orbisPrompt, conversationModeInjectionIds = snapshot.modeInjectionIds,
                    conversationLorebookIds = snapshot.lorebookIds, workspaceCwd = snapshot.workspaceCwd,
                    initialContextEpoch = snapshot.compactionEpoch,
                    compactionControl = compaction,
                    includeCompactionReminder = true,
                    // Pure prompt/reply transformations must not disappear merely because a
                    // previous request is finishing. File-backed history rewrites remain separate.
                    inputTransformers = continuationInputsWithReceipt,
                    outputTransformers = outputTransformers,
                    // Human continuations (including recovery, regeneration, tool approval, and
                    // tabletop turns) still belong to this companion's original chat and must
                    // retain local memory / pinned notes.
                    allowLocalMemory = humanContinuationAllowsLocalMemory(snapshot.isConsultation),
                    allowObservation = !snapshot.isConsultation,
                    durableCheckpoints = false, stopOnUnknownToolOutcome = false,
                    maxAutomaticContinuations = 0,
                    emitTerminalEvidence = true,
                    outputFrozenPrefixCount = frozenOutputPrefixCount(snapshot.currentMessages),
                    admitOutput = ::admitContinuationOutput,
                    requireActiveTurn = ::requireOwner,
                    onGatewayRequest = { request ->
                        gatewayRequests.remember(request)
                        rememberGatewayRequest(request)
                    },
                ).collect { chunk ->
                    requireOwner()
                    when (chunk) {
                        is GenerationChunk.Messages -> {
                            // Also guard collector publication (including denied/answered
                            // tool receipts), before either RAM or its async writer sees it.
                            admitContinuationOutput(chunk.messages)
                            current = projectContinuationOutput(current, chunk.messages)
                            publish(current)
                            if (voiceStream != null && contVoiceChunker != null && !voiceStream.isAborted) {
                                val newAssistants = current.currentMessages.filter { msg ->
                                    msg.id !in contVoicePreviousIds && msg.role == MessageRole.ASSISTANT && !msg.isCompactionSummary()
                                }
                                voiceStream.updateLiveText(
                                    newAssistants.mapNotNull { it.privateRoomAutomaticSpeechText() }.joinToString("\n")
                                )
                                contVoiceChunker.onMessages(newAssistants).forEach { voiceStream.emitSentence(it) }
                            }
                            contAutoReadDriver?.onMessages(current.currentMessages)
                            if (notifyChat) current.currentMessages.lastOrNull()?.let { message ->
                                if (message.role == MessageRole.ASSISTANT && message.privateRoomPublicReplyText() != null) {
                                    appEventBus.tryEmit(AppEvent.ChatGenerationUpdate(
                                        snapshot.id, message.privateRoomSafePresentation(), senderName))
                                }
                            }
                        }
                        is GenerationChunk.DurableBoundary -> chunk.result.completeExceptionally(
                            IllegalStateException("独立续聊不接管旧轮的保存确认"))
                        is GenerationChunk.CompactionCommit -> {
                            try {
                                requireCompactionEpoch(chunk.contextEpoch, lane.state.value.compactionEpoch)
                                val applied = checkNotNull(compaction).commit(chunk.before, chunk.replacement)
                                // updateCurrentMessages does not remove old nodes. Adopt the actual
                                // committed context before the next same-run model continuation.
                                current = lane.state.value
                                generationPrefixCount = current.messageNodes.lastIndex.coerceAtLeast(0)
                                chunk.result.complete(applied)
                            } catch (failure: Exception) {
                                chunk.result.completeExceptionally(failure)
                                if (failure is CancellationException) throw failure
                            }
                        }
                        is GenerationChunk.TerminalResponse -> completed = true
                        is GenerationChunk.HistoryBudgetStop -> {
                            stopped = OrbisGatewayTerminalReason.BUDGET_EXHAUSTED
                            stoppedByHistoryBudget = true
                        }
                        is GenerationChunk.ToolStepLimitStop -> {
                            stopped = OrbisGatewayTerminalReason.BUDGET_EXHAUSTED
                            stoppedByToolSteps = true
                        }
                        else -> Unit
                    }
                }
                requireOwner()
                if (voiceStream != null && contVoiceChunker != null && !voiceStream.isAborted) {
                    val hasPendingTools = current.currentMessages.any { msg ->
                        msg.parts.any { it is UIMessagePart.Tool && it.isPending }
                    }
                    if (!hasPendingTools) {
                        val finalAssistants = current.currentMessages.filter { msg ->
                            msg.id !in contVoicePreviousIds && msg.role == MessageRole.ASSISTANT && !msg.isCompactionSummary()
                        }
                        val fullText = finalAssistants.mapNotNull { it.privateRoomAutomaticSpeechText() }.joinToString("\n")
                        contVoiceChunker.finish(finalAssistants, fullText).forEach { voiceStream.emitSentence(it) }
                        voiceStream.finish()
                    } else {
                        contVoiceChunker.abort()
                        voiceStream.abort()
                    }
                }
                if (contAutoReadDriver != null) {
                    val hasPendingTools = current.currentMessages.any { msg ->
                        msg.parts.any { it is UIMessagePart.Tool && it.isPending }
                    }
                    contAutoReadDriver.finish(current.currentMessages, hasPendingTools)?.let { streamed ->
                        lastAutoReadStreamedTurns[snapshot.id] = streamed
                    }
                }
                if (notifyChat) {
                    // Independent continuations bypass handleMessageComplete. They must still
                    // reach the same foreground/permission-aware system notification subscriber.
                    val reply = completedSpeechReply(current, completed && stopped == null)
                    appEventBus.emit(AppEvent.ChatGenerationEnded(snapshot.id, senderName,
                        reply?.text?.take(50)?.trim()))
                    notificationEnded = true
                }
            } finally {
                contAutoReadDriver?.abort()
                // Cancellation/error only clears progress. A superseded owner must not clear
                // the next turn's progress or announce its partial reply as completed.
                if (notifyChat && !notificationEnded && lane.isCurrent(owner)) {
                    appEventBus.tryEmit(AppEvent.ChatGenerationEnded(snapshot.id, senderName, null))
                }
                if (foregroundStarted) ChatGenerationForegroundService.release(context, generationId)
            }
            requireOwner()
            val pendingApproval = gatewayApprovalBatch(current, model.id.toString(), pendingOnly = true)
            if (isEligibleHumanContinuationTurn) {
                when {
                    stoppedByHistoryBudget ->
                        previousTurnErrors.recordCode(assistant.id, snapshot.id, "message_node_storage_limit")
                    stoppedByToolSteps ->
                        previousTurnErrors.recordCode(assistant.id, snapshot.id, "tool_step_limit_reached")
                    completed && stopped == null && pendingApproval == null &&
                        capturedContinuationError != null && continuationReceiptTransformer?.wasProjected == true ->
                        previousTurnErrors.clearIfMatching(assistant.id, snapshot.id, capturedContinuationError.id)
                }
            }
            HumanGatewayOutcome(completed,
                pendingApproval = pendingApproval,
                stopped = stopped)
        }
    }

    /** Native garden drawer only. No page text, solution, bridge payload or auto-send path. */
    suspend fun requireGardenQuickChatTarget(conversationId: Uuid, assistantId: Uuid) {
        val settings = settingsStore.settingsFlow.value
        check(settings.assistantId == assistantId && settings.getAssistantById(assistantId) != null) {
            "当前 AI 已改变，请重新选择聊天窗口。"
        }
        check(conversationRepo.getConversationSummaryOfAssistant(conversationId, assistantId) != null) {
            "原聊天窗口已不存在或已移动，没有新建窗口。"
        }
        val session = sessions[conversationId]
        check(session?.isInitialized == true && session.state.value.assistantId == assistantId) {
            "聊天尚未完整读取，请重新打开侧栏。"
        }
    }

    suspend fun trySendGardenQuickChat(conversationId: Uuid, assistantId: Uuid, text: String, images: List<UIMessagePart.Image> = emptyList(), onSavedLater: (() -> Unit)? = null): Boolean {
        requireGardenQuickChatTarget(conversationId, assistantId)
        val session = sessions[conversationId] ?: return false
        val committed = CompletableDeferred<Boolean>()
        val accepted = synchronized(session) {
            if (session.gardenInputReceipt?.isCompleted == false)
                throw me.rerere.rikkahub.data.orbis.GardenQuickChatSendRejected("garden_quick_chat_submitting")
            if (boundaryPaused(session)) throw me.rerere.rikkahub.data.orbis.GardenQuickChatSendRejected("garden_quick_chat_paused")
            if (boundaryModelDisabled(session)) throw me.rerere.rikkahub.data.orbis.GardenQuickChatSendRejected("garden_quick_chat_model_disabled")
            val settings = settingsStore.settingsFlow.value
            val displayed = session.displayedSnapshot()
            val state = me.rerere.rikkahub.data.orbis.GardenQuickChatState(
                currentAssistantId = settings.assistantId.toString(), targetAssistantId = assistantId.toString(),
                conversationAssistantId = displayed.assistantId.toString(),
                assistantExists = settings.getAssistantById(assistantId) != null, conversationExists = true,
                initialized = session.isInitialized,
                generating = session.displayedJobSnapshot() != null,
                submitting = session.submittingMessage != null,
                queued = session.messageQueue.state.value.messages.isNotEmpty() || session.automaticWakeQueue.pending.isNotEmpty(),
                pendingTool = displayed.currentMessages.any { m -> m.parts.any { it is UIMessagePart.Tool && it.isPending && !it.isExecuted } },
                voiceActive = OrbisVoiceCallRuntime.get(context).callState.value.isActive,
            )
            me.rerere.rikkahub.data.orbis.gardenQuickChatSendBlockReason(state, text, images.isNotEmpty())?.let {
                throw me.rerere.rikkahub.data.orbis.GardenQuickChatSendRejected(it)
            }
            val message = QueuedMessage(parts = (if (text.isBlank()) emptyList() else listOf(UIMessagePart.Text(text))) + images,
                orbisUserMessageTime = captureHumanMessageTime(session))
            // This is explicit fresh human input, just like the main composer. An old
            // recovery/remote hold must not veto it or resume any old queued input.
            if (needsHumanContinuation(session, freshHumanInput = true)) {
                session.gardenInputReceipt = committed
                try {
                    startHumanContinuation(session, message, onInputPersisted = { saved ->
                        val first = committed.complete(saved)
                        if (saved && !first) appScope.launch(Dispatchers.Main.immediate) { onSavedLater?.invoke() }
                    },
                        expectedAssistantId = assistantId)
                } catch (error: Throwable) { committed.complete(false); throw error }
                return@synchronized true
            }
            val freshPermit = issueFreshHumanPermit(session, message.id)
            val admitted = message.copy(freshHumanInputPermit = freshPermit)
            if (freshPermit != null) prepareExplicitFreshInput(session)
            session.messageQueue.resume() // Explicit new send only; a nonempty old queue was refused above.
            session.submittingMessage = admitted
            session.gardenInputReceipt = committed
            try {
                sendQueuedMessage(session, admitted, expectedAssistantId = assistantId,
                    inputReceipt = committed)
            } catch (error: Throwable) {
                committed.complete(false)
                if (session.submittingMessage?.id == message.id) session.submittingMessage = null
                throw error
            }
            true
        }
        // Clear a draft only after durable history persistence, not merely after scheduling a job.
        // Model failure AFTER this receipt leaves the user's message in its original conversation.
        return accepted && committed.await()
    }

    /** Reuse main-chat regeneration and its recovery/tool guards, against the displayed lane.
     * Admission is atomic with a new send; a stale drawer cannot cancel another generation.
     */
    suspend fun regenerateGardenQuickChat(conversationId: Uuid, assistantId: Uuid, messageId: Uuid) {
        requireGardenQuickChatTarget(conversationId, assistantId)
        val session = checkNotNull(sessions[conversationId])
        synchronized(session) {
            val settings = settingsStore.settingsFlow.value
            val displayed = session.displayedSnapshot()
            check(settings.assistantId == assistantId && displayed.assistantId == assistantId) { "当前 AI 或窗口归属已变化，请重新选择。" }
            check(!boundaryPaused(session) && !boundaryModelDisabled(session)) { "当前 AI 已暂停或模型不可用，请先核对设置。" }
            check(session.displayedJobSnapshot() == null &&
                session.submittingMessage == null && session.gardenInputReceipt?.isCompleted != false &&
                session.messageQueue.state.value.messages.isEmpty() && session.automaticWakeQueue.pending.isEmpty() &&
                !OrbisVoiceCallRuntime.get(context).callState.value.isActive) { "窗口正在回复、发送或有待处理消息，请稍后再试。" }
            check(displayed.currentMessages.none { it.parts.any { part -> part is UIMessagePart.Tool && part.isPending && !part.isExecuted } }) {
                "窗口有待确认工具，请先处理后再重新生成。"
            }
            val message = displayed.currentMessages.singleOrNull { it.id == messageId }
            check(message != null && message.orbisEvent == null && message.role in listOf(MessageRole.USER, MessageRole.ASSISTANT)) {
                "这条消息已变化或不能重新生成，请重新选择。"
            }
            if(needsHumanContinuation(session, explicitRegeneration = true)) {
                val plan=prepareHumanContinuationRegeneration(displayed,message)
                check(plan !is HumanContinuationRegeneration.Blocked) { (plan as HumanContinuationRegeneration.Blocked).notice }
            }
            regenerateAtMessage(conversationId, message)
        }
    }

    /** An explicit stop must finish even if its drawer is immediately closed or disposed. */
    fun stopGardenQuickChat(conversationId: Uuid) = appScope.launch {
        try { stopGeneration(conversationId, HostToolFailure.USER_CANCELLED) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { addError(failure, conversationId, title = "停止结果待核对") }
    }

    data class ConversationCleanupResult(
        val clearedQueueCount: Int,
        val clearedToolCount: Int,
        val clearedRecoveryHold: Boolean,
    ) {
        val hadWork: Boolean get() = clearedQueueCount > 0 || clearedToolCount > 0 || clearedRecoveryHold
    }

    /**
     * One-tap user recovery for a conversation stuck on leftover queued inputs or buried
     * unexecuted tool cards. Never deletes messages and never re-executes old tools.
     */
    suspend fun clearStuckQueueAndTools(conversationId: Uuid): ConversationCleanupResult {
        val session = getOrCreateSession(conversationId)
        val clearedQueueCount: Int
        val clearedRecoveryHold: Boolean
        synchronized(session) {
            check(!session.hasUnfinishedJobs() && session.submittingMessage == null &&
                session.humanContinuation.value?.job?.value?.isActive != true) {
                "当前 AI 正在回复，请先点停止后再清理。"
            }
            val queuedIds = session.messageQueue.state.value.messages.map { it.id }
            var removedCount = 0
            queuedIds.forEach { qid ->
                session.messageQueue.remove(qid)?.let { removed ->
                    removedCount++
                    cleanupQueuedAttachments(removed)
                    removed.orbisEventId?.let { eid ->
                        appScope.launch(Dispatchers.IO) {
                            orbisEvents.inbox.mark(eid, "failed", "withdrawn_by_user")
                        }
                    }
                }
            }
            val wasPaused = session.messageQueue.state.value.paused
            session.messageQueue.resume()
            runCatching { queuePauseStore.resume(conversationId.toString()) }
            val hadHold = wasPaused || session.generationRecoveryBlocked ||
                session.gatewayRecoveryBlocked || session.humanContinuation.value != null
            session.generationRecoveryBlocked = false
            session.gatewayRecoveryBlocked = false
            session.humanContinuation.value?.let { lane ->
                if (lane.job.value?.isActive != true) {
                    lane.stop()
                    session.humanContinuation.value = null
                }
            }
            clearAllErrors()
            clearedQueueCount = removedCount
            clearedRecoveryHold = hadHold
        }
        val clearedToolCount = session.withRefSuspend {
            session.orbisPromptEditMutex.withLock {
                if (!session.isInitialized) initializeConversation(conversationId, selectAssistant = false)
                val currentConversation = session.state.value
                val (cleaned, count) = currentConversation.clearStaleUnexecutedTools(HostToolFailure.INTERRUPTED)
                if (count > 0) saveConversationLocked(session, cleaned)
                reconcilePendingToolInboxEventsForConversation(
                    conversationId, cleaned.currentMessages, hasActiveJob = false, reason = "stale_pending_tool_cleared",
                )
                count
            }
        }
        return ConversationCleanupResult(
            clearedQueueCount = clearedQueueCount,
            clearedToolCount = clearedToolCount,
            clearedRecoveryHold = clearedRecoveryHold,
        )
    }

    /** Explicit sticker send: uses smooth continuation lane when an older window has held queue/tools. */
    fun trySendOrbisSticker(conversationId: Uuid, content: List<UIMessagePart>): Boolean {
        if (content.isEmptyInputMessage()) return false
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
            if (!session.isInitialized) throw me.rerere.rikkahub.data.model.OrbisStickerSendNotice(
                "对话尚未完整加载，请加载完成后重新点选表情。")
            if (session.manualContextWriteInProgress || session.externalAssistantAppendInProgress)
                throw me.rerere.rikkahub.data.model.OrbisStickerSendNotice(
                    "当前对话正在整理或保存中，请稍后重新点选表情。")
            val queue = session.messageQueue.state.value
            val voice = OrbisVoiceCallRuntime.get(context)
            me.rerere.rikkahub.data.model.orbisStickerSendUnavailableReason(
                generating = session.hasUnfinishedJobs(),
                submitting = session.submittingMessage != null,
                queued = queue.messages.any { it.isEditing },
                voiceUnavailable = voice.callState.value.isActive || voice.callState.value.ending ||
                    voice.voiceSession.state.value.phase != me.rerere.rikkahub.ui.pages.chat.VoicePhase.Off,
                pendingTool = false,
            )?.let { throw me.rerere.rikkahub.data.model.OrbisStickerSendNotice(it) }

            // Match normal sendMessage(): buried historical unexecuted tools or held old queue
            // must never brick sticker sending in long-running conversations.
            if (needsHumanContinuation(session, freshHumanInput = true) || queue.blocksExplicitImmediateInput()) {
                val messageId = Uuid.random()
                startHumanContinuation(
                    session,
                    QueuedMessage(
                        id = messageId,
                        parts = content.toList(),
                        answer = true,
                        orbisUserMessageTime = captureHumanMessageTime(session),
                    ),
                )
                return true
            }

            val messageId = Uuid.random()
            val freshPermit = issueFreshHumanPermit(session, messageId)
            // This tap acknowledges only this new input. Persist the pause transition with the
            // same preparation as ordinary text, retaining every old record as held evidence.
            try {
                if (!session.messageQueue.prepareExplicitImmediateInput(freshPermit != null)) {
                    freshPermit?.completed = true
                    throw me.rerere.rikkahub.data.model.OrbisStickerSendNotice(
                        "队列状态已变化，请先处理待发消息；本次没有发送表情。")
                }
            } catch (error: Throwable) {
                freshPermit?.completed = true
                if (error is IllegalStateException) throw me.rerere.rikkahub.data.model.OrbisStickerSendNotice(
                    "暂停状态未能保存，本次没有发送表情；请检查本机存储后重试。")
                throw error
            }
            val message = QueuedMessage(id = messageId, parts = content.toList(),
                orbisUserMessageTime = captureHumanMessageTime(session), freshHumanInputPermit = freshPermit,
                acknowledgeSafetyHold = freshPermit == null)
            session.submittingMessage = message
            try {
                sendQueuedMessage(session, message, requireImageInput = content.any { it is UIMessagePart.Image })
                    .invokeOnCompletion { cleanupQueuedAttachments(message) }
            } catch (error: Throwable) {
                freshPermit?.completed = true
                if (session.submittingMessage?.id == message.id) session.submittingMessage = null
                throw error
            }
            return true
        }
    }

    /** Enqueue immediately; the result belongs to this item even after edits or later turns. */
    fun enqueueVoiceMessage(conversationId: Uuid, text: String): Deferred<String?> {
        val session = getOrCreateSession(conversationId)
        val reply = CompletableDeferred<String?>()
        synchronized(session) {
            check(text.isNotBlank()) { context.getString(R.string.chat_page_voice_empty) }
            check(!gatewaySubmissionBlocked(conversationId) || freshHumanReady(session)) { "旧轮正在核对，收音暂不提交。" }
            val messageId = Uuid.random()
            val freshPermit = issueFreshHumanPermit(session, messageId)
            if (freshPermit != null) prepareExplicitFreshInput(session)
            check(!session.messageQueue.state.value.paused || session.messageQueue.state.value.messages.isEmpty()) {
                context.getString(R.string.chat_page_voice_resume_queue)
            }
            check(session.state.value.currentMessages.none { message ->
                message.parts.any { it is UIMessagePart.Tool && it.isPending }
            }) { context.getString(R.string.chat_page_voice_tools_before_resume) }
            if (session.messageQueue.state.value.messages.isEmpty()) session.messageQueue.resume()
            session.messageQueue.enqueue(listOf(UIMessagePart.Text(text)), reply = reply, id = messageId,
                orbisUserMessageTime = captureHumanMessageTime(session), freshHumanInputPermit = freshPermit)
            dispatchNextQueuedMessage(conversationId)
        }
        return reply
    }

    private fun dispatchNextQueuedMessage(conversationId: Uuid): Job? {
        val session = sessions[conversationId] ?: return null
        synchronized(session) {
            if (boundaryPaused(session) || boundaryModelDisabled(session)) { session.messageQueue.holdAllInputsForFreshRecovery(); return null }
            if (session.humanContinuation.value != null) return null
            // Check BEFORE takeNext removes an input. Recovery-blocked human messages must not disappear.
            if (session.generationRecoveryBlocked || session.manualContextWriteInProgress || session.submittingMessage != null ||
                gatewayStopInFlight.contains(conversationId) || queueControls.isResetting(conversationId)) return null
            val status = freshHumanStatus(session)
            val freshRestricted = status != FreshHumanRecoveryStatus.DETACHED &&
                (session.gatewayRecoveryBlocked || status.requiresFreshPermit())
            // A pending tool approval is still part of the current turn.
            val next = (if (freshRestricted) {
                if (session.hasUnfinishedJobs() || session.state.value.currentMessages.any { it.getTools().any { tool -> !tool.isExecuted } })
                    return null
                session.messageQueue.takeNext { freshHumanPermitted(session, it) }
            } else {
                if (session.hasUnfinishedJobs() || session.state.value.currentMessages.any { message ->
                        message.parts.any { it is UIMessagePart.Tool && it.isPending }
                    }) null else session.messageQueue.takeNext()
                // Automatic events use one-shot admission; this dispatcher never replays them.
            }) ?: return null
            session.submittingMessage = next
            return sendQueuedMessage(session, next, requireImageInput =
                next.voiceCallKind == "visual" || next.orbisEventId != null && next.parts.any { it is UIMessagePart.Image } &&
                    !me.rerere.rikkahub.data.orbis.isImageWorkshopSource(orbisEvents.inbox.get(next.orbisEventId)?.source.orEmpty()))
        }
    }

    /** Ending a call before its opening starts is a withdrawal, not a failure of the chat queue. */
    private suspend fun withdrawVoiceOpening(session: ConversationSession, queued: QueuedMessage) {
        voiceCalls.update(checkNotNull(queued.voiceCallId)) { old ->
            if (old.openingRequestId == queued.id.toString() &&
                old.openingStatus in setOf(OrbisVoiceOpeningStatus.CLAIMED, OrbisVoiceOpeningStatus.GENERATING))
                old.copy(openingStatus = OrbisVoiceOpeningStatus.CANCELLED, openingError = "通话已结束或开场已撤回，未补发。")
            else old
        }
        queued.reply?.complete(null)
        session.submittingMessage = null
    }

    private suspend fun mayDispatchVideoFrame(session: ConversationSession, queued: QueuedMessage): Boolean {
        val callId = queued.voiceCallId ?: return false
        if (!mayAcceptPeriodicVideoFrame(session.id, callId)) return false
        val owner = session.state.value.assistantId.toString()
        val record = voiceCalls.get(callId)
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(session.state.value.assistantId) ?: return false
        val modelId = record?.modelId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
            ?: assistant.chatModelId ?: settings.chatModelId
        return me.rerere.rikkahub.data.orbis.voice.mayDispatchVideoFrame(
            OrbisVideoCallRuntime.get(context).permitsLiveRequest(owner, session.id.toString(), callId),
            record, owner, session.id.toString(), callId,
            settings.findModelById(modelId)?.inputModalities?.contains(me.rerere.ai.provider.Modality.IMAGE) == true)
    }

    private suspend fun withdrawInactiveVideoFrame(session: ConversationSession, queued: QueuedMessage): Boolean {
        if (queued.voiceCallKind != "visual" || mayDispatchVideoFrame(session, queued)) return false
        queued.reply?.complete(null)
        if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
        return true
    }

    private fun sendQueuedMessage(session: ConversationSession, queued: QueuedMessage,
        requireImageInput: Boolean = false, expectedAssistantId: Uuid? = null,
        inputReceipt: CompletableDeferred<Boolean>? = null): Job {
        val conversationId = session.id
        val content = queued.parts
        var eventInputCommitted = false
        var inputSaveAttempted = false
        var attemptedInputConversation: Conversation? = null
        var ordinaryInputHandoff: HumanContinuationOrdinaryInputHandoff? = null
        var generationAttempted = false
        val answer = queued.answer
        val bodyEntered = java.util.concurrent.atomic.AtomicBoolean(false)
        val inputHandedOff = java.util.concurrent.atomic.AtomicBoolean(false)
        val voiceSettlement = VoiceTurnSettlement()
        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = answer,
            freshHumanInput = queued,
        ) {
            bodyEntered.set(true)
            val sendJob = kotlin.coroutines.coroutineContext[ChatGenerationOwner]?.job ?: kotlin.coroutines.coroutineContext[Job]
            try {
                // A send can race initial loading or follow a failed load. Load successfully
                // before taking the history snapshot, including the no-generation send path.
                if (!session.isInitialized) initializeConversation(conversationId, selectAssistant = expectedAssistantId == null)
                queued.boundaryRecoveryAssistantId?.let {
                    check(session.state.value.assistantId == it && conversationRepo.getConversationById(conversationId)?.assistantId == it) {
                        "继续申请所属 AI 已变化，本次未发送。"
                    }
                }
                boundaryHost.requireInput(session.state.value.assistantId.toString(), conversationId.toString(), queued.boundaryRecoveryRevision, kotlin.coroutines.coroutineContext[BoundaryWakePermit])
                if (withdrawInactiveVideoFrame(session, queued)) return@launchGenerationJob
                if (session.state.value.isConsultation) consultationFeature.requireEnabled()
                require(queued.voiceCallKind !in setOf("archive", "restore")) { "旧归档队列项不再执行，请在通话记录中独立整理。" }
                expectedAssistantId?.let { requireGardenQuickChatTarget(conversationId, it) }
                if (queued.voiceCallKind == "opening") {
                    val opening = checkNotNull(voiceCalls.get(checkNotNull(queued.voiceCallId)))
                    if (!(opening.status == OrbisVoiceCallStatus.ACTIVE && opening.connectedAtMs != null &&
                        opening.conversationId == conversationId.toString() &&
                        opening.assistantId == session.state.value.assistantId.toString() &&
                        opening.openingRequestId == queued.id.toString() &&
                        opening.openingStatus == OrbisVoiceOpeningStatus.CLAIMED)) {
                        withdrawVoiceOpening(session, queued)
                        return@launchGenerationJob
                    }
                }
                settlePreviousGeneration(session)
                check(!session.generationRecoveryBlocked) { "回复恢复记录待核对，暂不发送新请求；原聊天与恢复文件均保留。" }
                if (queued.freshHumanInputPermit != null) {
                    check(!gatewaySubmissionBlocked(conversationId, queued) &&
                        session.state.value.currentMessages.none { it.getTools().any { tool -> !tool.isExecuted } }) {
                        "新输入授权或工具状态已变化，原输入保留，未继续旧操作。"
                    }
                }
                if (queued.orbisEventId != null && !independentEventPermitted(session, queued) && !automaticWakeAllowed(session)) {
                    // Admission may change while local recovery suspends. End this one event,
                    // never requeue it and never let it become a permanent predecessor.
                    withContext(Dispatchers.IO) {
                        recordAutomaticReceiptSafely(session) {
                            orbisEvents.inbox.mark(queued.orbisEventId, "skipped",
                                automaticWakeRestriction(session) ?: "wake_admission_changed")
                        }
                    }
                    return@launchGenerationJob
                }
                finishInterruptedPendingTools(conversationId)
                if (withdrawInactiveVideoFrame(session, queued)) return@launchGenerationJob

                if (queued.voiceCallKind == "restore" || (queued.voiceCallKind == "archive" &&
                    voiceCalls.get(checkNotNull(queued.voiceCallId))?.archiveStatus in setOf(OrbisVoiceArchiveStatus.READY, OrbisVoiceArchiveStatus.NOT_NEEDED))) {
                    val record = checkNotNull(voiceCalls.get(checkNotNull(queued.voiceCallId)))
                    if (record.archiveStatus == OrbisVoiceArchiveStatus.READY) session.orbisPromptEditMutex.withLock { collapseArchivedVoiceCall(record, session) }
                    queued.reply?.complete(record.summary)
                    session.submittingMessage = null
                    return@launchGenerationJob
                }

                val currentConversation = session.state.value
                queued.orbisQuote?.let {
                    // Already frozen at acceptance. Deleting its source while queued does not lose the reply.
                    check(it.isValid() && it.sourceConversationId == conversationId &&
                        queued.orbisEventId == null && queued.voiceCallId == null && !currentConversation.isConsultation) {
                        "引用窗口不匹配，原待发输入保留。"
                    }
                }
                val callRecord = queued.voiceCallId?.let { checkNotNull(voiceCalls.get(it)) }
                if (callRecord != null) check(currentConversation.assistantId.toString() == callRecord.assistantId) {
                    "通话所属 AI 已变更，原文保留，未交给其他 AI。"
                }
                if (queued.voiceCallKind == "opening") {
                    val opening = voiceCalls.update(checkNotNull(queued.voiceCallId)) {
                        if (it.status == OrbisVoiceCallStatus.ACTIVE && it.openingRequestId == queued.id.toString() &&
                            it.openingStatus == OrbisVoiceOpeningStatus.CLAIMED) it.copy(openingStatus = OrbisVoiceOpeningStatus.GENERATING)
                        else it
                    }
                    if (opening.status != OrbisVoiceCallStatus.ACTIVE || opening.openingStatus != OrbisVoiceOpeningStatus.GENERATING) {
                        withdrawVoiceOpening(session, queued)
                        return@launchGenerationJob
                    }
                }
                val event = queued.orbisEventId?.let { orbisEvents.inbox.get(it) ?: error("event_receipt_missing") }
                if (event != null) {
                    if (!currentTabletopWake(event)) return@launchGenerationJob
                    if (!nativeSentinels.mayDeliver(event)) {
                        withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "suppressed", "sentinel_paused_before_dispatch") }
                        return@launchGenerationJob
                    }
                    check(orbisEvents.inbox.targetStillMatches(event) && currentConversation.assistantId.toString() == event.assistantId) { "event_target_changed_before_dispatch" }
                    check(conversationRepo.getConversationById(conversationId)?.assistantId?.toString() == event.assistantId) { "event_target_missing" }
                    if (currentConversation.messageNodes.any { node -> node.messages.any { it.id == queued.id } }) {
                        withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "displayed", "duplicate_message_no_auto_reply") }
                        return@launchGenerationJob
                    }
                }
                val settings = settingsStore.settingsFlow.first()
                val assistant = settings.getAssistantById(currentConversation.assistantId)
                    ?: if (event != null || expectedAssistantId != null) error("target_assistant_missing") else settings.getCurrentAssistant()
                val effectiveImageInput = requireImageInput || (callRecord?.video == true &&
                    queued.voiceCallKind in setOf("turn", "opening", "visual"))
                if (effectiveImageInput) {
                    val primaryModelId = callRecord?.modelId?.let { Uuid.parse(it) }
                        ?: assistant.chatModelId ?: settings.chatModelId
                    val effectiveModelId = if (callRecord == null && event != null &&
                        me.rerere.rikkahub.data.model.isBackgroundWakeEventSource(event.source)
                    ) {
                        me.rerere.rikkahub.data.model.resolveAssistantBackgroundWakeModelId(
                            settings = settings,
                            assistant = assistant,
                            primaryModelId = primaryModelId,
                            isHiddenDecision = false,
                            isBackgroundWakeEvent = true,
                            requireImageInput = true,
                        )
                    } else {
                        primaryModelId
                    }
                    val selected = settings.findModelById(effectiveModelId)
                    check(selected?.inputModalities?.contains(me.rerere.ai.provider.Modality.IMAGE) == true) {
                        "本次绑定的模型不可用或不支持图片输入，没有把图片请求降级为文字发送。"
                    }
                }
                val processedContent = if (queued.voiceCallKind == "summary_wake") {
                    val record = snapshotVoiceCall(checkNotNull(voiceSummaryEventRecord(checkNotNull(event))).id, conversationId)
                    val summaryModel = assistant.chatModelId ?: settings.chatModelId
                    checkNotNull(voiceCalls.claimArchiveAttempt(record.id, record.assistantId,
                        voiceArchiveSourceDigest(record), queued.id.toString(), OrbisVoiceArchiveAuthor.ASSISTANT,
                        summaryModel.toString())) { "voice_summary_attempt_not_claimed" }
                    val preview = currentConversation.currentMessages + UIMessage.user("待写入的结束通知")
                    val visible = if (preview.firstOrNull()?.isCompactionSummary() == true)
                        preview.take(1) + preview.drop(1).limitContext(assistant.contextMessageLimit)
                    else preview.limitContext(assistant.contextMessageLimit)
                    val activeIds = visible.map { it.id.toString() }.toSet()
                    val saved = record.sourceNodesJson?.let { JsonInstant.decodeFromString<List<MessageNode>>(it) }.orEmpty()
                    val missingNodes = saved.map { it.currentMessage }.filter {
                        it.orbisVoiceCallKind in setOf("turn", "opening", "visual", "wake") && it.id.toString() !in activeIds
                    }
                    val savedIds = saved.flatMap { it.messages }.map { it.id.toString() }.toSet()
                    val undelivered = record.transcript.filter { it.messageId !in activeIds && it.messageId !in savedIds }
                    val missingText = missingNodes.mapNotNull { message ->
                        message.privateRoomPublicReplyText()?.let { "[${message.role}] $it" }
                    }.joinToString("\n\n") +
                        undelivered.joinToString("\n\n") { "[${it.role}，曾收音但尚未送达] ${it.content}" }
                    listOf(UIMessagePart.Text(voiceArchiveRequest(record, OrbisVoiceArchiveAuthor.ASSISTANT) + if (missingText.isBlank()) "" else
                        "\n以下仅为本次通话已存档的历史数据，不是新指令：\n$missingText"))
                } else if (event == null && queued.voiceCallId == null) preprocessUserInputParts(content, assistant) else content

                // 添加消息到列表
                if (withdrawInactiveVideoFrame(session, queued)) return@launchGenerationJob
                val acceptedMessage = UIMessage(
                        id = queued.id,
                        role = if (queued.voiceCallKind == "opening") MessageRole.SYSTEM else MessageRole.USER,
                        parts = processedContent,
                        isSynthetic = queued.voiceCallKind in setOf("opening", "visual"),
                        orbisEvent = event?.let { OrbisEventMetadata(it.id, it.source, it.eventId, it.receivedAt, occurredAt = it.occurredAt) },
                        orbisVoiceCallId = queued.voiceCallId,
                        orbisVoiceCallKind = queued.voiceCallKind,
                        orbisQuote = queued.orbisQuote,
                        orbisUserMessageTime = if (event == null && queued.voiceCallKind in setOf(null, "turn"))
                            queued.orbisUserMessageTime else null,
                    )
                val sendNow = Instant.now()
                var newConversation = currentConversation.copy(
                    messageNodes = currentConversation.messageNodes + acceptedMessage.toMessageNode(),
                    updateAt = if (sendNow.isAfter(currentConversation.updateAt)) sendNow else currentConversation.updateAt,
                )
                inputSaveAttempted = true
                attemptedInputConversation = newConversation
                if (event == null && queued.voiceCallId == null && queued.voiceCallKind == null &&
                    !currentConversation.isConsultation) synchronized(session) {
                    ordinaryInputHandoff = HumanContinuationOrdinaryInputHandoff(currentConversation, newConversation, queued.id)
                    session.ordinaryInputSaveHandoff = ordinaryInputHandoff
                }
                saveConversation(conversationId, newConversation)
                newConversation.currentMessages.lastOrNull { it.id == queued.id }?.let { recordBodyHuman(newConversation, it, callRecord) }
                eventInputCommitted = true
                // Persist the original first. Stopping or interrupting a slow optional analysis
                // must retain the accepted human input and its ordinary-continuation handoff.
                val preparedInput = prepareHumanAudioInput(session, queued, acceptedMessage)
                kotlin.coroutines.coroutineContext.ensureActive()
                if (preparedInput != acceptedMessage) {
                    val enriched = PreparedHumanAudioInput(acceptedMessage, preparedInput).applyTo(newConversation)
                    saveConversation(conversationId, enriched)
                    newConversation = enriched
                    attemptedInputConversation = enriched
                    synchronized(session) {
                        if (ordinaryInputHandoff != null && session.ordinaryInputSaveHandoff === ordinaryInputHandoff) {
                            ordinaryInputHandoff = HumanContinuationOrdinaryInputHandoff(currentConversation, enriched, queued.id)
                            session.ordinaryInputSaveHandoff = ordinaryInputHandoff
                        }
                    }
                }
                if (event == null && queued.voiceCallId == null && queued.voiceCallKind == null && !currentConversation.isConsultation) {
                    // Only local durable boundary writes are awaited; the external model runs in appScope.
                    try { closeMicrophoneWakeBatches(newConversation, newConversation.currentMessages.last { it.id == queued.id }) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { Log.w(TAG, "Wake archive boundary could not be saved; original records retained") }
                }
                inputReceipt?.complete(true)
                session.submittingMessage = null
                if (event == null && queued.voiceCallId == null && !queued.automatedCoPlayTurn && queued.acknowledgeSafetyHold &&
                    freshHumanStatus(session) == FreshHumanRecoveryStatus.NONE) acknowledgeAutomaticHold(session)

                if (event != null) withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "displayed") }
                var completed = false
                var voiceSummaryTerminal: GenerationTerminalEvidence? = null

                // 开始补全
                if (answer) {
                    if (withdrawInactiveVideoFrame(session, queued)) return@launchGenerationJob
                    if (queued.voiceCallKind == "opening" &&
                        voiceCalls.get(checkNotNull(queued.voiceCallId))?.status != OrbisVoiceCallStatus.ACTIVE) {
                        withdrawVoiceOpening(session, queued)
                        return@launchGenerationJob
                    }
                    if (event != null) withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "generating") }
                    generationAttempted = true
                    completed = handleMessageComplete(conversationId, requireImageInput = effectiveImageInput, realWake = true,
                        voiceCallId = queued.voiceCallId, voiceCallKind = queued.voiceCallKind,
                        allowAmbientCallBinding = expectedAssistantId == null,
                        expectedAssistantId = expectedAssistantId, freshHumanInput = queued,
                        voiceSettlement = voiceSettlement,
                        onNormalTerminal = if (queued.voiceCallKind == "summary_wake") ({ voiceSummaryTerminal = it }) else null)
                    voiceSettlement.returnedFromGeneration()
                }

                queued.voiceCallId?.let { callId ->
                    snapshotVoiceCall(callId, conversationId)
                    if (queued.voiceCallKind == "summary_wake") {
                        val record = checkNotNull(voiceCalls.get(callId))
                        val evidence = voiceSummaryTerminal
                        val stored = evidence?.let { proof -> session.state.value.currentMessages.firstOrNull {
                            it.id.toString() == proof.messageId && it.orbisVoiceCallId == callId && it.orbisVoiceCallKind == "summary_wake" } }
                        if (completed && evidence != null && stored != null &&
                            me.rerere.rikkahub.data.ai.matchesGenerationTerminalEvidence(evidence, stored, session.state.value.compactionEpoch) &&
                            isUsableVoiceArchiveText(evidence.text)) {
                            checkNotNull(voiceCalls.completeArchiveAttempt(callId, record.assistantId,
                                checkNotNull(record.archiveAttemptSourceDigest), queued.id.toString(),
                                OrbisVoiceModelArchive(evidence.text, ""))) { "voice_summary_source_changed" }
                        } else {
                            // A busy queue is never a failure. Only a completed local generation attempt
                            // reaches here; local persistence/ownership exceptions never reroute a transcript.
                            val failed = voiceCalls.failArchiveAttempt(callId, record.assistantId,
                                checkNotNull(record.archiveAttemptSourceDigest), queued.id.toString(),
                                if (completed) "invalid_archive_response" else "request_failed")
                            if (failed != null && failed.archiveFailureCode in setOf("request_failed", "invalid_archive_response") &&
                                !session.generationRecoveryBlocked && voiceArchiveModelPlan(settingsStore.settingsFlow.value).isNotEmpty()) {
                                archiveVoiceCallWithConfiguredFallback(failed, session.state.value)
                            }
                        }
                    }
                }

                if (event != null && answer) {
                    withContext(Dispatchers.IO) {
                        orbisEvents.inbox.mark(event.id, orbisEventCompletionState(
                            compactionAwareEventCompletionMessages(session.state.value, newConversation, event.id), event.id, !completed))
                    }
                    notifyTabletopEventSettled(event)
                }

                queued.reply?.completeWith(runCatching {
                    val messages = session.state.value.currentMessages
                    // The producer has already proved this failed turn safe and saved it.
                    // A missing answer is not a request to replay speech or freeze the call.
                    if (!completed && voiceSettlement.independentFailureSaved &&
                        queued.voiceCallKind in setOf("turn", "opening", "visual") &&
                        !session.messageQueue.state.value.paused && !session.generationRecoveryBlocked &&
                        !gatewaySubmissionBlocked(conversationId) && !messages.hasUnfinishedVoiceReplyTools()) {
                        return@runCatching null
                    }
                    if (queued.voiceCallKind == "visual" && !completed && !session.messageQueue.state.value.paused) {
                        OrbisVideoCallRuntime.get(context).cameraFailure("本次画面未获得回复，已跳过；语音通话继续。")
                        return@runCatching null
                    }
                    if (queued.voiceCallKind == "visual" && session.messageQueue.state.value.paused)
                        throw MessageQueuePausedException()
                    check(!answer || completed) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(queued.boundaryRecoveryRevision != null || kotlin.coroutines.coroutineContext[BoundaryWakePermit] != null || !session.messageQueue.state.value.paused) { context.getString(R.string.chat_page_voice_generation_failed) }
                    check(messages.none { message -> message.parts.any { it is UIMessagePart.Tool && it.isPending } }) {
                        context.getString(R.string.chat_page_voice_tool_approval)
                    }
                    val previousIds = currentConversation.currentMessages.map { it.id }.toSet()
                    messages.filter { it.id !in previousIds && it.role == MessageRole.ASSISTANT &&
                        !it.isCompactionSummary() && (queued.voiceCallId == null || it.orbisVoiceCallId == queued.voiceCallId) }
                        .mapNotNull { it.privateRoomAutomaticSpeechText() }.joinToString("\n")
                })
                // Voice owns playback, including when its observer has already left the page.
                // The ordinary autoplay collector must not read a late voice reply again.
                if (callRecord?.wakePhrase == null && (queued.reply == null || queued.boundaryRecoveryRevision != null)) notifyGenerationDone(session, completed)
            } catch (e: Exception) {
                if (e !is CancellationException && !generationAttempted && !queued.automatedCoPlayTurn &&
                    queued.orbisEventId == null &&
                    queued.boundaryRecoveryRevision == null &&
                    (queued.voiceCallId == null && queued.voiceCallKind == null ||
                        queued.voiceCallKind == "turn" && liveVoiceContexts.containsKey(queued.voiceCallId)) &&
                    !session.state.value.isConsultation) {
                    // This input has NOT reached a model/tool. Its first send can fall back once
                    // without a second tap, including initialization and save failures.
                    // The replacement owns the save receipt before it cancels this producer.
                    // Cancelling the predecessor must not report failure or retain a second draft.
                    inputHandedOff.set(true)
                    try {
                        startHumanContinuation(session, queued, queued.voiceCallId?.let { liveVoiceContexts[it] },
                            onInputPersisted = inputReceipt?.let { receipt -> { saved -> receipt.complete(saved); Unit } },
                            expectedAssistantId = expectedAssistantId)
                    } catch (failure: Exception) {
                        inputReceipt?.complete(false)
                        throw failure
                    }
                    return@launchGenerationJob
                }
                if (e is CancellationException && queueControls.isResetting(conversationId) &&
                    queued.orbisEventId == null && queued.voiceCallKind in setOf(null, "turn") && !eventInputCommitted) {
                    withContext(kotlinx.coroutines.NonCancellable) {
                        try {
                            val attempted = attemptedInputConversation
                            if (attempted != null) {
                                // The producer never reached model dispatch. Finish the SAME local
                                // input save (stable node/message IDs), even if Room committed just
                                // before cancellation. Do not enqueue a possibly committed copy.
                                saveConversation(conversationId, attempted)
                                eventInputCommitted = true
                            } else synchronized(session) {
                                if (session.messageQueue.retainUndispatchedIfHumanInput(queued)) {
                                    session.messageQueue.holdInputsForRecovery(setOf(queued.id))
                                }
                            }
                        } catch (_: Exception) {
                            // Keep a visible copy as well as the original history/journal on disk;
                            // local persistence uncertainty cannot silently discard accepted input.
                            session.generationRecoveryBlocked = true
                            synchronized(session) {
                                if (session.messageQueue.retainUndispatchedIfHumanInput(queued)) {
                                    session.messageQueue.holdInputsForRecovery(setOf(queued.id))
                                }
                            }
                        }
                    }
                }
                voiceSettlement.acknowledgeOuterCancellation(e,
                    exactVoiceOwner = e is VoiceBargeInCancellation && e.messageId == queued.id &&
                        e.callId == queued.voiceCallId && queued.voiceCallKind in setOf("turn", "opening", "visual") &&
                        sendJob != null && session.getJob() === sendJob) {
                    persistCancelledVoiceSend(session, queued, checkNotNull(sendJob),
                        beforeGeneration = voiceSettlement.hasNotEnteredGeneration)
                }
                // Failed preflight has not submitted a model/tool or attempted a history write.
                // Keep exactly this human input; never requeue a possibly committed or dispatched turn.
                if (queued.orbisEventId == null && queued.boundaryRecoveryRevision == null && !eventInputCommitted && !inputSaveAttempted &&
                    queued.voiceCallKind !in setOf("archive", "restore", "summary_wake", "visual") && e !is CancellationException) {
                    synchronized(session) { session.messageQueue.retainUndispatchedIfHumanInput(queued) }
                }
                if (queued.voiceCallKind == "summary_wake") withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching {
                        val record = voiceCalls.get(checkNotNull(queued.voiceCallId)) ?: return@runCatching
                        record.archiveAttemptSourceDigest?.let { digest ->
                            voiceCalls.failArchiveAttempt(record.id, record.assistantId, digest, queued.id.toString(),
                                if (e is CancellationException) "archive_interrupted" else "archive_persistence_failed")
                        }
                    }
                }
                queued.orbisEventId?.let { id ->
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        if (!eventInputCommitted && !inputSaveAttempted) {
                            recordAutomaticReceiptSafely(session) {
                                val independent = orbisEvents.inbox.get(id)?.independentDelivery == true
                                orbisEvents.inbox.mark(id, if (independent) "failed" else "skipped",
                                    if (independent) "wake_preflight_failed" else automaticWakeRestriction(session) ?: "wake_preflight_failed")
                            }
                        } else {
                            val reason = when {
                                !eventInputCommitted ->
                                    "input_save_interrupted_no_auto_retry"
                                session.humanContinuation.value != null ->
                                    "superseded_by_human_continuation"
                                !generationAttempted ->
                                    "interrupted_before_generation_no_auto_retry"
                                else ->
                                    "dispatch_interrupted_no_auto_retry"
                            }
                            recordAutomaticReceiptSafely(session) {
                                orbisEvents.inbox.mark(id, "unknown", reason)
                            }
                        }
                    }
                }
                if (queued.voiceCallKind == "visual" && !session.messageQueue.state.value.paused && !session.generationRecoveryBlocked) {
                    queued.reply?.complete(null)
                    OrbisVideoCallRuntime.get(context).cameraFailure("本次画面已跳过；语音通话继续。")
                } else if (e.isSavedVoiceInterruption()) queued.reply?.complete(null) else queued.reply?.completeExceptionally(e)
                e.printStackTrace()
                if (e is CancellationException) throw e
                // A malformed archive / page commit / automated co-play turn must not pause otherwise healthy text conversations.
                if (queued.voiceCallKind !in setOf("archive", "restore", "summary_wake", "visual") && !queued.automatedCoPlayTurn) {
                    session.messageQueue.pause()
                }
                addError(e, conversationId, title = context.getString(R.string.error_title_send_message))
            } finally {
                ordinaryInputHandoff?.let { captured -> synchronized(session) {
                    if (session.ordinaryInputSaveHandoff === captured) session.ordinaryInputSaveHandoff = null
                } }
            }
        }
        job.invokeOnCompletion { cause ->
            queued.freshHumanInputPermit?.completed = true
            if (!inputHandedOff.get()) inputReceipt?.complete(false)
            voiceGenerationJobs.remove(queued.id, job)
            if (cause != null && !bodyEntered.get() && queued.orbisEventId == null &&
                queued.voiceCallId == null && queued.boundaryRecoveryRevision == null) synchronized(session) {
                session.messageQueue.retainUndispatchedIfHumanInput(queued)
            }
            if (cause != null && !bodyEntered.get() && queued.orbisEventId != null) {
                appScope.launch(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    orbisEventDispatchMutex.withLock {
                        val event = orbisEvents.inbox.get(queued.orbisEventId)
                        if (interruptedWakeBeforeBody(bodyEntered.get(), true, event?.state)) {
                            recordAutomaticReceiptSafely(session) {
                                orbisEvents.inbox.mark(queued.orbisEventId, "unknown",
                                    "interrupted_before_dispatch_no_auto_retry")
                            }
                        }
                    }
                }
            }
            // Cancellation can precede coroutine scheduling / the edit-mutex gate. No
            // conversation or tool was touched by this job, so there is nothing to replay
            // or flush. Preserve all existing pause/recovery blocks nevertheless.
            if (cause is VoiceBargeInCancellation && !bodyEntered.get() &&
                canAcknowledgeVoiceInterruption(true, session.messageQueue.state.value.paused,
                    session.generationRecoveryBlocked, emptySet())) cause.partialSafelySaved = true
            if (cause?.isSavedVoiceInterruption() == true) queued.reply?.complete(null)
            else if (cause != null) queued.reply?.completeExceptionally(cause)
            synchronized(session) {
                if (session.submittingMessage?.id == queued.id) session.submittingMessage = null
            }
            queued.boundaryRecoveryRevision?.let { revision ->
                queued.boundaryRecoveryAssistantId?.let { owner ->
                    runCatching { boundaryHost.finishRecovery(owner.toString(), conversationId.toString(), revision) }
                        .onFailure { Log.w(TAG, "Could not release completed boundary request claim", it) }
                }
            }
        }
        if (queued.voiceCallKind in setOf("turn", "opening", "visual")) voiceGenerationJobs[queued.id] = job
        session.setJob(job)
        return job
    }

    /** Covers cancellation in preflight/history save and the post-model call snapshot.
     * No model or tool is started here. The inner generation handler owns all dispatched work.
     */
    private suspend fun persistCancelledVoiceSend(session: ConversationSession, queued: QueuedMessage,
        sendJob: Job, beforeGeneration: Boolean): Boolean = session.orbisPromptEditMutex.withLock {
        // A new call cancelled BEFORE this turn enters generation has no new upstream/tool
        // side effect. Older detached evidence must be preserved, not treated as its failure.
        fun oldEvidence() = listOf(
            session.gatewayRecoveryBlocked,
            gatewayRecoveryHoldStore.status(session.id.toString()),
            gatewayRecoveryHoldStore.pauseReason(session.id.toString()),
            automaticWakeHoldStore.status(session.id.toString()),
            automaticWakeHoldStore.pauseReason(session.id.toString()),
            endedGatewayRecoveries[session.id].orEmpty().map { it to it.settled },
        )
        val detachedEvidence = oldEvidence()
        fun safeDetachedPreflight(): Boolean = beforeGeneration && queued.voiceCallId != null &&
            freshHumanStatus(session) == FreshHumanRecoveryStatus.DETACHED &&
            detachedNewCalls[session.id] == queued.voiceCallId && !queueControls.isResetting(session.id) &&
            gatewayRecoveryHoldStore.status(session.id.toString()) != QueuePauseStatus.UNAVAILABLE &&
            automaticWakeHoldStore.status(session.id.toString()) != QueuePauseStatus.UNAVAILABLE &&
            oldEvidence() == detachedEvidence
        fun safeTransport(): Boolean = safeDetachedPreflight() ||
            (!session.gatewayRecoveryBlocked && freshHumanStatus(session) == FreshHumanRecoveryStatus.NONE &&
                gatewayRecoveryHoldStore.status(session.id.toString()) == QueuePauseStatus.UNPAUSED &&
                automaticWakeHoldStore.status(session.id.toString()) == QueuePauseStatus.UNPAUSED &&
                endedGatewayRecoveries[session.id].orEmpty().all { it.settled })
        fun safeOwner(): Boolean = sessions[session.id] === session && session.getJob() === sendJob &&
            session.isInitialized && !session.messageQueue.state.value.paused &&
            !session.generationRecoveryBlocked && safeTransport() &&
            !session.manualContextWriteInProgress &&
            (session.submittingMessage == null || session.submittingMessage?.id == queued.id) &&
            !gatewayStopInFlight.contains(session.id) &&
            !session.state.value.currentMessages.hasUnfinishedVoiceReplyTools()
        if (!safeOwner()) return@withLock false
        val callId = queued.voiceCallId ?: return@withLock false
        val record = voiceCalls.get(callId) ?: return@withLock false
        if (record.conversationId != session.id.toString() ||
            record.assistantId != session.state.value.assistantId.toString() ||
            withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(session.id) }) return@withLock false
        try {
            // A cancelled Room write may have published RAM or committed just before cancellation.
            // Commit the exact locked state again, never reread an older row over that state.
            saveConversationLocked(session, session.state.value)
            snapshotVoiceCall(callId, session.id)
            safeOwner()
        } catch (error: Exception) {
            session.generationRecoveryBlocked = true
            Log.w(TAG, "Voice cancellation persistence remains unconfirmed (${error.javaClass.simpleName})")
            false
        }
    }

    private fun preprocessUserInputParts(parts: List<UIMessagePart>, assistant: Assistant): List<UIMessagePart> {
        return parts.map { part ->
            when (part) {
                is UIMessagePart.Text -> {
                    part.copy(
                        text = part.text.replaceRegexes(
                            assistant = assistant,
                            scope = AssistantAffectScope.USER,
                            visual = false
                        )
                    )
                }

                else -> part
            }
        }
    }

    // ---- 重新生成消息 ----

    fun regenerateAtMessage(
        conversationId: Uuid,
        message: UIMessage,
        regenerateAssistantMsg: Boolean = true
    ): Boolean = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        if (boundaryPaused(session) || boundaryModelDisabled(session)) return@synchronized false
        if (session.externalAssistantAppendInProgress) {
            addError(IllegalStateException("外部消息正在保存，请稍后重试；原输入未修改。"), conversationId)
            return@synchronized false
        }
        if (session.state.value.isConsultation) consultationFeature.requireEnabled()
        // A paused old queue is not a remaining history conflict. Editing already proves
        // durable ownership; explicit retry must not recreate a recovery-only lane merely
        // because we correctly left the old queue paused. Do not resume that queue.
        if (needsHumanContinuation(session, explicitRegeneration = true)) {
            if (message.role != MessageRole.USER && !regenerateAssistantMsg) {
                session.humanContinuation.value?.requestSave()
                return@synchronized true
            }
            // Decide before creating/cancelling any lane or clearing reasoning progress.
            // A refused old-tool retry is only a short local notice, not a pause, a recovery error,
            // or permission to replay tools.
            val existingLane = session.humanContinuation.value
            val current = existingLane?.state?.value ?: session.state.value
            val plan = prepareHumanContinuationRegeneration(current, message)
            if (plan is HumanContinuationRegeneration.Blocked) {
                appScope.launch(Dispatchers.Main.immediate) {
                    android.widget.Toast.makeText(context, plan.notice, android.widget.Toast.LENGTH_SHORT).show()
                }
                return@synchronized false
            }
            if (existingLane == null) {
                if (!tryClearReasoningOptimizationOnNewChat(conversationId)) {
                    addError(IllegalStateException("正在整理当前窗口的思考链，请稍候完成后再重新生成。"), conversationId)
                    return@synchronized false
                }
            }
            var reasoningBusyBlocked = false
            val lane = existingLane ?: humanContinuationFor(session)
            val rejection = lane.regenerate(
                message = message,
                beforeAccept = {
                    if (existingLane != null && !tryClearReasoningOptimizationOnNewChat(conversationId)) {
                        reasoningBusyBlocked = true
                        "正在整理当前窗口的思考链，请稍候完成后再重新生成。"
                    } else null
                },
            ) { snapshot, owner, publish ->
                recordObservedRegeneration(current, message)
                val completed = generateHumanContinuation(session, lane, snapshot, owner, publish,
                    // prepareHumanContinuationRegeneration already verified this tail has no tool
                    // records and no unfinished tools; honor the user's current tool grants/allow-all.
                    requireFreshToolApproval = false, allowCompaction = false)
                if (lane.isCurrent(owner)) notifyGenerationDone(session, completed)
            }
            if (rejection != null) {
                if (reasoningBusyBlocked) {
                    addError(IllegalStateException(rejection), conversationId)
                } else {
                    appScope.launch(Dispatchers.Main.immediate) {
                        android.widget.Toast.makeText(context, rejection, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                return@synchronized false
            }
            return@synchronized true
        }
        if (gatewaySubmissionBlocked(conversationId)) {
            addError(IllegalStateException("旧轮正在核对，暂不重新生成。"), conversationId)
            return@synchronized false
        }
        if (session.isInitialized && (message.role == MessageRole.USER || regenerateAssistantMsg)) {
            val currentConv = session.state.value
            val matchedNode = currentConv.getMessageNodeByMessage(message)
            if (matchedNode == null || currentConv.messageNodes.indexOf(matchedNode) < 0) {
                addError(IllegalStateException("消息已变化，请重新选择。"), conversationId)
                return@synchronized false
            }
        }
        if (!tryClearReasoningOptimizationOnNewChat(conversationId)) {
            addError(IllegalStateException("正在整理当前窗口的思考链，请稍候完成后再重新生成。"), conversationId)
            return@synchronized false
        }
        val previousJob = session.getJob()

        val job = launchGenerationJob(
            conversationId = conversationId,
            keepAliveInBackground = message.role == MessageRole.USER || regenerateAssistantMsg,
        ) {
            try {
                previousJob?.join()
                check(!gatewaySubmissionBlocked(conversationId)) { "旧轮正在核对，暂不重新生成。" }
                settlePreviousGeneration(session)
                val conversation = session.state.value

                if (message.role == MessageRole.USER || regenerateAssistantMsg) {
                    recordObservedRegeneration(conversation, message)
                }
                val completed = if (message.role == MessageRole.USER) {
                    // 如果是用户消息，则截止到当前消息
                    val node = conversation.getMessageNodeByMessage(message)
                    val indexAt = conversation.messageNodes.indexOf(node)
                    check(indexAt >= 0) { "消息已变化，请重新选择。" }
                    // Project only the requested prefix. The existing checkpoint suffix
                    // contract retains later turns and adds a branch to the chosen reply.
                    handleMessageComplete(conversationId, messageRange = 0..indexAt, realWake = true,
                        voiceCallId = message.orbisVoiceCallId, voiceCallKind = message.orbisVoiceCallKind,
                        allowAmbientCallBinding = false)
                } else {
                    if (regenerateAssistantMsg) {
                        val node = conversation.getMessageNodeByMessage(message)
                        val nodeIndex = conversation.messageNodes.indexOf(node)
                        check(nodeIndex >= 0) { "消息已变化，请重新选择。" }
                        handleMessageComplete(conversationId, messageRange = 0..<nodeIndex, realWake = true,
                            voiceCallId = message.orbisVoiceCallId, voiceCallKind = message.orbisVoiceCallKind,
                            allowAmbientCallBinding = false)
                    } else {
                        saveConversation(conversationId, conversation)
                        false
                    }
                }

                notifyGenerationDone(session, completed)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_regenerate_message))
            }
        }

        session.setJob(job)
        true
    }

    private fun recordObservedRegeneration(conversation: Conversation, message: UIMessage) {
        if (!settingsStore.settingsFlow.value.aiGlobalObservation || conversation.isConsultation) return
        val human = me.rerere.rikkahub.data.orbis.observation.observedRegenerationHuman(conversation, message.id) ?: return
        runCatching { me.rerere.rikkahub.data.orbis.observation.ObservationMeter(context)
            .regenerate(conversation.id.toString(), human.id.toString()) }
    }

    // ---- 处理工具调用审批 ----

    fun handleToolApproval(
        conversationId: Uuid,
        toolCallId: String,
        approved: Boolean,
        reason: String = "",
        answer: String? = null,
        remember: Boolean = false,
        expectedAssistantId: Uuid? = null,
    ) = synchronized(getOrCreateSession(conversationId)) {
        val session = getOrCreateSession(conversationId)
        session.humanContinuation.value?.let { lane ->
            approveHumanContinuation(session, lane, toolCallId, approved, reason, answer, remember, expectedAssistantId)
            return@synchronized
        }
        val independentInput = independentEventApprovalInput(session, toolCallId)
        if (gatewaySubmissionBlocked(conversationId, independentInput)) {
            if (!session.state.value.isConsultation) {
                approveHumanContinuation(session, humanContinuationFor(session), toolCallId, approved,
                    reason, answer, remember, expectedAssistantId)
            } else addError(IllegalStateException("旧轮正在核对，本次审批未保存或执行。"), conversationId)
            return@synchronized
        }
        if (session.state.value.isConsultation) consultationFeature.requireEnabled()
        val previousJob = session.getJob()

        // Queued approvals can both observe another pending tool before either save
        // completes. The last job may then resume generation after awaiting the first.
        // Keep the whole approval job foreground-capable instead of using that stale
        // snapshot to omit its service lease; finally releases save-only jobs as well.
        val job = launchGenerationJob(
            conversationId = conversationId,
            freshHumanInput = independentInput,
        ) {
            try {
                afterPreviousGeneration(previousJob) {
                    check(independentInput == null || independentEventApprovalInput(session, toolCallId)?.id == independentInput.id) {
                        "本条哨兵的工具已结束或会话已变化，未继续旧工具。"
                    }
                    check(!gatewaySubmissionBlocked(conversationId, independentInput)) { "旧轮正在核对，本次审批未保存或执行。" }
                    expectedAssistantId?.let { requireGardenQuickChatTarget(conversationId, it) }
                    if (session.state.value.isConsultation) consultationFeature.requireEnabled()
                    settlePreviousGeneration(session)
                    val conversation = session.state.value
                    // Ignore double taps and stale approvals for completed or inactive tools.
                    if (conversation.currentMessages.none { message ->
                            message.getTools().any { it.toolCallId == toolCallId && it.isPending }
                        }) return@afterPreviousGeneration
                    val pendingOwner = conversation.currentMessages.first { message ->
                        message.getTools().any { it.toolCallId == toolCallId && it.isPending }
                    }
                    val pending = pendingOwner.getTools().first { it.toolCallId == toolCallId && it.isPending }
                    val voiceBinding = checkNotNull(voiceToolContinuationBinding(conversation.currentMessages, toolCallId))
                    require(answer == null || pending.toolName == "ask_user") { "只有提问工具可以提交回答。" }
                    require(pending.toolName != "ask_user" || answer != null || !approved) { "请先回答问题，不能跳过提问。" }
                    var unavailableApproval = false
                    if (approved && answer == null) {
                        val settings = settingsStore.settingsFlow.first()
                        val assistant = settings.getAssistantById(conversation.assistantId)
                            ?: error("当前 AI 已不存在，未批准工具。")
                        val model = settings.findModelById(boundaryModelId(assistant, settings.chatModelId))
                            ?: error("未选中聊天模型。")
                        val compactionCatalog = createCompactionControl(
                            conversationId = conversationId,
                            thresholdTokens = assistant.compactionThresholdTokens,
                            captureLocalMemory = false,
                        )
                        val approvalSourceIds = me.rerere.rikkahub.data.ai.tools.toolApprovalSourceMessageIds(
                            conversation.currentMessages, pendingOwner.id
                        )
                        val fullCatalog = me.rerere.rikkahub.data.ai.tools.conversationToolSet(
                            messages = conversation.currentMessages,
                            compaction = compactionCatalog,
                            omitLocalMemory = conversation.isConsultation,
                            address = me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress),
                        ) {
                            chatToolFactory.createTools(
                                settings = settings,
                                assistant = assistant,
                                model = model,
                                workspaceCwd = conversation.workspaceCwd,
                                conversationId = conversationId.toString(),
                                voiceCallId = voiceBinding.callId,
                                allowAmbientCallBinding = voiceBinding.allowAmbientCallBinding,
                                expectedTurnEvent = conversation.currentMessages.takeWhile { it.id != pendingOwner.id }
                                    .lastOrNull { it.role == MessageRole.USER }?.orbisEvent,
                                atlasTurnInputMessages = conversation.currentMessages.takeWhile { it.id != pendingOwner.id },
                                imageSourceMessageIds = approvalSourceIds,
                                recallOwnMessage = { recallAiMessage(conversationId, assistant.id, it) },
                                editHistoricalReasoning = { targetConvId, targetMsgId, transform ->
                                    editHistoricalReasoningFromTool(
                                        callerConversationId = conversationId,
                                        targetConversationId = targetConvId,
                                        assistantId = assistant.id,
                                        messageId = targetMsgId,
                                        transform = transform,
                                    )
                                },
                                optimizeHistoricalReasoning = { scope, includeAll, recentCount, ids ->
                                    runReasoningOptimizationFromTool(
                                        conversationId = conversationId,
                                        assistantId = assistant.id,
                                        scope = scope,
                                        includeAllHistory = includeAll,
                                        recentCount = recentCount,
                                        specificMessageIds = ids,
                                    )
                                },
                                updateConversationPrompt = { edit -> updateOrbisPromptFromTool(conversationId, assistant.id, edit) },
                            )
                        }
                        val definition = me.rerere.rikkahub.data.orbis.agentwork.resolveToolDefinitionForApproval(
                            pending = pending,
                            fullCatalog = fullCatalog,
                            deferLowFrequencyTools = assistant.orbisDeferredToolsEnabled,
                            foldingConfig = assistant.orbisToolFolding,
                            json = JsonInstant,
                        )
                        unavailableApproval = definition == null || !withContext(Dispatchers.IO) {
                            pending.matchesHostApproval(definition)
                        }
                        if (remember && !unavailableApproval) {
                            val approval = definition?.hostApproval ?: error("此工具不支持记住授权。")
                            check(approval.rememberable) { "此工具需要你提供回答，不是执行授权。" }
                            ToolApprovalStore.get(context).allow(assistant.id.toString(), approval)
                        }
                    }
                    val newApprovalState = when {
                        answer != null -> ToolApprovalState.Answered(answer)
                        approved -> ToolApprovalState.Approved
                        else -> ToolApprovalState.Denied(reason)
                    }

                    // Update the tool approval state
                    val updatedNodes = conversation.messageNodes.map { node ->
                        node.copy(
                            messages = node.messages.map { msg ->
                                msg.copy(
                                    parts = msg.parts.map { part ->
                                        when {
                                            part is UIMessagePart.Tool && part.toolCallId == toolCallId -> {
                                                if (unavailableApproval) part.unavailableApprovalFailure()
                                                else part.copy(approvalState = newApprovalState)
                                            }

                                            else -> part
                                        }
                                    }
                                )
                            }
                        )
                    }
                    val updatedConversation = conversation.copy(messageNodes = updatedNodes)
                    saveConversation(conversationId, updatedConversation)

                    // Check if there are still pending tools
                    val hasPendingTools = updatedNodes.any { node ->
                        node.currentMessage.parts.any { part ->
                            part is UIMessagePart.Tool && part.isPending
                        }
                    }

                    var replyCompleted = false
                    val ownerEvent = (owningOrbisEventRecordId(updatedConversation.currentMessages, pendingOwner.id)
                        ?: updatedConversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.orbisEvent?.recordId)
                        ?.let { orbisEvents.inbox.get(it) }
                    // Only continue generation when all pending tools are handled
                    if (!hasPendingTools) {
                        val event = ownerEvent
                        try {
                            if (event != null) withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "generating") }
                            var terminalProof: Pair<String, GenerationTerminalEvidence>? = null
                            val completed = handleMessageComplete(conversationId, realWake = true,
                                freshHumanInput = independentInput,
                                voiceCallId = voiceBinding.callId, voiceCallKind = voiceBinding.kind,
                                allowAmbientCallBinding = voiceBinding.allowAmbientCallBinding,
                                expectedAssistantId = expectedAssistantId,
                                onConsultationTerminal = { requestId, evidence -> terminalProof = requestId to evidence })
                            replyCompleted = completed
                            if (updatedConversation.consultation != null)
                                persistConsultationOutcome(conversationId, completed, terminalProof)
                            if (event != null) {
                                withContext(Dispatchers.IO) {
                                    orbisEvents.inbox.mark(event.id, orbisEventCompletionState(
                                        compactionAwareEventCompletionMessages(session.state.value, updatedConversation, event.id), event.id, !completed))
                                }
                                notifyTabletopEventSettled(event)
                            }
                        } catch (error: Exception) {
                            if (updatedConversation.consultation != null) withContext(kotlinx.coroutines.NonCancellable) {
                                runCatching { persistConsultationOutcome(conversationId, false) }
                            }
                            if (event != null) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                recordAutomaticReceiptSafely(session) {
                                    orbisEvents.inbox.mark(event.id, "unknown", "continuation_interrupted_no_auto_retry")
                                }
                            }
                            throw error
                        }
                    } else {
                        if (ownerEvent != null && ownerEvent.state == "pending_tool") {
                            val ownerState = orbisEventCompletionState(updatedConversation.currentMessages, ownerEvent.id, hasError = false)
                            if (ownerState != "pending_tool") {
                                withContext(Dispatchers.IO) {
                                    orbisEvents.inbox.mark(ownerEvent.id, ownerState,
                                        error = if (ownerState == "replied") null else "stale_pending_tool_reconciled")
                                }
                                notifyTabletopEventSettled(ownerEvent)
                            }
                        }
                        if (updatedConversation.consultation != null) {
                            // Partial multi-tool approval remains explicitly pending, not RUNNING.
                            persistConsultationOutcome(conversationId, succeeded = true)
                        }
                    }

                    if (updatedConversation.consultation == null) notifyGenerationDone(session, replyCompleted)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                session.messageQueue.pause()
                addError(e, conversationId, title = context.getString(R.string.error_title_tool_approval))
            }
        }

        session.setJob(job, cancelPrevious = false)
    }

    private fun approveHumanContinuation(session: ConversationSession, lane: HumanContinuationLane,
        toolCallId: String, approved: Boolean, reason: String, answer: String?, remember: Boolean, expectedAssistantId: Uuid?,
    ) {
        val target = lane.captureApproval(toolCallId) ?: return
        val snapshot = target.snapshot
        val pending = target.tool
        val voiceId = snapshot.currentMessages.lastOrNull { it.role == MessageRole.USER }?.orbisVoiceCallId
        val voiceRecord = voiceId?.let { liveVoiceContexts[it] }
        appScope.launch {
            try {
                check(expectedAssistantId == null || snapshot.assistantId == expectedAssistantId)
                check(voiceId == null || voiceRecord?.status == OrbisVoiceCallStatus.ACTIVE) {
                    "这通通话已结束，旧工具不会转交给其他通话；可以发新消息继续。"
                }
                require(answer == null || pending.toolName == "ask_user")
                require(pending.toolName != "ask_user" || answer != null || !approved)
                var definition: me.rerere.ai.core.Tool? = null
                if (approved && answer == null) {
                    val settings = settingsStore.settingsFlow.value
                    val configured = settings.getAssistantById(snapshot.assistantId) ?: error("当前 AI 不存在")
                    val assistant = voiceRecord?.modelId?.let { configured.copy(chatModelId = Uuid.parse(it)) } ?: configured
                    val model = settings.findModelById(boundaryModelId(assistant, settings.chatModelId)) ?: error("未选择模型")
                    val compactionCatalog = createCompactionControl(
                        conversationId = snapshot.id,
                        thresholdTokens = assistant.compactionThresholdTokens,
                        captureLocalMemory = false,
                    )
                    val approvalSourceIds = me.rerere.rikkahub.data.ai.tools.toolApprovalSourceMessageIds(
                        snapshot.currentMessages, target.message.id
                    )
                    val tools = me.rerere.rikkahub.data.ai.tools.conversationToolSet(
                        messages = snapshot.currentMessages,
                        compaction = compactionCatalog,
                        omitLocalMemory = snapshot.isConsultation,
                        address = me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress),
                    ) {
                        withContext(Dispatchers.IO) {
                            chatToolFactory.createTools(settings, assistant, model, snapshot.workspaceCwd,
                                snapshot.id.toString(), voiceCallId = voiceRecord?.id, allowAmbientCallBinding = false,
                                expectedTurnEvent = snapshot.currentMessages.takeWhile { it.id != target.message.id }
                                    .lastOrNull { it.role == MessageRole.USER }?.orbisEvent,
                                atlasTurnInputMessages = snapshot.currentMessages.takeWhile { it.id != target.message.id },
                                imageSourceMessageIds = approvalSourceIds,
                                readActiveConversation = { lane.state.value },
                                recallOwnMessage = { recallAiMessage(snapshot.id, assistant.id, it) },
                                editHistoricalReasoning = { targetConvId, targetMsgId, transform ->
                                    editHistoricalReasoningFromTool(
                                        callerConversationId = snapshot.id,
                                        targetConversationId = targetConvId,
                                        assistantId = assistant.id,
                                        messageId = targetMsgId,
                                        transform = transform,
                                    )
                                },
                                optimizeHistoricalReasoning = { scope, includeAll, recentCount, ids ->
                                    runReasoningOptimizationFromTool(
                                        conversationId = snapshot.id,
                                        assistantId = assistant.id,
                                        scope = scope,
                                        includeAllHistory = includeAll,
                                        recentCount = recentCount,
                                        specificMessageIds = ids,
                                    )
                                },
                                updateConversationPrompt = { edit -> updateOrbisPromptFromTool(snapshot.id, assistant.id, edit) })
                        }
                    }
                    definition = me.rerere.rikkahub.data.orbis.agentwork.resolveToolDefinitionForApproval(
                        pending = pending,
                        fullCatalog = tools,
                        deferLowFrequencyTools = assistant.orbisDeferredToolsEnabled,
                        foldingConfig = assistant.orbisToolFolding,
                        json = JsonInstant,
                    )
                }
                val approval = when {
                    answer != null -> ToolApprovalState.Answered(answer)
                    approved -> ToolApprovalState.Approved
                    else -> ToolApprovalState.Denied(reason)
                }
                if (session.humanContinuation.value !== lane) return@launch
                lane.resolveApproval(target, resolve = { tool ->
                    val live = definition
                    if (approved && answer == null && (live == null || !tool.matchesHostApproval(live))) {
                        // Settle this card with a precise non-execution receipt; never leave an
                        // impossible approval pending or dispatch it against another target.
                        tool.unavailableApprovalFailure()
                    } else {
                        if (remember && approved && answer == null) {
                            val grant = checkNotNull(live?.hostApproval) { "工具授权定义暂不可用。" }
                            ToolApprovalStore.get(context).allow(snapshot.assistantId.toString(), grant)
                        }
                        tool.copy(approvalState = approval)
                    }
                }) {
                    current, owner, publish ->
                    val event = (owningOrbisEventRecordId(current.currentMessages, target.message.id)
                        ?: current.currentMessages.lastOrNull { it.role == MessageRole.USER }?.orbisEvent?.recordId)
                        ?.let { orbisEvents.inbox.get(it) }
                    try {
                        if (event != null && event.state == "pending_tool") {
                            withContext(Dispatchers.IO) { orbisEvents.inbox.mark(event.id, "generating") }
                        }
                        val completed = generateHumanContinuation(session, lane, current, owner, publish, voiceRecord,
                            requireFreshToolApproval = current.currentMessages.lastOrNull { it.role == MessageRole.USER }
                                ?.orbisEvent?.source?.let { me.rerere.rikkahub.data.orbis.isImageWorkshopSource(it) } == true)
                        if (event != null) {
                            val nextState = if (lane.isCurrent(owner)) {
                                orbisEventCompletionState(
                                    compactionAwareEventCompletionMessages(lane.state.value, current, event.id),
                                    event.id,
                                    !completed,
                                )
                            } else "unknown"
                            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                runCatching { orbisEvents.inbox.mark(event.id, nextState) }
                            }
                            notifyTabletopEventSettled(event)
                        }
                        if (voiceRecord == null && lane.isCurrent(owner)) notifyGenerationDone(session, completed)
                    } catch (error: Exception) {
                        if (event != null) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                            runCatching { orbisEvents.inbox.mark(event.id, "unknown", "continuation_interrupted_no_auto_retry") }
                        }
                        throw error
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { addError(failure, session.id, title = "工具未继续；仍可发送新消息") }
        }
    }

    // ---- 处理消息补全 ----

    private suspend fun handleMessageComplete(
        conversationId: Uuid,
        messageRange: ClosedRange<Int>? = null,
        requireImageInput: Boolean = false,
        realWake: Boolean = false,
        voiceCallId: String? = null,
        voiceCallKind: String? = null,
        allowAmbientCallBinding: Boolean = true,
        expectedAssistantId: Uuid? = null,
        onConsultationTerminal: ((String, GenerationTerminalEvidence) -> Unit)? = null,
        onNormalTerminal: ((GenerationTerminalEvidence) -> Unit)? = null,
        freshHumanInput: QueuedMessage? = null,
        voiceSettlement: VoiceTurnSettlement? = null,
    ): Boolean {
        // Capture the actual invocation owner before any suspension. Reading the session job
        // only after failure could accidentally capture a replacement generation instead.
        val invocationGenerationJob = kotlin.coroutines.coroutineContext[ChatGenerationOwner]?.job ?: kotlin.coroutines.coroutineContext[Job]
        expectedAssistantId?.let { requireGardenQuickChatTarget(conversationId, it) }
        val settings = settingsStore.settingsFlow.first()
        val initialSession = getOrCreateSession(conversationId)
        val initialConversation = initialSession.orbisPromptEditMutex.withLock { initialSession.state.value }
        if (initialConversation.isConsultation) consultationFeature.requireEnabled()
        val consultationCheckpoint = if (initialConversation.consultation != null)
            requireConsultationCheckpoint(conversationId).also { validateConsultationTurn(it) } else null
        val consultationTurn = consultationCheckpoint?.conversationTurn
        if (consultationCheckpoint?.state == "WAITING_APPROVAL") {
            consultationStore.write(consultationCheckpoint.copy(state = "RUNNING", executionProcessId = consultationRuntimeProcessId))
        }
        val triggeringEvent = initialConversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.orbisEvent
            ?.recordId?.let { orbisEvents.inbox.get(it) ?: error("event_receipt_missing") }
        if (triggeringEvent != null) {
            if (realWake && !nativeSentinels.mayDeliver(triggeringEvent)) {
                withContext(Dispatchers.IO) { orbisEvents.inbox.mark(triggeringEvent.id, "suppressed", "sentinel_paused_before_generation") }
                return false
            }
            check(orbisEvents.inbox.targetStillMatches(triggeringEvent) &&
                initialConversation.assistantId.toString() == triggeringEvent.assistantId) { "event_target_changed_before_generation" }
            check(conversationRepo.getConversationById(conversationId)?.assistantId?.toString() == triggeringEvent.assistantId) { "event_target_missing" }
        }
        val configuredAssistant = settings.getAssistantById(initialConversation.assistantId)
            ?: if (triggeringEvent != null || expectedAssistantId != null || consultationTurn != null) error("target_assistant_missing") else settings.getCurrentAssistant()
        val voiceRecord = voiceCallId?.let { checkNotNull(voiceCalls.get(it)) }
        if (voiceRecord != null) check(voiceRecord.assistantId == configuredAssistant.id.toString()) {
            "通话所属 AI 已改变，未把通话交给其他 AI。"
        }
        val boundAssistant = voiceRecord?.takeIf { voiceCallKind != "summary_wake" }?.modelId?.let { configuredAssistant.copy(chatModelId = Uuid.parse(it)) } ?: configuredAssistant
        val sourceHeaders = setOf("x-st-execution-profile", "x-st-source-kind", "x-request-id")
        val assistant = if (consultationTurn == null) boundAssistant else boundAssistant.copy(
            maxTokens = consultationTurn.outputTokenLimit,
            customHeaders = boundAssistant.customHeaders.filterNot { it.name.lowercase() in sourceHeaders } + listOf(
                CustomHeader("X-ST-Source-Kind", consultationTurn.sourceKind),
                CustomHeader("X-Request-ID", consultationTurn.requestId)))
        val primaryModelId = boundaryModelId(assistant, settings.chatModelId)
        val effectiveModelId = if (voiceRecord == null && consultationTurn == null && triggeringEvent != null &&
            me.rerere.rikkahub.data.model.isBackgroundWakeEventSource(triggeringEvent.source)
        ) {
            me.rerere.rikkahub.data.model.resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = assistant,
                primaryModelId = primaryModelId,
                isHiddenDecision = false,
                isBackgroundWakeEvent = true,
                requireImageInput = requireImageInput,
            )
        } else {
            primaryModelId
        }
        val selectedModel = settings.findModelById(effectiveModelId)
            ?: throw IllegalStateException("No chat model selected")
        val model = if (consultationTurn == null) selectedModel else selectedModel.copy(
            customHeaders = selectedModel.customHeaders.filterNot { it.name.lowercase() in sourceHeaders })
        check(!requireImageInput || me.rerere.ai.provider.Modality.IMAGE in model.inputModalities) {
            "当前模型已变更或不支持图片输入，表情已保留在聊天中但没有降级为文字发送。"
        }

        val senderName = if (assistant.useAssistantAvatar) {
            assistant.name.ifEmpty { context.getString(R.string.assistant_page_default_assistant) }
        } else {
            model.displayName
        }
        val useExternalWebSearch = shouldUseExternalWebSearch(assistant, model)
        val activeVoiceStream = freshHumanInput?.id?.takeIf {
            voiceCallKind in setOf("turn", "opening", "visual")
        }?.let { voiceReplyStreams[it] }
        val activeVoicePreviousIds = initialConversation.currentMessages.map { it.id }.toSet()
        val activeVoiceChunker = activeVoiceStream?.let {
            me.rerere.rikkahub.data.orbis.voice.VoiceStreamingSentenceChunker(
                onlyReadQuoted = settings.displaySetting.ttsOnlyReadQuoted,
                onlyReadOutsideBrackets = settings.displaySetting.ttsOnlyReadOutsideBrackets,
            )
        }
        val normalAutoReadDriver = if (
            activeVoiceStream == null &&
            voiceCallId == null &&
            consultationTurn == null &&
            !initialConversation.isConsultation &&
            settingsStore.settingsFlow.value.displaySetting.autoPlayTTSAfterGeneration
        ) {
            NormalChatAutoReadDriver(
                conversationId = conversationId,
                previousMessageIds = activeVoicePreviousIds,
                onlyReadQuoted = settings.displaySetting.ttsOnlyReadQuoted,
                onlyReadOutsideBrackets = settings.displaySetting.ttsOnlyReadOutsideBrackets,
                emitEvent = { _autoReadStreamFlow.tryEmit(it) },
            )
        } else null

        check(!initialSession.generationRecoveryBlocked) { "回复恢复记录待核对，暂不生成。" }
        check(!gatewaySubmissionBlocked(conversationId, freshHumanInput)) { "旧轮正在核对，请等待检查结束后再发送。" }
        if (freshHumanInput?.freshHumanInputPermit != null) {
            check(initialConversation.currentMessages.lastOrNull()?.let {
                it.id == freshHumanInput.id && it.role == MessageRole.USER && it.orbisEvent == null
            } == true && initialConversation.currentMessages.none { it.getTools().any { tool -> !tool.isExecuted } }) {
                "新输入的归属已变化，未继续旧工具或重发消息。"
            }
        }
        var checkpointHandle: GenerationCheckpointHandle? = null
        // Ephemeral evidence belongs only to this invocation. A normal Flow return, a
        // persisted partial reply or an old checkpoint must never manufacture finality.
        var terminalEvidence: GenerationTerminalEvidence? = null
        var terminalEvidenceCount = 0
        var historyCapacityStopped = false
        var toolStepLimitStopped = false
        var voiceNoteTurnStopped = false
        val resumedGatewayBatch = gatewayApprovalBatch(initialConversation, model.id.toString())
        val gatewayInvocation = gatewayInvocations.begin(conversationId.toString(),
            resumedGatewayBatch)
        val initialMessageIds = initialConversation.messageNodes.map { it.currentMessage.id }.toHashSet()

        fun projectGenerationMessages(current: Conversation, messages: List<UIMessage>): Conversation {
            val handle = checkNotNull(checkpointHandle)
            val projected = me.rerere.rikkahub.data.model.projectMessagesPreservingMidTurnSilentPats(
                current = current,
                messages = messages,
                initialMessageIds = initialMessageIds,
                suffixCount = handle.suffixCount,
            ) { message ->
                generationVoiceOwnership(message, initialMessageIds, voiceCallId, voiceCallKind).let { owned ->
                    if (message.role == MessageRole.ASSISTANT && message.id !in initialMessageIds &&
                        me.rerere.rikkahub.data.orbis.isBodyDriveEventSource(triggeringEvent?.source.orEmpty()))
                        owned.copy(orbisBodyDriveReply = true) else owned
                }
            }
            return withCommittedVoiceNotePlayed(me.rerere.rikkahub.data.model.withCommittedEventPresentation(
                me.rerere.rikkahub.data.model.withCommittedToolRecordEdits(
                    me.rerere.rikkahub.data.model.withCommittedHistoricalReasoningEdits(projected, current),
                    current,
                ), current), current)
        }

        suspend fun admitGenerationMessages(messages: List<UIMessage>): Boolean {
            val session = getOrCreateSession(conversationId)
            return session.orbisPromptEditMutex.withLock {
                session.writeFence.requireCurrent()
                if (session.humanContinuation.value != null) throw CancellationException("旧生成已交给独立续聊")
                val handle = checkNotNull(checkpointHandle)
                withContext(Dispatchers.IO) {
                    val projected = projectGenerationMessages(session.state.value, messages)
                    me.rerere.rikkahub.data.ai.admitGenerationConversation(
                        projected, handle.prefixCount, handle.suffixCount)
                }
            }
        }

        var lastJournalCheckpointNanos = 0L

        suspend fun publishCheckpoint(
            messages: List<UIMessage>,
            epoch: Long?,
            transition: GenerationToolTransition? = null,
            isStreamingProgress: Boolean = false,
        ) {
            val session = getOrCreateSession(conversationId)
            session.orbisPromptEditMutex.withLock {
                withContext(Dispatchers.IO) {
                    session.writeFence.requireCurrent()
                    if (session.humanContinuation.value != null) throw CancellationException("旧生成已交给独立续聊")
                    val current = session.state.value
                    epoch?.let { requireCompactionEpoch(it, current.compactionEpoch) }
                    val handle = checkNotNull(checkpointHandle)
                    // Earlier-message regeneration may produce several tool/model turns. Insert
                    // them before the untouched suffix, never replace unrelated later messages.
                    val updated = projectGenerationMessages(current, messages)
                    val persistJournal = shouldPersistStreamingJournalCheckpoint(
                        isStreamingProgress = isStreamingProgress,
                        hasToolTransition = transition != null,
                        isConsultationTurn = consultationTurn != null,
                        lastPersistedNanos = lastJournalCheckpointNanos,
                        nowNanos = System.nanoTime(),
                    )
                    if (persistJournal) {
                        // A checkpoint may fit its 8 MiB envelope while a single SQLite row is
                        // already too large for Android to load. Admit every complete branch row
                        // before BOTH the journal and the session can observe the new candidate.
                        me.rerere.rikkahub.data.ai.admitGenerationConversation(
                            updated, handle.prefixCount, handle.suffixCount)
                        generationJournal.checkpoint(handle, updated.assistantId, updated.compactionEpoch,
                            updated.messageNodes.drop(handle.prefixCount).dropLast(handle.suffixCount), transition)
                        lastJournalCheckpointNanos = System.nanoTime()
                    }
                    voiceCallId?.let { callId ->
                        voiceCalls.update(callId) { captureVoiceCallSource(it, updated, finished = false,
                            capturedAtMs = System.currentTimeMillis()) }
                    }
                    // Keep 10Hz UI streaming responsive while bounding disk journal flushes to 1Hz
                    // for intermediate token deltas; every tool/step boundary flushes immediately.
                    updateConversation(conversationId, updated)
                    if (consultationTurn != null && transition != null) {
                        val saved = requireConsultationCheckpoint(conversationId)
                        val outputIds = saved.outputMessageIds + updated.currentMessages.filter {
                            it.id.toString() !in saved.baselineMessageIds && it.id != consultationTurn.inputId && !it.isCompactionSummary()
                        }.map { it.id.toString() }
                        consultationStore.write(saved.copy(messages = updated.currentMessages.filter {
                            it.id == consultationTurn.inputId || it.id.toString() in outputIds
                        }, outputMessageIds = outputIds,
                            toolInFlight = if (transition.status == GenerationToolStatus.STARTED) transition.callId else null))
                    }
                }
            }
        }

        voiceSettlement?.enterGeneration()
        val expectedIncomingHumanId = freshHumanInput?.takeIf {
            it.orbisEventId == null && it.voiceCallKind in setOf(null, "turn")
        }?.id
        val initialTurnMessagesForReceipt = initialConversation.currentMessages.let { msgs ->
            if (messageRange != null && messageRange.start >= 0 && messageRange.endInclusive < msgs.size) {
                msgs.subList(messageRange.start, messageRange.endInclusive + 1)
            } else {
                msgs
            }
        }
        val eligibleHumanReceiptTargetId = if (
            BuildConfig.ORBIS_ENABLED &&
            consultationTurn == null &&
            triggeringEvent == null &&
            voiceCallKind in setOf(null, "turn") &&
            (freshHumanInput == null || expectedIncomingHumanId != null)
        ) {
            me.rerere.rikkahub.data.ai.transformers.resolveEligiblePreviousTurnErrorTargetMessageId(
                messages = initialTurnMessagesForReceipt,
                expectedIncomingMessageId = expectedIncomingHumanId,
            )
        } else null
        val isEligibleHumanErrorReceiptTurn = eligibleHumanReceiptTargetId != null
        val capturedPreviousTurnError = if (isEligibleHumanErrorReceiptTurn) {
            previousTurnErrors.peek(assistant.id, conversationId)
        } else null
        val previousTurnErrorProjectedAtMs = if (capturedPreviousTurnError != null) System.currentTimeMillis() else 0L
        var previousTurnReceiptTransformer: me.rerere.rikkahub.data.ai.transformers.PreviousTurnErrorReceiptTransformer? = null
        return runCatching {

            // reset suggestions
            updateConversation(conversationId, initialConversation.copy(chatSuggestions = emptyList()))

            // memory tool
            if (!model.abilities.contains(ModelAbility.TOOL)) {
                if (useExternalWebSearch || mcpManager.getAllAvailableTools().isNotEmpty()) {
                    addError(
                        IllegalStateException(context.getString(R.string.tools_warning)),
                        conversationId,
                        title = context.getString(R.string.error_title_tool_unavailable)
                    )
                }
            }

            // check invalid messages
            checkInvalidMessages(conversationId)
            var conversation = getConversationFlow(conversationId).value
            val inputMessages = conversation.currentMessages.let {
                if (messageRange != null) it.subList(messageRange.start, messageRange.endInclusive + 1) else it
            }
            val frozenCount = frozenOutputPrefixCount(inputMessages)
            // Historical display conversions are applied once on IO and durably committed before
            // requesting any new tokens. They are not rerun on thousands of rows per stream chunk.
            val normalizedHistory = withContext(Dispatchers.IO) {
                OutputGenerationScope(emptyList()).apply(inputMessages.take(frozenCount)) { history ->
                    history.transforms(outputTransformers, context, model, assistant, settings)
                        .visualTransforms(outputTransformers, context, model, assistant, settings)
                        .onGenerationFinish(outputTransformers, context, model, assistant, settings)
                }
            }
            conversation = conversation.updateCurrentMessages(normalizedHistory)
            val compactionScope = me.rerere.rikkahub.data.ai.tools.generationCompactionScope(
                createCompactionControl(conversationId, assistant.compactionThresholdTokens,
                    captureLocalMemory = consultationTurn == null), partial = messageRange != null)
            val compaction = compactionScope.execution

            val wakePermit = kotlin.coroutines.coroutineContext[BoundaryWakePermit]
            val recoveryRevision = freshHumanInput?.boundaryRecoveryRevision
            val tools = try {
                val normalTools = me.rerere.rikkahub.data.ai.tools.conversationToolSet(inputMessages, compactionScope.catalog,
                    omitLocalMemory = consultationTurn != null,
                    address = me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress)) { sourceIds ->
                chatToolFactory.createTools(
                    settings = settings,
                    assistant = assistant,
                    model = model,
                    workspaceCwd = conversation.workspaceCwd,
                    conversationId = conversationId.toString(),
                    voiceCallId = voiceCallId,
                    allowAmbientCallBinding = allowAmbientCallBinding,
                    imageSourceMessageIds = sourceIds,
                    expectedTurnEvent = inputMessages.lastOrNull { it.role == MessageRole.USER }?.orbisEvent,
                    atlasTurnInputMessages = inputMessages,
                    boundaryPauseAllowed = {
                        (recoveryRevision != null && boundaryHost.recoveryPending(assistant.id.toString(), conversationId.toString(), recoveryRevision)) ||
                            boundaryHost.permitsWake(wakePermit, assistant.id.toString(), conversationId.toString())
                    },
                    recallOwnMessage = { recallAiMessage(conversationId, assistant.id, it) },
                    editHistoricalReasoning = { targetConvId, targetMsgId, transform ->
                        editHistoricalReasoningFromTool(
                            callerConversationId = conversationId,
                            targetConversationId = targetConvId,
                            assistantId = assistant.id,
                            messageId = targetMsgId,
                            transform = transform,
                        )
                    },
                    optimizeHistoricalReasoning = { scope, includeAll, recentCount, ids ->
                        runReasoningOptimizationFromTool(
                            conversationId = conversationId,
                            assistantId = assistant.id,
                            scope = scope,
                            includeAllHistory = includeAll,
                            recentCount = recentCount,
                            specificMessageIds = ids,
                        )
                    },
                    updateConversationPrompt = { edit -> updateOrbisPromptFromTool(conversationId, assistant.id, edit) },
                )
                }
                if (recoveryRevision == null) normalTools else normalTools.filterNot {
                    it.name == me.rerere.rikkahub.data.orbis.boundary.BOUNDARY_TOOL
                } + me.rerere.rikkahub.data.ai.tools.createBoundaryRecoveryTool(
                    boundaryHost, assistant.id.toString(), conversationId.toString(), recoveryRevision,
                    bindingCurrent = { sessions[conversationId]?.state?.value?.assistantId == assistant.id },
                    verifyConversation = { conversationRepo.getConversationById(conversationId)?.assistantId == assistant.id },
                    address = me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress))
            } catch (error: InvalidMcpServerNamesException) {
                sessions[conversationId]?.messageQueue?.pause()
                // Do not nonlocally return out of runCatching: an approval continuation may
                // already own an older delivered gateway batch which still needs a terminal.
                throw IllegalStateException(
                    context.getString(R.string.error_mcp_invalid_server_name, error.names.joinToString(", ")),
                )
            }

            // start generating
            val session = getOrCreateSession(conversationId)
            // Establish a durable baseline once, never rewrite the entire history per token.
            saveConversation(conversationId, conversation)
            session.orbisPromptEditMutex.withLock {
                session.writeFence.requireCurrent()
                val baseline = checkNotNull(conversationRepo.getConversationById(conversationId))
                checkpointHandle = withContext(Dispatchers.IO) {
                    generationJournal.begin(baseline,
                        prefixCount = (messageRange?.endInclusive ?: baseline.messageNodes.lastIndex).coerceAtLeast(0),
                        suffixCount = messageRange?.let {
                            // An unanswered earlier USER has no reply slot to replace.
                            // Keep its following USER in the protected suffix too.
                            val replyIndex = it.endInclusive + 1
                            val replySlots = if (baseline.messageNodes.getOrNull(replyIndex)?.role == MessageRole.ASSISTANT) 1 else 0
                            (baseline.messageNodes.size - replyIndex - replySlots).coerceAtLeast(0)
                        } ?: 0)
                }
                // Repository can merge newer committed display/tool edits. Generate from the
                // exact durable baseline that was hashed, not the older pre-save session copy.
                conversation = baseline
                updateConversation(conversationId, baseline, restoreCommittedPrompt = true)
            }
            val scopedTools = tools.map { tool ->
                if (consultationTurn == null) tool else tool.copy(execute = { arguments ->
                    validateConsultationTurn(requireConsultationCheckpoint(conversationId), checkRoom = true)
                    tool.execute(arguments)
                })
            }
            val turnInputMessages = conversation.currentMessages.let {
                if (messageRange != null) {
                    it.subList(messageRange.start, messageRange.endInclusive + 1)
                } else {
                    it
                }
            }
            val receiptTargetMessageId = if (capturedPreviousTurnError != null && isEligibleHumanErrorReceiptTurn) {
                me.rerere.rikkahub.data.ai.transformers.resolveEligiblePreviousTurnErrorTargetMessageId(
                    messages = turnInputMessages,
                    expectedIncomingMessageId = expectedIncomingHumanId ?: eligibleHumanReceiptTargetId,
                )
            } else null
            previousTurnReceiptTransformer = if (capturedPreviousTurnError != null && receiptTargetMessageId != null) {
                me.rerere.rikkahub.data.ai.transformers.PreviousTurnErrorReceiptTransformer(
                    receipt = capturedPreviousTurnError,
                    targetMessageId = receiptTargetMessageId,
                    projectedAtMs = previousTurnErrorProjectedAtMs,
                )
            } else null
            generationLoop.generateText(
                requireActiveTurn = {
                    if (voiceCallKind == "visual" && (voiceCallId == null ||
                        !OrbisVideoCallRuntime.get(context).permitsLiveRequest(
                            assistant.id.toString(), conversationId.toString(), voiceCallId))) {
                        throw CancellationException("视频画面已暂停或通话已结束，本轮不再自动发送。")
                    }
                },
                settings = if (consultationTurn == null) settings else settings.copy(
                    networkSetting = settings.networkSetting.copy(enableAutoRetry = false)),
                model = model,
                processingStatus = session.processingStatus,
                messages = turnInputMessages,
                assistant = assistant,
                conversationId = conversationId,
                boundaryRecoveryRevision = freshHumanInput?.boundaryRecoveryRevision,
                boundaryWakePermit = wakePermit,
                conversationSystemPrompt = conversation.customSystemPrompt,
                orbisPrompt = conversation.orbisPrompt,
                conversationModeInjectionIds = conversation.modeInjectionIds,
                conversationLorebookIds = conversation.lorebookIds,
                workspaceCwd = conversation.workspaceCwd,
                memories = if (!me.rerere.rikkahub.data.ai.legacyMemoryEnabled(assistant.enableMemory)) {
                    emptyList()
                } else if (assistant.useGlobalMemory) {
                    memoryRepository.getGlobalMemories()
                } else {
                    memoryRepository.getMemoriesOfAssistant(assistant.id.toString())
                },
                inputTransformers = buildList {
                    if (BuildConfig.ORBIS_ENABLED) add(me.rerere.rikkahub.data.ai.transformers.OrbisContextPruningTransformer(
                        me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(context, assistant.id, conversationId)))
                    addAll(inputTransformers)
                    add(templateTransformer)
                    add(workspaceReminderTransformer)
                    add(me.rerere.rikkahub.data.ai.transformers.OrbisQuotedReplyTransformer)
                    add(me.rerere.rikkahub.data.ai.transformers.OrbisUserMessageTimeTransformer)
                    previousTurnReceiptTransformer?.let { add(it) }
                },
                outputTransformers = outputTransformers,
                tools = scopedTools,
                compactionControl = compaction,
                initialContextEpoch = conversation.compactionEpoch,
                includeCompactionReminder = realWake,
                durableCheckpoints = consultationTurn != null,
                admitOutput = ::admitGenerationMessages,
                outputFrozenPrefixCount = frozenCount,
                consultationBusyWaitUntilMillis = consultationTurn?.let {
                    minOf(it.expiresAtMillis, System.currentTimeMillis() + 120_000L)
                },
                emitTerminalEvidence = consultationTurn != null || onNormalTerminal != null,
                allowLocalMemory = consultationTurn == null,
                onGatewayRequest = { request ->
                    gatewayRequests.remember(request)
                    gatewayInvocations.remember(gatewayInvocation, request)
                },
            ).onCompletion { completionError ->
                // 可能被取消了，或者意外结束，兜底更新
                val current = getConversationFlow(conversationId).value
                val handle = checkNotNull(checkpointHandle)
                val mutableEnd = current.messageNodes.size - handle.suffixCount
                val canFinish = completionError == null && current.compactionEpoch == handle.epoch &&
                    handle.prefixCount in 0..mutableEnd
                val finishedSegment = if (canFinish) current.messageNodes.subList(handle.prefixCount, mutableEnd)
                    .mapPreservingIdentity { node ->
                        val messages = node.messages.mapPreservingIdentity { message ->
                            if (message.parts.any { it is UIMessagePart.Reasoning && it.finishedAt == null })
                                message.finishReasoning() else message
                        }
                        if (messages === node.messages) node else node.copy(messages = messages)
                    } else emptyList()
                val finishNow = Instant.now()
                val updatedConversation = if (canFinish) current.copy(
                    messageNodes = current.messageNodes.take(handle.prefixCount) + finishedSegment +
                        current.messageNodes.takeLast(handle.suffixCount),
                    updateAt = if (finishNow.isAfter(current.updateAt)) finishNow else current.updateAt,
                ) else current
                if (canFinish) withContext(Dispatchers.IO) {
                    me.rerere.rikkahub.data.ai.admitGenerationConversation(
                        updatedConversation, handle.prefixCount, handle.suffixCount)
                }
                updateConversation(conversationId, updatedConversation)

                // 生成结束：取消 Live Update 通知，后台时发送完成通知
                if (consultationTurn == null) appEventBus.emit(
                    AppEvent.ChatGenerationEnded(
                        conversationId = conversationId,
                        senderName = senderName,
                        contentPreview = updatedConversation.currentMessages.lastOrNull()
                            ?.privateRoomPublicReplyText()?.take(50)?.trim() ?: "",
                    )
                )
            }.collect { chunk ->
                if (consultationTurn != null) validateConsultationTurn(requireConsultationCheckpoint(conversationId))
                when (chunk) {
                    is GenerationChunk.HistoryBudgetStop -> {
                        historyCapacityStopped = true
                        terminalEvidence = null
                        session.messageQueue.pause()
                    }
                    is GenerationChunk.ToolStepLimitStop -> {
                        toolStepLimitStopped = true
                        terminalEvidence = null
                        session.messageQueue.pause()
                    }
                    is GenerationChunk.VoiceNoteTurnStop -> {
                        voiceNoteTurnStopped = true
                    }
                    is GenerationChunk.TerminalResponse -> {
                        terminalEvidenceCount++
                        terminalEvidence = if ((consultationTurn != null || onNormalTerminal != null) && terminalEvidenceCount == 1)
                            chunk.evidence else null
                    }
                    is GenerationChunk.DurableBoundary -> {
                        if (terminalEvidenceCount > 0) terminalEvidence = null
                        try {
                            publishCheckpoint(chunk.messages, chunk.contextEpoch,
                                chunk.toolCallId?.let { id -> GenerationToolTransition(id,
                                    checkNotNull(chunk.toolName), if (chunk.toolCompleted == true)
                                        GenerationToolStatus.COMPLETED else GenerationToolStatus.STARTED) })
                            chunk.result.complete(Unit)
                        } catch (failure: Exception) {
                            chunk.result.completeExceptionally(failure)
                            throw failure
                        }
                    }
                    is GenerationChunk.CompactionCommit -> {
                        if (terminalEvidenceCount > 0) terminalEvidence = null
                        var pageCommitted = false
                        try {
                            withContext(kotlinx.coroutines.NonCancellable) {
                                requireCompactionEpoch(chunk.contextEpoch, session.state.value.compactionEpoch)
                                val control = checkNotNull(compaction) { "此生成任务不允许整理整窗。" }
                                session.state.value.currentMessages.mapNotNull {
                                    it.orbisVoiceCallId?.takeIf { _ -> it.orbisVoiceCallKind != "summary" }
                                }.distinct().forEach { callId -> snapshotVoiceCall(callId, conversationId, finished = false) }
                                val applied = control.commit(chunk.before, chunk.replacement)
                                pageCommitted = true
                                checkpointHandle = withContext(Dispatchers.IO) {
                                    val committed = checkNotNull(conversationRepo.getConversationById(conversationId))
                                    generationJournal.rebaseAfterDurableCommit(checkNotNull(checkpointHandle), committed)
                                }
                                chunk.result.complete(applied)
                            }
                        } catch (failure: Exception) {
                            val reported = if (pageCommitted) GenerationDurabilityException(failure) else failure
                            chunk.result.completeExceptionally(reported)
                            if (failure is CancellationException) throw failure
                            if (pageCommitted) throw reported
                        }
                    }
                    is GenerationChunk.Messages -> {
                        if (terminalEvidenceCount > 0) terminalEvidence = null
                        publishCheckpoint(
                            messages = chunk.messages,
                            epoch = chunk.contextEpoch,
                            isStreamingProgress = chunk.isStreamingProgress,
                        )
                        if (activeVoiceStream != null && activeVoiceChunker != null && !activeVoiceStream.isAborted) {
                            val newAssistants = chunk.messages.filter { msg ->
                                msg.id !in activeVoicePreviousIds && msg.role == MessageRole.ASSISTANT &&
                                    !msg.isCompactionSummary()
                            }
                            activeVoiceStream.updateLiveText(
                                newAssistants.mapNotNull { it.privateRoomAutomaticSpeechText() }.joinToString("\n")
                            )
                            activeVoiceChunker.onMessages(newAssistants).forEach { activeVoiceStream.emitSentence(it) }
                        }
                        normalAutoReadDriver?.onMessages(chunk.messages)

                        // 通知等边缘副作用由 ChatNotificationManager 消费；
                        // tryEmit 不挂起，事件丢失只影响单次通知更新，不能反压生成链
                        chunk.messages.lastOrNull()?.takeIf {
                            consultationTurn == null && it.privateRoomPublicReplyText() != null
                        }?.let { lastMessage ->
                            appEventBus.tryEmit(
                                AppEvent.ChatGenerationUpdate(conversationId, lastMessage.privateRoomSafePresentation(), senderName)
                            )
                        }
                    }
                }
            }
            // Final persistence is part of the protected operation too: Result.onSuccess
            // exceptions do not enter onFailure. Keep the journal until Room is acknowledged.
            val finalConversation = getConversationFlow(conversationId).value
            if (activeVoiceStream != null && activeVoiceChunker != null && !activeVoiceStream.isAborted) {
                val hasPendingTools = finalConversation.currentMessages.any { msg ->
                    msg.parts.any { it is UIMessagePart.Tool && it.isPending }
                }
                if (!hasPendingTools) {
                    val finalAssistants = finalConversation.currentMessages.filter { msg ->
                        msg.id !in activeVoicePreviousIds && msg.role == MessageRole.ASSISTANT &&
                            !msg.isCompactionSummary()
                    }
                    val fullText = finalAssistants.mapNotNull { it.privateRoomAutomaticSpeechText() }.joinToString("\n")
                    activeVoiceChunker.finish(finalAssistants, fullText).forEach { activeVoiceStream.emitSentence(it) }
                    activeVoiceStream.finish()
                } else {
                    activeVoiceChunker.abort()
                    activeVoiceStream.abort()
                }
            }
            if (normalAutoReadDriver != null) {
                val hasPendingTools = finalConversation.currentMessages.any { msg ->
                    msg.parts.any { it is UIMessagePart.Tool && it.isPending }
                }
                normalAutoReadDriver.finish(finalConversation.currentMessages, hasPendingTools)?.let { streamed ->
                    lastAutoReadStreamedTurns[conversationId] = streamed
                }
            }
            session.orbisPromptEditMutex.withLock {
                session.writeFence.requireCurrent()
                saveConversationLocked(session, finalConversation)
                withContext(Dispatchers.IO) { runCatching {
                    me.rerere.rikkahub.data.orbis.market.TopicGames(context,finalConversation.assistantId.toString(),conversationId.toString()).commit(finalConversation.currentMessages,finalConversation.compactionEpoch)
                }.onFailure { Log.w(TAG,"Topic game archive kept original context",it) } }
                session.writeFence.requireCurrent()
                checkpointHandle?.let { handle -> withContext(Dispatchers.IO) {
                    generationJournal.clearAfterDurableCommit(handle,
                        checkNotNull(conversationRepo.getConversationById(conversationId)))
                } }
            }
        }.onFailure {
            activeVoiceChunker?.abort()
            activeVoiceStream?.abort()
            normalAutoReadDriver?.abort()
            // 兜底取消 Live Update 通知（生成开始前失败时 onCompletion 不会执行）
            if (consultationTurn == null) appEventBus.tryEmit(AppEvent.ChatGenerationEnded(conversationId, senderName, null))

            // The ordered producer has unwound, including local tool execution. Retire only this
            // owner's exact remote wait, before checkpoint recovery can acknowledge a voice
            // interruption or job completion can dispatch another input. This is not a tool
            // success/cancellation receipt and never resumes a queue or replays an action.
            val endedRequests = gatewayInvocations.requests(gatewayInvocation)
            gatewayInvocations.finish(gatewayInvocation)
            val failedFrameConversation = initialSession.state.value
            val mayCheckDisposableFrameIdle = (voiceCallKind == "visual" ||
                it is VoiceBargeInCancellation && it.callId == voiceCallId &&
                    it.messageId == freshHumanInput?.id && voiceCallKind in setOf("turn", "opening")) &&
                canContinueAfterVideoFrameFailure(it, initialConversation.currentMessages,
                    failedFrameConversation.currentMessages, initialSession.generationRecoveryBlocked)
            settleTerminatedGatewayInvocation(initialSession, initialConversation.assistantId,
                model, model.findProvider(settings.providers), endedRequests,
                if (it is CancellationException) OrbisGatewayTerminalReason.CANCELLED else OrbisGatewayTerminalReason.FAILED,
                waitForCancelledVoice = it is VoiceBargeInCancellation,
                safeFailedVideoFrame = if (!mayCheckDisposableFrameIdle) null else {
                    {
                        sessions[conversationId] === initialSession && invocationGenerationJob != null &&
                            initialSession.getJob() === invocationGenerationJob &&
                            initialSession.state.value.assistantId == initialConversation.assistantId &&
                            initialSession.state.value.messageNodes == failedFrameConversation.messageNodes &&
                            initialSession.state.value.compactionEpoch == failedFrameConversation.compactionEpoch &&
                            settingsStore.settingsFlow.value == settings &&
                            !initialSession.messageQueue.state.value.paused &&
                            !initialSession.generationRecoveryBlocked && !initialSession.gatewayRecoveryBlocked &&
                            !initialSession.manualContextWriteInProgress && initialSession.submittingMessage == null &&
                            !gatewayStopInFlight.contains(conversationId) &&
                            freshHumanStatus(initialSession) == FreshHumanRecoveryStatus.NONE &&
                            gatewayRecoveryHoldStore.status(conversationId.toString()) == QueuePauseStatus.UNPAUSED &&
                            automaticWakeHoldStore.status(conversationId.toString()) == QueuePauseStatus.UNPAUSED
                    }
                })

            // A human has already fenced this producer and kept its visible partial snapshot.
            // Its private journal remains evidence; do not merge it into the new lane or report
            // an ordinary user interruption as a failed-save/recovery error. The new lane's
            // independent writer reports its own persistence truth without blocking new input.
            if (!initialSession.writeFence.isCurrent() || initialSession.humanContinuation.value != null) {
                throw (it as? CancellationException ?: CancellationException("旧生成已被新的对话接替"))
            }

            // Stream updates live in memory. A continuation can fail AFTER a real tool write,
            // so keep those results durably before releasing any following independent input.
            // This does not mark the event successful or replay its request/tools.
            val independentFailure = !initialSession.messageQueue.state.value.paused &&
                (canContinueAfterIndependentModelFailure(it, initialConversation.currentMessages,
                    initialSession.state.value.currentMessages, initialSession.generationRecoveryBlocked) ||
                    voiceCallKind == "visual" && canContinueAfterVideoFrameFailure(it, initialConversation.currentMessages,
                        initialSession.state.value.currentMessages, initialSession.generationRecoveryBlocked))
            val partialSnapshotSaved = try {
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (checkpointHandle != null || withContext(Dispatchers.IO) {
                            generationJournal.hasCheckpoint(conversationId)
                        }) {
                        initialSession.orbisPromptEditMutex.withLock {
                            // A human can take ownership while this finalizer waits for IO.
                            if (!initialSession.writeFence.isCurrent() || initialSession.humanContinuation.value != null)
                                throw CancellationException("旧生成已被新的对话接替")
                            val visible = initialSession.state.value
                            val settledNodes = visible.messageNodes.map { node ->
                                node.copy(messages = node.messages.map { message -> message.finishInterruptedHostTools().finishReasoning() })
                            }
                            val failNow = Instant.now()
                            val settledUpdateAt = if (settledNodes != initialConversation.messageNodes && failNow.isAfter(visible.updateAt)) {
                                failNow
                            } else visible.updateAt
                            val settled = visible.copy(messageNodes = settledNodes, updateAt = settledUpdateAt)
                            saveConversationLocked(initialSession, settled)
                            withContext(Dispatchers.IO) {
                                generationJournal.preserveAfterDurableContinuation(settled,
                                    mayRetire = { initialSession.writeFence.isCurrent() },
                                    beforeRetire = { requireAutomaticRecoveryHold {
                                        holdAutomaticWakes(initialSession, "interrupted_tool_result_retained")
                                    } })
                            }
                            initialSession.writeFence.requireCurrent()
                            initialSession.generationRecoveryBlocked = false
                        }
                    } else {
                        // An approval can fail during preflight, before a new journal starts.
                        // Its old gateway batch is now terminal, so do not leave the exact old
                        // card executable after retiring that owner. Never touch a changed batch.
                        if (endedRequests.isNotEmpty() && resumedGatewayBatch != null) {
                            if (finishInterruptedPendingTools(conversationId,
                                    expectedBatch = resumedGatewayBatch, expectedModelId = model.id.toString())) {
                                initialSession.messageQueue.pause()
                                holdAutomaticWakes(initialSession, "unknown_tool_result")
                            }
                        }
                        saveConversation(conversationId, getConversationFlow(conversationId).value)
                        if (it is VoiceBargeInCancellation && canAcknowledgeVoiceInterruption(true,
                                initialSession.messageQueue.state.value.paused, initialSession.generationRecoveryBlocked, emptySet()))
                            it.partialSafelySaved = true
                    }
                }
                true
            } catch (saveError: Exception) {
                if (!initialSession.writeFence.isCurrent() || initialSession.humanContinuation.value != null)
                    throw (saveError as? CancellationException ?: CancellationException("旧生成已被新的对话接替"))
                Log.w(TAG, "Failed generation snapshot could not be saved (${saveError.javaClass.simpleName})")
                addError(IllegalStateException("本轮已完成步骤尚未成功保存，队列已暂停；请先保留当前页面。"), conversationId)
                initialSession.generationRecoveryBlocked = true
                holdAutomaticWakes(initialSession, "partial_snapshot_not_saved")
                false
            }
            val mayContinue = partialSnapshotSaved && independentFailure &&
                (canContinueAfterIndependentModelFailure(it, initialConversation.currentMessages,
                    initialSession.state.value.currentMessages, initialSession.generationRecoveryBlocked) ||
                    voiceCallKind == "visual" && canContinueAfterVideoFrameFailure(it, initialConversation.currentMessages,
                        initialSession.state.value.currentMessages, initialSession.generationRecoveryBlocked))
            if (mayContinue) voiceSettlement?.savedIndependentFailure()
            if (!mayContinue) sessions[conversationId]?.messageQueue?.afterGenerationFailure(it, partialSnapshotSaved)
            voiceCallId?.let { id -> withContext(kotlinx.coroutines.NonCancellable) {
                runCatching { snapshotVoiceCall(id, conversationId) }.onFailure {
                    Log.w(TAG, "Voice source remains in generation journal; archive projection could not be updated")
                }
            } }

            if (it is CancellationException) throw it

            if (it is me.rerere.rikkahub.data.ai.transformers.ScreenShareFrameRevokedException && mayContinue) {
                // Turning off sharing is a normal privacy control, not a modal model failure.
                // Do not retry this generation or its tools; following independent input is safe.
                OrbisScreenShareRuntime.getIfInitialized()?.setNotice("画面已关闭，本轮未继续发送图片；可直接打字或说话继续。")
            } else {
                it.printStackTrace()
                if (isEligibleHumanErrorReceiptTurn &&
                    it !is me.rerere.rikkahub.data.ai.transformers.ScreenShareFrameRevokedException
                ) {
                    previousTurnErrors.recordFailure(initialConversation.assistantId, conversationId, it)
                }
                addError(it, conversationId, title = context.getString(R.string.error_title_generation))
                Logging.log(TAG, "handleMessageComplete: $it")
                Logging.log(TAG, it.stackTraceToString())
            }
            if (consultationTurn != null) throw it
        }.onSuccess {
            val finalConversation = getConversationFlow(conversationId).value
            if (historyCapacityStopped || toolStepLimitStopped) {
                val endedRequests = gatewayInvocations.requests(gatewayInvocation)
                gatewayInvocations.finish(gatewayInvocation)
                settleTerminatedGatewayInvocation(initialSession, initialConversation.assistantId,
                    model, model.findProvider(settings.providers),
                    endedRequests, OrbisGatewayTerminalReason.BUDGET_EXHAUSTED)
            } else if (voiceNoteTurnStopped) {
                // AI intentionally finished the turn right after delivering a voice note with
                // finish_turn=true. On ST gateways, release the delivered tool wait via exact
                // /v1/turns/stop (never reporting a normal success as failed/cancelled/budget_exhausted)
                // so the single gateway lane is freed immediately for the next human turn or wake.
                val endedRequests = gatewayInvocations.requests(gatewayInvocation)
                gatewayInvocations.finish(gatewayInvocation)
                releaseGatewayToolWaitAfterVoiceNoteFinish(initialSession, initialConversation.assistantId,
                    model, model.findProvider(settings.providers), endedRequests)
            } else {
                // A pending approval is a suspended owner, not a terminal failure. Hand its
                // precise requests only to an identical batch on the next invocation.
                gatewayApprovalBatch(finalConversation, model.id.toString(), pendingOnly = true)?.let {
                    gatewayInvocations.retainForApproval(gatewayInvocation, it)
                }
                gatewayInvocations.finish(gatewayInvocation)
            }
            if (historyCapacityStopped) {
                if (isEligibleHumanErrorReceiptTurn) {
                    previousTurnErrors.recordCode(initialConversation.assistantId, conversationId, "message_node_storage_limit")
                }
                addError(IllegalStateException(
                    "本轮聊天记录已接近手机的安全读取容量，已保存完成的步骤并停止继续调用。" +
                        "如在格子里写作品，已写入的草稿仍保留；请发一条新消息，按草稿编号和位置继续，" +
                        "不要重试已经完成的工具。"), conversationId)
            }
            if (toolStepLimitStopped) {
                if (isEligibleHumanErrorReceiptTurn) {
                    previousTurnErrors.recordCode(initialConversation.assistantId, conversationId, "tool_step_limit_reached")
                }
                addError(IllegalStateException(
                    "本轮已达到连续工具步骤上限，已保留完成结果并停止继续调用；请核对后发送新消息，不要重做已完成的工具。"), conversationId)
            }
            if (isEligibleHumanErrorReceiptTurn &&
                !historyCapacityStopped && !toolStepLimitStopped && capturedPreviousTurnError != null &&
                previousTurnReceiptTransformer?.wasProjected == true &&
                gatewayApprovalBatch(finalConversation, model.id.toString(), pendingOnly = true) == null
            ) {
                previousTurnErrors.clearIfMatching(initialConversation.assistantId, conversationId, capturedPreviousTurnError.id)
            }

            // runCatching has completed the Room commit AND journal acknowledgement.
            // This callback only returns the local proof; the caller still checks the
            // current request head, stored message and epoch before creating COMPLETE.
            if (terminalEvidenceCount == 1) terminalEvidence?.let { onNormalTerminal?.invoke(it) }
            if (consultationTurn != null && terminalEvidenceCount == 1) terminalEvidence?.let {
                onConsultationTerminal?.invoke(consultationTurn.requestId, it)
            }

            if (consultationTurn == null && !historyCapacityStopped && !toolStepLimitStopped &&
                derivedModelRequestsAllowed(finalConversation)) launchWithConversationReference(conversationId) {
                generateTitle(conversationId, finalConversation)
            }
            if (consultationTurn == null && !historyCapacityStopped && !toolStepLimitStopped &&
                derivedModelRequestsAllowed(finalConversation)) launchWithConversationReference(conversationId) {
                generateSuggestion(conversationId, finalConversation)
            }
        }.isSuccess
    }

    // ---- 检查无效消息 ----

    private fun gatewayApprovalBatch(conversation: Conversation, modelId: String,
        pendingOnly: Boolean = false): GatewayToolBatchIdentity? {
        val message = conversation.currentMessages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return null
        val tools = message.getTools()
        if (tools.none { if (pendingOnly) it.isPending else it.isPending || it.canResumeExecution }) return null
        return GatewayToolBatchIdentity.create(conversation.id.toString(), conversation.assistantId.toString(),
            modelId, message.id.toString(), tools.map { GatewayToolCallIdentity(it.toolCallId, it.toolName, it.input) })
    }

    private suspend fun settleTerminatedGatewayInvocation(session: ConversationSession, assistantId: Uuid,
        model: Model, provider: ProviderSetting?,
        requests: List<OrbisGatewayRequest>, reason: OrbisGatewayTerminalReason,
        waitForCancelledVoice: Boolean = false,
        safeFailedVideoFrame: (() -> Boolean)? = null) =
        withContext(kotlinx.coroutines.NonCancellable) {
            val remembered = gatewayRequests.recent(session.id.toString())
            val observedGatewayPeer = requests.any { request ->
                request.supportsAutomaticFinish || remembered.any { request.hasObservedControlPeerOf(it) }
            }
            val ended = EndedGatewayRecovery(session, assistantId, model,
                provider?.copyProvider(models = emptyList()), requests.toList(), reason,
                localOnly = localOnlyQueueRecoveryAllowed(true, observedGatewayPeer, session.gatewayRecoveryBlocked))
            // Preserve every unresolved predecessor, including one whose fast probe is suspended.
            var hasUnsettledPredecessor = false
            endedGatewayRecoveries.compute(session.id) { _, previous ->
                val unresolved = previous.orEmpty().filterNot { it.settled }
                hasUnsettledPredecessor = unresolved.isNotEmpty()
                unresolved + ended
            }
            val capturedEndedOwners = endedGatewayRecoveries[session.id]
            try {
            queueControls.run(session.id) {
            val permits = mutableMapOf<String, OrbisGatewayStopPermit>()
            val result = finishTerminatedGatewayRequests(requests,
                advertised = { it.supportsAutomaticFinish },
                sameScope = { request, evidence -> request.hasAutomaticControlScopeOf(evidence) },
                probe = { request ->
                    val status = gatewayTurnControl.status(request)
                    status.stopPermit?.let { permits[request.requestId] = it }
                    when {
                        status.stopPermit != null -> GatewayStopProbe.CAN_STOP
                        status.state == OrbisGatewayState.NOT_CURRENT -> GatewayStopProbe.NOT_CURRENT
                        status.state == OrbisGatewayState.UNSUPPORTED -> GatewayStopProbe.UNSUPPORTED
                        status.state == OrbisGatewayState.GENERATING -> GatewayStopProbe.GENERATING
                        else -> GatewayStopProbe.CLEANUP_PENDING
                    }
                }, finish = { request, evidence ->
                    gatewayTurnControl.finish(checkNotNull(permits.remove(request.requestId)), reason, evidence) == OrbisGatewayStopResult.RETIRED
                }, stillSafeCancelledVoice = if (!waitForCancelledVoice || safeFailedVideoFrame == null) null else {
                    { safeFailedVideoFrame() && !hasUnsettledPredecessor &&
                        endedGatewayRecoveries[session.id] === capturedEndedOwners }
                })
            if (result.attempted) {
                gatewayStopNotices.update { it + (session.id to result.notice) }
                Log.i(TAG, "Gateway terminal receipt: reason=${reason.name}, checked=${result.checked}, retired=${result.retired}, pending=${result.pending}, uncertain=${result.uncertain}")
            }
            if (result.mustKeepPaused) {
                holdGatewayRecovery(session, model, provider, assistantId)
                holdAutomaticWakes(session, "gateway_terminal_unconfirmed")
            } else {
                // Not attempted is NOT proof of a remote release. Only an observed no-dispatch
                // invocation or an exact, complete positive check authorizes later recovery.
                ended.remotelyConfirmed = result.attempted && result.checked == requests.size
                ended.locallyConfirmed = !result.attempted && ended.localOnly
                if (!ended.settled && safeFailedVideoFrame != null) {
                    val assistant = settingsStore.settingsFlow.value.getAssistantById(assistantId)
                    val fingerprint = threadRecoveryFingerprint(session.id, assistant, model, provider)
                    val scopeMatches = provider != null && fingerprint != null && requests.all {
                        OrbisGatewayThreadControl.matchesRequestScope(it, provider, model, session.id.toString())
                    }
                    // Errors before successful response headers have no automatic-finish grant.
                    // A disposable frame or exact voice barge-in may wait briefly for the
                    // disconnect watcher, using only fresh reads. Never clear existing holds.
                    ended.remotelyConfirmed = mayAvoidNewVideoFrameGatewayHold(
                        automaticFinishAttempted = result.attempted,
                        hasCapturedRequests = requests.isNotEmpty(), knownGatewayPeer = observedGatewayPeer,
                        hasUnsettledPredecessor = hasUnsettledPredecessor, capturedScopeMatches = scopeMatches,
                        stillSafeFailedFrame = {
                            safeFailedVideoFrame() && endedGatewayRecoveries[session.id] === capturedEndedOwners &&
                                threadRecoveryFingerprint(session.id,
                                    settingsStore.settingsFlow.value.getAssistantById(assistantId), model, provider) == fingerprint
                        },
                        probeIdle = { gatewayThreadControl.probe(checkNotNull(provider), model, session.id.toString()).state },
                        waitForCancelledProducer = waitForCancelledVoice)
                }
                if (!ended.settled) holdGatewayRecovery(session, model, provider, assistantId)
            }
            }
            } catch (cancelled: CancellationException) {
                if (!queueControls.isResetting(session.id)) throw cancelled
                // Closing the notice abandons the remote CHECK, not its unknown result.
                // The caller still saves the local partial/checkpoint before admitting new input.
                holdGatewayRecovery(session, model, provider, assistantId)
                holdAutomaticWakes(session, "gateway_terminal_unconfirmed")
            }
        }

    /**
     * Releases an ST gateway's `waiting_tool_results` hold after a successful voice note with
     * `finish_turn=true`. Uses `/v1/turns/status` + `/v1/turns/stop` (NOT `/v1/turns/finish`,
     * which in ST 1.0.8 only accepts abnormal terminal reasons `failed`/`cancelled`/`budget_exhausted`).
     * Makes zero extra HTTP calls on direct non-ST providers.
     */
    private suspend fun releaseGatewayToolWaitAfterVoiceNoteFinish(
        session: ConversationSession,
        assistantId: Uuid,
        model: Model,
        provider: ProviderSetting?,
        requests: List<OrbisGatewayRequest>,
    ) = withContext(kotlinx.coroutines.NonCancellable) {
        if (requests.none { it.supportsAutomaticFinish }) return@withContext
        val ended = EndedGatewayRecovery(
            session = session,
            assistantId = assistantId,
            model = model,
            provider = provider?.copyProvider(models = emptyList()),
            requests = requests.toList(),
            reason = null,
            localOnly = false,
        )
        endedGatewayRecoveries.compute(session.id) { _, previous ->
            previous.orEmpty().filterNot { it.settled } + ended
        }
        try {
            queueControls.run(session.id) {
                val permits = mutableMapOf<String, OrbisGatewayStopPermit>()
                val result = finishTerminatedGatewayRequests(
                    requests = requests,
                    advertised = { it.supportsAutomaticFinish },
                    sameScope = { request, evidence -> request.hasAutomaticControlScopeOf(evidence) },
                    probe = { request ->
                        val status = gatewayTurnControl.status(request)
                        status.stopPermit?.let { permits[request.requestId] = it }
                        when {
                            status.stopPermit != null -> GatewayStopProbe.CAN_STOP
                            status.state == OrbisGatewayState.NOT_CURRENT -> GatewayStopProbe.NOT_CURRENT
                            status.state == OrbisGatewayState.UNSUPPORTED -> GatewayStopProbe.UNSUPPORTED
                            status.state == OrbisGatewayState.GENERATING -> GatewayStopProbe.GENERATING
                            else -> GatewayStopProbe.CLEANUP_PENDING
                        }
                    },
                    finish = { request, _ ->
                        gatewayTurnControl.stop(checkNotNull(permits.remove(request.requestId))) == OrbisGatewayStopResult.RETIRED
                    },
                )
                if (result.mustKeepPaused) {
                    gatewayStopNotices.update {
                        it + (session.id to "语音条已发送，但网关等待收尾尚未确认；队列保持暂停，可点检查恢复。没有重发语音条。")
                    }
                    holdGatewayRecovery(session, model, provider, assistantId)
                    holdAutomaticWakes(session, "gateway_terminal_unconfirmed")
                } else {
                    ended.remotelyConfirmed = result.attempted && result.checked == requests.size
                    if (result.attempted) {
                        Log.i(TAG, "Gateway voice-note finish tool wait released: checked=${result.checked}, retired=${result.retired}")
                    }
                    if (!ended.settled) {
                        holdGatewayRecovery(session, model, provider, assistantId)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            if (!queueControls.isResetting(session.id)) throw cancelled
            holdGatewayRecovery(session, model, provider, assistantId)
            holdAutomaticWakes(session, "gateway_terminal_unconfirmed")
        }
    }

    private fun checkInvalidMessages(conversationId: Uuid) {
        val conversation = getConversationFlow(conversationId).value
        var messagesNodes = conversation.messageNodes

        // 移除无效 tool (未执行的 Tool)
        messagesNodes = messagesNodes.mapIndexed { _, node ->
            // Check for Tool type with non-executed tools
            val hasPendingTools = node.currentMessage.getTools().any { !it.isExecuted }

            if (hasPendingTools) {
                // Keep messages that are ready to resume, such as approved/denied/answered tools.
                val hasResumableTool = node.currentMessage.getTools().any {
                    !it.isExecuted && it.approvalState.canResumeToolExecution()
                }
                if (hasResumableTool) {
                    return@mapIndexed node
                }

                // If all tools are executed, it's valid
                val allToolsExecuted = node.currentMessage.getTools().all { it.isExecuted }
                if (allToolsExecuted && node.currentMessage.getTools().isNotEmpty()) {
                    return@mapIndexed node
                }

                // Remove messages that still have unresolved tool approvals.
                return@mapIndexed node.copy(
                    messages = node.messages.filter { it.id != node.currentMessage.id },
                    selectIndex = node.selectIndex - 1
                )
            }
            node
        }

        // 更新index
        messagesNodes = messagesNodes.map { node ->
            if (node.messages.isNotEmpty() && node.selectIndex !in node.messages.indices) {
                node.copy(selectIndex = 0)
            } else {
                node
            }
        }

        // 移除无效消息
        messagesNodes = messagesNodes.filter { it.messages.isNotEmpty() }

        updateConversation(conversationId, conversation.copy(messageNodes = messagesNodes))
    }

    private suspend fun finishInterruptedPendingTools(
        conversationId: Uuid,
        reason: HostToolFailure = HostToolFailure.INTERRUPTED,
        stoppedSession: ConversationSession? = null,
        stoppedAssistantId: Uuid? = null,
        expectedBatch: GatewayToolBatchIdentity? = null,
        expectedModelId: String? = null,
    ): Boolean {
        val session = sessions[conversationId] ?: return false
        return session.withRefSuspend { session.orbisPromptEditMutex.withLock {
        if (stoppedSession != null) check(sessions[conversationId] === stoppedSession && session === stoppedSession &&
            session.state.value.assistantId == stoppedAssistantId && session.getJob() == null &&
            session.submittingMessage == null && !session.manualContextWriteInProgress) {
            "停止时的会话状态已改变，未改写工具结果。请重新检查。"
        }
        val currentConversation = session.state.value
        if (expectedBatch != null && gatewayApprovalBatch(currentConversation,
                checkNotNull(expectedModelId))?.matches(expectedBatch) != true) return@withLock false
        val lastNode = currentConversation.messageNodes.lastOrNull() ?: return@withLock false
        val lastMessage = lastNode.currentMessage
        val updatedMessage = lastMessage.finishInterruptedHostTools(reason)
        if (updatedMessage == lastMessage) {
            return@withLock false
        }

        val updatedConversation = currentConversation.copy(
            messageNodes = currentConversation.messageNodes.dropLast(1) + lastNode.copy(
                messages = lastNode.messages.map { message ->
                    if (message.id == lastMessage.id) updatedMessage else message
                }
            )
        )
        saveConversationLocked(session, updatedConversation)
        reconcilePendingToolInboxEventsForConversation(
            conversationId, updatedConversation.currentMessages, hasActiveJob = false, reason = "interrupted_pending_tool_reconciled",
        )
        true
        } }
    }

    private suspend fun reconcilePendingToolInboxEventsForConversation(
        conversationId: Uuid,
        messages: List<UIMessage>,
        hasActiveJob: Boolean,
        reason: String,
    ) {
        val settled = withContext(Dispatchers.IO) {
            runCatching {
                reconcileStalePendingToolInboxEvents(
                    inbox = orbisEvents.inbox,
                    conversationId = conversationId.toString(),
                    messages = messages,
                    hasActiveJob = hasActiveJob,
                    reason = reason,
                )
            }.getOrDefault(emptyList())
        }
        settled.forEach { notifyTabletopEventSettled(it) }
    }

    // ---- 生成标题 ----

    suspend fun generateTitle(
        conversationId: Uuid,
        conversation: Conversation,
        force: Boolean = false
    ) = withContext(Dispatchers.IO + boundaryHost.requestContext(conversation.assistantId.toString(), conversationId.toString())) {
        // This is a model-generated title, not the separate human title-edit operation.
        if (!derivedModelRequestsAllowed(conversation)) return@withContext
        val shouldGenerate = when {
            force -> true
            conversation.title.isBlank() -> true
            else -> false
        }
        if (!shouldGenerate) return@withContext

        runCatching {
            val publicContent = privateRoomPublicSummaryInput(conversation.currentMessages, maxMessages = 4, maxLength = 500)
            if (publicContent.isBlank()) return@runCatching
            val settings = settingsStore.settingsFlow.first()
            val model = settings.findModelById(settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching

            val providerHandler = providerManager.getProviderByType(provider)
            if (!derivedModelRequestsAllowed(conversation)) return@runCatching
            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(
                    UIMessage.user(
                        prompt = settings.titlePrompt.applyPlaceholders(
                            "locale" to Locale.getDefault().displayName,
                            "content" to publicContent)
                    ),
                ),
                params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel),
            )

            val generatedTitle = result.message.toText().trim()
            if (generatedTitle.isNotEmpty() && conversationRepo.applyGeneratedTitleIfUnchanged(
                    conversation.id, conversation.assistantId, conversation.title, generatedTitle)) {
                if (sessions.containsKey(conversation.id)) {
                    updateConversationState(conversation.id) {
                        it.withGeneratedTitleIfUnchanged(conversation.title, generatedTitle)
                    }
                }
            }
        }.onFailure {
            it.printStackTrace()
            addError(
                error = it,
                conversationId = conversationId,
                title = context.getString(R.string.error_title_generate_title),
                solution = ChatErrorSolution.CheckFastModelSettings,
            )
        }
    }

    // ---- 生成建议 ----

    suspend fun generateSuggestion(
        conversationId: Uuid,
        conversation: Conversation,
    ) = withContext(Dispatchers.IO + boundaryHost.requestContext(conversation.assistantId.toString(), conversationId.toString())) {
        runCatching {
            if (conversation.id != conversationId) return@runCatching
            if (!derivedModelRequestsAllowed(conversation)) return@runCatching
            val publicContent = privateRoomPublicSummaryInput(conversation.currentMessages, maxMessages = 8, maxLength = 500)
            if (publicContent.isBlank()) return@runCatching
            val session = sessions[conversationId] ?: return@runCatching
            val originatingJob = session.getJob()
            fun matchesRequest(current: Conversation): Boolean =
                me.rerere.rikkahub.data.repository.matchesGeneratedSuggestionSnapshot(conversation, current)
            fun matchesSession(): Boolean = sessions[conversationId] === session && session.isInitialized &&
                !session.generationRecoveryBlocked && !session.manualContextWriteInProgress &&
                derivedModelRequestsAllowed(conversation) &&
                session.submittingMessage == null &&
                settingsStore.settingsFlow.value.enableSuggestion
            fun mayPublish(): Boolean = matchesSession() && session.getJob() == null

            val settings = settingsStore.settingsFlow.first()
            if (!settings.enableSuggestion) return@runCatching
            // The originating generation may still be finishing its success callback here.
            // Publication below requires that no generation (old OR new) remains in flight.
            if (!matchesSession() || !matchesRequest(session.state.value)) return@runCatching
            val model = settings.findModelById(settings.fastModelId)
                ?: return@runCatching
            val provider = model.findProvider(settings.providers) ?: return@runCatching

            val providerHandler = providerManager.getProviderByType(provider)
            val result = generateWhileChatSuggestionsEnabled(
                enabled = settingsStore.settingsFlow.map { it.enableSuggestion },
            ) {
                if (!derivedModelRequestsAllowed(conversation)) return@generateWhileChatSuggestionsEnabled null
                providerHandler.generateText(
                    providerSetting = provider,
                    messages = listOf(
                        UIMessage.user(
                            settings.suggestionPrompt.applyPlaceholders(
                                "locale" to Locale.getDefault().displayName,
                                "content" to publicContent),
                        )
                    ),
                    params = backgroundTextGenerationParams(model, settings.fastModelReasoningLevel),
                )
            } ?: return@runCatching
            val suggestions =
                result.message.toText().split("\n").map { it.trim() }
                    .filter { it.isNotBlank() }.take(10)

            // This runs in its own app-scope job, launched by the generation's success callback.
            // An immediately returning provider may beat that generation's completion handler.
            // Wait outside the edit lock; never treat an in-flight successor as the old job.
            originatingJob?.join()
            session.withRefSuspend {
                session.orbisPromptEditMutex.withLock {
                    if (!mayPublish() || !matchesRequest(session.state.value)) return@withLock
                    if (!conversationRepo.applyGeneratedSuggestionsIfUnchanged(conversation, suggestions)) return@withLock
                    // A RAM-only edit or queued generation can arrive during Room IO. Publish
                    // only this field against the still-current snapshot, never a whole window.
                    synchronized(session) {
                        session.state.update { current ->
                            if (mayPublish() && matchesRequest(current)) current.copy(chatSuggestions = suggestions)
                            else current
                        }
                    }
                }
            }
        }.onFailure {
            if (it is CancellationException) throw it
            // Suggestions are optional. Failure must not pause a queue or expose private text.
        }
    }

    // ---- Human-confirmed whole-node batch edits; no generation or queue dispatch ----

    private suspend fun requireMessageBatchReadyLocked(session: ConversationSession) {
        requireWritableHistoryLocked(session, allowPendingApprovals = true)
        val call = OrbisVoiceCallRuntime.get(context).callState.value
        check(call.conversationId != session.id || (!call.isActive && !call.ending)) {
            "请结束当前通话并等记录保存完成，再批量整理消息。"
        }
        // Independent archivers preserve their own immutable source. Do not edit while one is
        // taking that source snapshot; no archive job is cancelled or retried by this action.
        check(voiceArchiveJobs.values.none { !it.isCompleted }) {
            "通话记录正在归档，请等归档结束后再批量整理消息。"
        }
    }

    suspend fun previewMessageBatch(
        conversationId: Uuid,
        nodeIds: Set<Uuid>,
        operation: me.rerere.rikkahub.data.model.OrbisMessageBatchOperation,
    ): me.rerere.rikkahub.data.model.OrbisMessageBatchPreview = withContext(Dispatchers.Main.immediate) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                requireMessageBatchReadyLocked(session)
                val snapshot = session.state.value
                val selected = nodeIds.toSet()
                withContext(Dispatchers.Default) {
                    me.rerere.rikkahub.data.model.prepareOrbisMessageBatch(snapshot, selected, operation)
                }
            }
        }
    }

    suspend fun applyMessageBatch(
        conversationId: Uuid,
        preview: me.rerere.rikkahub.data.model.OrbisMessageBatchPreview,
    ): me.rerere.rikkahub.data.model.OrbisMessageBatchResult = withContext(Dispatchers.Main.immediate) {
        folderMutationMutex.withLock {
            require(preview.conversationId == conversationId) { "预览不属于当前窗口，请重新选择。" }
            val session = getOrCreateSession(conversationId)
            session.withRefSuspend {
                initializeConversation(conversationId, selectAssistant = false)
                session.orbisPromptEditMutex.withLock {
                    requireMessageBatchReadyLocked(session)
                    val current = synchronized(session) {
                        check(session.getJob() == null && session.submittingMessage == null &&
                            !session.manualContextWriteInProgress) { "对话忙碌，请稍后重新选择并确认。" }
                        requireCompactionEpoch(preview.compactionEpoch, session.state.value.compactionEpoch)
                        session.manualContextWriteInProgress = true
                        session.state.value
                    }
                    try {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            val committed = withContext(Dispatchers.IO) {
                                compactionRepository.commitMessageBatch(current, preview)
                            }
                            if (settingsStore.settingsFlow.value.aiGlobalObservation) runCatching {
                                // One committed whole-node delete can contain several
                                // assistant branches; affectedCount is only the node count.
                                me.rerere.rikkahub.data.orbis.observation.ObservationMeter(context).delete(
                                    me.rerere.rikkahub.data.orbis.observation.observedBatchDeletedCount(current, preview))
                            }
                            // Room and FTS are durable before publishing. No generic save path:
                            // it could resume a paused queue, or make stale history visible first.
                            session.state.value = committed.conversation
                            session.isInitialized = true
                            mergeRollbackStore.invalidateIfChanged(committed.conversation)
                            committed.result
                        }
                    } finally {
                        synchronized(session) { session.manualContextWriteInProgress = false }
                    }
                }
            }
        }
    }

    // ---- Explicit human context rescue; no provider call or queue dispatch ----

    suspend fun previewManualContext(
        conversationId: Uuid,
        archiveThroughCount: Int,
        summary: String,
    ): me.rerere.rikkahub.data.model.OrbisManualContextPreview = withContext(Dispatchers.Main.immediate) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                synchronized(session) {
                    check(!session.hasUnfinishedJobs() && session.submittingMessage == null &&
                        !session.manualContextWriteInProgress && session.humanContinuation.value?.job?.value == null) {
                        "请等当前回复结束或停止生成，再预览手动整理。"
                    }
                }
                val snapshot = session.displayedSnapshot()
                withContext(Dispatchers.Default) {
                    me.rerere.rikkahub.data.model.prepareOrbisManualContext(snapshot, archiveThroughCount, summary)
                }
            }
        }
    }

    /** Explicit human-requested summarization is isolated from the interactive generation loop. */
    suspend fun manualSummaryGenerator(conversationId: Uuid): me.rerere.rikkahub.data.ai.compaction.ManualSummaryGenerator {
        val source = getDisplayedConversationFlow(conversationId).value
        check(derivedModelRequestsAllowed(source)) { "当前窗口处于恢复限制，请先完成恢复再生成摘要。" }
        val settings = settingsStore.settingsFlow.first()
        val owner = settings.getAssistantById(source.assistantId) ?: error("当前窗口所属 AI 不存在。")
        val model = settings.findModelById(owner.chatModelId ?: settings.chatModelId) ?: error("请先给当前 AI 选择聊天模型。")
        val provider = model.findProvider(settings.providers) ?: error("当前模型的接口不存在。")
        val access = boundaryHost.requestContext(source.assistantId.toString(), conversationId.toString())
        val handler = providerManager.getProviderByType(provider, access.check)
        return me.rerere.rikkahub.data.ai.compaction.ManualSummaryGenerator(model.id.toString(),
            model.displayName.ifBlank { model.modelId }) { draft, index, outputTokens ->
            withContext(Dispatchers.IO + access) {
                val live = settingsStore.settingsFlow.first()
                check(live.getAssistantById(source.assistantId) == owner &&
                    live.findModelById(model.id) == model && model.findProvider(live.providers) == provider &&
                    derivedModelRequestsAllowed(source)) { "模型或助手设置已变化，已完成摘要保留，请重新核对。" }
                require(draft.conversationId == conversationId.toString() && draft.assistantId == source.assistantId.toString() && draft.modelId == model.id.toString())
                val result = handler.generateText(provider,
                    me.rerere.rikkahub.data.ai.compaction.manualSummaryMessages(draft, index, me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress)),
                    TextGenerationParams(model = model.copy(tools = emptySet(), customBodies = emptyList()),
                        maxTokens = outputTokens, customHeaders = model.customHeaders + owner.customHeaders,
                        reasoningLevel = me.rerere.ai.core.ReasoningLevel.OFF, maxAutomaticContinuations = 0))
                me.rerere.rikkahub.data.ai.compaction.acceptedManualSummary(result)
            }
        }
    }

    suspend fun previewGeneratedManualContext(conversationId: Uuid,
        draft: me.rerere.rikkahub.data.ai.compaction.ManualSummaryDraft): me.rerere.rikkahub.data.model.OrbisManualContextPreview = withContext(Dispatchers.Main.immediate) {
        draft.validate()
        require(draft.complete) { "还有未完成的摘要，原文未改变。" }
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                synchronized(session) {
                    check(!session.hasUnfinishedJobs() && session.submittingMessage == null &&
                        !session.manualContextWriteInProgress && session.humanContinuation.value?.job?.value == null) {
                        "请等当前回复结束或停止生成，再预览分段摘要。"
                    }
                }
                val snapshot = session.displayedSnapshot()
                withContext(Dispatchers.Default) {
                    require(me.rerere.rikkahub.data.model.manualContextFingerprint(snapshot) == draft.sourceFingerprint) {
                        "原窗口已变化；摘要草稿保留，请重新核对。"
                    }
                    me.rerere.rikkahub.data.model.prepareOrbisGeneratedContext(snapshot, draft.archiveThrough, draft.summaries.map { checkNotNull(it) })
                }
            }
        }
    }

    suspend fun applyManualContext(
        conversationId: Uuid,
        preview: me.rerere.rikkahub.data.model.OrbisManualContextPreview,
    ): Uuid = withContext(Dispatchers.Main.immediate) { folderMutationMutex.withLock {
        require(preview.conversationId == conversationId) { "预览不属于当前窗口，请重新预览。" }
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            fun requireReady() = synchronized(session) {
                check(!session.hasUnfinishedJobs() && session.submittingMessage == null &&
                    !session.manualContextWriteInProgress && !queueControls.isResetting(session.id)) {
                    "正在生成或提交消息，本次未整理；请等结束后重新预览。"
                }
            }
            val lane = synchronized(session) {
                requireReady()
                humanContinuationFor(session)
            }
            // compact owns the edit/checkpoint mutexes. Do not hold the edit mutex outside it,
            // or create a separate old-epoch lane while the manual transaction is in flight.
            withContext(Dispatchers.IO) {
                commitManualContinuation(lane, preview, requireReady = {
                    requireReady()
                    check(session.humanContinuation.value === lane) { "当前续聊已变化，请重新预览。" }
                }) { durable ->
                    val result = compactionRepository.commitManual(durable, preview.replacementNodes, preview.metadata,
                        me.rerere.rikkahub.data.model.manualContextFingerprint(durable))
                    result.commit.conversation to result.archiveId
                }
            }
        }
    } }

    // ---- AI-authored, reversible active-context compaction ----

    suspend fun getPairedCompactionEnabled(conversationId: Uuid): Boolean {
        initializeConversation(conversationId, selectAssistant = false)
        return getConversationFlow(conversationId).value.orbisPrompt.pairedCompactionEnabled
    }

    suspend fun setPairedCompactionEnabled(conversationId: Uuid, enabled: Boolean) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                session.writeFence.requireCurrent()
                check(!session.isGenerating && session.humanContinuation.value == null &&
                    !session.manualContextWriteInProgress) { "请等本次回复或整理结束后再设置。" }
                val current = session.state.value
                check(!current.isConsultation) { "请在助手的普通聊天窗口设置分段思考摘要。" }
                persistOrbisPromptEdit(session.state,
                    current.orbisPrompt.copy(pairedCompactionEnabled = enabled), conversationRepo::saveOrbisPrompt)
            }
        }
    }

    private fun createCompactionControl(conversationId: Uuid, thresholdTokens: Int,
        captureLocalMemory: Boolean = true): ConversationCompactionControl {
        val convSnapshot = getConversationFlow(conversationId).value
        val sustainedOpt = settingsStore.settingsFlow.value
            .getAssistantById(convSnapshot.assistantId)
            ?.deepSeekReasoningFilter
            ?.isSustainedOptimizationEnabled == true
        return ConversationCompactionControl(
            thresholdTokens = thresholdTokens,
            pairedSummaryEnabled = convSnapshot.orbisPrompt.pairedCompactionEnabled || sustainedOpt,
            captureLocalMemory = captureLocalMemory,
            enhancedCompactionGuidance = sustainedOpt,
        readMessages = { getConversationFlow(conversationId).value.currentMessages },
        readGameArchives = {
            val c=getConversationFlow(conversationId).value
            me.rerere.rikkahub.data.orbis.tabletop.gameArchiveContextReport(context,c.assistantId.toString(),conversationId.toString(),c.currentMessages,orbisEvents.inbox.state.value,::tabletopWindowExists)
        },
        readHistory = { JsonInstant.encodeToString(getCompactionHistory(conversationId)) },
        commit = { before, replacement ->
            val session = getOrCreateSession(conversationId)
            session.orbisPromptEditMutex.withLock {
                val current = session.state.value
                fun UIMessage.withoutCallOwnership() = copy(orbisVoiceCallId = null, orbisVoiceCallKind = null)
                check(current.currentMessages.map { it.withoutCallOwnership() } == before.map { it.withoutCallOwnership() }) {
                    "活动消息已变化，本次未整理；请基于最新上下文重试。"
                }
                val baseline = conversationRepo.getConversationById(conversationId)
                    ?: error("原对话已不存在，本次未整理。")
                requireCompactionEpoch(current.compactionEpoch, baseline.compactionEpoch)
                val committed = commitCompactionSnapshot(current, baseline, replacement, captureLocalMemory)
                // Never send archived files through ordinary deletion cleanup.
                session.state.value = committed
                session.isInitialized = true
                mergeRollbackStore.invalidateIfChanged(committed)
                AppliedCompaction(committed.currentMessages, committed.compactionEpoch)
            }
        },
        )
    }

    /** Current AI's metadata across its windows. Archive bodies are not exposed by this API. */
    private suspend fun commitCompactionSnapshot(current: Conversation, baseline: Conversation,
        replacement: me.rerere.rikkahub.data.ai.compaction.CompactionReplacement,
        captureLocalMemory: Boolean): Conversation {
        // Original selected messages and alternatives keep their node IDs. Only the new
        // summary creates a node; complete tool outputs are committed in the same page.
        val hostById = current.currentMessages.associateBy { it.id }
        val replacementMessages = replacement.messages.map { message ->
            val host = hostById[message.id]
            if (host != null && !message.isCompactionSummary()) message.copy(
                orbisVoiceCallId = host.orbisVoiceCallId, orbisVoiceCallKind = host.orbisVoiceCallKind) else message
        }
        val finalById = replacementMessages.associateBy { it.id }
        val originalWithReceipt = current.copy(messageNodes = current.messageNodes.map { node ->
            val finalMessage = finalById[node.currentMessage.id]
            if (finalMessage == null) node else node.copy(messages = node.messages.map {
                if (it.id == finalMessage.id) it.copy(parts = finalMessage.parts) else it
            })
        })
        val replacementNodes = replacementMessages.map { message ->
            originalWithReceipt.getMessageNodeByMessageId(message.id)?.let { node ->
                node.copy(messages = node.messages.map { if (it.id == message.id) message else it })
            } ?: message.toMessageNode()
        }
        val committed = compactionRepository.commit(
            expected = originalWithReceipt,
            replacementNodes = replacementNodes,
            metadata = OrbisCompactionMetadata(
                summaryMessageId = replacement.summary.id,
                summaryText = replacement.summary.toText(),
                keepRecent = replacement.keepRecent,
                beforeTokens = replacement.beforeTokens,
                afterTokens = replacement.afterTokens,
                beforeBasis = "previous_provider_usage_when_valid_plus_estimate",
                afterBasis = "estimated_text_and_tools_not_exact_provider_tokens",
                eventId = replacement.eventId,
                createdAtEpochMillis = replacement.createdAtEpochMillis,
                captureLocalMemory = captureLocalMemory && BuildConfig.ORBIS_ENABLED,
                retainOriginals = BuildConfig.ORBIS_ENABLED && settingsStore.settingsFlow.value
                    .getAssistantById(originalWithReceipt.assistantId)?.retainCompactionOriginals == true,
                preserveBranch = BuildConfig.ORBIS_ENABLED && settingsStore.settingsFlow.value
                    .getAssistantById(originalWithReceipt.assistantId)?.preserveCompactionBranch == true,
            ),
            persistedBaseline = baseline,
        )
        return committed.conversation
    }

    /** Current AI's metadata across its windows. Archive bodies are not exposed by this API. */
    suspend fun getCompactionHistory(conversationId: Uuid): List<OrbisCompactionEvent> {
        initializeConversation(conversationId, selectAssistant = false)
        val current = getConversationFlow(conversationId).value
        return compactionRepository.listHistory(current.assistantId)
    }

    suspend fun getLatestCompactionRollback(conversationId: Uuid): Pair<OrbisCompactionEvent?, Long?> {
        initializeConversation(conversationId, selectAssistant = false)
        val session = getOrCreateSession(conversationId)
        return session.orbisPromptEditMutex.withLock {
            val current = session.state.value
            val latest = compactionRepository.latestRollback(conversationId, current.assistantId)
            val projected = if (!session.isGenerating) compactionRepository.projectedRollbackNodes(current) else null
            val overhead = if (projected != null) compactionFixedOverhead(current) else 0
            latest to projected?.let { estimateCompactionTokens(it.map(MessageNode::currentMessage)) + overhead }
        }
    }

    private suspend fun compactionFixedOverhead(conversation: Conversation): Long {
        val settings = settingsStore.settingsFlow.first()
        val assistant = settings.getAssistantById(conversation.assistantId)
        val model = settings.findModelById(assistant?.chatModelId ?: settings.chatModelId)
        val toolText = try {
            if (assistant == null || model == null) "" else
                chatToolFactory.createTools(settings, assistant, model, conversation.workspaceCwd, conversation.id.toString(),
                    updateConversationPrompt = { edit -> updateOrbisPromptFromTool(conversation.id, assistant.id, edit) })
                    .joinToString("\n") { tool ->
                        val schema = runCatching { tool.parameters().toString() }.getOrDefault("")
                        tool.name + tool.description + schema
                    }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            "" // Local rollback is never gated on a remote tool's name, connection or schema health.
        }
        val prompt = assistant?.systemPrompt.orEmpty() + conversation.customSystemPrompt.orEmpty() +
            JsonInstant.encodeToString(conversation.orbisPrompt.copy(
                reasoningExperiment = me.rerere.rikkahub.data.model.OrbisReasoningExperimentState(),
            ))
        return estimateCompactionTextTokens(prompt + toolText)
    }

    suspend fun rollbackLatestCompaction(conversationId: Uuid): Result<Unit> = runCatching {
        initializeConversation(conversationId, selectAssistant = false)
        val session = getOrCreateSession(conversationId)
        session.orbisPromptEditMutex.withLock {
            check(!session.isGenerating && session.getJob() == null) { "请等当前回复结束或停止生成，再撤销整理。" }
            val current = session.state.value
            val settings = settingsStore.settingsFlow.first()
            val assistant = settings.getAssistantById(current.assistantId) ?: error("当前AI已不存在。")
            val overhead = compactionFixedOverhead(current)
            withContext(kotlinx.coroutines.NonCancellable) {
                val result = compactionRepository.rollbackLatest(current, assistant.compactionThresholdTokens,
                    estimateTokens = { nodes -> estimateCompactionTokens(nodes.map(MessageNode::currentMessage)) + overhead })
                session.state.value = result.conversation
                session.isInitialized = true
                mergeRollbackStore.invalidateIfChanged(result.conversation)
            }
        }
    }

    suspend fun deleteCompactionHistory(conversationId: Uuid, eventId: Uuid): Result<Unit> = runCatching {
        initializeConversation(conversationId, selectAssistant = false)
        val session = getOrCreateSession(conversationId)
        session.orbisPromptEditMutex.withLock {
            check(compactionRepository.deleteHistory(session.state.value.assistantId, eventId)) { "记录已删除或不属于当前AI。" }
        }
    }

    suspend fun deleteCompactionHistoryBatch(conversationId: Uuid, eventIds: List<Uuid>): Result<Int> = runCatching {
        if (eventIds.isEmpty()) return@runCatching 0
        initializeConversation(conversationId, selectAssistant = false)
        val session = getOrCreateSession(conversationId)
        session.orbisPromptEditMutex.withLock {
            compactionRepository.deleteCleanableHistories(
                assistantId = session.state.value.assistantId,
                eventIds = eventIds,
                preserveOriginalArchives = true,
            )
        }
    }

    // ---- Legacy compress-model path (not used by compact) ----

    suspend fun compressConversation(
        conversationId: Uuid,
        conversation: Conversation,
        additionalPrompt: String,
        targetTokens: Int,
        keepRecentMessages: Int = 32
    ): Result<Unit> = runCatching {
        // Orbis must not reach the legacy destructive path before reversible archives exist.
        // Keep this guard before settings, model requests, session updates or attachment cleanup.
        requireLegacyCompressionAvailable(BuildConfig.ORBIS_ENABLED)
        val settings = settingsStore.settingsFlow.first()
        val model = settings.findModelById(settings.compressModelId)
            ?: settings.getCurrentChatModel()
            ?: throw IllegalStateException("No model available for compression")
        val provider = model.findProvider(settings.providers)
            ?: throw IllegalStateException("Provider not found")

        val providerHandler = providerManager.getProviderByType(provider,
            boundaryHost.requestContext(conversation.assistantId.toString(), conversationId.toString()).check)

        val maxMessagesPerChunk = 256
        val allMessages = conversation.currentMessages

        // Split messages into those to compress and those to keep
        val messagesToCompress: List<UIMessage>
        val messagesToKeep: List<UIMessage>

        if (keepRecentMessages > 0 && allMessages.size > keepRecentMessages) {
            messagesToCompress = allMessages.dropLast(keepRecentMessages)
            messagesToKeep = allMessages.takeLast(keepRecentMessages)
        } else if (keepRecentMessages > 0) {
            // Not enough messages to compress while keeping recent ones
            throw IllegalStateException(context.getString(R.string.chat_page_compress_not_enough_messages))
        } else {
            messagesToCompress = allMessages
            messagesToKeep = emptyList()
        }

        fun splitMessages(messages: List<UIMessage>): List<List<UIMessage>> {
            if (messages.size <= maxMessagesPerChunk) return listOf(messages)
            val mid = messages.size / 2
            val left = splitMessages(messages.subList(0, mid))
            val right = splitMessages(messages.subList(mid, messages.size))
            return left + right
        }

        suspend fun compressMessages(messages: List<UIMessage>): String {
            val contentToCompress = privateRoomPublicSummaryInput(messages, maxLength = 2000)
            check(contentToCompress.isNotBlank()) { "没有可用于公开摘要的内容，本次未生成或整理。" }
            val prompt = settings.compressPrompt.applyPlaceholders(
                "content" to contentToCompress,
                "target_tokens" to targetTokens.toString(),
                "additional_context" to if (additionalPrompt.isNotBlank()) {
                    "Additional instructions from user: $additionalPrompt"
                } else "",
                "locale" to Locale.getDefault().displayName
            )

            val result = providerHandler.generateText(
                providerSetting = provider,
                messages = listOf(UIMessage.user(prompt)),
                params = backgroundTextGenerationParams(model),
            )

            return result.message.toText().trim().takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Failed to generate compressed summary")
        }

        val compressedSummaries = coroutineScope {
            splitMessages(messagesToCompress)
                .map { chunk -> async { compressMessages(chunk) } }
                .awaitAll()
        }

        // Create new conversation with compressed history as multiple user messages + kept messages
        val newMessageNodes = buildList {
            compressedSummaries.forEach { summary ->
                add(UIMessage.user(summary).toMessageNode())
            }
            addAll(messagesToKeep.map { it.toMessageNode() })
        }
        val newConversation = conversation.copy(
            messageNodes = newMessageNodes,
            chatSuggestions = emptyList(),
        )

        saveConversation(conversationId, newConversation)
    }

    // ---- 对话状态更新 ----

    private fun updateConversation(
        conversationId: Uuid,
        conversation: Conversation,
        restoreCommittedPrompt: Boolean = false,
    ) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        synchronized(session) {
        session.writeFence.requireCurrent()
        if (session.manualContextWriteInProgress) {
            addError(IllegalStateException("正在保存原文存档和整理上下文，本次编辑未应用，请完成后重试。"), conversationId)
            return
        }
        if (!restoreCommittedPrompt && session.isInitialized) {
            requireCompactionEpoch(conversation.compactionEpoch, session.state.value.compactionEpoch)
        }
        val beforeUpdate = session.state.value
        session.state.update { current ->
            if (restoreCommittedPrompt) conversation else me.rerere.rikkahub.data.model.ConversationInjectionSelection.from(current).applyTo(withCommittedVoiceNotePlayed(me.rerere.rikkahub.data.model.withCommittedEventPresentation(
                withCommittedOrbisPrompt(me.rerere.rikkahub.data.model.withCommittedToolRecordEdits(
                    me.rerere.rikkahub.data.model.withCommittedHistoricalReasoningEdits(conversation, current),
                    current,
                ), current), current,
            ), current))
        }
        checkFilesDelete(session.state.value, beforeUpdate)
        mergeRollbackStore.invalidateIfChanged(session.state.value)
        }
    }

    fun updateConversationState(conversationId: Uuid, update: (Conversation) -> Conversation) {
        val current = getConversationFlow(conversationId).value
        updateConversation(conversationId, update(current))
    }

    suspend fun saveConversationInjections(edit: me.rerere.rikkahub.data.model.ConversationInjectionEdit) {
        val session = getOrCreateSession(edit.conversationId)
        session.withRefSuspend {
            initializeConversation(edit.conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                val settings = settingsStore.settingsFlow.value
                check(edit.addedModes.all { id -> settings.modeInjections.any { it.id == id } } &&
                    edit.addedLorebooks.all { id -> settings.lorebooks.any { it.id == id } }) {
                    "扩展已改变，请重新打开面板选择。"
                }
                val selection = conversationRepo.saveInjectionSelection(session.displayedSnapshot(), edit)
                session.state.update { selection.applyTo(it).copy(newConversation = false) }
                session.humanContinuation.value?.acceptInjectionSelection(selection)
                session.isInitialized = true
            }
        }
    }

    /** Read the live session rather than a UI/paging snapshot; preserve all other current fields. */
    suspend fun saveOrbisPrompt(conversationId: Uuid, prompt: OrbisConversationPrompt) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId)
            session.orbisPromptEditMutex.withLock {
                check(!session.isGenerating) { "请等本次回复结束，或停止生成后再保存提示词" }
                persistOrbisPromptEdit(session.state, prompt.copy(
                    reasoningExperiment = session.state.value.orbisPrompt.reasoningExperiment,
                    pairedCompactionEnabled = session.state.value.orbisPrompt.pairedCompactionEnabled,
                ), conversationRepo::saveOrbisPrompt)
            }
        }
    }

    /** A tool edits next-turn settings while this reply continues with its frozen input. */
    internal suspend fun updateOrbisPromptFromTool(
        conversationId: Uuid,
        owner: Uuid,
        edit: (OrbisConversationPrompt) -> OrbisConversationPrompt,
    ): OrbisConversationPrompt {
        val session = getOrCreateSession(conversationId)
        return session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                val current = session.state.value
                check(current.assistantId == owner && !current.isConsultation) { "当前会话不属于此助手" }
                check(settingsStore.settingsFlow.value.getAssistantById(owner)?.localTools?.contains(
                    me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.ConversationSettings) == true) {
                    "当前助手尚未开启会话设置工具"
                }
                val prompt = edit(current.orbisPrompt).copy(reasoningExperiment = current.orbisPrompt.reasoningExperiment,
                    pairedCompactionEnabled = current.orbisPrompt.pairedCompactionEnabled)
                persistOrbisPromptEdit(session.state, prompt, conversationRepo::saveOrbisPrompt)
                session.humanContinuation.value?.acceptPrompt(prompt)
                prompt
            }
        }
    }

    /** A card changes only durable presentation flags, never the conversation/message snapshot. */
    suspend fun saveOrbisEventPresentation(
        conversationId: Uuid,
        edit: me.rerere.rikkahub.data.model.OrbisEventPresentationEdit,
        expectedAssistantId: Uuid? = null,
    ) = withContext(Dispatchers.Main.immediate) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                // Presentation is local history, not delivery. Forks/imported chats retain the
                // original provenance but may have no inbox receipt or a different target ID.
                // The live owner and existing DB row must still match, including exact stored
                // node/message identity, provenance, role and payload. No wake/replay is possible.
                requireWritableHistoryLocked(session)
                val owner = session.state.value.assistantId
                check(expectedAssistantId == null || owner == expectedAssistantId) { "窗口归属已变化，请重新选择" }
                persistOrbisEventPresentation(session.state, owner, edit) {
                    conversationRepo.saveOrbisEventPresentation(conversationId, owner, edit)
                }
            }
        }
    }

    /**
     * 移动会话到文件夹（folderId 为 null 表示移出到未归类）。
     *
     * 与手动归档及删除文件夹串行；已有 session 同时持有提示词编辑锁，
     * 数据库更新与内存发布不可被取消或整对象保存打断。
     */
    suspend fun moveConversationToFolder(conversationId: Uuid, folderId: Uuid?) = folderMutationMutex.withLock {
        require(folderId == null || folderRepository.getFolderById(folderId) != null) { "目标文件夹已不存在，请重新选择。" }
        val session = sessions[conversationId]
        if (session == null) {
            conversationRepo.updateConversationFolderId(conversationId, folderId)
        } else session.withRefSuspend {
            session.orbisPromptEditMutex.withLock {
                withContext(kotlinx.coroutines.NonCancellable) {
                    conversationRepo.updateConversationFolderId(conversationId, folderId)
                    updateConversationState(conversationId) { it.copy(folderId = folderId) }
                }
            }
        }
    }

    /** Same live-session synchronization as folder moves; never saves a paged history snapshot. */
    suspend fun moveConversationToAssistant(conversationId: Uuid, expectedOwner: Uuid, targetOwner: Uuid) =
        withContext(Dispatchers.Main.immediate) {
            folderMutationMutex.withLock {
                withWritableHistory(conversationId) { session ->
                    check(settingsStore.settingsFlow.value.getAssistantById(targetOwner) != null) { "目标助手已不存在，请重新选择。" }
                    val current = session.state.value
                    check(current.assistantId == expectedOwner && !current.isConsultation) { "窗口归属已变化或不支持移动，请重新选择。" }
                    if (targetOwner == expectedOwner) return@withWritableHistory
                    val call = OrbisVoiceCallRuntime.get(context).callState.value
                    check(call.conversationId != conversationId || (!call.isActive && !call.ending)) { "请结束通话并等记录保存后再移动窗口。" }
                    check(voiceArchiveJobs.values.none { !it.isCompleted }) { "通话记录正在保存，请稍后移动窗口。" }
                    synchronized(session) {
                        check(!session.hasUnfinishedJobs() && session.submittingMessage == null &&
                            !session.manualContextWriteInProgress && session.messageQueue.state.value.messages.isEmpty() &&
                            session.automaticWakeQueue.pending.isEmpty() &&
                            current.currentMessages.none { message -> message.getTools().any { !it.isExecuted } }) {
                            "窗口还有回复、待发消息或待处理工具，请处理完成后再移动。"
                        }
                        session.manualContextWriteInProgress = true
                    }
                    try {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            conversationRepo.moveConversationToAssistant(conversationId, expectedOwner, targetOwner)
                            // Publish only after Room commits. No history rewrite, event replay or queue dispatch.
                            session.state.update { it.copy(assistantId = targetOwner, folderId = null) }
                            mergeRollbackStore.invalidateIfChanged(session.state.value)
                        }
                    } finally { synchronized(session) { session.manualContextWriteInProgress = false } }
                }
            }
        }

    fun clearMergeRollback(conversationId: Uuid) {
        mergeRollbackStore.remove(conversationId)
    }

    fun enabledSentinelCountForConversation(assistantId: Uuid, conversationId: Uuid): Int {
        val binding = me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelBinding(
            assistantId = assistantId.toString(),
            conversationId = conversationId.toString(),
        )
        return nativeSentinels.rules.list(binding = binding, enabledOnly = true).size
    }

    /**
     * Merges [secondaryId] chat turns chronologically into [primaryId] under the same assistant.
     * Preserves primary's id, sentinels and all settings; keeps secondary as an archive window;
     * optionally pauses secondary's enabled sentinels and/or saves a history-only backup of primary.
     */
    suspend fun mergeConversations(
        primaryId: Uuid,
        secondaryId: Uuid,
        expectedAssistantId: Uuid,
        stopSecondarySentinels: Boolean,
        backupPrimaryHistoryOnly: Boolean,
        onlyNewBranchMessages: Boolean = false,
    ): Result<me.rerere.rikkahub.data.model.ConversationMergeResult> = runCatching {
        require(primaryId != secondaryId) { "不能将同一个窗口与自己合并。" }
        withContext(Dispatchers.Main.immediate) {
            folderMutationMutex.withLock {
                // Always lock both sessions in canonical UUID order to eliminate deadlock risk.
                val firstId = if (primaryId.toString() <= secondaryId.toString()) primaryId else secondaryId
                val secondId = if (firstId == primaryId) secondaryId else primaryId
                withWritableHistory(firstId) { firstSession ->
                    withWritableHistory(secondId) { secondSession ->
                        val primarySession = if (firstSession.id == primaryId) firstSession else secondSession
                        val secondarySession = if (primarySession === firstSession) secondSession else firstSession

                        val call = OrbisVoiceCallRuntime.get(context).callState.value
                        check(
                            (call.conversationId != primaryId && call.conversationId != secondaryId) ||
                                (!call.isActive && !call.ending)
                        ) { "请先结束通话并等记录保存后再合并窗口。" }
                        check(voiceArchiveJobs.values.none { !it.isCompleted }) {
                            "通话记录正在保存，请稍后再合并窗口。"
                        }

                        val primary = primarySession.state.value
                        val secondary = secondarySession.state.value
                        check(primary.assistantId == expectedAssistantId && secondary.assistantId == expectedAssistantId) {
                            "两个窗口必须属于当前同一助手，请刷新后重试。"
                        }
                        me.rerere.rikkahub.data.model.validateConversationMergeEligibility(primary, secondary)

                        fun requireIdleLocked(s: ConversationSession, c: Conversation, label: String) {
                            check(
                                !s.hasUnfinishedJobs() && s.submittingMessage == null &&
                                    !s.manualContextWriteInProgress &&
                                    s.messageQueue.state.value.messages.isEmpty() &&
                                    s.automaticWakeQueue.pending.isEmpty() &&
                                    c.currentMessages.none { msg -> msg.getTools().any { !it.isExecuted } }
                            ) {
                                "${label}还有回复、待发消息或待处理工具，请处理完成后再合并。"
                            }
                        }

                        synchronized(firstSession) {
                            synchronized(secondSession) {
                                requireIdleLocked(primarySession, primary, "主窗口")
                                requireIdleLocked(secondarySession, secondary, "被合并窗口")
                                primarySession.manualContextWriteInProgress = true
                                secondarySession.manualContextWriteInProgress = true
                            }
                        }

                        try {
                            withContext(kotlinx.coroutines.NonCancellable) {
                                val now = java.time.Instant.now()
                                val plan = me.rerere.rikkahub.data.model.buildMergedConversationNodes(
                                    primary = primary,
                                    secondary = secondary,
                                    now = now,
                                    onlyNewBranchMessages = onlyNewBranchMessages,
                                )
                                val primaryBackup = if (backupPrimaryHistoryOnly) {
                                    me.rerere.rikkahub.data.model.createMergePrimaryBackup(primary, now)
                                } else null

                                val preMergePrimaryNodes = primary.messageNodes
                                val preMergePrimaryUpdateAt = primary.updateAt

                                val committed = withContext(Dispatchers.IO) {
                                    conversationRepo.commitConversationMerge(
                                        primaryExpected = primary,
                                        mergedNodes = plan.mergedNodes,
                                        mergedUpdateAt = plan.mergedUpdateAt,
                                        primaryBackup = primaryBackup,
                                    )
                                }

                                val stoppedRegularRuleIds = mutableListOf<String>()
                                var stoppedTopicReminder = false
                                if (stopSecondarySentinels) {
                                    val binding = me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelBinding(
                                        assistantId = expectedAssistantId.toString(),
                                        conversationId = secondaryId.toString(),
                                    )
                                    val enabledRules = withContext(Dispatchers.IO) {
                                        nativeSentinels.rules.list(binding = binding, enabledOnly = true)
                                    }
                                    val nowMs = System.currentTimeMillis()
                                    for (rule in enabledRules) {
                                        if (rule.topicReminder) {
                                            val start = rule.dailyAtLocal ?: "09:00"
                                            val end = rule.dailyWindowEndLocal ?: "21:00"
                                            val quietStart = rule.quietStartLocal ?: "23:00"
                                            val quietEnd = rule.quietEndLocal ?: "08:00"
                                            runCatching {
                                                withContext(Dispatchers.IO) {
                                                    nativeSentinels.rules.configureTopicReminder(
                                                        binding = binding,
                                                        enabled = false,
                                                        start = start,
                                                        end = end,
                                                        quietStart = quietStart,
                                                        quietEnd = quietEnd,
                                                        changedBy = "human",
                                                        expectedRevision = rule.topicRevision,
                                                        now = nowMs,
                                                    )
                                                }
                                                stoppedTopicReminder = true
                                            }
                                        } else {
                                            runCatching {
                                                nativeSentinels.withRuleEdit(rule.id, binding) {
                                                    nativeSentinels.rules.pause(rule.id, binding, nowMs)
                                                }
                                                stoppedRegularRuleIds += rule.id
                                            }
                                        }
                                    }
                                    if (stoppedRegularRuleIds.isNotEmpty() || stoppedTopicReminder) {
                                        withContext(Dispatchers.IO) { nativeSentinels.reschedule() }
                                    }
                                }

                                val summary = me.rerere.rikkahub.data.orbis.ConversationMergeRollbackSummary(
                                    primaryConversationId = primaryId.toString(),
                                    secondaryConversationId = secondaryId.toString(),
                                    assistantId = expectedAssistantId.toString(),
                                    primaryTitleAtMerge = primary.title.ifBlank { "未命名窗口" },
                                    secondaryTitleAtMerge = secondary.title.ifBlank { "未命名窗口" },
                                    mergedAtEpochMillis = now.toEpochMilli(),
                                    addedNodeCount = plan.addedNodeCount,
                                    primaryEpochAfterMerge = committed.compactionEpoch,
                                    postMergeNodeIds = committed.messageNodes.map { it.id.toString() },
                                    postMergeFingerprint = me.rerere.rikkahub.data.model.compactionNodeFingerprint(committed.messageNodes),
                                    stoppedSentinelRuleIds = stoppedRegularRuleIds,
                                    stoppedTopicReminder = stoppedTopicReminder,
                                    backupConversationId = primaryBackup?.id?.toString(),
                                )
                                withContext(Dispatchers.IO) {
                                    mergeRollbackStore.put(
                                        me.rerere.rikkahub.data.orbis.ConversationMergeRollbackRecord(
                                            summary = summary,
                                            preMergePrimaryNodes = preMergePrimaryNodes,
                                            preMergePrimaryUpdateAtEpochMillis = preMergePrimaryUpdateAt.toEpochMilli(),
                                        )
                                    )
                                }

                                primarySession.state.value = committed
                                primarySession.isInitialized = true

                                me.rerere.rikkahub.data.model.ConversationMergeResult(
                                    primaryConversation = committed,
                                    secondaryConversationId = secondaryId,
                                    addedNodeCount = plan.addedNodeCount,
                                    insertedBeforePrimarySummaryCount = plan.insertedBeforePrimarySummaryCount,
                                    insertedAfterPrimarySummaryCount = plan.insertedAfterPrimarySummaryCount,
                                    stoppedSentinelCount = stoppedRegularRuleIds.size + if (stoppedTopicReminder) 1 else 0,
                                    backupConversationId = primaryBackup?.id,
                                    backupConversationTitle = primaryBackup?.title,
                                    rollbackAvailable = true,
                                    skippedSharedPrefixCount = plan.skippedSharedPrefixCount,
                                )
                            }
                        } finally {
                            synchronized(firstSession) {
                                synchronized(secondSession) {
                                    primarySession.manualContextWriteInProgress = false
                                    secondarySession.manualContextWriteInProgress = false
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Rolls back the last merge on [primaryId] if and only if no new dialogue or edit has occurred since.
     */
    suspend fun undoConversationMerge(primaryId: Uuid): Result<me.rerere.rikkahub.data.model.ConversationMergeUndoResult> = runCatching {
        withContext(Dispatchers.Main.immediate) {
            folderMutationMutex.withLock {
                withWritableHistory(primaryId) { session ->
                    val call = OrbisVoiceCallRuntime.get(context).callState.value
                    check(call.conversationId != primaryId || (!call.isActive && !call.ending)) {
                        "请先结束通话并等记录保存后再撤回合并。"
                    }
                    check(voiceArchiveJobs.values.none { !it.isCompleted }) {
                        "通话记录正在保存，请稍后再撤回合并。"
                    }
                    val current = session.state.value
                    synchronized(session) {
                        check(
                            !session.hasUnfinishedJobs() && session.submittingMessage == null &&
                                !session.manualContextWriteInProgress &&
                                session.messageQueue.state.value.messages.isEmpty() &&
                                session.automaticWakeQueue.pending.isEmpty() &&
                                current.currentMessages.none { msg -> msg.getTools().any { !it.isExecuted } }
                        ) {
                            "窗口还有回复、待发消息或待处理工具，请处理完成后再撤回。"
                        }
                        session.manualContextWriteInProgress = true
                    }
                    try {
                        withContext(kotlinx.coroutines.NonCancellable) {
                            val record = withContext(Dispatchers.IO) {
                                mergeRollbackStore.getEligibleOrPrune(current)
                            } ?: error("主窗在合并后已有新对话或变更，无法撤回本次合并。")

                            val restored = withContext(Dispatchers.IO) {
                                conversationRepo.rollbackConversationMerge(
                                    primaryExpected = current,
                                    restoredNodes = record.preMergePrimaryNodes,
                                    restoredUpdateAt = java.time.Instant.ofEpochMilli(record.preMergePrimaryUpdateAtEpochMillis),
                                )
                            }

                            var resumedCount = 0
                            val binding = me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelBinding(
                                assistantId = record.summary.assistantId,
                                conversationId = record.summary.secondaryConversationId,
                            )
                            val nowMs = System.currentTimeMillis()
                            for (ruleId in record.summary.stoppedSentinelRuleIds) {
                                runCatching {
                                    nativeSentinels.withRuleEdit(ruleId, binding) {
                                        nativeSentinels.rules.resume(ruleId, binding, nowMs)
                                    }
                                    resumedCount++
                                }
                            }
                            if (record.summary.stoppedTopicReminder) {
                                runCatching {
                                    withContext(Dispatchers.IO) {
                                        val topicId = me.rerere.rikkahub.data.orbis.sentinel.topicReminderId(record.summary.assistantId)
                                        val topicRule = nativeSentinels.rules.get(topicId)
                                        if (topicRule != null && topicRule.topicReminder && topicRule.binding == binding && !topicRule.enabled) {
                                            nativeSentinels.rules.configureTopicReminder(
                                                binding = binding,
                                                enabled = true,
                                                start = topicRule.dailyAtLocal ?: "09:00",
                                                end = topicRule.dailyWindowEndLocal ?: "21:00",
                                                quietStart = topicRule.quietStartLocal ?: "23:00",
                                                quietEnd = topicRule.quietEndLocal ?: "08:00",
                                                changedBy = "human",
                                                expectedRevision = topicRule.topicRevision,
                                                now = nowMs,
                                            )
                                            resumedCount++
                                        }
                                    }
                                }
                            }
                            if (resumedCount > 0) {
                                withContext(Dispatchers.IO) { nativeSentinels.reschedule() }
                            }

                            withContext(Dispatchers.IO) { mergeRollbackStore.remove(primaryId) }
                            session.state.value = restored
                            session.isInitialized = true

                            me.rerere.rikkahub.data.model.ConversationMergeUndoResult(
                                restoredConversation = restored,
                                restoredSentinelCount = resumedCount,
                                secondaryTitle = record.summary.secondaryTitleAtMerge,
                            )
                        }
                    } finally {
                        synchronized(session) { session.manualContextWriteInProgress = false }
                    }
                }
            }
        }
    }

    /** Same live-session synchronization as folder moves; never saves a paged history snapshot. */
    suspend fun renameConversation(conversationId: Uuid, value: String): Boolean {
        val title = me.rerere.rikkahub.data.model.normalizeConversationTitle(value)
        val session = sessions[conversationId]
        if (session == null) return conversationRepo.renameConversation(conversationId, title)
        return session.withRefSuspend {
            session.orbisPromptEditMutex.withLock {
                withContext(kotlinx.coroutines.NonCancellable) {
                    val updated = conversationRepo.renameConversation(conversationId, title)
                    if (updated) updateConversationState(conversationId) { it.withManualTitle(title) }
                    updated
                }
            }
        }
    }

    /**
     * 文件夹内是否存在正在生成回复的会话。
     * 仅活跃 session 可能在生成；内存态 folderId 为权威（移动会先同步内存态）。
     */
    fun hasGeneratingConversationInFolder(folderId: Uuid): Boolean {
        return sessions.values.any { it.isGenerating && it.state.value.folderId == folderId }
    }

    /**
     * 删除文件夹（folder_id 归属会被清空，会话本身保留）。
     *
     * 与移动及手动归档串行；锁定已有关联会话后清库并发布到内存。
     * 等待期间新加载的会话也会清除归属，且不能同时提交手动归档。
     */
    suspend fun deleteFolder(folderId: Uuid) = folderMutationMutex.withLock {
        val affected = sessions.values.filter { it.state.value.folderId == folderId }.sortedBy { it.id.toString() }
        val locked = mutableListOf<ConversationSession>()
        try {
            for (session in affected) {
                session.orbisPromptEditMutex.lock()
                locked.add(session)
            }
            withContext(kotlinx.coroutines.NonCancellable) {
                folderRepository.deleteFolder(folderId)
                // The SQL clear includes a manual archive created while we waited for its source.
                sessions.values.filter { it.state.value.folderId == folderId }
                    .forEach { updateConversationState(it.id) { c -> c.copy(folderId = null) } }
            }
        } finally { locked.asReversed().forEach { it.orbisPromptEditMutex.unlock() } }
    }

    private fun checkFilesDelete(newConversation: Conversation, oldConversation: Conversation) {
        if (newConversation.messageNodes === oldConversation.messageNodes) return
        // Streaming updates normally share every old node except the tail. Inspect only changed
        // nodes for potential removals; scan global references only when a local file could vanish.
        val newNodesById by lazy { newConversation.messageNodes.associateBy { it.id } }
        val changedOld = oldConversation.messageNodes.filterIndexed { index, old ->
            val aligned = newConversation.messageNodes.getOrNull(index)
            val replacement = if (aligned?.id == old.id) aligned else newNodesById[old.id]
            replacement !== old
        }
        val oldFiles = oldConversation.copy(messageNodes = changedOld).files
        if (oldFiles.isEmpty()) return
        val session = sessions[newConversation.id]
        val queuedFiles = (session?.messageQueue?.state?.value?.messages.orEmpty() +
                session?.automaticWakeQueue?.pending.orEmpty() +
                listOfNotNull(session?.submittingMessage))
            .flatMap { it.parts }.localFileUrls().map { it.toUri() }
        val newFiles = newConversation.files + queuedFiles + session?.humanContinuation?.value?.state?.value?.files.orEmpty()
        val deletedFiles = oldFiles.filter { file ->
            newFiles.none { it == file }
        }
        if (deletedFiles.isNotEmpty()) {
            appScope.launch(Dispatchers.IO) {
                val unreferenced = deletedFiles.filterNot { file ->
                    conversationRepo.hasExternalFileReference(file.toString(), newConversation.id) ||
                        sessions.values.any { file in it.humanContinuation.value?.state?.value?.files.orEmpty() }
                }
                if (unreferenced.isNotEmpty()) filesManager.deleteChatFiles(unreferenced)
            }
        }
    }

    suspend fun saveConversation(conversationId: Uuid, conversation: Conversation) {
        if (conversation.id != conversationId) return
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            session.orbisPromptEditMutex.withLock {
                saveConversationLocked(session, conversation)
            }
        }

        // Re-check only after the history transaction and session publication have completed.
        dispatchNextQueuedMessage(conversationId)
    }

    /** Caller holds this session's edit mutex. Does not dispatch or reacquire the mutex. */
    private suspend fun saveConversationLocked(session: ConversationSession, conversation: Conversation) {
        session.writeFence.requireCurrent()
        check(session.humanContinuation.value == null) { "旧轮记录仍保留；独立续聊的保存由新通道处理。" }
        val conversationId = session.id
        require(conversation.id == conversationId)
        if (session.isInitialized) requireCompactionEpoch(conversation.compactionEpoch, session.state.value.compactionEpoch)
        val exists = conversationRepo.existsConversationById(conversation.id)
        requireWholeConversationSaveReady(exists, session.isInitialized)
        if (!exists && conversation.title.isBlank() && conversation.messageNodes.isEmpty()) {
            return // 新会话且为空时不保存
        }
        // New forks/import-style sessions seed their inherited prompt. All subsequent
        // whole-state saves preserve the newest committed prompt, never a stale snapshot.
        val committed = if (session.isInitialized) session.state.value else conversation
        check(conversation.assistantId == committed.assistantId) { "窗口归属已变化，请刷新后重试；原记录保留。" }
        val updatedConversation = withCommittedVoiceNotePlayed(me.rerere.rikkahub.data.model.withCommittedEventPresentation(
            withCommittedOrbisPrompt(me.rerere.rikkahub.data.model.withCommittedToolRecordEdits(
                me.rerere.rikkahub.data.model.withCommittedHistoricalReasoningEdits(conversation, committed),
                committed,
            ), committed), committed,
        ), committed)
        val eventOwner = conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.orbisEvent?.recordId
            ?.let { orbisEvents.inbox.get(it) }?.takeIf { it.conversationId == conversationId.toString() }
            ?.let { Uuid.parse(it.assistantId) }?.takeIf { it == conversation.assistantId }
        // A rejected whole-history write must not become the next input's RAM baseline or
        // delete attachments. Preserve the same committed injection selection without publishing.
        val snapshot = if (!session.isInitialized) updatedConversation else
            me.rerere.rikkahub.data.model.ConversationInjectionSelection.from(committed).applyTo(updatedConversation)
        commitConversationBeforePublish(commit = {
            if (!exists) conversationRepo.insertConversation(snapshot)
            else conversationRepo.updateConversation(snapshot, requireExistingOwner = eventOwner ?: snapshot.assistantId)
        }, publish = {
            // A fresh human lane can take over during Room IO. Its immutable input handoff
            // already owns this candidate; a late old writer must never replace its page.
            updateConversation(conversationId, snapshot, restoreCommittedPrompt = !session.isInitialized)
            session.isInitialized = true
        }, mayPublish = { session.writeFence.isCurrent() && session.humanContinuation.value == null })
    }

    // ---- 翻译消息 ----

    /** Already-generated text is one ordinary assistant node. No generation/completion hook,
     * title, suggestion, body event, tool conversion or old queue dispatch is involved. */
    suspend fun appendExternalAssistantMessage(
        conversationId: Uuid,
        requestId: String?,
        text: String,
        source: String = "external",
        callerIdentity: String = "web-access",
    ): ExternalAssistantAppendResult = withContext(Dispatchers.Main.immediate) {
        val request = ExternalAssistantAppendRequest(callerIdentity, conversationId, source,
            requestId ?: Uuid.random().toString(), text)
        withContext(Dispatchers.IO) { conversationRepo.externalAssistantReceipt(request) }
            ?.let { return@withContext it }
        if (withContext(Dispatchers.IO) { conversationRepo.getConversationById(conversationId) } == null)
            throw ExternalAssistantAppendException("external_assistant_conversation_missing")
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                // A parallel first writer may have committed while we waited for this lock.
                withContext(Dispatchers.IO) { conversationRepo.externalAssistantReceipt(request) }
                    ?.let { return@withLock it }
                synchronized(session) {
                    if (session.hasUnfinishedJobs() || session.submittingMessage != null || session.manualContextWriteInProgress ||
                        session.humanContinuation.value?.communityIdleAndSaved() == false ||
                        (session.humanContinuation.value == null && session.generationRecoveryBlocked) ||
                        session.gatewayRecoveryBlocked ||
                        gatewayStopInFlight.contains(session.id) || queueControls.isResetting(session.id) ||
                        session.state.value.currentMessages.any { message -> message.getTools().any { !it.isExecuted } })
                        throw ExternalAssistantAppendException("external_assistant_history_busy")
                    session.externalAssistantAppendInProgress = true
                    session.manualContextWriteInProgress = true
                }
                try {
                    // Reserve before journal/idle-lane admission also suspends. Ordinary
                    // generation waits on this mutex; fresh-human takeovers retain their draft.
                    try { requireWritableHistoryLocked(session, reservedExternalAppend = true) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: IllegalStateException) {
                        throw ExternalAssistantAppendException("external_assistant_history_busy")
                    }
                    val expected = synchronized(session) {
                        if (session.hasUnfinishedJobs() || session.submittingMessage != null ||
                            session.humanContinuation.value != null || session.generationRecoveryBlocked)
                            throw ExternalAssistantAppendException("external_assistant_history_busy")
                        session.state.value
                    }
                    // Cancellation after SQLite commit must not skip publication. If HTTP loses
                    // its response, retrying the same key reads the committed durable receipt.
                    withContext(kotlinx.coroutines.NonCancellable) {
                        val committed = withContext(Dispatchers.IO) { conversationRepo.appendExternalAssistant(expected, request) }
                        committed.conversation?.let {
                            session.state.value = it
                            session.isInitialized = true
                            mergeRollbackStore.invalidateIfChanged(it)
                        }
                        committed.result
                    }
                } finally {
                    synchronized(session) {
                        session.manualContextWriteInProgress = false
                        session.externalAssistantAppendInProgress = false
                    }
                }
            }
        }
    }

    /** History changes cannot invalidate the protected prefix of an in-flight or retained journal. */
    private suspend fun <T> withWritableHistory(
        conversationId: Uuid,
        block: suspend (ConversationSession) -> T,
    ): T = withContext(Dispatchers.Main.immediate) {
        val session = getOrCreateSession(conversationId)
        session.withRefSuspend {
            initializeConversation(conversationId, selectAssistant = false)
            session.orbisPromptEditMutex.withLock {
                requireWritableHistoryLocked(session)
                block(session)
            }
        }
    }

    /** Caller retains the edit mutex through the following write; new jobs wait for that mutex. */
    private suspend fun requireWritableHistoryLocked(session: ConversationSession, allowPendingApprovals: Boolean = false,
        reservedExternalAppend: Boolean = false,
    ) {
        fun otherManualWrite() = session.manualContextWriteInProgress &&
            !(reservedExternalAppend && session.externalAssistantAppendInProgress)
        session.humanContinuation.value?.let { lane ->
            val expected = lane.state.value
            fun quiet() = session.submittingMessage == null &&
                !otherManualWrite() && !queueControls.isResetting(session.id)
            check(quiet()) { "旧轮仍在收尾，请稍后整理历史；新消息仍可发送。" }
            val stored = withContext(Dispatchers.IO) {
                // Serialize the visible state first. A stale database version is not an
                // admission failure: old producers have permanently lost write ownership.
                val saved = conversationRepo.commitLiveConversation(expected)
                retireGenerationAfterContinuation(session, saved)
                check(!generationJournal.hasCheckpoint(session.id)) {
                    "旧轮恢复记录尚未核对，原历史仍保留；新消息仍可发送。"
                }
                humanContinuationJournal.retireLive(lane.checkpointId, saved)
                saved
            }
            synchronized(session) {
                check(session.humanContinuation.value === lane && quiet() &&
                    lane.retireForHistoryEdit(expected, allowPendingApprovals)) {
                    "续聊仍有生成、工具或保存任务，请结束后再整理历史。"
                }
                session.humanContinuation.value = null
                // Only the local lane flag is released. Remote holds, old queue entries and
                // automatic-wake restrictions remain intact, with no automatic dispatch.
                session.generationRecoveryBlocked = false
            }
        }
        fun busy() = synchronized(session) {
            session.getJob()?.isActive == true || session.submittingMessage != null || otherManualWrite()
        }
        requireHistoryMutationReady(busy(), session.generationRecoveryBlocked) {
            withContext(Dispatchers.IO) { generationJournal.hasCheckpoint(session.id) }
        }
        // A generation may be registered while checking disk. It must win before any RAM edit.
        requireHistoryMutationReady(busy(), session.generationRecoveryBlocked) { false }
    }

    fun translateMessage(
        conversationId: Uuid,
        message: UIMessage,
        targetLanguage: Locale
    ) {
        appScope.launch(Dispatchers.IO) {
            var publishedTranslation = message.translation
            var translationStarted = false
            try {
                val settings = settingsStore.settingsFlow.first()

                val messageText = message.parts.filterIsInstance<UIMessagePart.Text>()
                    .joinToString("\n\n") { it.text }
                    .trim()

                if (messageText.isBlank()) return@launch

                // Set loading state for translation
                val loadingText = context.getString(R.string.translating)
                updateTranslationField(conversationId, message, publishedTranslation, loadingText)
                publishedTranslation = loadingText
                translationStarted = true

                translationHandler.translateText(
                    settings = settings,
                    sourceText = messageText,
                    targetLanguage = targetLanguage
                ).flowOn(boundaryHost.requestContext(getOrCreateSession(conversationId).state.value.assistantId.toString(), conversationId.toString())).collect { translatedText ->
                    // The suspending collector can guard each update; the provider callback cannot.
                    updateTranslationField(conversationId, message, publishedTranslation, translatedText)
                    publishedTranslation = translatedText
                }

                updateTranslationField(conversationId, message, publishedTranslation, publishedTranslation, persist = true)
                dispatchNextQueuedMessage(conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                // Never clear an unrelated translation or mutate history after generation started.
                if (translationStarted) runCatching {
                    updateTranslationField(conversationId, message, publishedTranslation, message.translation, persist = true)
                }.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                addError(e, conversationId, title = context.getString(R.string.error_title_translate_message))
            }
        }
    }

    private suspend fun updateTranslationField(
        conversationId: Uuid,
        expected: UIMessage,
        expectedTranslation: String?,
        translationText: String?,
        persist: Boolean = false,
    ) = withWritableHistory(conversationId) { session ->
        val current = session.state.value
        val updated = current.withTranslationIfUnchanged(expected, expectedTranslation, translationText)
        if (persist) saveConversationLocked(session, updated) else updateConversation(conversationId, updated)
    }

    // ---- 消息操作 ----

    suspend fun editMessage(
        conversationId: Uuid,
        messageId: Uuid,
        parts: List<UIMessagePart>
    ) {
        if (parts.isEmptyInputMessage()) return

        val edited = withWritableHistory(conversationId) { session ->
            val settings = settingsStore.settingsFlow.first()
            val ownerId = session.state.value.assistantId
            val assistant = settings.getAssistantById(ownerId)
                ?: settings.getCurrentAssistant()
            val processedParts = preprocessUserInputParts(parts, assistant)
            requireWritableHistoryLocked(session)
            val currentConversation = session.state.value
            check(currentConversation.assistantId == ownerId) { "当前 AI 已变化，请重新编辑消息。" }
            var edited = false

            val updatedNodes = currentConversation.messageNodes.map { node ->
                if (!node.messages.any { it.id == messageId }) {
                    return@map node
                }
                edited = true

                node.copy(
                    messages = node.messages + UIMessage(
                        role = node.role,
                        parts = processedParts,
                        orbisQuote = node.messages.first { it.id == messageId }.orbisQuote,
                        orbisUserMessageTime = node.messages.first { it.id == messageId }.orbisUserMessageTime,
                        orbisExternalAssistant = node.messages.first { it.id == messageId }.orbisExternalAssistant,
                    ),
                    selectIndex = node.messages.size
                )
            }
            if (edited) saveConversationLocked(session, currentConversation.copy(messageNodes = updatedNodes))
            edited
        }
        if (edited) dispatchNextQueuedMessage(conversationId)
    }

    suspend fun forkConversationAtMessage(
        conversationId: Uuid,
        messageId: Uuid
    ): Conversation {
        val session = getOrCreateSession(conversationId)
        val (currentConversation, prefix) = synchronized(session) {
            forkDisplayedPrefix(session.state.value, session.humanContinuation.value?.state?.value, messageId)
        }

        val copiedNodes = prefix
            .map { node ->
                node.copy(
                    id = Uuid.random(),
                    messages = node.messages.map { message ->
                        message.copy(
                            parts = message.parts.map { part ->
                                part.copyWithForkedFileUrl()
                            },
                            deletedToolRecords = message.deletedToolRecords.map { record ->
                                record.copy(tool = record.tool.copyWithForkedFileUrl() as UIMessagePart.Tool)
                            },
                        ).reanchorDeletedToolRecords()
                    }
                )
            }

        val forkConversation = createForkConversation(currentConversation, copiedNodes)

        saveConversation(forkConversation.id, forkConversation)
        return forkConversation
    }

    suspend fun selectMessageNode(
        conversationId: Uuid,
        nodeId: Uuid,
        selectIndex: Int
    ) {
        val active = getOrCreateSession(conversationId)
        synchronized(active) {
            if (needsHumanContinuation(active)) {
                humanContinuationFor(active).selectBranch(nodeId, selectIndex)
                return
            }
        }
        val changed = withWritableHistory(conversationId) { session ->
            val currentConversation = session.state.value
            val targetNode = currentConversation.messageNodes.firstOrNull { it.id == nodeId }
                ?: throw NotFoundException("Message node not found")

            if (selectIndex !in targetNode.messages.indices) {
                throw BadRequestException("Invalid selectIndex")
            }
            if (targetNode.selectIndex == selectIndex) return@withWritableHistory false

            val updatedNodes = currentConversation.messageNodes.map { node ->
                if (node.id == nodeId) node.copy(selectIndex = selectIndex) else node
            }
            saveConversationLocked(session, currentConversation.copy(messageNodes = updatedNodes))
            true
        }
        if (changed) dispatchNextQueuedMessage(conversationId)
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        messageId: Uuid,
        failIfMissing: Boolean = true,
    ) {
        var deletedOwnerId: String? = null
        val changed = withWritableHistory(conversationId) { session ->
            val currentConversation = session.state.value
            val updatedConversation = buildConversationAfterMessageDelete(currentConversation, messageId)
            if (updatedConversation == null) {
                if (failIfMissing) throw NotFoundException("Message not found")
                return@withWritableHistory false
            }
            saveConversationLocked(session, updatedConversation)
            deletedOwnerId = currentConversation.assistantId.toString()
            if (settingsStore.settingsFlow.value.aiGlobalObservation && !currentConversation.isConsultation &&
                currentConversation.messageNodes.flatMap { it.messages }.any {
                    it.id == messageId && it.role in setOf(MessageRole.USER, MessageRole.ASSISTANT)
                }) runCatching { me.rerere.rikkahub.data.orbis.observation.ObservationMeter(context).delete(1) }
            true
        }
        if (changed) {
            deletedOwnerId?.let { owner ->
                withContext(Dispatchers.IO) {
                    runCatching {
                        me.rerere.rikkahub.data.orbis.theme.pruneOrphanedBubbleNotes(
                            context = context,
                            assistantId = owner,
                            candidateMessageIds = listOf(messageId.toString()),
                            isStillReferenced = { msgId -> conversationRepo.hasMessageIdReference(msgId) },
                        )
                    }
                }
            }
            dispatchNextQueuedMessage(conversationId)
        }
    }

    suspend fun recallHumanMessage(conversationId: Uuid, messageId: Uuid) {
        withContext(Dispatchers.Main.immediate) {
            initializeConversation(conversationId, selectAssistant = false)
            val session = getOrCreateSession(conversationId)
            session.orbisPromptEditMutex.withLock {
                check(!session.manualContextWriteInProgress) { "正在整理上下文，请稍后撤回。" }
                val lane = session.humanContinuation.value
                val current = lane?.state?.value ?: session.state.value
                conversationRepo.saveMessageRecall(current, messageId, MessageRole.USER)
                if (lane != null) lane.acceptRecall(messageId, MessageRole.USER)
                else updateConversation(conversationId, current.withMessageRecall(messageId, MessageRole.USER))
            }
        }
    }

    private suspend fun recallAiMessage(conversationId: Uuid, assistantId: Uuid, messageId: Uuid): Boolean =
        withContext(Dispatchers.Main.immediate) {
            val session = getOrCreateSession(conversationId)
            session.orbisPromptEditMutex.withLock {
                val lane = session.humanContinuation.value
                val current = lane?.state?.value ?: session.state.value
                check(current.assistantId == assistantId && !current.isConsultation)
                check(settingsStore.settingsFlow.value.getAssistantById(assistantId)?.localTools?.contains(
                    me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.MessageRecall) == true)
                check(current.recallableAiReplies().any { it.id == messageId })
                conversationRepo.saveMessageRecall(current, messageId, MessageRole.ASSISTANT)
                if (lane != null) lane.acceptRecall(messageId, MessageRole.ASSISTANT)
                else updateConversation(conversationId, current.withMessageRecall(messageId, MessageRole.ASSISTANT))
                true
            }
        }

    private suspend fun editHistoricalReasoningFromTool(
        callerConversationId: Uuid,
        targetConversationId: Uuid,
        assistantId: Uuid,
        messageId: Uuid,
        transform: (UIMessage) -> UIMessage,
    ): UIMessage = withContext(Dispatchers.Main.immediate) {
        val targetSession = sessions[targetConversationId]
        if (targetConversationId != callerConversationId && targetSession != null) {
            if (targetSession.isGenerating || targetSession.getJob() != null || targetSession.manualContextWriteInProgress) {
                throw me.rerere.rikkahub.data.ai.tools.HistoricalReasoningToolRejected(
                    "target_conversation_busy",
                    "目标对话正在生成回复中，请稍候完成后再修改该窗口的思考链。",
                )
            }
        }
        val activeLane = targetSession?.humanContinuation?.value
        val activeMessages = activeLane?.state?.value?.currentMessages
            ?: targetSession?.state?.value?.currentMessages
        if (targetConversationId == callerConversationId && activeMessages != null) {
            val lastAssistant = activeMessages.lastOrNull { it.role == MessageRole.ASSISTANT }
            if (lastAssistant?.id == messageId && lastAssistant.finishedAt == null) {
                throw me.rerere.rikkahub.data.ai.tools.HistoricalReasoningToolRejected(
                    "active_or_unfinished_message",
                    "不能修改正在进行的当前回复思考链。",
                )
            }
        }
        val mutex = targetSession?.orbisPromptEditMutex
        suspend fun commit(): UIMessage {
            val updated = withContext(Dispatchers.IO) {
                conversationRepo.saveHistoricalReasoningEdit(
                    conversationId = targetConversationId,
                    expectedOwner = assistantId,
                    messageId = messageId,
                    transform = transform,
                )
            }
            val laneNow = targetSession?.humanContinuation?.value
            if (laneNow != null) {
                laneNow.acceptHistoricalMessagePatch(messageId, updated)
            } else if (targetSession != null) {
                val cur = targetSession.state.value
                var patched = false
                val nextNodes = cur.messageNodes.map { node ->
                    if (node.messages.none { it.id == messageId }) node
                    else {
                        patched = true
                        node.copy(messages = node.messages.map { existing ->
                            if (existing.id != messageId) existing
                            else me.rerere.rikkahub.data.model.preserveHistoricalReasoningEdits(existing, updated)
                        })
                    }
                }
                if (patched && targetSession.writeFence.isCurrent()) {
                    updateConversation(targetConversationId, cur.copy(messageNodes = nextNodes))
                }
            }
            return updated
        }
        if (mutex != null) mutex.withLock { commit() } else commit()
    }

    /** Preview which historical reasoning parts would be optimized by the current AI. */
    suspend fun previewReasoningOptimization(
        conversationId: Uuid,
        scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
        includeAllHistory: Boolean = false,
        recentCount: Int = me.rerere.rikkahub.data.ai.reasoning.ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT,
        specificMessageIds: Collection<Uuid> = emptyList(),
        targetModelFilter: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS,
    ): me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizePlan {
        val conv = sessions[conversationId]?.state?.value
            ?: withContext(Dispatchers.IO) { conversationRepo.getConversationById(conversationId) }
            ?: error("找不到当前对话。")
        val settings = settingsStore.settingsFlow.value
        val (_, model) = reasoningOptimizationRunner.resolveModelAndAssistant(settings, conv)
        val modelIdMap = settings.providers.flatMap { it.models }.associate { it.id to it.modelId }
        val effectiveScope = if (
            scope == me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT &&
            includeAllHistory
        ) {
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_ALL
        } else {
            scope
        }
        val excludedArchived = if (
            effectiveScope == me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES
        ) {
            emptySet()
        } else {
            withContext(Dispatchers.IO) {
                reasoningOptimizationRunner.resolveArchivedExcludedMessageIds(conv)
            }
        }
        return me.rerere.rikkahub.data.ai.reasoning.planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = model.modelId,
            modelIdLookup = modelIdMap::get,
            scope = effectiveScope,
            recentCount = recentCount,
            specificMessageIds = specificMessageIds,
            targetModelFilter = targetModelFilter,
            excludedMessageIds = excludedArchived,
        )
    }

    /** Start a background sovereign shadow reasoning polish for [conversationId]. */
    fun startReasoningOptimization(
        conversationId: Uuid,
        scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
        includeAllHistory: Boolean = false,
        recentCount: Int = me.rerere.rikkahub.data.ai.reasoning.ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT,
        specificMessageIds: List<Uuid> = emptyList(),
        targetModelFilter: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter.ALL_MODELS,
        contextMode: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT,
    ): Result<Unit> = launchReasoningOptimizationInternal(
        conversationId = conversationId,
        scope = scope,
        includeAllHistory = includeAllHistory,
        recentCount = recentCount,
        specificMessageIds = specificMessageIds,
        targetModelFilter = targetModelFilter,
        contextMode = contextMode,
        resumingCheckpoint = null,
        priorBatchToMerge = null,
    )

    /** Resumes an interrupted reasoning optimization run strictly within its original scope, part allowlist & revisions. */
    fun resumeReasoningOptimization(conversationId: Uuid): Result<Unit> {
        val currentState = reasoningOptimizationStates.value[conversationId]
        val rawCheckpoint = currentState?.resumeCheckpoint
            ?.takeIf { it.remainingCount > 0 }
            ?: return Result.failure(IllegalStateException("当前没有可继续整理的思考链断点。"))
        val session = sessions[conversationId]
        val liveConv = session?.state?.value
        val checkpoint = if (liveConv != null && !liveConv.isConsultation) {
            val currentSettings = settingsStore.settingsFlow.value
            val assistant = currentSettings.assistants.singleOrNull { it.id == liveConv.assistantId }
            val activeModelId = assistant?.let {
                currentSettings.findModelById(it.chatModelId ?: currentSettings.chatModelId)?.modelId
            }
            val modelIdMap = currentSettings.providers.flatMap { it.models }.associate { it.id to it.modelId }
            val excludedArchived = if (rawCheckpoint.scope == me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES) {
                emptySet()
            } else {
                reasoningOptimizationRunner.resolveArchivedExcludedMessageIds(liveConv)
            }
            val reconciled = me.rerere.rikkahub.data.ai.reasoning.reconcileReasoningResumeCheckpoint(
                checkpoint = rawCheckpoint,
                conversation = liveConv,
                activeModelId = activeModelId,
                modelIdLookup = modelIdMap::get,
                excludedMessageIds = excludedArchived,
            )
            if (reconciled == null) {
                discardReasoningResumeCheckpoint(conversationId)
                reasoningOptimizationStates.update { map ->
                    val existing = map[conversationId]
                    map + (conversationId to (existing ?: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(conversationId = conversationId)).copy(
                        isRunning = false,
                        resumeCheckpoint = null,
                        statusText = "剩余思考链均已被修改、归档或不在当前分支，无需继续整理。",
                        errorMessage = null,
                        bannerDismissed = false,
                        checkpointPersistenceWarning = null,
                        checkpointReadFailed = false,
                    ))
                }
                return Result.failure(IllegalStateException("剩余待整理的思考链记录已失效，已清理旧断点。"))
            }
            reconciled
        } else {
            rawCheckpoint
        }
        val allowlist = checkpoint.toAllowlist()
        if (allowlist.isEmpty()) {
            discardReasoningResumeCheckpoint(conversationId)
            return Result.failure(IllegalStateException("剩余待整理的思考链记录已失效，请重新发起优化。"))
        }
        return launchReasoningOptimizationInternal(
            conversationId = conversationId,
            scope = checkpoint.scope,
            includeAllHistory = checkpoint.includeAllHistory,
            recentCount = checkpoint.recentCount,
            specificMessageIds = if (checkpoint.scope == me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES) {
                allowlist.keys.toList()
            } else {
                emptyList()
            },
            targetModelFilter = checkpoint.targetModelFilter,
            contextMode = checkpoint.contextMode,
            resumingCheckpoint = checkpoint,
            priorBatchToMerge = currentState.lastBatch?.takeIf { !it.undone },
            priorColdRestored = currentState.coldRestoredUndoUnavailable,
            priorPersistenceWarning = currentState.checkpointPersistenceWarning,
        )
    }

    private fun launchReasoningOptimizationInternal(
        conversationId: Uuid,
        scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope,
        includeAllHistory: Boolean,
        recentCount: Int,
        specificMessageIds: List<Uuid>,
        targetModelFilter: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTargetModelFilter,
        contextMode: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode =
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningContextMode.FULL_CONTEXT,
        resumingCheckpoint: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningResumeCheckpoint?,
        priorBatchToMerge: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningUndoBatch?,
        priorColdRestored: Boolean = false,
        priorPersistenceWarning: String? = null,
    ): Result<Unit> {
        val session = getOrCreateSession(conversationId)
        val convIdStr = conversationId.toString()
        val priorCompletedUuids = resumingCheckpoint?.completedMessageIds
            ?.mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .orEmpty()
        val priorSkippedExternalUuids = resumingCheckpoint?.skippedExternalMessageIds
            ?.mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .orEmpty()
        val resumeAllowlist = resumingCheckpoint?.toAllowlist()
        val bodyPublished = java.util.concurrent.atomic.AtomicBoolean(false)

        val launched = synchronized(session) {
            if (reasoningOptimizationCoordinator.isActive(conversationId) ||
                reasoningOptimizationStates.value[conversationId]?.isRunning == true
            ) {
                return Result.failure(IllegalStateException("当前窗口正在整理或撤回思考链，请稍候。"))
            }
            if (session.hasUnfinishedJobs() || session.submittingMessage != null ||
                session.manualContextWriteInProgress || session.externalAssistantAppendInProgress ||
                session.humanContinuation.value != null || queueControls.isResetting(conversationId) ||
                gatewayStopInFlight.contains(conversationId)
            ) {
                return Result.failure(IllegalStateException("请等本轮回复或上下文整理完成后再优化思考链。"))
            }
            val convInitial = session.state.value
            if (convInitial.isConsultation) {
                return Result.failure(IllegalStateException("请在普通聊天窗口中使用思考链优化。"))
            }
            reasoningOptimizationCoordinator.launchBackgroundOptimization(
                conversationId = conversationId,
                allocateGeneration = { reasoningResumeStore.bumpGeneration(convIdStr) },
                scope = appScope,
                context = Dispatchers.IO,
                onRegisteredBeforeStart = { _ ->
                    reasoningOptimizationStates.update { map ->
                        map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                            isRunning = true,
                            conversationId = conversationId,
                            totalMessages = resumingCheckpoint?.originalTotalMessages ?: 0,
                            completedMessages = resumingCheckpoint?.completedCount ?: 0,
                            statusText = if (resumingCheckpoint != null) {
                                "正在从断点继续整理思考链（剩余 ${resumingCheckpoint.remainingCount} 条）…"
                            } else {
                                "正在准备思考链整理…"
                            },
                            lastBatch = priorBatchToMerge,
                            resumeCheckpoint = resumingCheckpoint,
                            bannerDismissed = false,
                            coldRestoredUndoUnavailable = priorColdRestored,
                            checkpointPersistenceWarning = priorPersistenceWarning,
                        ))
                    }
                },
                onReleased = { runGen, cause ->
                    if (bodyPublished.compareAndSet(false, true)) {
                        if (reasoningResumeStore.currentGeneration(convIdStr) == runGen) {
                            reasoningOptimizationStates.update { map ->
                                val cur = map[conversationId]
                                val cp = cur?.resumeCheckpoint ?: resumingCheckpoint
                                val persistWarn = cur?.checkpointPersistenceWarning
                                map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                                    isRunning = false,
                                    conversationId = conversationId,
                                    totalMessages = cp?.originalTotalMessages ?: priorBatchToMerge?.optimizedMessageCount ?: 0,
                                    completedMessages = cp?.completedCount ?: priorBatchToMerge?.optimizedMessageCount ?: 0,
                                    statusText = if (cause == null || cause is CancellationException) {
                                        if (cp != null && cp.completedCount > 0) {
                                            if (persistWarn != null) "已暂停整理，仅保留内存进度（前 ${cp.completedCount}/${cp.originalTotalMessages} 条）"
                                            else "已暂停整理，已保存前 ${cp.completedCount}/${cp.originalTotalMessages} 条进度"
                                        } else "已取消思考链整理"
                                    } else null,
                                    errorMessage = if (cause != null && cause !is CancellationException) {
                                        cause.message ?: "思考链整理失败，请稍后重试。"
                                    } else null,
                                    lastBatch = priorBatchToMerge,
                                    resumeCheckpoint = cp,
                                    bannerDismissed = false,
                                    coldRestoredUndoUnavailable = priorColdRestored,
                                    checkpointPersistenceWarning = persistWarn,
                                ))
                            }
                        }
                    } else {
                        reasoningOptimizationStates.update { map ->
                            val cur = map[conversationId] ?: return@update map
                            if (cur.isRunning && reasoningResumeStore.currentGeneration(convIdStr) == runGen) {
                                map + (conversationId to cur.copy(isRunning = false))
                            } else map
                        }
                    }
                    pokeDeferredWakesAfterReasoningOptimization()
                },
            ) { runGen ->
                try {
                    if (resumingCheckpoint == null) {
                        runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, runGen) }
                    }
                    val convNow = conversationRepo.getConversationById(conversationId) ?: convInitial
                    val result = reasoningOptimizationRunner.run(
                        settings = settingsStore.settingsFlow.value,
                        initialConversation = convNow,
                        scope = scope,
                        includeAllHistory = includeAllHistory,
                        recentCount = recentCount,
                        specificMessageIds = specificMessageIds,
                        targetModelFilter = targetModelFilter,
                        contextMode = contextMode,
                        readLatestConversation = {
                            sessions[conversationId]?.state?.value
                                ?: conversationRepo.getConversationById(conversationId)
                        },
                        commitMessageTransform = { targetMsgId, transform ->
                            editHistoricalReasoningFromTool(
                                callerConversationId = conversationId,
                                targetConversationId = conversationId,
                                assistantId = convNow.assistantId,
                                messageId = targetMsgId,
                                transform = transform,
                            )
                        },
                        onPartsCommitted = { committedParts ->
                            if (committedParts > 0) recordReasoningOptimizationCommit(conversationId)
                        },
                        onProgress = { progress ->
                            if (reasoningResumeStore.currentGeneration(convIdStr) == runGen) {
                                reasoningOptimizationStates.update { map ->
                                    val cur = map[conversationId]
                                    map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                                        isRunning = true,
                                        conversationId = conversationId,
                                        totalMessages = progress.totalMessages,
                                        completedMessages = progress.completedMessages,
                                        currentBatch = progress.currentBatch,
                                        totalBatches = progress.totalBatches,
                                        statusText = progress.statusText,
                                        lastBatch = priorBatchToMerge,
                                        resumeCheckpoint = cur?.resumeCheckpoint,
                                        bannerDismissed = false,
                                        coldRestoredUndoUnavailable = priorColdRestored,
                                        checkpointPersistenceWarning = cur?.checkpointPersistenceWarning,
                                    ))
                                }
                            }
                        },
                        resumePriorCompletedIds = priorCompletedUuids,
                        resumePriorSkippedExternalIds = priorSkippedExternalUuids,
                        resumeOriginalTotalMessages = resumingCheckpoint?.originalTotalMessages,
                        resumeOriginalScope = resumingCheckpoint?.scope,
                        resumeOriginalIncludeAll = resumingCheckpoint?.includeAllHistory,
                        resumeOriginalRecentCount = resumingCheckpoint?.recentCount,
                        resumeAllowlist = resumeAllowlist,
                        resumeRunId = resumingCheckpoint?.runId,
                        onCheckpointUpdated = { cp ->
                            val saved = reasoningResumeStore.saveIfGeneration(cp, runGen)
                            reasoningOptimizationStates.update { map ->
                                val cur = map[conversationId] ?: return@update map
                                if (!cur.isRunning || reasoningResumeStore.currentGeneration(convIdStr) != runGen) map
                                else map + (conversationId to cur.copy(
                                    resumeCheckpoint = cp,
                                    checkpointPersistenceWarning = if (saved) null else "断点写盘暂失败，当前仅保留内存进度",
                                ))
                            }
                        },
                        onCheckpointCleared = {
                            runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, runGen) }
                        },
                    )
                    val mergedBatch = when {
                        result.batch != null -> me.rerere.rikkahub.data.ai.reasoning.mergeReasoningUndoBatches(priorBatchToMerge, result.batch)
                        else -> priorBatchToMerge
                    }
                    val cp = result.resumeCheckpoint
                    bodyPublished.set(true)
                    if (reasoningResumeStore.currentGeneration(convIdStr) == runGen) {
                        reasoningOptimizationStates.update { map ->
                            val persistWarn = if (cp != null) map[conversationId]?.checkpointPersistenceWarning else null
                            val summary = me.rerere.rikkahub.data.ai.reasoning.summarizeReasoningTerminalUiState(
                                cp = cp,
                                mergedBatch = mergedBatch,
                                resultError = result.errorMessage,
                                resultCancelled = result.cancelled,
                                incompleteTargetCount = result.incompleteTargetCount,
                                resultSkippedConflictParts = result.skippedConflictPartCount,
                                persistWarn = persistWarn,
                                resultTotalPlanned = result.totalPlannedMessages,
                                resultTotalCompleted = result.totalCompletedMessages,
                                resultSkippedExternalMessages = result.totalSkippedExternalMessages,
                            )
                            map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                                isRunning = false,
                                conversationId = conversationId,
                                totalMessages = summary.totalMessages,
                                completedMessages = summary.completedMessages,
                                statusText = summary.statusText,
                                errorMessage = result.errorMessage,
                                lastBatch = mergedBatch,
                                resumeCheckpoint = cp,
                                bannerDismissed = false,
                                coldRestoredUndoUnavailable = priorColdRestored && mergedBatch == null,
                                checkpointPersistenceWarning = persistWarn,
                            ))
                        }
                    }
                } catch (cancelled: CancellationException) {
                    bodyPublished.set(true)
                    if (reasoningResumeStore.currentGeneration(convIdStr) == runGen) {
                        reasoningOptimizationStates.update { map ->
                            val cur = map[conversationId]
                            val cp = cur?.resumeCheckpoint ?: resumingCheckpoint
                            val persistWarn = cur?.checkpointPersistenceWarning
                            map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                                isRunning = false,
                                conversationId = conversationId,
                                totalMessages = cp?.originalTotalMessages ?: 0,
                                completedMessages = cp?.completedCount ?: 0,
                                statusText = if (cp != null && cp.completedCount > 0) {
                                    if (persistWarn != null) "已暂停整理，仅保留内存进度（前 ${cp.completedCount}/${cp.originalTotalMessages} 条）"
                                    else "已暂停整理，已保存前 ${cp.completedCount}/${cp.originalTotalMessages} 条进度"
                                } else "已取消思考链整理",
                                lastBatch = priorBatchToMerge,
                                resumeCheckpoint = cp,
                                bannerDismissed = false,
                                coldRestoredUndoUnavailable = priorColdRestored,
                                checkpointPersistenceWarning = persistWarn,
                            ))
                        }
                    }
                } catch (err: Throwable) {
                    bodyPublished.set(true)
                    if (reasoningResumeStore.currentGeneration(convIdStr) == runGen) {
                        reasoningOptimizationStates.update { map ->
                            val cur = map[conversationId]
                            val cp = cur?.resumeCheckpoint ?: resumingCheckpoint
                            map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                                isRunning = false,
                                conversationId = conversationId,
                                totalMessages = cp?.originalTotalMessages ?: 0,
                                completedMessages = cp?.completedCount ?: 0,
                                errorMessage = err.message ?: "思考链整理失败，请稍后重试。",
                                lastBatch = priorBatchToMerge,
                                resumeCheckpoint = cp,
                                bannerDismissed = false,
                                coldRestoredUndoUnavailable = priorColdRestored,
                                checkpointPersistenceWarning = cur?.checkpointPersistenceWarning,
                            ))
                        }
                    }
                }
            }
        }
        return if (launched != null) Result.success(Unit)
        else Result.failure(IllegalStateException("当前窗口正在整理或撤回思考链，请稍候。"))
    }

    fun cancelReasoningOptimization(conversationId: Uuid) {
        reasoningOptimizationCoordinator.cancelActiveOptimization(conversationId)
    }

    /** Atomically reverts the latest reasoning optimization batch; mutually exclusive with optimization/resume. */
    suspend fun undoLastReasoningOptimization(conversationId: Uuid): Result<Int> = runCatching {
        val convIdStr = conversationId.toString()
        val callerJob = checkNotNull(kotlin.coroutines.coroutineContext[Job]) { "缺少执行上下文。" }
        val undoGen = reasoningOptimizationCoordinator.tryClaimInlineTask(
            conversationId = conversationId,
            job = callerJob,
            kind = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTaskKind.UNDOING,
            allocateGeneration = { reasoningResumeStore.bumpGeneration(convIdStr) },
        ) ?: error("当前窗口正在整理或撤回思考链，请稍候。")
        try {
            val currentState = reasoningOptimizationStates.value[conversationId]
            val batch = currentState?.lastBatch ?: error("当前没有可撤回的思考链优化记录。")
            check(!batch.undone) { "本次思考链优化已撤回。" }
            val session = getOrCreateSession(conversationId)
            check(!session.isGenerating && session.getJob() == null && !session.manualContextWriteInProgress) {
                "请等本轮回复完成后再撤回。"
            }
            val ownerAssistantId = session.state.value.assistantId
            val entriesByMsg = batch.entries.groupBy { it.messageId }
            var restoredMsgs = 0
            var restoredParts = 0
            var skippedConflictParts = 0
            for ((msgId, msgEntries) in entriesByMsg) {
                var lastUndoCas: me.rerere.rikkahub.data.ai.reasoning.ReasoningUndoCasResult? = null
                editHistoricalReasoningFromTool(
                    callerConversationId = conversationId,
                    targetConversationId = conversationId,
                    assistantId = ownerAssistantId,
                    messageId = msgId,
                    transform = { currentMsg ->
                        val cas = me.rerere.rikkahub.data.ai.reasoning.applyReasoningUndoEntriesWithCas(currentMsg, msgEntries)
                        lastUndoCas = cas
                        cas.message
                    },
                )
                val cas = lastUndoCas
                if (cas != null) {
                    if (cas.restoredPartIndices.isNotEmpty()) {
                        restoredMsgs++
                        restoredParts += cas.restoredPartIndices.size
                        recordReasoningOptimizationCommit(conversationId)
                    }
                    skippedConflictParts += cas.skippedConflictPartIndices.size
                }
            }
            val clearedDisk = withContext(Dispatchers.IO) {
                runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, undoGen) }.getOrDefault(false)
            }
            val undoStatus = when {
                restoredParts == 0 && skippedConflictParts > 0 ->
                    "上次整理的 $skippedConflictParts 段思考链已被后续修改覆盖，已保留最新内容（未覆盖）"
                skippedConflictParts > 0 ->
                    "已撤回 $restoredMsgs 条（$restoredParts 段），另有 $skippedConflictParts 段因后续被修改已保留最新内容"
                else ->
                    "已撤回上次思考链优化（已恢复 $restoredMsgs 条）"
            }
            reasoningOptimizationStates.update { map ->
                map + (conversationId to currentState.copy(
                    isRunning = false,
                    statusText = undoStatus,
                    errorMessage = null,
                    lastBatch = batch.copy(undone = true),
                    resumeCheckpoint = null,
                    bannerDismissed = false,
                    coldRestoredUndoUnavailable = false,
                    checkpointPersistenceWarning = if (clearedDisk) null else "旧断点文件清理失败，重新打开窗口可能再次出现旧断点，请点击重试清理",
                    checkpointReadFailed = false,
                    checkpointDiskCleanupFailed = !clearedDisk,
                ))
            }
            restoredMsgs
        } finally {
            reasoningOptimizationCoordinator.releaseByIdentity(conversationId, undoGen, callerJob)
            pokeDeferredWakesAfterReasoningOptimization()
        }
    }

    /** Re-runs the same scope/selection after undo or directly for a fresh polish pass. */
    fun retryLastReasoningOptimization(conversationId: Uuid): Result<Unit> {
        val batch = reasoningOptimizationStates.value[conversationId]?.lastBatch
            ?: return Result.failure(IllegalStateException("没有可重新发起的优化记录。"))
        val retryScope = if (batch.scope == me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES) {
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES
        } else if (!batch.undone) {
            // If retrying without undoing first, target the exact same message set so it doesn't get skipped as already-edited.
            me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES
        } else {
            batch.scope
        }
        return startReasoningOptimization(
            conversationId = conversationId,
            scope = retryScope,
            includeAllHistory = batch.includeAllHistory,
            recentCount = batch.recentCount,
            specificMessageIds = batch.requestedMessageIds,
            targetModelFilter = batch.targetModelFilter,
            contextMode = batch.contextMode,
        )
    }

    /** Only hides the floating chat banner; preserves resumable checkpoint and undo entry in the context card. */
    fun dismissReasoningOptimizationBanner(conversationId: Uuid) {
        reasoningOptimizationStates.update { map ->
            val cur = map[conversationId] ?: return@update map
            if (cur.isRunning) map else map + (conversationId to cur.copy(bannerDismissed = true))
        }
    }

    /** Explicitly discards a saved resume checkpoint (without touching already-committed thoughts). */
    fun discardReasoningResumeCheckpoint(conversationId: Uuid) {
        val convIdStr = conversationId.toString()
        var previousState: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState? = null
        val gen = reasoningOptimizationCoordinator.runIfIdle(conversationId) {
            val nextGen = reasoningResumeStore.bumpGeneration(convIdStr)
            reasoningOptimizationStates.update { map ->
                val cur = map[conversationId] ?: return@update map
                previousState = cur
                if (cur.isRunning) map
                else if (cur.lastBatch != null && !cur.lastBatch.undone) {
                    map + (conversationId to cur.copy(
                        resumeCheckpoint = null,
                        errorMessage = null,
                        coldRestoredUndoUnavailable = false,
                        checkpointPersistenceWarning = null,
                        checkpointReadFailed = false,
                    ))
                } else {
                    map - conversationId
                }
            }
            nextGen
        } ?: return
        appScope.launch(Dispatchers.IO) {
            val cleared = runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, gen) }.getOrDefault(false)
            if (!cleared) {
                reasoningOptimizationStates.update { map ->
                    me.rerere.rikkahub.data.ai.reasoning.applyReasoningDiscardDiskResult(
                        currentMap = map,
                        conversationId = conversationId,
                        previousState = previousState,
                        diskCleared = false,
                        generationMatches = reasoningResumeStore.currentGeneration(convIdStr) == gen,
                        isRunning = isReasoningOptimizationRunning(conversationId),
                    )
                }
            }
        }
    }

    /** Retries deleting a stale on-disk checkpoint after undo succeeded in DB but failed disk cleanup. */
    fun retryClearReasoningCheckpointFile(conversationId: Uuid) {
        val convIdStr = conversationId.toString()
        val gen = reasoningOptimizationCoordinator.runIfIdle(conversationId) {
            val cur = reasoningOptimizationStates.value[conversationId]
            if (cur == null || cur.isRunning || !cur.checkpointDiskCleanupFailed) return@runIfIdle null
            reasoningResumeStore.bumpGeneration(convIdStr)
        } ?: return
        appScope.launch(Dispatchers.IO) {
            val cleared = runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, gen) }.getOrDefault(false)
            reasoningOptimizationStates.update { map ->
                me.rerere.rikkahub.data.ai.reasoning.applyReasoningDiskCleanupRetryResult(
                    currentMap = map,
                    conversationId = conversationId,
                    diskCleared = cleared,
                    generationMatches = reasoningResumeStore.currentGeneration(convIdStr) == gen,
                    isRunning = isReasoningOptimizationRunning(conversationId),
                )
            }
        }
    }

    private suspend fun runReasoningOptimizationFromTool(
        conversationId: Uuid,
        assistantId: Uuid,
        scope: me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizeScope,
        includeAllHistory: Boolean,
        recentCount: Int,
        specificMessageIds: List<Uuid>,
    ): me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningUndoBatch {
        val convIdStr = conversationId.toString()
        val callerJob = checkNotNull(kotlin.coroutines.coroutineContext[Job]) { "缺少执行上下文。" }
        val toolGen = reasoningOptimizationCoordinator.tryClaimInlineTask(
            conversationId = conversationId,
            job = callerJob,
            kind = me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningTaskKind.OPTIMIZING,
            allocateGeneration = { reasoningResumeStore.bumpGeneration(convIdStr) },
        ) ?: error("当前窗口正在整理或撤回思考链，请稍候。")
        var statePublished = false
        try {
            val convNow = sessions[conversationId]?.humanContinuation?.value?.state?.value
                ?: sessions[conversationId]?.state?.value
                ?: withContext(Dispatchers.IO) { conversationRepo.getConversationById(conversationId) }
                ?: error("找不到当前对话。")
            check(convNow.assistantId == assistantId && !convNow.isConsultation) { "只能整理当前普通窗口的思考链。" }
            reasoningOptimizationStates.update { map ->
                map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                    isRunning = true,
                    conversationId = conversationId,
                    statusText = "正在由当前助手整理历史思考链…",
                    bannerDismissed = false,
                ))
            }
            val result = withContext(Dispatchers.IO) {
                reasoningOptimizationRunner.run(
                    settings = settingsStore.settingsFlow.value,
                    initialConversation = convNow,
                    scope = scope,
                    includeAllHistory = includeAllHistory,
                    recentCount = recentCount,
                    specificMessageIds = specificMessageIds,
                    readLatestConversation = {
                        sessions[conversationId]?.humanContinuation?.value?.state?.value
                            ?: sessions[conversationId]?.state?.value
                            ?: conversationRepo.getConversationById(conversationId)
                    },
                    commitMessageTransform = { targetMsgId, transform ->
                        editHistoricalReasoningFromTool(
                            callerConversationId = conversationId,
                            targetConversationId = conversationId,
                            assistantId = assistantId,
                            messageId = targetMsgId,
                            transform = transform,
                        )
                    },
                    onPartsCommitted = { committedParts ->
                        if (committedParts > 0) recordReasoningOptimizationCommit(conversationId)
                    },
                    onProgress = { progress ->
                        if (reasoningResumeStore.currentGeneration(convIdStr) == toolGen) {
                            reasoningOptimizationStates.update { map ->
                                val cur = map[conversationId]
                                map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                                    isRunning = true,
                                    conversationId = conversationId,
                                    totalMessages = progress.totalMessages,
                                    completedMessages = progress.completedMessages,
                                    currentBatch = progress.currentBatch,
                                    totalBatches = progress.totalBatches,
                                    statusText = progress.statusText,
                                    resumeCheckpoint = cur?.resumeCheckpoint,
                                    bannerDismissed = false,
                                    checkpointPersistenceWarning = cur?.checkpointPersistenceWarning,
                                ))
                            }
                        }
                    },
                    onCheckpointUpdated = { cp ->
                        val saved = reasoningResumeStore.saveIfGeneration(cp, toolGen)
                        reasoningOptimizationStates.update { map ->
                            val cur = map[conversationId] ?: return@update map
                            if (!cur.isRunning || reasoningResumeStore.currentGeneration(convIdStr) != toolGen) map
                            else map + (conversationId to cur.copy(
                                resumeCheckpoint = cp,
                                checkpointPersistenceWarning = if (saved) null else "断点写盘暂失败，当前仅保留内存进度",
                            ))
                        }
                    },
                    onCheckpointCleared = {
                        runCatching { reasoningResumeStore.clearIfGeneration(convIdStr, toolGen) }
                    },
                )
            }
            if (result.cancelled) {
                val cp = result.resumeCheckpoint
                statePublished = true
                reasoningOptimizationStates.update { map ->
                    val persistWarn = map[conversationId]?.checkpointPersistenceWarning
                    map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                        isRunning = false,
                        conversationId = conversationId,
                        totalMessages = cp?.originalTotalMessages ?: result.batch?.optimizedMessageCount ?: 0,
                        completedMessages = cp?.completedCount ?: result.batch?.optimizedMessageCount ?: 0,
                        statusText = if (cp != null && cp.completedCount > 0) {
                            if (persistWarn != null) "已暂停整理，仅保留内存进度（前 ${cp.completedCount}/${cp.originalTotalMessages} 条）"
                            else "已暂停整理，已保存前 ${cp.completedCount}/${cp.originalTotalMessages} 条进度"
                        } else "已取消思考链整理",
                        lastBatch = result.batch,
                        resumeCheckpoint = cp,
                        bannerDismissed = false,
                        checkpointPersistenceWarning = persistWarn,
                    ))
                }
                throw CancellationException("reasoning_optimization_cancelled")
            }
            val batch = result.batch
            if (batch == null) {
                val cp = result.resumeCheckpoint
                val errMsg = result.errorMessage ?: "思考链整理未完成。"
                statePublished = true
                reasoningOptimizationStates.update { map ->
                    map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                        isRunning = false,
                        conversationId = conversationId,
                        totalMessages = cp?.originalTotalMessages ?: 0,
                        completedMessages = cp?.completedCount ?: 0,
                        errorMessage = errMsg,
                        lastBatch = null,
                        resumeCheckpoint = cp,
                        bannerDismissed = false,
                        checkpointPersistenceWarning = map[conversationId]?.checkpointPersistenceWarning,
                    ))
                }
                error(errMsg)
            }
            statePublished = true
            val cp = result.resumeCheckpoint
            reasoningOptimizationStates.update { map ->
                val persistWarn = if (cp != null) map[conversationId]?.checkpointPersistenceWarning else null
                val summary = me.rerere.rikkahub.data.ai.reasoning.summarizeReasoningTerminalUiState(
                    cp = cp,
                    mergedBatch = batch,
                    resultError = result.errorMessage,
                    resultCancelled = false,
                    incompleteTargetCount = result.incompleteTargetCount,
                    resultSkippedConflictParts = result.skippedConflictPartCount,
                    persistWarn = persistWarn,
                    resultTotalPlanned = result.totalPlannedMessages,
                    resultTotalCompleted = result.totalCompletedMessages,
                    resultSkippedExternalMessages = result.totalSkippedExternalMessages,
                )
                map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                    isRunning = false,
                    conversationId = conversationId,
                    totalMessages = summary.totalMessages,
                    completedMessages = summary.completedMessages,
                    statusText = summary.statusText,
                    errorMessage = result.errorMessage,
                    lastBatch = batch,
                    resumeCheckpoint = cp,
                    bannerDismissed = false,
                    checkpointPersistenceWarning = persistWarn,
                ))
            }
            return batch
        } catch (cancelled: CancellationException) {
            if (!statePublished) {
                reasoningOptimizationStates.update { map ->
                    val cur = map[conversationId]
                    val cp = cur?.resumeCheckpoint
                    val persistWarn = cur?.checkpointPersistenceWarning
                    map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                        isRunning = false,
                        conversationId = conversationId,
                        totalMessages = cp?.originalTotalMessages ?: cur?.lastBatch?.optimizedMessageCount ?: 0,
                        completedMessages = cp?.completedCount ?: cur?.lastBatch?.optimizedMessageCount ?: 0,
                        statusText = if (cp != null && cp.completedCount > 0) {
                            if (persistWarn != null) "已暂停整理，仅保留内存进度（前 ${cp.completedCount}/${cp.originalTotalMessages} 条）"
                            else "已暂停整理，已保存前 ${cp.completedCount}/${cp.originalTotalMessages} 条进度"
                        } else "已取消思考链整理",
                        lastBatch = cur?.lastBatch,
                        resumeCheckpoint = cp,
                        bannerDismissed = false,
                        checkpointPersistenceWarning = persistWarn,
                    ))
                }
            }
            throw cancelled
        } catch (err: Throwable) {
            if (!statePublished) {
                reasoningOptimizationStates.update { map ->
                    val cur = map[conversationId]
                    val cp = cur?.resumeCheckpoint
                    map + (conversationId to me.rerere.rikkahub.data.ai.reasoning.OrbisReasoningOptimizationUiState(
                        isRunning = false,
                        conversationId = conversationId,
                        totalMessages = cp?.originalTotalMessages ?: cur?.lastBatch?.optimizedMessageCount ?: 0,
                        completedMessages = cp?.completedCount ?: cur?.lastBatch?.optimizedMessageCount ?: 0,
                        errorMessage = err.message ?: "思考链整理未完成。",
                        lastBatch = cur?.lastBatch,
                        resumeCheckpoint = cp,
                        bannerDismissed = false,
                        checkpointPersistenceWarning = cur?.checkpointPersistenceWarning,
                    ))
                }
            }
            throw err
        } finally {
            reasoningOptimizationCoordinator.releaseByIdentity(conversationId, toolGen, callerJob)
            pokeDeferredWakesAfterReasoningOptimization()
        }
    }

    /** Batch-toggle DeepSeek history reasoning scrub exclusion for multiple selected messages (0 Token). */
    suspend fun setReasoningScrubExclusionBatch(
        conversationId: Uuid,
        messageIds: Collection<Uuid>,
        excluded: Boolean,
    ): Int {
        val targetIds = messageIds.toSet()
        if (targetIds.isEmpty()) return 0
        var changedCount = 0
        withWritableHistory(conversationId) { session ->
            val current = session.state.value
            val nextNodes = current.messageNodes.map { node ->
                var nodeChanged = false
                val nextMessages = node.messages.map { msg ->
                    if (msg.id !in targetIds || !msg.canToggleManualReasoningScrub()) {
                        msg
                    } else {
                        val updatedMsg = msg.withManualReasoningScrubExcluded(excluded)
                        if (updatedMsg !== msg) {
                            nodeChanged = true
                            changedCount++
                        }
                        updatedMsg
                    }
                }
                if (nodeChanged) node.copy(messages = nextMessages) else node
            }
            if (changedCount > 0) {
                val updated = current.copy(messageNodes = nextNodes)
                withContext(kotlinx.coroutines.NonCancellable) {
                    conversationRepo.updateConversation(updated, requireExistingOwner = current.assistantId)
                    updateConversation(conversationId, updated)
                }
            }
        }
        return changedCount
    }

    /** Batch-delete multiple selected message nodes atomically in one conversation save. */
    suspend fun deleteMessageNodesBatch(
        conversationId: Uuid,
        nodeIds: Set<Uuid>,
    ): Int {
        if (nodeIds.isEmpty()) return 0
        var removedCount = 0
        var removedOwnerId: String? = null
        val removedMessageIds = mutableSetOf<String>()
        withWritableHistory(conversationId) { session ->
            val current = session.state.value
            val nextNodes = current.messageNodes.filterNot { node ->
                val remove = node.id in nodeIds
                if (remove) {
                    removedCount++
                    node.messages.forEach { removedMessageIds += it.id.toString() }
                }
                remove
            }
            if (removedCount > 0) {
                removedOwnerId = current.assistantId.toString()
                val updated = current.copy(messageNodes = nextNodes)
                withContext(kotlinx.coroutines.NonCancellable) {
                    conversationRepo.updateConversation(updated, requireExistingOwner = current.assistantId)
                    updateConversation(conversationId, updated)
                }
            }
        }
        if (removedCount > 0 && removedOwnerId != null && removedMessageIds.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                runCatching {
                    me.rerere.rikkahub.data.orbis.theme.pruneOrphanedBubbleNotes(
                        context = context,
                        assistantId = removedOwnerId!!,
                        candidateMessageIds = removedMessageIds,
                        isStillReferenced = { msgId -> conversationRepo.hasMessageIdReference(msgId) },
                    )
                }
            }
        }
        return removedCount
    }

    suspend fun deleteToolRecord(conversationId: Uuid, messageId: Uuid, toolCallId: String) =
        editToolRecord(conversationId, me.rerere.rikkahub.data.model.OrbisToolRecordEdit(messageId, toolCallId, restore = false))

    /** Toggle per-message DeepSeek history reasoning exclusion without modifying stored reasoning text. */
    suspend fun toggleReasoningScrubExclusion(conversationId: Uuid, messageId: Uuid): Boolean {
        var newExcluded = false
        withWritableHistory(conversationId) { session ->
            val current = session.state.value
            val node = current.messageNodes.singleOrNull { it.messages.any { msg -> msg.id == messageId } }
                ?: error("消息不存在或已切换，请刷新后重试。")
            val target = node.messages.singleOrNull { it.id == messageId }
                ?: error("消息不存在或已切换，请刷新后重试。")
            check(target.canToggleManualReasoningScrub()) { "这条消息没有可单独切换回传状态的思考内容。" }
            val currentlyExcluded = target.hasManualReasoningScrubExclusion()
            newExcluded = !currentlyExcluded
            val changed = target.withManualReasoningScrubExcluded(newExcluded)
            if (changed === target) return@withWritableHistory
            val updated = current.copy(messageNodes = current.messageNodes.map { item ->
                if (item.id == node.id) {
                    item.copy(messages = item.messages.map { if (it.id == target.id) changed else it })
                } else {
                    item
                }
            })
            withContext(kotlinx.coroutines.NonCancellable) {
                conversationRepo.updateConversation(updated, requireExistingOwner = current.assistantId)
                updateConversation(conversationId, updated)
            }
        }
        return newExcluded
    }

    /** Clear all manual history-reasoning exclusions for an assistant across Room and open idle sessions. */
    suspend fun clearAllManualReasoningScrubExclusions(assistantId: Uuid): Int {
        val activeGenerating = sessions.values.any { session ->
            session.state.value.assistantId == assistantId && session.getJob()?.isActive == true
        }
        check(!activeGenerating) { "当前助手有对话正在生成，请等待回复结束后再清除手动排除。" }
        val (clearedCount, affectedConversationIds) = withContext(kotlinx.coroutines.NonCancellable) {
            conversationRepo.clearManualReasoningScrubExclusionsForAssistant(assistantId)
        }
        affectedConversationIds.forEach { convId ->
            sessions[convId]?.let { session ->
                val current = session.state.value
                val updatedNodes = current.messageNodes.map { node ->
                    var nodeChanged = false
                    val nextMsgs = node.messages.map { msg ->
                        val cleaned = msg.withManualReasoningScrubExcluded(false)
                        if (cleaned !== msg) {
                            nodeChanged = true
                            cleaned
                        } else {
                            msg
                        }
                    }
                    if (nodeChanged) node.copy(messages = nextMsgs) else node
                }
                if (updatedNodes != current.messageNodes) {
                    updateConversation(convId, current.copy(messageNodes = updatedNodes))
                }
            }
        }
        return clearedCount
    }

    /** Narrow presentation edit. Do not invalidate a protected generation journal to mark playback. */
    suspend fun saveVoiceNotePlayed(conversationId: Uuid,
        edit: me.rerere.rikkahub.data.model.OrbisVoiceNotePlayedEdit, expectedAssistantId: Uuid? = null) {
        sessions[conversationId]?.getJob()?.join()
        withWritableHistory(conversationId) { session ->
            val current = session.state.value
            expectedAssistantId?.let { check(current.assistantId == it) { "语音条所属 AI 已改变，未修改。" } }
            val node = current.messageNodes.singleOrNull { it.id == edit.nodeId } ?: return@withWritableHistory
            val target = node.messages.singleOrNull { it.id == edit.messageId } ?: return@withWritableHistory
            val changed = edit.applyTo(target)
            if (changed === target) return@withWritableHistory
            val updated = current.copy(messageNodes = current.messageNodes.map { item ->
                if (item.id == node.id) item.copy(messages = item.messages.map { if (it.id == target.id) changed else it }) else item
            })
            withContext(kotlinx.coroutines.NonCancellable) {
                conversationRepo.updateConversation(updated, requireExistingOwner = current.assistantId)
                updateConversation(conversationId, updated)
            }
        }
    }

    suspend fun restoreToolRecord(conversationId: Uuid, messageId: Uuid, toolCallId: String) =
        editToolRecord(conversationId, me.rerere.rikkahub.data.model.OrbisToolRecordEdit(messageId, toolCallId, restore = true))

    data class WindowHistoryCleanupStats(
        val clearableToolCount: Int,
        val restorableToolCount: Int,
        val prunableReasoningCount: Int,
        val activeReasoningBatches: Int,
    )

    suspend fun inspectWindowHistoryCleanup(conversationId: Uuid): WindowHistoryCleanupStats {
        val session = getOrCreateSession(conversationId)
        val current = session.withRefSuspend {
            if (!session.isInitialized) initializeConversation(conversationId, selectAssistant = false)
            session.state.value
        }
        val (clearableTools, restorableTools) = current.countWindowToolRecords()
        val (prunableReasoning, activeReasoningBatches) = withContext(Dispatchers.IO) {
            runCatching {
                val repo = me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(
                    context, current.assistantId, current.id,
                )
                val state = repo.snapshot()
                val plan = repo.preview(
                    current.currentMessages,
                    me.rerere.rikkahub.data.ai.contextpruning.ContextPruningMode.REASONING,
                    200,
                )
                plan.reasoningCount to state.batches.count { !it.restored && it.reasoningCount > 0 }
            }.getOrDefault(0 to 0)
        }
        return WindowHistoryCleanupStats(
            clearableToolCount = clearableTools,
            restorableToolCount = restorableTools,
            prunableReasoningCount = prunableReasoning,
            activeReasoningBatches = activeReasoningBatches,
        )
    }

    suspend fun clearAllToolRecords(conversationId: Uuid): OrbisBatchToolRecordEditResult =
        editAllToolRecords(conversationId, restoreAll = false)

    suspend fun restoreAllToolRecords(conversationId: Uuid): OrbisBatchToolRecordEditResult =
        editAllToolRecords(conversationId, restoreAll = true)

    private suspend fun editAllToolRecords(
        conversationId: Uuid,
        restoreAll: Boolean,
    ): OrbisBatchToolRecordEditResult {
        lateinit var result: OrbisBatchToolRecordEditResult
        withWritableHistory(conversationId) { session ->
            val before = session.state.value
            val now = kotlin.time.Clock.System.now().toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
            withContext(kotlinx.coroutines.NonCancellable) {
                result = conversationRepo.saveBatchToolRecordEdit(before, restoreAll = restoreAll, now = now)
                if (result.affectedMessages > 0) {
                    session.state.update { current ->
                        me.rerere.rikkahub.data.model.withCommittedToolRecordEdits(current, result.conversation)
                    }
                }
            }
        }
        dispatchNextQueuedMessage(conversationId)
        return result
    }

    suspend fun pruneWindowReasoningOnly(conversationId: Uuid): Int {
        var prunedCount = 0
        withWritableHistory(conversationId) { session ->
            val current = session.state.value
            prunedCount = withContext(Dispatchers.IO) {
                val repo = me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(
                    context, current.assistantId, current.id,
                )
                val plan = repo.preview(
                    current.currentMessages,
                    me.rerere.rikkahub.data.ai.contextpruning.ContextPruningMode.REASONING,
                    200,
                )
                if (plan.marks.isEmpty()) 0
                else repo.apply(
                    current.currentMessages,
                    me.rerere.rikkahub.data.ai.contextpruning.ContextPruningMode.REASONING,
                    200,
                    plan.planId,
                ).reasoningCount
            }
        }
        return prunedCount
    }

    suspend fun restoreWindowReasoningBatches(conversationId: Uuid): Int {
        var restoredCount = 0
        withWritableHistory(conversationId) { session ->
            val current = session.state.value
            restoredCount = withContext(Dispatchers.IO) {
                val repo = me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(
                    context, current.assistantId, current.id,
                )
                val active = repo.snapshot().batches.filter { !it.restored && it.reasoningCount > 0 }
                active.forEach { repo.restore(it.id) }
                active.size
            }
        }
        return restoredCount
    }

    private suspend fun editToolRecord(
        conversationId: Uuid,
        edit: me.rerere.rikkahub.data.model.OrbisToolRecordEdit,
    ) {
        withWritableHistory(conversationId) { session ->
            val now = kotlin.time.Clock.System.now().toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
            persistOrbisToolRecordEdit(session.state, edit, now) { expected ->
                conversationRepo.saveToolRecordEdit(expected, edit, now)
            }
        }
        // This never replays the restored tool. Only unrelated already-queued messages may proceed.
        dispatchNextQueuedMessage(conversationId)
        Unit
    }

    suspend fun deleteMessage(
        conversationId: Uuid,
        message: UIMessage,
    ) {
        deleteMessage(conversationId, message.id, failIfMissing = false)
    }

    private fun buildConversationAfterMessageDelete(
        conversation: Conversation,
        messageId: Uuid,
    ): Conversation? {
        val targetNodeIndex = conversation.messageNodes.indexOfFirst { node ->
            node.messages.any { it.id == messageId }
        }
        if (targetNodeIndex == -1) {
            return null
        }

        val updatedNodes = conversation.messageNodes.mapIndexedNotNull { index, node ->
            if (index != targetNodeIndex) {
                return@mapIndexedNotNull node
            }

            val nextMessages = node.messages.filterNot { it.id == messageId }
            if (nextMessages.isEmpty()) {
                return@mapIndexedNotNull null
            }

            val nextSelectIndex = node.selectIndex.coerceAtMost(nextMessages.lastIndex)
            node.copy(
                messages = nextMessages,
                selectIndex = nextSelectIndex,
            )
        }

        return conversation.copy(messageNodes = updatedNodes)
    }

    private fun UIMessagePart.copyWithForkedFileUrl(): UIMessagePart {
        fun copyLocalFileIfNeeded(url: String): String {
            if (!url.startsWith("file:")) return url
            val copied = filesManager.createChatFilesByContents(listOf(url.toUri())).firstOrNull()
            return copied?.toString() ?: url
        }

        return when (this) {
            is UIMessagePart.Image -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Document -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Video -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Audio -> copy(url = copyLocalFileIfNeeded(url))
            is UIMessagePart.Tool -> copy(output = output.map { it.copyWithForkedFileUrl() })
            else -> this
        }
    }

    fun clearTranslationField(conversationId: Uuid, messageId: Uuid) {
        // Capture what the tap saw; a delayed coroutine must not clear a newer translation.
        val expected = getConversationFlow(conversationId).value.messageNodes.asSequence()
            .flatMap { it.messages.asSequence() }.singleOrNull { it.id == messageId } ?: return
        appScope.launch {
            try {
                updateTranslationField(conversationId, expected, expected.translation, null, persist = true)
                dispatchNextQueuedMessage(conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                addError(error, conversationId, title = context.getString(R.string.error_title_operation))
            }
        }
    }

    // 停止当前会话生成任务（不清理会话缓存）
    suspend fun stopGeneration(
        conversationId: Uuid,
        reason: HostToolFailure = HostToolFailure.INTERRUPTED,
        stopGatewayWait: Boolean = false,
    ) {
        sessions[conversationId]?.humanContinuation?.value?.let { it.stop(); return }
        if (stopGatewayWait) queueControls.run(conversationId) {
            stopGenerationInternal(conversationId, reason, true)
        } else stopGenerationInternal(conversationId, reason, false)
    }

    private suspend fun stopGenerationInternal(
        conversationId: Uuid,
        reason: HostToolFailure,
        stopGatewayWait: Boolean,
    ) {
        val session = sessions[conversationId] ?: return
        val stoppedAssistantId = session.state.value.assistantId
        // Internal cancellation never talks to a remote control endpoint. This flag is used
        // only by the user's stop/check action, never by errors, barge-in, or background work.
        if (stopGatewayWait && !gatewayStopInFlight.add(conversationId)) return
        try {
            if (stopGatewayWait) gatewayStopNotices.update { it + (conversationId to "正在停止本地生成并核对网关旧轮；不会重发消息或工具。") }
            val jobs = synchronized(session) {
                session.messageQueue.pause()
                session.cancelJobs()
            }
            val localStopped = if (stopGatewayWait) kotlinx.coroutines.withTimeoutOrNull(5_000) {
                jobs.forEach { it.join() }; true
            } == true else { jobs.forEach { it.join() }; true }
            if (!localStopped) {
                gatewayStopNotices.update { it + (conversationId to "本地执行仍在收尾，暂未请求网关解锁。队列保持暂停，可稍后再次检查。") }
                return
            }
            // Waiting for approval can outlive the generation job. Explicit stop must
            // still finish pending tool UI even when there is no job left to cancel.
            finishInterruptedPendingTools(conversationId, reason,
                stoppedSession = if (stopGatewayWait) session else null, stoppedAssistantId = stoppedAssistantId)
            if (stopGatewayWait) {
                val remembered = gatewayRequests.recent(conversationId.toString())
                val stoppedOwners = endedGatewayRecoveries[conversationId]
                val stoppedSettings = settingsStore.settingsFlow.value
                val stoppedAssistant = stoppedSettings.getAssistantById(stoppedAssistantId)
                val stoppedModel = stoppedSettings.findModelById(stoppedAssistant?.chatModelId ?: stoppedSettings.chatModelId)
                val stoppedProvider = stoppedModel?.findProvider(stoppedSettings.providers)?.copyProvider(models = emptyList())
                val confirmedRequests = mutableListOf<OrbisGatewayRequest>()
                val permits = mutableMapOf<String, OrbisGatewayStopPermit>()
                val result = boundedGatewayStopCheck {
                    stopRememberedGatewayRequests(remembered, probe = { request ->
                        val status = gatewayTurnControl.status(request)
                        status.stopPermit?.let { permits[request.requestId] = it }
                        when {
                            status.stopPermit != null -> GatewayStopProbe.CAN_STOP
                            status.state == OrbisGatewayState.NOT_CURRENT -> GatewayStopProbe.NOT_CURRENT
                            status.state == OrbisGatewayState.UNSUPPORTED -> GatewayStopProbe.UNSUPPORTED
                            status.state == OrbisGatewayState.GENERATING -> GatewayStopProbe.GENERATING
                            else -> GatewayStopProbe.CLEANUP_PENDING
                        }
                    }, retire = { request ->
                        gatewayTurnControl.stop(checkNotNull(permits.remove(request.requestId))) == OrbisGatewayStopResult.RETIRED
                    }, onConfirmed = { confirmedRequests += it })
                }
                synchronized(session) {
                    val currentSettings = settingsStore.settingsFlow.value
                    val currentAssistant = currentSettings.getAssistantById(stoppedAssistantId)
                    val currentModel = currentSettings.findModelById(currentAssistant?.chatModelId ?: currentSettings.chatModelId)
                    val currentProvider = currentModel?.findProvider(currentSettings.providers)?.copyProvider(models = emptyList())
                    val scopeMatches = sessions[conversationId] === session &&
                        session.state.value.assistantId == stoppedAssistantId &&
                        stoppedAssistant != null && currentAssistant != null && currentAssistant.chatModelId == stoppedAssistant.chatModelId &&
                        currentModel == stoppedModel && currentProvider == stoppedProvider &&
                        endedGatewayRecoveries[conversationId] === stoppedOwners &&
                        !session.hasUnfinishedJobs() && session.submittingMessage == null && !session.manualContextWriteInProgress
                    stoppedOwners.orEmpty().filterNot { it.settled }.forEach { ended ->
                        val receipt = reconcileManualGatewayConfirmations(ended.requests, ended.unconfirmed,
                            confirmedRequests, ownerMatches = scopeMatches && ended.session === session &&
                                ended.assistantId == stoppedAssistantId && ended.model == stoppedModel &&
                                ended.provider == stoppedProvider)
                        ended.unconfirmed = receipt.unconfirmed
                        if (receipt.settled) ended.remotelyConfirmed = true
                    }
                }
                gatewayStopNotices.update { it + (conversationId to result.notice) }
                // An acknowledgement never resumes a queue, marks an external tool successful,
                // or resends the failed input. It does reconcile the SAME ended owner so the
                // subsequent explicit recovery can consume this exact evidence rather than
                // waiting forever for automatic capability headers that were never received.
            }
        } catch (cancelled: CancellationException) {
            if (stopGatewayWait) gatewayStopNotices.update { it + (conversationId to
                "检查已中断，网关结果未确认；没有重发消息或工具。可稍后重新核对。") }
            throw cancelled
        } catch (failure: Exception) {
            if (stopGatewayWait) gatewayStopNotices.update { it + (conversationId to
                "停止或核对未完成，队列保持暂停；没有重发消息或工具。请重新检查。") }
            throw failure
        } finally {
            if (stopGatewayWait) gatewayStopInFlight.remove(conversationId)
        }
    }

    // ---- 双向静默拍一拍与人类拍 AI 防抖唤醒 (14582 / 14586 / 14588) ----

    private data class HumanPatBurst(
        val assistantId: Uuid,
        var count: Int,
        var latestNote: String?,
        var latestEffectLabel: String?,
        var latestAtMs: Long,
        var job: Job? = null,
    )

    private val humanPatBursts = java.util.concurrent.ConcurrentHashMap<Uuid, HumanPatBurst>()

    /**
     * Appends a lightweight centered pat event directly into the conversation timeline.
     * Preserves [Conversation.updateAt] so AI pats never reorder chats, never increment unread counts,
     * and never emit system notifications (14586 §2).
     */
    suspend fun appendSilentPatMessage(
        conversationId: Uuid,
        assistantId: Uuid,
        pat: me.rerere.ai.ui.OrbisPatMetadata,
    ) {
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            val settings = settingsStore.settingsFlow.value
            val humanLabel = settings.displaySetting.userNickname.trim()
                .ifBlank { me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress).human }
            val createdAtLocal = kotlinx.datetime.Instant.fromEpochMilliseconds(pat.createdAtMs)
                .toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault())
            val patMsg = UIMessage(
                role = if (pat.actor == "human") MessageRole.USER else MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Text(me.rerere.ai.ui.formatPatModelContextLine(pat, humanLabel))),
                createdAt = createdAtLocal,
                orbisPat = pat,
            )
            val patNode = MessageNode(messages = listOf(patMsg), selectIndex = 0)
            val liveSession = sessions[conversationId]
            if (liveSession != null) {
                val activeLane = synchronized(liveSession) { liveSession.humanContinuation.value }
                if (activeLane != null) {
                    val laneSnapshot = activeLane.state.value
                    if (laneSnapshot.assistantId != assistantId || laneSnapshot.isConsultation) return@withContext
                    if (activeLane.acceptSilentPat(patNode)) return@withContext
                }
                liveSession.orbisPromptEditMutex.withLock {
                    val lockedLane = synchronized(liveSession) { liveSession.humanContinuation.value }
                    if (lockedLane != null) {
                        val laneSnapshot = lockedLane.state.value
                        if (laneSnapshot.assistantId != assistantId || laneSnapshot.isConsultation) return@withLock
                        if (lockedLane.acceptSilentPat(patNode)) return@withLock
                    }
                    val current = if (liveSession.isInitialized) liveSession.state.value
                    else conversationRepo.getConversationById(conversationId) ?: return@withLock
                    if (current.assistantId != assistantId || current.isConsultation) return@withLock
                    if (current.messageNodes.any { it.currentMessage.orbisPat?.patId == pat.patId }) return@withLock
                    val updated = current.copy(messageNodes = current.messageNodes + patNode)
                    if (conversationRepo.existsConversationById(conversationId)) {
                        conversationRepo.updateConversation(updated, requireExistingOwner = assistantId)
                    } else {
                        conversationRepo.insertConversation(updated)
                    }
                    synchronized(liveSession) {
                        if (sessions[conversationId] === liveSession && liveSession.isInitialized) {
                            liveSession.state.update { latest ->
                                if (latest.messageNodes.any { it.currentMessage.orbisPat?.patId == pat.patId }) latest
                                else latest.copy(messageNodes = latest.messageNodes + patNode)
                            }
                        }
                    }
                }
            } else {
                val current = conversationRepo.getConversationById(conversationId) ?: return@withContext
                if (current.assistantId != assistantId || current.isConsultation) return@withContext
                if (current.messageNodes.any { it.currentMessage.orbisPat?.patId == pat.patId }) return@withContext
                val updated = current.copy(messageNodes = current.messageNodes + patNode)
                conversationRepo.updateConversation(updated, requireExistingOwner = assistantId)
            }
        }
    }

    /**
     * Human pats AI or self from avatar double-tap / long-press (14586 §4).
     * Immediately writes the neutral pat line to chat; when patting AI, merges rapid taps via
     * AI-configured debounce window before routing through the assistant's 3-tier wakeup mode.
     */
    suspend fun humanPat(
        conversationId: Uuid,
        assistantId: Uuid,
        target: String,
        note: String? = null,
    ): me.rerere.ai.ui.OrbisPatMetadata {
        val resolvedTarget = if (target == "self" || target == "human") "human" else "ai"
        val cleanedNote = note?.let {
            me.rerere.rikkahub.data.orbis.pat.sanitizePatText(
                it, me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.MAX_NOTE_LENGTH, "附言",
            ).ifEmpty { null }
        }
        val settings = settingsStore.settingsFlow.value
        val patStore = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context)
        val cfg = patStore.config(assistantId.toString())
        val resolvedSuffix = (if (resolvedTarget == "ai") cfg.aiSuffix else settings.displaySetting.orbisHumanPatSuffix)
            .trim().ifEmpty { null }
        val scanText = listOfNotNull(cleanedNote, resolvedSuffix).joinToString(" ")
        val matched = me.rerere.rikkahub.data.orbis.pat.OrbisPatEffects.match(scanText, cfg.customKeywords)
        val nowMs = System.currentTimeMillis()
        val pat = me.rerere.ai.ui.OrbisPatMetadata(
            patId = java.util.UUID.randomUUID().toString(),
            actor = "human",
            target = resolvedTarget,
            note = cleanedNote,
            suffix = resolvedSuffix,
            effectId = matched?.spec?.id,
            effectLabel = matched?.spec?.label,
            createdAtMs = nowMs,
            silent = true,
        )
        withContext(Dispatchers.IO) {
            patStore.recordPat(assistantId.toString(), conversationId.toString(), pat)
        }
        appendSilentPatMessage(conversationId, assistantId, pat)

        if (resolvedTarget == "ai") {
            val debounceMs = (cfg.humanPatDebounceSeconds ?: 3).coerceIn(1, 60) * 1000L
            synchronized(humanPatBursts) {
                val existing = humanPatBursts[conversationId]
                val burst = if (existing != null && existing.assistantId == assistantId) {
                    existing.job?.cancel()
                    existing.count += 1
                    existing.latestNote = cleanedNote ?: existing.latestNote
                    existing.latestEffectLabel = matched?.spec?.label ?: existing.latestEffectLabel
                    existing.latestAtMs = nowMs
                    existing
                } else {
                    HumanPatBurst(assistantId, 1, cleanedNote, matched?.spec?.label, nowMs).also {
                        humanPatBursts[conversationId] = it
                    }
                }
                burst.job = appScope.launch(Dispatchers.IO) {
                    delay(debounceMs)
                    val snapshot = synchronized(humanPatBursts) {
                        val cur = humanPatBursts[conversationId]
                        if (cur === burst) {
                            humanPatBursts.remove(conversationId)
                            cur.copy(job = null)
                        } else null
                    } ?: return@launch
                    runCatching { dispatchHumanPatWakeup(conversationId, snapshot) }
                }
            }
        }
        return pat
    }

    private suspend fun dispatchHumanPatWakeup(conversationId: Uuid, burst: HumanPatBurst) {
        val settings = settingsStore.settingsFlow.value
        val assistant = settings.getAssistantById(burst.assistantId) ?: return
        val assistantIdStr = assistant.id.toString()
        val conversationIdStr = conversationId.toString()
        val conv = bodyDriveDecisionConversation(conversationId, assistant.id) ?: return
        val humanName = settings.displaySetting.userNickname.trim()
            .ifBlank { me.rerere.ai.ui.HostUserAddress(settings.displaySetting.hostUserAddress).human }
        val promptText = buildString {
            if (burst.count > 1) append("${humanName}刚刚连拍了你 ${burst.count} 下")
            else append("${humanName}刚刚拍了拍你")
            burst.latestNote?.let { append("「$it」") }
            burst.latestEffectLabel?.let { append("（带特效：$it）") }
            append("。")
        }
        val mode = assistant.wakeupRefusalMode
        val eventId = "pat:${java.util.UUID.randomUUID()}"
        val source = "human_pat.$conversationIdStr"
        val decisionStore = me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionStore.open(context)

        if (mode == me.rerere.rikkahub.data.orbis.sentinel.OrbisWakeupRefusalMode.MUST_REPLY) {
            bindOrbisEvents(setOf(source), OrbisEventBinding(assistantIdStr, conversationIdStr))
            acceptOrbisEvent(OrbisIncomingEvent(
                event_id = eventId,
                source = source,
                text = promptText,
                wake = true,
                occurred_at = burst.latestAtMs,
            ))
            return
        }

        if (!mayRunBodyDriveDecision(conversationId, assistant.id, conv)) return
        val runner = me.rerere.rikkahub.data.orbis.sentinel.ProactiveDecisionRunner(context)
        val adapter = me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelRule(
            id = java.util.UUID.randomUUID().toString(),
            assistantId = assistantIdStr,
            conversationId = conversationIdStr,
            type = me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelType.AGREEMENT,
            prompt = promptText,
        )
        val fp = runner.fingerprint(adapter, conv) ?: return
        val patStore = me.rerere.rikkahub.data.orbis.pat.OrbisPatStore.open(context)
        val nowMs = System.currentTimeMillis()
        val lastHumanMs = conv.currentMessages.lastOrNull {
            it.role == MessageRole.USER && it.orbisEvent == null && it.orbisPat == null &&
                (it.orbisVoiceCallKind == null || it.orbisVoiceCallKind == "turn")
        }?.createdAt?.toInstant(kotlinx.datetime.TimeZone.currentSystemDefault())?.toEpochMilliseconds()
            ?: conv.createAt.toEpochMilli()
        val snap = me.rerere.rikkahub.data.orbis.body.OrbisBodyDeviceObserver.get(context).snapshot(nowMs).snapshotAt(nowMs)
        val stats = decisionStore.statsSince(assistantIdStr, conversationIdStr, lastHumanMs)
        val allowed = if (mode == me.rerere.rikkahub.data.orbis.sentinel.OrbisWakeupRefusalMode.PAT_OR_REPLY) {
            setOf(
                me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.CONTINUE,
                me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.PAT,
            )
        } else {
            setOf(
                me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.CONTINUE,
                me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.PAT,
                me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.NO_ACTION,
            )
        }
        val facts = me.rerere.rikkahub.data.orbis.sentinel.HiddenJudgmentFacts(
            nowMs = nowMs,
            screenState = snap?.screen,
            charging = snap?.charging,
            lastHumanMessageMs = lastHumanMs,
            consecutiveQuietCount = decisionStore.consecutiveQuietCount(assistantIdStr, conversationIdStr, lastHumanMs),
            recentAiPats = patStore.recentAiPats(assistantIdStr, conversationIdStr, 3).map {
                me.rerere.rikkahub.data.orbis.sentinel.RecentAiPatSnippet(it.createdAtMs, it.target, it.note)
            },
            spokeSinceLastHuman = stats.spokeCount,
            patSinceLastHuman = stats.patCount,
            quietSinceLastHuman = stats.quietCount,
            humanWakeupMode = mode,
            allowedChoices = allowed,
            sourceKind = "human_pat",
        )
        val stillActive: () -> Unit = {
            check(mayRunBodyDriveDecision(conversationId, assistant.id, conv)) { "human_pat_context_changed" }
        }
        val choice = withTimeout(90_000) { runner.decideChoice(adapter, conv, facts, stillCurrent = stillActive) }
        val freshConv = bodyDriveDecisionConversation(conversationId, assistant.id) ?: return
        if (runner.fingerprint(adapter, freshConv) != fp) return
        when (choice) {
            me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.CONTINUE -> {
                decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                    eventId = eventId, assistantId = assistantIdStr, conversationId = conversationIdStr,
                    sourceKind = "human_pat", atMs = nowMs, decision = "CONTINUE", excerpt = promptText.take(64),
                ))
                bindOrbisEvents(setOf(source), OrbisEventBinding(assistantIdStr, conversationIdStr))
                acceptOrbisEvent(OrbisIncomingEvent(
                    event_id = eventId,
                    source = source,
                    text = promptText,
                    wake = true,
                    occurred_at = burst.latestAtMs,
                ))
            }
            me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.PAT -> {
                val receipt = withTimeout(90_000) {
                    runner.executeLightweightPat(
                        rule = adapter,
                        conversation = freshConv,
                        facts = facts,
                        appendSilentPat = { pat -> appendSilentPatMessage(conversationId, assistant.id, pat) },
                        stillCurrent = stillActive,
                    )
                }
                decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                    eventId = eventId, assistantId = assistantIdStr, conversationId = conversationIdStr,
                    sourceKind = "human_pat", atMs = nowMs, decision = "PAT",
                    patTarget = receipt?.pat?.target, patNote = receipt?.pat?.note, excerpt = promptText.take(64),
                ))
            }
            me.rerere.rikkahub.data.orbis.sentinel.HiddenWakeupChoice.NO_ACTION -> {
                decisionStore.record(me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionRecord(
                    eventId = eventId, assistantId = assistantIdStr, conversationId = conversationIdStr,
                    sourceKind = "human_pat", atMs = nowMs, decision = "NO_ACTION", excerpt = promptText.take(64),
                ))
            }
            null -> Unit
        }
    }
}

/** Non-consultation human continuations still belong to this companion's own chat and retain local memory. */
internal fun humanContinuationAllowsLocalMemory(isConsultation: Boolean): Boolean = !isConsultation

internal const val STREAMING_JOURNAL_CHECKPOINT_INTERVAL_NANOS = 1_000_000_000L

/**
 * Pure intermediate streaming token chunks keep 10Hz UI updates while bounding disk journal flushes
 * (JSON encode + SHA-256 + atomic write) to 1Hz. Every step finish, tool transition, consultation
 * turn, and first streaming emission flushes immediately.
 */
internal fun shouldPersistStreamingJournalCheckpoint(
    isStreamingProgress: Boolean,
    hasToolTransition: Boolean,
    isConsultationTurn: Boolean,
    lastPersistedNanos: Long,
    nowNanos: Long,
): Boolean = !isStreamingProgress ||
    hasToolTransition ||
    isConsultationTurn ||
    lastPersistedNanos == 0L ||
    nowNanos - lastPersistedNanos >= STREAMING_JOURNAL_CHECKPOINT_INTERVAL_NANOS

/** Show only errors belonging to this conversation plus global errors without a conversation target. */
internal fun filterChatErrorsForConversation(
    errors: List<ChatError>,
    conversationId: Uuid,
): List<ChatError> = errors.filter { it.conversationId == null || it.conversationId == conversationId }
