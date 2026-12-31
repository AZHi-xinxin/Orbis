package me.rerere.rikkahub.data.ai.reasoning

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.GenerationChunk
import me.rerere.rikkahub.data.ai.GenerationLoop
import me.rerere.rikkahub.data.ai.legacyMemoryEnabled
import me.rerere.rikkahub.data.ai.transformers.OrbisContextPruningTransformer
import me.rerere.rikkahub.data.ai.transformers.OrbisEventTransformer
import me.rerere.rikkahub.data.ai.transformers.OrbisQuotedReplyTransformer
import me.rerere.rikkahub.data.ai.transformers.OrbisUserMessageTimeTransformer
import me.rerere.rikkahub.data.ai.transformers.PlaceholderTransformer
import me.rerere.rikkahub.data.ai.transformers.PromptInjectionTransformer
import me.rerere.rikkahub.data.ai.transformers.TemplateTransformer
import me.rerere.rikkahub.data.ai.transformers.ThinkTagTransformer
import me.rerere.rikkahub.data.ai.transformers.TimeReminderTransformer
import me.rerere.rikkahub.data.ai.transformers.WorkspaceReminderTransformer
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.repository.MemoryRepository
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import kotlin.uuid.Uuid

internal data class OrbisReasoningOptimizationProgress(
    val completedMessages: Int,
    val totalMessages: Int,
    val currentBatch: Int,
    val totalBatches: Int,
    val statusText: String,
)

internal data class OrbisReasoningOptimizationRunResult(
    val batch: OrbisReasoningUndoBatch?,
    val partial: Boolean = false,
    val cancelled: Boolean = false,
    val errorMessage: String? = null,
    val resumeCheckpoint: OrbisReasoningResumeCheckpoint? = null,
    val incompleteTargetCount: Int = 0,
    val skippedConflictPartCount: Int = 0,
    val totalPlannedMessages: Int = 0,
    val totalCompletedMessages: Int = 0,
    val totalSkippedExternalMessages: Int = 0,
)

/**
 * Pure per-message batch commit tracker: validates which requested part indices were actually
 * committed for each target, tracks externally conflicted parts separately (never marking them
 * completed), updates remaining per-part specs immediately after each target commit, and marks
 * a message completed ONLY when all of its requested parts were actually committed by this run.
 */
internal class OrbisReasoningBatchProgressTracker(
    plannedTargets: List<OrbisReasoningOptimizeTarget>,
    priorCompletedIds: List<Uuid> = emptyList(),
    priorSkippedExternalIds: List<Uuid> = emptyList(),
) {
    private val remainingPartsByMsg = LinkedHashMap<Uuid, MutableList<OrbisReasoningOptimizePartTarget>>().apply {
        for (target in plannedTargets) {
            put(target.messageId, target.parts.toMutableList())
        }
    }
    private val completedInRun = LinkedHashSet<Uuid>()
    private val conflictedInRun = LinkedHashSet<Uuid>()
    private val priorSkippedExternal = priorSkippedExternalIds.distinct().toSet()
    private val priorCompleted = priorCompletedIds.distinct().filterNot { it in priorSkippedExternal }

    val completedInRunCount: Int get() = completedInRun.size
    val totalCompletedCount: Int get() = (priorCompleted + completedInRun).distinct().count { it !in conflictedInRun && it !in priorSkippedExternal }
    val remainingTargetCount: Int get() = remainingPartsByMsg.size
    val skippedExternalCount: Int get() = (priorSkippedExternal + conflictedInRun).size

    fun recordCommittedParts(messageId: Uuid, committedPartIndices: Collection<Int>): Boolean {
        val pending = remainingPartsByMsg[messageId] ?: return false
        val committedSet = committedPartIndices.toSet()
        pending.removeAll { it.partIndex in committedSet }
        if (pending.isEmpty()) {
            remainingPartsByMsg.remove(messageId)
            if (messageId !in conflictedInRun && messageId !in priorSkippedExternal) {
                completedInRun.add(messageId)
                return true
            }
        }
        return false
    }

    fun recordSkippedConflictParts(messageId: Uuid, conflictPartIndices: Collection<Int>) {
        if (conflictPartIndices.isEmpty()) return
        val pending = remainingPartsByMsg[messageId] ?: return
        val conflictSet = conflictPartIndices.toSet()
        if (pending.removeAll { it.partIndex in conflictSet }) {
            conflictedInRun.add(messageId)
            completedInRun.remove(messageId)
            if (pending.isEmpty()) {
                remainingPartsByMsg.remove(messageId)
            }
        }
    }

    fun buildCheckpoint(
        conversationId: Uuid,
        assistantId: Uuid,
        scope: OrbisReasoningOptimizeScope,
        includeAllHistory: Boolean,
        recentCount: Int,
        targetModelFilter: OrbisReasoningTargetModelFilter,
        originalTotalMessages: Int,
        nowMs: Long = System.currentTimeMillis(),
        runId: String = "",
        contextMode: OrbisReasoningContextMode = OrbisReasoningContextMode.FULL_CONTEXT,
    ): OrbisReasoningResumeCheckpoint? {
        if (remainingPartsByMsg.isEmpty()) return null
        val specs = remainingPartsByMsg.entries.mapNotNull { (msgId, parts) ->
            if (parts.isEmpty()) null
            else OrbisReasoningResumeTargetSpec(
                messageId = msgId.toString(),
                partIndices = parts.map { it.partIndex },
                expectedRevisions = parts.associate { it.partIndex to it.expectedRevision },
            )
        }
        if (specs.isEmpty()) return null
        val skippedExternal = (priorSkippedExternal + conflictedInRun).distinct()
        val skippedSet = skippedExternal.toSet()
        val completed = (priorCompleted + completedInRun).distinct().filterNot { it in skippedSet }
        return OrbisReasoningResumeCheckpoint(
            conversationId = conversationId.toString(),
            assistantId = assistantId.toString(),
            scope = scope,
            includeAllHistory = includeAllHistory,
            recentCount = recentCount,
            targetModelFilter = targetModelFilter,
            originalTotalMessages = maxOf(originalTotalMessages, completed.size + specs.size),
            completedMessageIds = completed.map { it.toString() },
            remainingMessageIds = specs.map { it.messageId },
            remainingTargets = specs,
            updatedAtMs = nowMs,
            runId = runId,
            skippedExternalMessageIds = skippedExternal.map { it.toString() },
            contextMode = contextMode,
        )
    }
}

/**
 * Executes a silent shadow-turn reasoning polish using the current conversation's OWN AI model,
 * full context, system prompt, world book, and memories—never delegating to an external model
 * and never inserting polish prompts/replies into visible `message_node` chat history.
 */
internal class OrbisReasoningOptimizationRunner(
    private val context: Context,
    private val generationLoop: GenerationLoop,
    private val json: Json,
    private val memoryRepo: MemoryRepository,
    private val workspaceRepo: WorkspaceRepository,
    private val templateTransformer: TemplateTransformer,
) {
    fun resolveModelAndAssistant(
        settings: Settings,
        conversation: Conversation,
    ): Pair<Assistant, Model> {
        val assistant = settings.assistants.singleOrNull { it.id == conversation.assistantId }
            ?: error("找不到当前对话对应的助手配置。")
        val modelId = assistant.chatModelId ?: settings.chatModelId
        val model = settings.findModelById(modelId)
            ?: error("当前助手未配置可用的聊天模型。")
        val provider = model.findProvider(settings.providers)
            ?: error("找不到当前模型所属的供应商配置。")
        check(provider.enabled) { "当前模型所属供应商已禁用，请先启用后再优化思考链。" }
        return assistant to model
    }

    fun resolveArchivedExcludedMessageIds(conversation: Conversation): Set<Uuid> {
        val messages = conversation.currentMessages
        if (messages.isEmpty()) return emptySet()
        val excluded = mutableSetOf<Uuid>()
        runCatching {
            val segState = me.rerere.rikkahub.data.ai.segmentarchive.AndroidSegmentArchive
                .open(context, conversation.assistantId, conversation.id)
                .snapshot()
            for (record in segState.archives) {
                if (record.restored) continue
                val range = me.rerere.rikkahub.data.ai.segmentarchive.segmentArchiveMatchRange(messages, record)
                    ?: continue
                for (idx in range) {
                    excluded.add(messages[idx].id)
                }
            }
        }
        runCatching {
            val archives = me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore(context)
                .indexes(conversation.assistantId.toString())
                .filter { it.conversation == conversation.id.toString() }
            for (archive in archives) {
                if (me.rerere.rikkahub.data.orbis.tabletop.archiveProjectionReason(messages, archive) == "ready_to_exclude") {
                    for (idStr in archive.sourceDigests.keys) {
                        runCatching { Uuid.parse(idStr) }.getOrNull()?.let(excluded::add)
                    }
                }
            }
        }
        return excluded
    }

    suspend fun run(
        settings: Settings,
        initialConversation: Conversation,
        scope: OrbisReasoningOptimizeScope,
        includeAllHistory: Boolean = false,
        recentCount: Int = ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT,
        specificMessageIds: List<Uuid> = emptyList(),
        targetModelFilter: OrbisReasoningTargetModelFilter = OrbisReasoningTargetModelFilter.ALL_MODELS,
        contextMode: OrbisReasoningContextMode = OrbisReasoningContextMode.FULL_CONTEXT,
        readLatestConversation: suspend () -> Conversation?,
        commitMessageTransform: suspend (Uuid, (UIMessage) -> UIMessage) -> UIMessage,
        onProgress: (OrbisReasoningOptimizationProgress) -> Unit = {},
        resumePriorCompletedIds: List<Uuid> = emptyList(),
        resumePriorSkippedExternalIds: List<Uuid> = emptyList(),
        resumeOriginalTotalMessages: Int? = null,
        resumeOriginalScope: OrbisReasoningOptimizeScope? = null,
        resumeOriginalIncludeAll: Boolean? = null,
        resumeOriginalRecentCount: Int? = null,
        resumeAllowlist: Map<Uuid, OrbisReasoningResumeTargetSpec>? = null,
        resumeRunId: String? = null,
        onPartsCommitted: (Int) -> Unit = {},
        onCheckpointUpdated: suspend (OrbisReasoningResumeCheckpoint) -> Unit = {},
        onCheckpointCleared: suspend () -> Unit = {},
    ): OrbisReasoningOptimizationRunResult {
        val (originalAssistant, originalModel) = resolveModelAndAssistant(settings, initialConversation)
        val modelIdMap = settings.providers
            .flatMap { it.models }
            .associate { it.id to it.modelId }
        val effectiveScope = if (scope == OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT && includeAllHistory) {
            OrbisReasoningOptimizeScope.CONVERSATION_ALL
        } else {
            scope
        }
        val excludedArchived = if (effectiveScope == OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES) {
            emptySet()
        } else {
            resolveArchivedExcludedMessageIds(initialConversation)
        }
        val plan = planReasoningOptimizationTargets(
            conversation = initialConversation,
            activeModelId = originalModel.modelId,
            modelIdLookup = modelIdMap::get,
            scope = effectiveScope,
            recentCount = recentCount,
            specificMessageIds = specificMessageIds,
            targetModelFilter = targetModelFilter,
            excludedMessageIds = excludedArchived,
            resumeAllowlist = resumeAllowlist,
        )
        check(!plan.isEmpty) {
            when {
                plan.skippedAlreadyEditedCount > 0 || plan.skippedToolOrSentinelCount > 0 ->
                    "当前上下文里符合条件的未整理思考链已处理过（如需重整已整理、工具轮或哨兵轮，请勾选「包含已整理、工具轮与哨兵轮」）。"
                plan.skippedSignedOrForeignCount > 0 && targetModelFilter == OrbisReasoningTargetModelFilter.DEEPSEEK_ONLY ->
                    "当前上下文里没有符合条件的 DeepSeek 思考链（已跳过 ${plan.skippedSignedOrForeignCount} 条其他模型记录；可切回「全部模型」）。"
                else -> "当前上下文范围内没有需要整理的思考链。"
            }
        }

        val batches = partitionOptimizationBatches(plan.targets)
        val lightweight = contextMode == OrbisReasoningContextMode.LIGHTWEIGHT_NEARBY
        val memories = if (lightweight || !legacyMemoryEnabled(originalAssistant.enableMemory)) {
            emptyList()
        } else if (originalAssistant.useGlobalMemory) {
            memoryRepo.getGlobalMemories()
        } else {
            memoryRepo.getMemoriesOfAssistant(originalAssistant.id.toString())
        }

        val useToolCommit = ModelAbility.TOOL in originalModel.abilities
        val shadowAssistant = originalAssistant.copy(
            streamOutput = true,
            enableWebSearch = false,
        )
        val loop = generationLoop

        val allUndoEntries = mutableListOf<OrbisReasoningUndoEntry>()
        val optimizedMsgIds = linkedSetOf<Uuid>()
        var optimizedPartsCount = 0
        var skippedConflictPartsCount = 0
        var partial = false
        var wasCancelled = false
        var failureMessage: String? = null

        val effectiveRunId = resumeRunId?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        val allPlannedIds = plan.targets.map { it.messageId }
        val priorCompletedIds = resumePriorCompletedIds.distinct()
        val isResumeRun = priorCompletedIds.isNotEmpty() || resumeOriginalTotalMessages != null || resumeAllowlist != null
        val displayTotalMessages = maxOf(
            resumeOriginalTotalMessages ?: 0,
            (priorCompletedIds + resumePriorSkippedExternalIds + allPlannedIds).distinct().size,
        )
        val checkpointScope = resumeOriginalScope ?: effectiveScope
        val checkpointIncludeAll = resumeOriginalIncludeAll ?: includeAllHistory
        val checkpointRecentCount = resumeOriginalRecentCount ?: recentCount
        val tracker = OrbisReasoningBatchProgressTracker(
            plannedTargets = plan.targets,
            priorCompletedIds = priorCompletedIds,
            priorSkippedExternalIds = resumePriorSkippedExternalIds,
        )

        fun buildCheckpoint(nowMs: Long = System.currentTimeMillis()): OrbisReasoningResumeCheckpoint? =
            tracker.buildCheckpoint(
                conversationId = initialConversation.id,
                assistantId = originalAssistant.id,
                scope = checkpointScope,
                includeAllHistory = checkpointIncludeAll,
                recentCount = checkpointRecentCount,
                targetModelFilter = targetModelFilter,
                originalTotalMessages = displayTotalMessages,
                nowMs = nowMs,
                runId = effectiveRunId,
                contextMode = contextMode,
            )

        // Persist initial plan immediately so even an interruption during batch 1 can resume cleanly.
        buildCheckpoint()?.let { runCatching { onCheckpointUpdated(it) } }

        try {
            for ((batchIdx, batchTargets) in batches.withIndex()) {
                currentCoroutineContext().ensureActive()
                val overallCompleted = tracker.totalCompletedCount
                val statusLabel = if (isResumeRun) {
                    "正在由 ${originalAssistant.name} 继续整理思考链（剩余第 ${batchIdx + 1}/${batches.size} 批，总进度 $overallCompleted/$displayTotalMessages 条）…"
                } else {
                    "正在由 ${originalAssistant.name} 整理思考链（第 ${batchIdx + 1}/${batches.size} 批，已完成 ${tracker.completedInRunCount}/${plan.totalMessageCount} 条）…"
                }
                onProgress(
                    OrbisReasoningOptimizationProgress(
                        completedMessages = overallCompleted,
                        totalMessages = displayTotalMessages,
                        currentBatch = batchIdx + 1,
                        totalBatches = batches.size,
                        statusText = statusLabel,
                    )
                )

                val latestConv = readLatestConversation() ?: initialConversation
                val history = if (lightweight) {
                    buildLightweightShadowHistory(latestConv, batchTargets)
                } else {
                    sanitizedShadowHistory(latestConv)
                }
                val prompt = buildShadowReasoningPolishPrompt(
                    batch = batchTargets,
                    batchIndex = batchIdx,
                    totalBatches = batches.size,
                    useToolCommit = useToolCommit,
                )

                var toolCapturedEdits: List<ParsedPolishEdit> = emptyList()
                val commitTool = createShadowPolishCommitTool(batchTargets) { parsed ->
                    if (parsed.isNotEmpty()) {
                        toolCapturedEdits = parsed
                    }
                }

                val shadowMessages = history + UIMessage.user(prompt).copy(isSynthetic = true)
                var latestMessagesSnapshot: List<UIMessage> = emptyList()
                var terminalText = ""

                loop.generateText(
                    settings = settings.copy(
                        networkSetting = settings.networkSetting.copy(enableAutoRetry = false)
                    ),
                    model = originalModel,
                    messages = shadowMessages,
                    assistant = shadowAssistant,
                    memories = memories,
                    tools = if (useToolCommit) listOf(commitTool) else emptyList(),
                    maxSteps = 1,
                    maxAutomaticContinuations = 0,
                    conversationId = latestConv.id,
                    conversationSystemPrompt = latestConv.customSystemPrompt,
                    orbisPrompt = latestConv.orbisPrompt,
                    conversationModeInjectionIds = latestConv.modeInjectionIds,
                    conversationLorebookIds = if (lightweight) emptySet() else latestConv.lorebookIds,
                    workspaceCwd = if (lightweight) null else latestConv.workspaceCwd,
                    inputTransformers = buildList {
                        add(
                            OrbisContextPruningTransformer(
                                me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(
                                    context,
                                    originalAssistant.id,
                                    latestConv.id,
                                )
                            )
                        )
                        add(TimeReminderTransformer)
                        add(PromptInjectionTransformer)
                        add(PlaceholderTransformer)
                        add(OrbisEventTransformer)
                        add(templateTransformer)
                        if (!lightweight) {
                            add(WorkspaceReminderTransformer(workspaceRepo))
                        }
                        add(OrbisQuotedReplyTransformer)
                        add(OrbisUserMessageTimeTransformer)
                    },
                    outputTransformers = listOf(ThinkTagTransformer),
                    initialContextEpoch = latestConv.compactionEpoch,
                    readOnlyLocalMemory = true,
                    emitTerminalEvidence = true,
                    wakeSource = "hidden_decision",
                ).collect { chunk ->
                    when (chunk) {
                        is GenerationChunk.DurableBoundary -> {
                            chunk.result.complete(Unit)
                        }
                        is GenerationChunk.Messages -> {
                            latestMessagesSnapshot = chunk.messages
                        }
                        is GenerationChunk.TerminalResponse -> {
                            terminalText = chunk.evidence.text
                        }
                        else -> Unit
                    }
                }

                val parsedEdits = if (toolCapturedEdits.isNotEmpty()) {
                    toolCapturedEdits
                } else {
                    val candidateText = terminalText.ifBlank {
                        latestMessagesSnapshot
                            .lastOrNull { it.role == MessageRole.ASSISTANT }
                            ?.parts
                            ?.filterIsInstance<UIMessagePart.Text>()
                            ?.joinToString("\n") { it.text }
                            .orEmpty()
                    }
                    parsePolishEditsPayload(candidateText, batchTargets, json)
                }

                // Commit validated edits per message inside Room transaction with CAS revision check:
                // any part edited concurrently in another window/tool is preserved untouched and NEVER
                // counted as completed or added to undo.
                val editsByMsg = parsedEdits.groupBy { it.messageId }
                for (target in batchTargets) {
                    val requestedParts = target.parts.map { it.partIndex }.toSet()
                    val expectedRevByPart = target.parts.associate { it.partIndex to it.expectedRevision }
                    val msgEdits = editsByMsg[target.messageId]
                        .orEmpty()
                        .filter { it.partIndex in requestedParts }
                        .distinctBy { it.partIndex }
                    if (msgEdits.isEmpty()) continue
                    var capturedBefore: UIMessage? = null
                    var lastCasResult: ShadowPolishCasResult? = null
                    val updated = commitMessageTransform(target.messageId) { currentMsg ->
                        capturedBefore = currentMsg
                        val cas = applyShadowPolishEditsWithCas(
                            message = currentMsg,
                            edits = msgEdits,
                            editorModelId = originalModel.modelId,
                            reason = "当前 AI 整理思考链",
                            expectedRevisions = expectedRevByPart,
                            optimizeRunId = effectiveRunId,
                        )
                        lastCasResult = cas
                        cas.message
                    }
                    val before = capturedBefore
                    val casResult = lastCasResult
                    val skippedConflicts = casResult?.skippedConflictPartIndices.orEmpty()
                    if (skippedConflicts.isNotEmpty()) {
                        skippedConflictPartsCount += skippedConflicts.size
                        tracker.recordSkippedConflictParts(target.messageId, skippedConflicts)
                    }
                    val actuallyCommittedParts = mutableListOf<Int>()
                    if (before != null && casResult != null) {
                        val appliedSet = casResult.appliedPartIndices.toSet()
                        for (edit in msgEdits) {
                            if (edit.partIndex !in appliedSet) continue
                            captureReasoningUndoEntry(before, updated, edit.partIndex)?.let { entry ->
                                allUndoEntries.add(entry)
                                actuallyCommittedParts.add(edit.partIndex)
                            }
                        }
                    }
                    if (actuallyCommittedParts.isNotEmpty()) {
                        onPartsCommitted(actuallyCommittedParts.size)
                        optimizedMsgIds.add(target.messageId)
                        optimizedPartsCount += actuallyCommittedParts.size
                        tracker.recordCommittedParts(target.messageId, actuallyCommittedParts)
                        // Persist checkpoint immediately after each committed message so a crash
                        // before the batch finishes never loses per-message progress.
                        val nextCp = buildCheckpoint()
                        if (nextCp != null) {
                            runCatching { onCheckpointUpdated(nextCp) }
                        }
                    } else if (skippedConflicts.isNotEmpty()) {
                        val nextCp = buildCheckpoint()
                        if (nextCp != null) runCatching { onCheckpointUpdated(nextCp) }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            wasCancelled = true
            partial = true
            val cp = buildCheckpoint()
            withContext(NonCancellable) {
                if (cp != null) runCatching { onCheckpointUpdated(cp) }
            }
        } catch (err: Throwable) {
            partial = tracker.completedInRunCount > 0 || priorCompletedIds.isNotEmpty()
            failureMessage = err.message?.takeIf { it.isNotBlank() } ?: "思考链整理中途中断，可从断点继续。"
            val cp = buildCheckpoint()
            if (cp != null) runCatching { onCheckpointUpdated(cp) }
        }

        val remainingCheckpoint = buildCheckpoint()
        val incompleteRemaining = tracker.remainingTargetCount
        val totalSkippedExternal = tracker.skippedExternalCount
        val totalCompletedAcrossTask = tracker.totalCompletedCount
        val undoBatch = if (allUndoEntries.isNotEmpty()) {
            OrbisReasoningUndoBatch(
                batchId = Uuid.random().toString(),
                conversationId = initialConversation.id,
                createdAtMs = System.currentTimeMillis(),
                scope = checkpointScope,
                includeAllHistory = checkpointIncludeAll,
                recentCount = checkpointRecentCount,
                requestedMessageIds = (priorCompletedIds + specificMessageIds.ifEmpty { allPlannedIds }).distinct(),
                entries = allUndoEntries,
                optimizedMessageCount = optimizedMsgIds.size,
                optimizedPartCount = optimizedPartsCount,
                skippedCount = plan.skippedSignedOrForeignCount,
                undone = false,
                targetModelFilter = targetModelFilter,
                totalPlannedMessages = displayTotalMessages,
                remainingMessageCount = incompleteRemaining,
                partial = partial || remainingCheckpoint != null || skippedConflictPartsCount > 0 || totalSkippedExternal > 0,
                skippedConflictPartCount = skippedConflictPartsCount,
                completedMessageCount = tracker.completedInRunCount,
                contextMode = contextMode,
            )
        } else {
            null
        }

        if (!wasCancelled && failureMessage == null && undoBatch == null) {
            if (remainingCheckpoint == null && skippedConflictPartsCount > 0) {
                runCatching { onCheckpointCleared() }
                return OrbisReasoningOptimizationRunResult(
                    batch = null,
                    partial = priorCompletedIds.isNotEmpty() || totalSkippedExternal > 0,
                    cancelled = false,
                    errorMessage = "目标思考链在整理期间已被其他修改更新，已保留最新内容（未覆盖）。",
                    resumeCheckpoint = null,
                    incompleteTargetCount = 0,
                    skippedConflictPartCount = skippedConflictPartsCount,
                    totalPlannedMessages = displayTotalMessages,
                    totalCompletedMessages = totalCompletedAcrossTask,
                    totalSkippedExternalMessages = totalSkippedExternal,
                )
            }
            return OrbisReasoningOptimizationRunResult(
                batch = null,
                partial = priorCompletedIds.isNotEmpty() || totalSkippedExternal > 0,
                cancelled = false,
                errorMessage = "本轮整理未能生成有效的思考链替换内容，请稍后重试。",
                resumeCheckpoint = remainingCheckpoint,
                incompleteTargetCount = incompleteRemaining,
                skippedConflictPartCount = skippedConflictPartsCount,
                totalPlannedMessages = displayTotalMessages,
                totalCompletedMessages = totalCompletedAcrossTask,
                totalSkippedExternalMessages = totalSkippedExternal,
            )
        }

        if (!wasCancelled && failureMessage == null && remainingCheckpoint == null) {
            runCatching { onCheckpointCleared() }
        } else if (!wasCancelled && failureMessage == null && remainingCheckpoint != null) {
            runCatching { onCheckpointUpdated(remainingCheckpoint) }
        }

        return OrbisReasoningOptimizationRunResult(
            batch = undoBatch,
            partial = partial || remainingCheckpoint != null || skippedConflictPartsCount > 0 || totalSkippedExternal > 0,
            cancelled = wasCancelled,
            errorMessage = failureMessage,
            resumeCheckpoint = remainingCheckpoint,
            incompleteTargetCount = incompleteRemaining,
            skippedConflictPartCount = skippedConflictPartsCount,
            totalPlannedMessages = displayTotalMessages,
            totalCompletedMessages = totalCompletedAcrossTask,
            totalSkippedExternalMessages = totalSkippedExternal,
        )
    }

    private fun createShadowPolishCommitTool(
        batchTargets: List<OrbisReasoningOptimizeTarget>,
        onParsed: (List<ParsedPolishEdit>) -> Unit,
    ): Tool = Tool(
        name = ORBIS_REASONING_POLISH_COMMIT_TOOL_NAME,
        description = "提交本批整理完成的历史思考链（仅内部静默整理使用）。",
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    put("edits", buildJsonObject {
                        put("type", "array")
                        put("description", "本批待提交的思考链整理条目列表。")
                        put("items", buildJsonObject {
                            put("type", "object")
                            put("properties", buildJsonObject {
                                put("message_id", buildJsonObject {
                                    put("type", "string")
                                    put("description", "目标消息的完整 UUID。")
                                })
                                put("part_index", buildJsonObject {
                                    put("type", "integer")
                                    put("minimum", 0)
                                    put("description", "该消息内思考链片段序号（从 0 起）。")
                                })
                                put("reasoning", buildJsonObject {
                                    put("type", "string")
                                    put("description", "整理后的自然真实思考内容。")
                                })
                            })
                            put("required", buildJsonArray {
                                add(JsonPrimitive("message_id"))
                                add(JsonPrimitive("part_index"))
                                add(JsonPrimitive("reasoning"))
                            })
                        })
                    })
                },
                required = listOf("edits"),
            )
        },
        execute = { args ->
            val raw = args.toString()
            val parsed = parsePolishEditsPayload(raw, batchTargets, json)
            onParsed(parsed)
            listOf(
                UIMessagePart.Text(
                    buildJsonObject {
                        put("ok", parsed.isNotEmpty())
                        put("accepted", parsed.size)
                    }.toString()
                )
            )
        },
    )

    private fun sanitizedShadowHistory(conversation: Conversation): List<UIMessage> =
        conversation.currentMessages
            .filterNot { it.isSynthetic || it.orbisRecalled }
            .map { message ->
                message.copy(
                    parts = message.parts.mapNotNull { part ->
                        when (part) {
                            is UIMessagePart.Text, is UIMessagePart.Reasoning -> part
                            is UIMessagePart.Tool -> part.copy(
                                output = part.output.filterIsInstance<UIMessagePart.Text>()
                            )
                            else -> null
                        }
                    }
                )
            }
}
