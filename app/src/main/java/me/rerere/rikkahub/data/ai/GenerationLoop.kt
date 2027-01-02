package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.ai.mcp.matchesMcpModelName
import me.rerere.rikkahub.data.ai.mcp.withMcpModelNames

import me.rerere.ai.ui.projectHumanThoughts

import me.rerere.ai.ui.recallModelInput

import me.rerere.rikkahub.data.model.ChatAudioRoute
import me.rerere.rikkahub.data.model.callNativeAudioActive
import me.rerere.rikkahub.data.model.chatAudioRoute
import me.rerere.rikkahub.data.model.appendMimickedToolSummaryWarning
import me.rerere.rikkahub.data.model.detectMimickedClearedToolSummary
import me.rerere.rikkahub.data.model.projectDeletedToolBriefReceipts
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts

import android.content.Context
import android.util.Log
import me.rerere.rikkahub.data.ai.mcp.withMcpFailureDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.recordStepUsage
import me.rerere.rikkahub.data.ai.approval.awaitHostApproval
import me.rerere.rikkahub.data.ai.approval.approvalInputFingerprint
import me.rerere.rikkahub.data.ai.approval.matchesHostApproval
import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.orbis.body.withBodyDriveHistory
import me.rerere.rikkahub.data.orbis.boundary.selectModelTools
import me.rerere.ai.provider.Provider
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.withoutDeletedToolRecordData
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.handleTextGenerationResult
import me.rerere.ai.ui.finishReasoning
import me.rerere.rikkahub.data.ai.compaction.COMPACT_TOOL_NAME
import me.rerere.rikkahub.data.ai.compaction.ConversationCompactionControl
import me.rerere.rikkahub.data.ai.compaction.CompactionReplacement
import me.rerere.rikkahub.data.ai.compaction.AppliedCompaction
import me.rerere.rikkahub.data.ai.compaction.PreparedCompaction
import me.rerere.rikkahub.data.ai.compaction.buildCompactionReplacement
import me.rerere.rikkahub.data.ai.compaction.compactionError
import me.rerere.rikkahub.data.ai.compaction.estimateCurrentContext
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.ai.compaction.prepareCompaction
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkahub.data.ai.transformers.MessageTransformer
import me.rerere.rikkahub.data.ai.transformers.OutputMessageTransformer
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.hasInlineImageParts
import me.rerere.rikkahub.data.ai.transformers.onGenerationFinish
import me.rerere.rikkahub.data.ai.transformers.transforms
import me.rerere.rikkahub.data.ai.transformers.visualTransforms
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.db.MessageNodeCapacityException
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.OrbisConversationPrompt
import me.rerere.rikkahub.data.model.appendOrbisConversationPrompt
import me.rerere.rikkahub.utils.takeAtCodePointBoundary
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.time.Clock
import kotlin.uuid.Uuid

private const val TAG = "GenerationHandler"
private const val MAX_TOOL_OUTPUT_CHARS = 32 * 1024
private const val TOOL_OUTPUT_PREVIEW_CHARS = 4 * 1024
private const val MAX_PROVIDER_NETWORK_RETRIES = 3
private const val INITIAL_PROVIDER_RETRY_DELAY_MS = 1_000L

private class StreamChunkHandlingException(cause: Throwable) : RuntimeException(cause)

/** Storage failures must escape tool error handling: another external action is not safe. */
internal class GenerationDurabilityException(cause: Throwable) :
    IllegalStateException("本轮记录未能安全保存，已停止继续调用；请勿重复执行结果未知的工具。", cause)

internal class GenerationToolOutcomeUnknownException(
    failure: me.rerere.rikkahub.data.ai.mcp.McpToolCallFailure? = null,
    capacityFailure: MessageNodeCapacityException? = null,
) : IllegalStateException(
    failure?.message ?: "工具已开始但未收到可靠结果，后续调用已暂停；请核对外部结果，不要直接重试。",
    failure ?: capacityFailure,
)

/**
 * A tool-owned, side-effect-free preflight rejected the request before its mutation callback.
 * [publicReason] is deliberately supplied by the tool and must be safe to show to the model.
 */
internal class ToolRejectedBeforeExecutionException(
    val publicReason: String,
    cause: Throwable? = null,
) : IllegalArgumentException("Tool request was rejected before execution", cause)

internal const val STREAMING_VISUAL_EMISSION_INTERVAL_NANOS = 100_000_000L

internal fun shouldEmitStreamingVisualProgress(
    pluginChecksActive: Boolean,
    lastVisualEmissionNanos: Long,
    nowNanos: Long,
): Boolean = !pluginChecksActive && (
    lastVisualEmissionNanos == 0L ||
        nowNanos - lastVisualEmissionNanos >= STREAMING_VISUAL_EMISSION_INTERVAL_NANOS
)

internal fun toolOutcomeIsUnknown(
    executionStarted: Boolean,
    durableCheckpoints: Boolean,
    failure: Throwable,
): Boolean = executionStarted && failure !is ToolRejectedBeforeExecutionException &&
    (durableCheckpoints || failure is MessageNodeCapacityException)

internal fun rejectedToolPayload(failure: ToolRejectedBeforeExecutionException) = buildJsonObject {
    put("status", JsonPrimitive("failed"))
    put("reason_code", JsonPrimitive("tool_rejected_before_execution"))
    put("execution_performed", JsonPrimitive(false))
    put("message", JsonPrimitive(failure.publicReason.ifBlank {
        "工具在写入前拒绝了请求；请核对当前参数后再试。"
    }.take(300)))
}

/** Keep sanitized MCP diagnostics on the non-checkpoint tool-result path too.
 * Other exception messages may contain upstream bodies or credentials. */
internal fun generationToolFailurePayload(failure: Throwable): JsonObject {
    if (failure is ToolRejectedBeforeExecutionException) return rejectedToolPayload(failure)
    return buildJsonObject {
        if (failure is me.rerere.rikkahub.data.ai.mcp.McpToolCallFailure) {
            put("error", JsonPrimitive(failure.message))
            put("status", JsonPrimitive("failed"))
            put("reason_code", JsonPrimitive(failure.code))
            put("phase", JsonPrimitive("mcp_tools_call"))
            put("http_status", failure.httpStatus?.let(::JsonPrimitive) ?: JsonNull)
            put("rpc_code", failure.rpcCode?.let(::JsonPrimitive) ?: JsonNull)
            put("rpc_message", failure.rpcMessage?.let(::JsonPrimitive) ?: JsonNull)
            put("elapsed_ms", JsonPrimitive(failure.elapsedMs))
            put("execution_performed", JsonNull)
            put("automatic_retry", JsonPrimitive(false))
        } else {
            put("error", JsonPrimitive("工具未完成 [${failure.javaClass.simpleName}]。目标、权限或参数可能已变化；请检查工具设置。"))
        }
    }
}

@Serializable
sealed interface GenerationChunk {
    data class Messages(
        val messages: List<UIMessage>,
        val contextEpoch: Long? = null,
        val isStreamingProgress: Boolean = false,
    ) : GenerationChunk
    data class DurableBoundary(
        val messages: List<UIMessage>,
        val contextEpoch: Long,
        val toolCallId: String? = null,
        val toolName: String? = null,
        val toolCompleted: Boolean? = null,
        val result: CompletableDeferred<Unit>,
    ) : GenerationChunk
    data class CompactionCommit(
        val before: List<UIMessage>,
        val replacement: CompactionReplacement,
        val contextEpoch: Long,
        val result: CompletableDeferred<AppliedCompaction>,
    ) : GenerationChunk
    /** Consultation-only opt-in. Consumers must wait for their final durable commit. */
    data class TerminalResponse(val evidence: GenerationTerminalEvidence) : GenerationChunk
    /** Host capacity pause only; never a provider terminal/completion claim. */
    data object HistoryBudgetStop : GenerationChunk
    /** Completed tool results have no next request because the host step budget is exhausted. */
    data object ToolStepLimitStop : GenerationChunk
    /** AI intentionally ended the turn after delivering a successful voice note with finish_turn=true. */
    data object VoiceNoteTurnStop : GenerationChunk
}

class GenerationLoop(
    private val context: Context,
    private val providerManager: ProviderManager,
    private val json: Json,
    private val localMemory: me.rerere.rikkahub.data.orbis.memory.OrbisMemoryRuntime? = null,
    private val observation: me.rerere.rikkahub.data.orbis.observation.AiObservationRuntime? = null,
    private val bodyStatus: me.rerere.rikkahub.data.orbis.body.BodyStatusRuntime? = null,
    private val readRecallState: (suspend (Uuid, Uuid) -> List<UIMessage>)? = null,
    private val persistToolImages: suspend (List<UIMessagePart>) -> List<UIMessagePart> = { parts ->
        org.koin.java.KoinJavaComponent.getKoin()
            .get<me.rerere.rikkahub.data.files.FilesManager>().localizeInlineImages(parts)
    },
) {
    fun generateText(
        settings: Settings,
        model: Model,
        messages: List<UIMessage>,
        inputTransformers: List<InputMessageTransformer> = emptyList(),
        outputTransformers: List<OutputMessageTransformer> = emptyList(),
        assistant: Assistant,
        memories: List<AssistantMemory>? = null,
        tools: List<Tool> = emptyList(),
        maxSteps: Int = 256,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        boundaryRecoveryRevision: Long? = null,
        boundaryWakePermit: me.rerere.rikkahub.data.orbis.boundary.BoundaryWakePermit? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        orbisPrompt: OrbisConversationPrompt = OrbisConversationPrompt(),
        compactionControl: ConversationCompactionControl? = null,
        initialContextEpoch: Long = 0,
        includeCompactionReminder: Boolean = false,
        durableCheckpoints: Boolean = false,
        stopOnUnknownToolOutcome: Boolean = durableCheckpoints,
        outputFrozenPrefixCount: Int? = null,
        maxAutomaticContinuations: Int = 5,
        consultationBusyWaitUntilMillis: Long? = null,
        emitTerminalEvidence: Boolean = false,
        validateProviderCompletion: ((String?) -> Unit)? = null,
        // Group and AI-to-AI invocations must neither inject private notes nor advance human turns.
        allowLocalMemory: Boolean = true,
        // Human-requested continuations can report metadata without recapturing memory.
        allowObservation: Boolean = allowLocalMemory,
        // A proactive preflight may read the same context without advancing human memory turns.
        readOnlyLocalMemory: Boolean = false,
        admitOutput: suspend (List<UIMessage>) -> Boolean = { false },
        onGatewayRequest: ((me.rerere.ai.util.OrbisGatewayRequest) -> Unit)? = null,
        requireActiveTurn: () -> Unit = {},
        wakeSource: String? = null,
    ): Flow<GenerationChunk> = flow {
        val runPrep = prepareGenerationRun(
            settings = settings,
            assistant = assistant,
            model = model,
            messages = messages,
            tools = tools,
            processingStatus = processingStatus,
            conversationId = conversationId,
            allowObservation = allowObservation,
            readOnlyLocalMemory = readOnlyLocalMemory,
            onGatewayRequest = onGatewayRequest,
            wakeSource = wakeSource,
        )
        val screenShareTurn = if (allowLocalMemory && !readOnlyLocalMemory) me.rerere.rikkahub.data.ai.transformers.ScreenShareTurn.bind(
            me.rerere.rikkahub.service.OrbisScreenShareRuntime.getIfInitialized()?.state?.value,
            assistant.id.toString(), conversationId?.toString(), runPrep.hostAddress) else null
        val screenRuntime = me.rerere.rikkahub.service.OrbisScreenShareRuntime.getIfInitialized()
        val screenLease = screenShareTurn?.let { screenRuntime?.retainTurn(it.frameId) }
        var communityCompleted = false
        var encounterTurn: me.rerere.rikkahub.data.orbis.encounter.EncounterLiveBriefTurn? = null
        try {
        encounterTurn = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && !readOnlyLocalMemory && conversationId != null)
            me.rerere.rikkahub.data.orbis.encounter.EncounterLiveBriefTurn.begin(
                host = me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost.get(context),
                assistantId = assistant.id.toString(),
                conversationId = conversationId.toString(),
                messages = messages,
            ) else null
        val localMemoryTurn = if (allowLocalMemory && !runPrep.fastVoiceCallActive && me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED)
            localMemory?.begin(assistant, conversationId, messages, readOnly = readOnlyLocalMemory, address = runPrep.hostAddress) else null
        val approvalCatalog = ApprovalCatalogScope(assistant.id.toString(), conversationId?.toString(),
            runPrep.provider.id.toString(), model.id.toString(), model.modelId)
        val restoredTools = approvalCatalog.restore(messages, snapshotGenerationTools(
            tools + listOfNotNull(runPrep.modelTimelineTurn?.tool())))
        val allPreparedTools = me.rerere.rikkahub.data.ai.tools.refreshOrbisHelpForTools(
            restoredTools.map { me.rerere.rikkahub.data.ai.tools.projectBuiltinToolAddress(it, runPrep.hostAddress) }, runPrep.hostAddress)
        val toolDiscoveryStore = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && !readOnlyLocalMemory) {
            me.rerere.rikkahub.data.orbis.agentwork.OrbisToolDiscoveryStore.open(context, assistant.id.toString())
        } else null
        val toolPartition = if (runPrep.fastVoiceCallActive) {
            val fastTools = me.rerere.rikkahub.data.orbis.voice.filterFastVoiceCallTools(
                allPreparedTools = allPreparedTools,
                videoCall = runPrep.fastVoiceCallVideo,
            )
            me.rerere.rikkahub.data.orbis.agentwork.DeferredToolPartition(
                advertised = fastTools,
                deferred = emptyList(),
                fullCatalog = fastTools,
            )
        } else {
            val pendingToolNames = me.rerere.rikkahub.data.orbis.agentwork.pendingDirectToolNames(messages)
            me.rerere.rikkahub.data.orbis.agentwork.partitionDeferredTools(
                allTools = me.rerere.rikkahub.data.orbis.agentwork.bindToolFoldingCatalog(allPreparedTools),
                enabled = assistant.orbisDeferredToolsEnabled,
                pendingToolNames = pendingToolNames,
                forceIncludeProxy = me.rerere.rikkahub.data.orbis.agentwork.hasPendingDeferredProxyCall(messages),
                foldingConfig = assistant.orbisToolFolding,
                discoveryStore = toolDiscoveryStore,
            )
        }
        val tools = toolPartition.advertised
        val fullToolCatalog = toolPartition.fullCatalog
        val inspectVideoAvailable = fullToolCatalog.any {
            it.name == me.rerere.rikkahub.data.ai.tools.ORBIS_VIDEO_INSPECT_TOOL_NAME && it.isSelected()
        } && model.inputModalities.contains(me.rerere.ai.provider.Modality.IMAGE)
        val orbisChatVideoTurn = createOrbisChatVideoTurn(
            messages = messages,
            readOnlyPreflight = readOnlyLocalMemory,
            model = model,
            provider = runPrep.provider,
            settings = settings,
            assistant = assistant,
            canInspectMore = inspectVideoAvailable,
            conversationId = conversationId,
        )
        val orbisAnimatedGifTurn = me.rerere.rikkahub.data.model.OrbisAnimatedGifTurn(
            modelSupportsImages = !readOnlyLocalMemory && model.inputModalities.contains(me.rerere.ai.provider.Modality.IMAGE),
            expandGif = { img, maxFrames ->
                me.rerere.rikkahub.data.model.prepareAndroidAnimatedGifKeyFrames(context, img, maxFrames)
            },
        )
        val pluginChecks = if(me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && !readOnlyLocalMemory && allowObservation && conversationId!=null)
            me.rerere.rikkahub.data.orbis.plugins.PluginResponseChecks.open(context,assistant.id.toString(),conversationId.toString()) else null
        val agentTrace = if (tools.any { it.name == me.rerere.rikkahub.data.orbis.agentwork.TASK_TOOL } && conversationId != null)
            me.rerere.rikkahub.data.orbis.agentwork.AgentRunTrace(
                me.rerere.rikkahub.data.orbis.agentwork.agentTasks(context, assistant.id.toString()), conversationId.toString()) else null
        if (conversationId != null && !readOnlyLocalMemory)
            me.rerere.rikkahub.data.orbis.agentwork.recordAgentCatalog(context, assistant.id.toString(), conversationId.toString(), tools, fullToolCatalog)
        val requestModel = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.getIfInitialized()
            ?.state(assistant.id.toString())?.selectModelTools(model) ?: model
        val privatePresentation = PrivateRoomGenerationPresentation(
            enabled = fullToolCatalog.any { it.name == "orbis_private_room_write" },
            allowHostCompaction = compactionControl != null,
        )
        val schemaText = tools.joinToString("\n") { it.name + it.description + it.parameters().toString() }

        var messages: List<UIMessage> = messages
        privatePresentation.classify(messages, completed = false) // also cover approval/resume turns
        var contextEpoch = initialContextEpoch
        // Exactly the value given to context_compaction_status; no independent UI estimator.
        val usageConfiguration = preparedContextConfiguration(assistant, model,
            conversationSystemPrompt, orbisPrompt, conversationModeInjectionIds,
            conversationLorebookIds, workspaceCwd)
        var preparedUsage: Pair<Long, Long>? = null
        var lastVisualEmissionNanos = 0L
        var historySoftReached = false
        var resumedApprovalTailForSnapshot: Pair<Uuid, Set<String>>? = null
        suspend fun admit(candidate: List<UIMessage>) {
            requireBoundedWorkingMessage(candidate.lastOrNull())
            historySoftReached = admitOutput(candidate)
        }
        var outputScope = outputFrozenPrefixCount?.let { count ->
            require(count in 0..messages.size)
            OutputGenerationScope(messages.take(count))
        }
        suspend fun transformOutput(
            snapshot: List<UIMessage>, transform: suspend (List<UIMessage>) -> List<UIMessage>,
        ): List<UIMessage> = outputScope?.apply(snapshot, transform) ?: transform(snapshot)

        suspend fun durableBoundary(
            snapshot: List<UIMessage>,
            tool: UIMessagePart.Tool? = null,
            completed: Boolean? = null,
        ) {
            admit(snapshot)
            if (!durableCheckpoints) return
            val acknowledgement = CompletableDeferred<Unit>()
            emit(GenerationChunk.DurableBoundary(snapshot, contextEpoch,
                tool?.toolCallId, tool?.toolName, completed, acknowledgement))
            try {
                acknowledgement.await()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                throw GenerationDurabilityException(failure)
            }
        }

        for (stepIndex in 0 until maxSteps) {
            requireActiveTurn()
            agentTrace?.check()
            val boundary = me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.getIfInitialized()
            val owner = assistant.id.toString()
            val target = conversationId?.toString()
            if (boundaryRecoveryRevision != null) {
                // This is the original chat turn, admitted once while ordinary input remains paused.
                // Either explicit decision ends this turn, including a renewed pause with a new revision.
                if (boundary?.recoveryPending(owner, target, boundaryRecoveryRevision) != true) break
            } else if (boundary?.pause(owner, target) != null && !boundary.permitsWake(boundaryWakePermit, owner, target)) break
            if (boundary?.permits(owner, "model", model.id.toString()) == false) break
            // Provider-hosted capabilities cannot be intercepted as local function calls. A changed
            // selection ends this chain before another HTTP request; the next invocation refreshes it.
            if ((boundary?.state(assistant.id.toString())?.selectModelTools(model) ?: model).tools != requestModel.tools) break
            Log.i(TAG, "streamText: start step #$stepIndex (${model.id})")

            val protectedResume = privatePresentation.protectOutstandingTools(messages)
            if (protectedResume !== messages) {
                messages = protectedResume
                admit(messages)
                emit(GenerationChunk.Messages(messages, contextEpoch))
            }

            // Check if we have tool calls ready to continue after user interaction.
            val lastTools = messages.lastOrNull()?.getTools().orEmpty()
            if (lastTools.any { it.isPending }) break
            admit(messages) // Seed from persisted branches on a resumed/continued generation.
            if (canStopAtHistoryBudget(historySoftReached, messages)) {
                emit(GenerationChunk.HistoryBudgetStop)
                break
            }
            val pendingTools = resumedApprovalBatch(lastTools)

            val toolsToProcess: List<UIMessagePart.Tool>
            var responseForContinuation: UIMessage? = null

            // Skip generation if we have approved/denied tool calls to handle
            if (pendingTools.isEmpty()) {
                // Reset the streaming throttle per step so the first token after each tool call renders immediately.
                lastVisualEmissionNanos = 0L
                responseForContinuation = generateInternal(
                    gatewayImageTurn = runPrep.gatewayImageTurn,
                    attachmentMaterialTurn = runPrep.attachmentMaterialTurn,
                    orbisChatVideoTurn = orbisChatVideoTurn,
                    orbisAnimatedGifTurn = orbisAnimatedGifTurn,
                    readOnlyPreflight = readOnlyLocalMemory,
                    onPreparedUsage = { preparedUsage = it to System.currentTimeMillis() },
                    screenShareTurn = screenShareTurn,
                    requireActiveTurn = requireActiveTurn,
                    onGatewayRequest = runPrep.wrappedOnGatewayRequest,
                    inputSnapshot = runPrep.inputSnapshot,
                    assistant = assistant,
                    settings = settings,
                    messages = messages,
                    onUpdateMessages = {
                        val classified = privatePresentation.classify(it, completed = false)
                        val candidate = transformOutput(classified) { active -> active.transforms(
                            transformers = outputTransformers,
                            context = context,
                            model = model,
                            assistant = assistant,
                            settings = settings
                        ) }
                        requireBoundedWorkingMessage(candidate.lastOrNull())
                        // Persisted UI publication is bounded to 10Hz for all chats (both normal
                        // and durable-checkpoint runs). The working stream still merges every token;
                        // step completions, provider boundaries, and tool transitions are never skipped.
                        // Stamp lastVisualEmissionNanos AFTER admit+emit so a slow disk/UI boundary
                        // never degrades into a 1-token-per-publish feedback loop.
                        val nowNanos = System.nanoTime()
                        if (shouldEmitStreamingVisualProgress(
                                pluginChecksActive = pluginChecks != null,
                                lastVisualEmissionNanos = lastVisualEmissionNanos,
                                nowNanos = nowNanos,
                            )
                        ) {
                            val visible = transformOutput(candidate) { active -> active.visualTransforms(
                                transformers = outputTransformers,
                                context = context,
                                model = model,
                                assistant = assistant,
                                settings = settings
                            ) }
                            admit(visible)
                            emit(GenerationChunk.Messages(visible, contextEpoch, isStreamingProgress = true))
                            lastVisualEmissionNanos = System.nanoTime()
                        }
                        messages = candidate
                    },
                    transformers = inputTransformers,
                    model = requestModel,
                    providerImpl = runPrep.providerImpl,
                    provider = runPrep.provider,
                    tools = tools,
                    schemaText = schemaText,
                    memories = memories ?: emptyList(),
                    stream = assistant.streamOutput,
                    processingStatus = processingStatus,
                    conversationSystemPrompt = conversationSystemPrompt,
                    conversationId = conversationId,
                    conversationModeInjectionIds = conversationModeInjectionIds,
                    conversationLorebookIds = conversationLorebookIds,
                    workspaceCwd = workspaceCwd,
                    orbisPrompt = orbisPrompt,
                    compactionControl = compactionControl,
                    includeCompactionReminder = includeCompactionReminder,
                    localMemoryTurn = localMemoryTurn,
                    observationTurn = runPrep.observationTurn,
                    modelTimelineTurn = runPrep.modelTimelineTurn,
                    toolTiming = runPrep.toolTiming?.clock,
                    bodyStatusTurn = runPrep.bodyStatusTurn,
                    communityTurn = runPrep.communityTurn,
                    encounterTurn = encounterTurn,
                    maxAutomaticContinuations = maxAutomaticContinuations,
                    validateProviderCompletion = validateProviderCompletion,
                    orbisTurnId = runPrep.turnTracker.turnId,
                    orbisStepIndex = stepIndex,
                    orbisWakeSource = runPrep.turnTracker.wakeSource,
                    fastVoiceCallActive = runPrep.fastVoiceCallActive,
                    fastVoiceCallId = runPrep.fastVoiceCallId,
                    resumedApprovalTail = resumedApprovalTailForSnapshot,
                    consultationBusyWaitUntilMillis = consultationBusyWaitUntilMillis.takeIf {
                        stepIndex == 0 && messages.lastOrNull()?.role == MessageRole.USER
                    },
                )
                resumedApprovalTailForSnapshot = null
                responseForContinuation = responseForContinuation.copy(configuredModelReceipt = runPrep.modelReceipt)
                runPrep.turnTracker.record(responseForContinuation.usage)
                messages = transformOutput(messages) { active -> active.visualTransforms(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                ) }
                messages = transformOutput(messages) { active -> active.onGenerationFinish(
                    transformers = outputTransformers,
                    context = context,
                    model = model,
                    assistant = assistant,
                    settings = settings
                ) }
                messages = applyCompletedStepMetadata(
                    messages = messages,
                    turnUsage = runPrep.turnTracker.turnUsage,
                    privatePresentation = privatePresentation,
                    pluginChecks = pluginChecks,
                    modelReceipt = runPrep.modelReceipt,
                    responseForContinuation = responseForContinuation,
                    preparedUsage = preparedUsage,
                    contextEpoch = contextEpoch,
                    assistantId = assistant.id,
                    modelId = model.id,
                    usageConfiguration = usageConfiguration,
                )
                admit(messages)
                emit(GenerationChunk.Messages(messages, contextEpoch))

                val toolCalls = messages.last().getTools().filter { !it.isExecuted }
                if (toolCalls.isEmpty()) {
                    var terminalMessageChanged = false
                    if (messages.last().orbisApprovalToolCatalog != null ||
                        messages.last().orbisPendingApprovalBatchToolCallIds != null
                    ) {
                        messages = messages.dropLast(1) + messages.last().copy(
                            orbisApprovalToolCatalog = null,
                            orbisPendingApprovalBatchToolCallIds = null,
                        )
                        terminalMessageChanged = true
                    }
                    val rawTerminalResponse = responseForContinuation
                    if (tools.isNotEmpty() &&
                        rawTerminalResponse != null &&
                        !generationResponseHasToolParts(rawTerminalResponse) &&
                        detectMimickedClearedToolSummary(rawTerminalResponse)
                    ) {
                        val warned = appendMimickedToolSummaryWarning(
                            message = messages.last(),
                            hadRealToolsEarlierInTurn = messages.last().getTools().isNotEmpty(),
                        )
                        if (warned !== messages.last()) {
                            messages = messages.dropLast(1) + warned
                            terminalMessageChanged = true
                        }
                    }
                    if (terminalMessageChanged) {
                        admit(messages)
                        emit(GenerationChunk.Messages(messages, contextEpoch))
                    }
                    val topicGame = if (conversationId != null && allowObservation && !readOnlyLocalMemory)
                        me.rerere.rikkahub.data.orbis.market.TopicGames(context,assistant.id.toString(),conversationId.toString())
                            .takeIf {runCatching {it.awaitingSummary(messages)}.getOrDefault(false)} else null
                    if ((emitTerminalEvidence || topicGame != null) && rawTerminalResponse != null &&
                        !generationResponseHasToolParts(rawTerminalResponse)) {
                        // Use only this provider step, never the full merged bubble. Remove
                        // attachments before the same output pipeline to avoid duplicate file writes.
                        val terminalResponse = listOf(generationTerminalTextInput(rawTerminalResponse))
                            .transforms(outputTransformers, context, model, assistant, settings)
                            .visualTransforms(outputTransformers, context, model, assistant, settings)
                            .onGenerationFinish(outputTransformers, context, model, assistant, settings)
                            .singleOrNull()
                        terminalResponse?.let { final ->
                            createGenerationTerminalEvidence(rawTerminalResponse, final, messages.last(), contextEpoch)?.let {
                                if(emitTerminalEvidence) emit(GenerationChunk.TerminalResponse(it))
                                runCatching {topicGame?.completed(messages,it)}
                            }
                        }
                    }
                    communityCompleted = rawTerminalResponse != null
                    // no tool calls, break
                    break
                }

                // Check for tools that need approval
                var hasPendingApproval = false
                val updatedTools = toolCalls.map { tool ->
                    val protected = privatePresentation.protectTool(tool)
                    val resolved = me.rerere.rikkahub.data.orbis.agentwork.resolveEffectiveToolInvocation(
                        toolCall = tool,
                        advertisedTools = tools,
                        fullCatalog = fullToolCatalog,
                        json = json,
                    )
                    val target = resolved as? me.rerere.rikkahub.data.orbis.agentwork.ResolvedToolInvocation.Target
                    val toolDef = target?.definition
                    val toolArgs = target?.arguments ?: tool.inputAsJson()
                    when {
                        protected !== tool -> protected
                        tool.isExecuted -> tool
                        toolDef != null && (!toolDef.isSelected() || !toolDef.isApprovalCurrent()) ->
                            tool.unavailableApprovalFailure(toolDef.name)
                        // Tool needs approval and state is Auto -> set to Pending
                        toolDef?.needsApproval(toolArgs) == true &&
                            tool.approvalState is ToolApprovalState.Auto -> {
                            hasPendingApproval = true
                            tool.awaitHostApproval(toolDef)
                        }
                        // State is Pending -> keep waiting
                        tool.approvalState is ToolApprovalState.Pending -> {
                            hasPendingApproval = true
                            tool
                        }

                        else -> tool
                    }
                }

                // If any tools were updated to Pending, update the message and break
                if (updatedTools != toolCalls || hasPendingApproval) {
                    val lastMessage = messages.last()
                    val updatedParts = lastMessage.parts.map { part ->
                        if (part is UIMessagePart.Tool) {
                            updatedTools.find { it.toolCallId == part.toolCallId } ?: part
                        } else {
                            part
                        }
                    }
                    val pendingBatchIds = if (hasPendingApproval) {
                        (responseForContinuation?.getTools()?.map { it.toolCallId }?.takeIf { it.isNotEmpty() }
                            ?: toolCalls.map { it.toolCallId }).distinct()
                    } else {
                        lastMessage.orbisPendingApprovalBatchToolCallIds
                    }
                    messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts,
                        orbisApprovalToolCatalog = if (hasPendingApproval) approvalCatalog.capture(messages, fullToolCatalog)
                            else lastMessage.orbisApprovalToolCatalog,
                        orbisPendingApprovalBatchToolCallIds = pendingBatchIds)
                    admit(messages)
                    emit(GenerationChunk.Messages(messages, contextEpoch))
                }

                // If there are pending approvals, break and wait for user
                if (hasPendingApproval) {
                    Log.i(TAG, "generateText: waiting for tool approval")
                    break
                }

                toolsToProcess = updatedTools
                runPrep.inputSnapshot.validateResponseTools(responseForContinuation, toolsToProcess)
            } else {
                // Resuming after user interaction - use the resumable tools directly.
                Log.i(TAG, "generateText: resuming with ${pendingTools.size} resumable tools")
                toolsToProcess = pendingTools.map(privatePresentation::protectTool)
                hydrateResumeVideoTurnIfNeeded(
                    orbisChatVideoTurn = orbisChatVideoTurn,
                    toolsToProcess = toolsToProcess,
                    messages = messages,
                    assistant = assistant,
                    conversationId = conversationId,
                )
            }

            // Handle tools (execute approved tools, handle denied tools)
            val executedTools = arrayListOf<UIMessagePart.Tool>()
            val resolvedToolNamesByCallId = mutableMapOf<String, String>()
            fun withCurrentToolResults(): List<UIMessage> {
                if (executedTools.isEmpty()) return messages
                val completedById = executedTools.associateBy { it.toolCallId }
                return messages.dropLast(1) + messages.last().copy(parts = messages.last().parts.map { part ->
                    if (part is UIMessagePart.Tool) completedById[part.toolCallId] ?: part else part
                })
            }
            var requestedCompaction: Pair<UIMessagePart.Tool, PreparedCompaction>? = null
            var compactionPreparationTiming: ToolTimingFacts? = null
            val toolBatches = partitionToolExecutionBatches(
                toolsToProcess = toolsToProcess,
                advertisedTools = tools,
                fullCatalog = fullToolCatalog,
                json = json,
                compactionControlActive = compactionControl != null,
                allowConcurrentReadBatch = !durableCheckpoints && !stopOnUnknownToolOutcome,
            )
            toolBatches.forEach { batch ->
                if (batch is ToolExecutionBatch.ConcurrentReadRun) {
                    runConcurrentReadBatchInGenerationLoop(
                        batch = batch,
                        messageId = messages.last().id,
                        hasShellAccess = fullToolCatalog.any { it.name == "workspace_shell" },
                        agentTrace = agentTrace,
                        toolTiming = runPrep.toolTiming,
                        resolvedToolNamesByCallId = resolvedToolNamesByCallId,
                        executedTools = executedTools,
                        withCurrentToolResults = { withCurrentToolResults() },
                        requireActiveTurn = { requireActiveTurn() },
                        persistToolImages = persistToolImages,
                        maybeTruncateToolOutput = { id, parts, shell -> maybeTruncateToolOutput(id, parts, shell) },
                        admit = { snapshot -> admit(snapshot) },
                        emitMessages = { snapshot -> emit(GenerationChunk.Messages(snapshot, contextEpoch)) },
                        executeTool = { toolDef, args, toolCallId ->
                            withContext(
                                me.rerere.rikkahub.data.ai.tools.OrbisChatVideoTurnContext {
                                    orbisChatVideoTurn.activeBinding
                                }
                            ) {
                                executeGenerationTool(
                                    toolDef,
                                    args,
                                    toolCallId,
                                    messages.last().id.toString(),
                                    conversationId?.toString(),
                                )
                            }
                        },
                        logTag = TAG,
                    )
                    return@forEach
                }
                val tool = (batch as ToolExecutionBatch.SequentialSingle).tool
                requireActiveTurn()
                var executionStarted = false
                var timingStart: ToolTimingStart? = null
                var timingOutcome = ToolTimingOutcome.NOT_EXECUTED
                var dispatchTiming: ToolTimingFacts? = null
                if (tool.toolName == COMPACT_TOOL_NAME && compactionControl != null &&
                    tool.approvalState !is ToolApprovalState.Denied && !tool.isPending) {
                    val output = runCatching {
                        check(requestedCompaction == null) { "一批工具只执行一次compact，请先读取这次回执。" }
                        check(runPrep.inputSnapshot.isPrepared && responseForContinuation != null) {
                            "本轮在恢复旧工具审批，请在接下来的自动续轮重新调用compact；原文未改变。"
                        }
                        timingStart = runPrep.toolTiming?.clock?.beginTool()
                        val prepared = prepareCompaction(json.parseToJsonElement(tool.input.ifBlank { "{}" }), messages,
                            responseForContinuation,
                            pairedSummaryEnabled = compactionControl.pairedSummaryEnabled)
                        compactionPreparationTiming = runPrep.toolTiming?.clock?.finishTool(timingStart, ToolTimingOutcome.COMPLETED)
                        requestedCompaction = tool to prepared
                        "{\"status\":\"pending_batch_completion\",\"context_changed\":false}"
                    }.getOrElse {
                        compactionError(
                            it.message ?: "参数无效，本次未整理。",
                            compactionControl.pairedSummaryEnabled,
                            compactionControl.enhancedCompactionGuidance,
                        )
                    }
                    executedTools += tool.withGenerationToolOutput(listOf(UIMessagePart.Text(output)))
                    // A prepared compaction is not committed yet; its final receipt is added after ack.
                    if (requestedCompaction?.first?.toolCallId != tool.toolCallId) runPrep.toolTiming?.let {
                        it.record(messages.last().id, tool.toolCallId, it.clock.finishTool(timingStart,
                            if (timingStart == null) ToolTimingOutcome.NOT_EXECUTED else ToolTimingOutcome.FAILED))
                    }
                    return@forEach
                }
                when (tool.approvalState) {
                    is ToolApprovalState.Denied -> {
                        // Tool was denied by user
                        val reason = (tool.approvalState as ToolApprovalState.Denied).reason
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(
                                    json.encodeToString(
                                        buildJsonObject {
                                            put(
                                                "error",
                                                JsonPrimitive("人类拒绝执行工具。原因：${reason.ifBlank { "未填写" }}")
                                            )
                                        }
                                    )
                                )
                            )
                        )
                    }

                    is ToolApprovalState.Answered -> {
                        // Tool was answered by user (e.g., ask_user tool)
                        val answer = (tool.approvalState as ToolApprovalState.Answered).answer
                        executedTools += tool.copy(
                            output = listOf(
                                UIMessagePart.Text(answer)
                            )
                        )
                    }

                    is ToolApprovalState.Pending -> {
                        // Should not reach here, but just in case
                    }

                    else -> {
                        // Auto or Approved - execute the tool (including deferred proxy calls)
                        runCatching {
                            executedTools += if (tool.isExecuted) {
                                tool
                            } else when (val resolved = me.rerere.rikkahub.data.orbis.agentwork.resolveEffectiveToolInvocation(
                                toolCall = tool,
                                advertisedTools = tools,
                                fullCatalog = fullToolCatalog,
                                json = json,
                            )) {
                                is me.rerere.rikkahub.data.orbis.agentwork.ResolvedToolInvocation.NotProvided ->
                                    tool.withHostToolFailure(HostToolFailure.NOT_PROVIDED)
                                is me.rerere.rikkahub.data.orbis.agentwork.ResolvedToolInvocation.ProxyError -> {
                                    val completed = tool.withGenerationToolOutput(
                                        output = listOf(UIMessagePart.Text(resolved.errorJson))
                                    )
                                    val previous = withCurrentToolResults()
                                    admit(previous.dropLast(1) + previous.last().copy(parts = previous.last().parts.map {
                                        if (it is UIMessagePart.Tool && it.toolCallId == completed.toolCallId) completed else it
                                    }))
                                    completed
                                }
                                is me.rerere.rikkahub.data.orbis.agentwork.ResolvedToolInvocation.Target -> {
                                    val toolDef = resolved.definition
                                    resolvedToolNamesByCallId[tool.toolCallId] = toolDef.name
                                    val approvalArgs = if (resolved.isDeferredProxy) resolved.arguments else tool.inputAsJson()
                                    when {
                                        !toolDef.isSelected() || !toolDef.isApprovalCurrent() ->
                                            tool.unavailableApprovalFailure(toolDef.name)
                                        tool.approvalState is ToolApprovalState.Approved && !tool.matchesHostApproval(toolDef) ->
                                            tool.unavailableApprovalFailure(toolDef.name)
                                        tool.approvalState !is ToolApprovalState.Approved && toolDef.needsApproval(approvalArgs) ->
                                            // A remembered grant may have been revoked after model generation.
                                            tool.awaitHostApproval(toolDef)
                                        else -> {
                                            val args = if (resolved.isDeferredProxy) {
                                                resolved.arguments
                                            } else {
                                                runCatching {
                                                    json.parseToJsonElement(tool.input.ifBlank { "{}" })
                                                }.getOrElse {
                                                    error("Invalid tool arguments JSON")
                                                }
                                            }
                                            Log.i(TAG, "generateText: executing tool ${toolDef.name}; arguments withheld")
                                            durableBoundary(withCurrentToolResults(), tool, completed = false)
                                            requireActiveTurn()
                                            executionStarted = true
                                            suspend fun dispatch(): List<UIMessagePart> {
                                                // Task claims can reject without invoking dispatch. Do not count those as execution.
                                                timingStart = runPrep.toolTiming?.clock?.beginTool()
                                                try {
                                                    return withContext(
                                                        me.rerere.rikkahub.data.ai.tools.OrbisChatVideoTurnContext {
                                                            orbisChatVideoTurn.activeBinding
                                                        }
                                                    ) {
                                                        executeGenerationTool(toolDef, args, tool.toolCallId,
                                                            messages.last().id.toString(), conversationId?.toString())
                                                    }
                                                } finally {
                                                    // Capture only the duration here; the actual outcome is decided below.
                                                    dispatchTiming = runPrep.toolTiming?.clock?.finishTool(timingStart, ToolTimingOutcome.COMPLETED)
                                                }
                                            }
                                            val traceCallId = java.security.MessageDigest.getInstance("SHA-256")
                                                .digest("${messages.last().id}/${tool.toolCallId}".toByteArray())
                                                .joinToString("") { "%02x".format(it) }
                                            val rawResult = agentTrace?.execute(traceCallId, toolDef.name) { dispatch() } ?: dispatch()
                                            val result = if (rawResult.hasInlineImageParts()) {
                                                persistToolImages(rawResult)
                                            } else rawResult
                                            val hasShellAccess = fullToolCatalog.any { it.name == "workspace_shell" }
                                            val finalizedOutput = me.rerere.rikkahub.ui.components.message.appendOrbisOrderCardHostHint(
                                                if (keepCompleteToolOutput(toolDef.name)) result
                                                else maybeTruncateToolOutput(tool.toolCallId, result, hasShellAccess)
                                            )
                                            val completed = tool.copy(
                                                hostApproval = toolDef.hostApproval,
                                                approvalInputFingerprint = approvalInputFingerprint(tool.input),
                                            ).withGenerationToolOutput(
                                                // Private results must not spill; native paged reads must retain
                                                // their complete JSON cursor even when PRoot is unavailable.
                                                output = finalizedOutput
                                            )
                                            timingOutcome = if (timingStart == null) ToolTimingOutcome.NOT_EXECUTED else ToolTimingOutcome.COMPLETED
                                            val previous = withCurrentToolResults()
                                            admit(previous.dropLast(1) + previous.last().copy(parts = previous.last().parts.map {
                                                if (it is UIMessagePart.Tool && it.toolCallId == completed.toolCallId) completed else it
                                            }))
                                            if (timingOutcome == ToolTimingOutcome.COMPLETED) {
                                                toolDiscoveryStore?.recordSuccessIfEligible(toolDef, args, finalizedOutput)
                                            }
                                            completed
                                        }
                                    }
                                }
                            }
                        }.onFailure {
                            // 取消必须向上传播，否则停止生成会被误报为工具执行错误
                            if (it is CancellationException) throw it
                            if (it is GenerationDurabilityException) throw it
                            if (toolOutcomeIsUnknown(executionStarted, stopOnUnknownToolOutcome, it)) {
                                if (it is me.rerere.rikkahub.data.ai.mcp.McpToolCallFailure) {
                                    val previous = withCurrentToolResults()
                                    val diagnosticSnapshot = previous.dropLast(1) + previous.last()
                                        .withMcpFailureDiagnostic(tool.toolCallId, tool.toolName, it)
                                    // Metadata only: preserve the existing STARTED transition and
                                    // publish only after its journal acknowledgement. Never replay.
                                    durableBoundary(diagnosticSnapshot)
                                    emit(GenerationChunk.Messages(diagnosticSnapshot, contextEpoch))
                                }
                                // A transport/implementation exception after dispatch is not proof
                                // that the external effect failed. Keep STARTED, never synthesize
                                // a completed receipt or advance to another external action.
                                throw GenerationToolOutcomeUnknownException(
                                    failure = it as? me.rerere.rikkahub.data.ai.mcp.McpToolCallFailure,
                                    capacityFailure = it as? MessageNodeCapacityException,
                                )
                            }
                            if (it is MessageNodeCapacityException) throw it
                            timingOutcome = if (timingStart == null) ToolTimingOutcome.NOT_EXECUTED else ToolTimingOutcome.FAILED
                            Log.w(TAG, "Tool failed (${it.javaClass.simpleName}); private details withheld")
                            executedTools += tool.copy(
                                output = listOf(
                                    UIMessagePart.Text(
                                        generationToolFailurePayload(it).toString()
                                    )
                                )
                            )
                        }
                    }
                }
                // One receipt barrier per completed tool, before the next external action or
                // continuation request. Unknown remote effects remain unknown on interruption.
                val receipt = executedTools.lastOrNull { it.toolCallId == tool.toolCallId }
                if (receipt != null && !receipt.isPending) {
                    runPrep.toolTiming?.let { timing ->
                        timing.record(messages.last().id, tool.toolCallId,
                            timing.clock.finishTool(timingStart, timingOutcome).copy(toolElapsedNanos = dispatchTiming?.toolElapsedNanos))
                    }
                }
                if (receipt != null) {
                    // Rikka-style live history: publish each tool result before
                    // the next tool/request, independently of disk checkpoints.
                    emit(GenerationChunk.Messages(withCurrentToolResults(), contextEpoch))
                    durableBoundary(withCurrentToolResults(),
                        tool = tool.takeIf { executionStarted },
                        completed = true.takeIf { executionStarted })
                }
            }

            if (executedTools.isEmpty()) {
                // No results to add (all tools were pending)
                break
            }

            if (executedTools.any { it.isPending } && requestedCompaction != null) {
                val compactCall = requestedCompaction!!.first
                val index = executedTools.indexOfFirst { it.toolCallId == compactCall.toolCallId }
                if (index >= 0) executedTools[index] = compactCall.withGenerationToolOutput(listOf(UIMessagePart.Text(
                    compactionError("同批另一个工具的授权已变化，本次未整理；处理该工具后可再次调用compact。"),
                )))
                runPrep.toolTiming?.let { timing -> timing.record(messages.last().id, compactCall.toolCallId,
                    timing.clock.finishTool(null, ToolTimingOutcome.NOT_EXECUTED)) }
                requestedCompaction = null
            }

            // Update last message with executed tools (NOT create TOOL message)
            val lastMessage = messages.last()
            val resumedApprovalBatchIds = lastMessage.orbisPendingApprovalBatchToolCallIds
            val updatedParts = lastMessage.parts.map { part ->
                if (part is UIMessagePart.Tool) {
                    executedTools.find { it.toolCallId == part.toolCallId } ?: part
                } else part
            }
            val stillHasPending = executedTools.any { it.isPending }
            val nextPendingBatchIds = if (stillHasPending) {
                (responseForContinuation?.getTools()?.map { it.toolCallId }?.takeIf { it.isNotEmpty() }
                    ?: resumedApprovalBatchIds)?.distinct()
            } else null
            messages = messages.dropLast(1) + lastMessage.copy(parts = updatedParts,
                orbisApprovalToolCatalog = if (stillHasPending) approvalCatalog.capture(messages, fullToolCatalog)
                    else lastMessage.orbisApprovalToolCatalog,
                orbisPendingApprovalBatchToolCallIds = nextPendingBatchIds)
            // Publish actual completed results before continuation validation can refuse another
            // request. In particular, an empty-content invocation must not hide its batch peers.
            messages = transformOutput(messages) { active -> active.transforms(
                        transformers = outputTransformers,
                        context = context,
                        model = model,
                        assistant = assistant,
                        settings = settings
            ) }
            admit(messages)
            emit(GenerationChunk.Messages(messages, contextEpoch))
            if (executedTools.any { it.isPending }) break
            val requested = requestedCompaction
            var rebased = false
            if (requested != null && compactionControl != null && responseForContinuation != null) {
                val response = responseForContinuation
                val uiMessageId = messages.last().id
                val commitTimingStart = runPrep.toolTiming?.clock?.beginTool()
                fun compactTiming(outcome: ToolTimingOutcome): ToolTimingFacts? = runPrep.toolTiming?.clock?.let { clock ->
                    val final = clock.finishTool(commitTimingStart, outcome)
                    val prep = compactionPreparationTiming?.toolElapsedNanos
                    val commit = final.toolElapsedNanos
                    // Only preparation + commit spans; sibling tools in between are excluded.
                    final.copy(toolElapsedNanos = if (prep != null && commit != null && prep <= Long.MAX_VALUE - commit)
                        prep + commit else null)
                }
                try {
                    val replacement = buildCompactionReplacement(requested.second, messages, requested.first.toolCallId,
                        captureLocalMemory = allowLocalMemory && compactionControl.captureLocalMemory &&
                            localMemory != null && me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED)
                    val finalTools = replacement.messages.last().getTools().filter { result ->
                        executedTools.any { it.toolCallId == result.toolCallId }
                    }
                    val rebasedInput = runPrep.inputSnapshot.prepareCompactionInput(replacement.messages, response, finalTools, uiMessageId,
                        requestOnlyToolNotices = runPrep.toolTiming?.forMessage(uiMessageId).orEmpty())
                    // flowOn buffers emissions. The ordered collector must consume prior message
                    // chunks before it commits, then acknowledge the durable page + session epoch.
                    val acknowledgement = CompletableDeferred<AppliedCompaction>()
                    emit(GenerationChunk.CompactionCommit(messages, replacement, contextEpoch, acknowledgement))
                    val applied = acknowledgement.await()
                    withContext(NonCancellable) {
                        messages = applied.messages
                        contextEpoch = applied.epoch
                        if (outputScope != null) outputScope = OutputGenerationScope(
                            messages.take(frozenOutputPrefixCount(messages)))
                        compactTiming(ToolTimingOutcome.COMPLETED)?.let { facts ->
                            runPrep.toolTiming?.record(uiMessageId, requested.first.toolCallId, facts)
                        }
                        val finalInput = rebasedInput.map { message ->
                            if (message.id == response.id) projectToolTimingNotices(message,
                                runPrep.toolTiming?.forMessage(uiMessageId).orEmpty()) else message
                        }
                        runPrep.inputSnapshot.acceptCompactionInput(finalInput, response, finalTools, uiMessageId)
                        compactionControl.observeCompactedInput(finalInput, schemaText)
                        rebased = true
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (error is GenerationDurabilityException) throw error
                    compactTiming(ToolTimingOutcome.FAILED)?.let { facts ->
                        runPrep.toolTiming?.record(uiMessageId, requested.first.toolCallId, facts)
                    }
                    val failure = requested.first.withGenerationToolOutput(listOf(UIMessagePart.Text(
                        compactionError("整理未提交 [${error.javaClass.simpleName}]：${error.message.orEmpty().take(300)}"),
                    )))
                    val index = executedTools.indexOfFirst { it.toolCallId == failure.toolCallId }
                    if (index >= 0) executedTools[index] = failure
                    messages = messages.dropLast(1) + messages.last().copy(parts = messages.last().parts.map {
                        if (it is UIMessagePart.Tool && it.toolCallId == failure.toolCallId) failure else it
                    })
                }
                admit(messages)
                emit(GenerationChunk.Messages(messages, contextEpoch))
            }
            if (!rebased) {
                val response = responseForContinuation
                if (response != null) {
                    runPrep.inputSnapshot.appendCompletedResponse(response, executedTools, messages.last().id,
                        requestOnlyToolNotices = runPrep.toolTiming?.forMessage(messages.last().id).orEmpty())
                } else {
                    resumedApprovalTailForSnapshot = messages.last().id to executedTools.map { it.toolCallId }.toSet()
                }
            }
            val voiceNoteFinalized = maybeFinishVoiceNoteTurn(
                messages = messages,
                executedTools = executedTools,
                responseForContinuation = responseForContinuation,
                resumedApprovalBatchIds = resumedApprovalBatchIds,
                resolvedToolNamesByCallId = resolvedToolNamesByCallId,
                hasPendingCompaction = requestedCompaction != null,
                emitTerminalEvidence = emitTerminalEvidence,
                conversationId = conversationId,
                allowObservation = allowObservation,
                readOnlyLocalMemory = readOnlyLocalMemory,
                provider = runPrep.provider,
                assistant = assistant,
                model = model,
                settings = settings,
                outputTransformers = outputTransformers,
                outputScope = outputScope,
                privatePresentation = privatePresentation,
                pluginChecks = pluginChecks,
                modelReceipt = runPrep.modelReceipt,
                observedGatewayRequests = runPrep.observedTurnGatewayRequests,
                gatewayImageTurn = runPrep.gatewayImageTurn,
                attachmentMaterialTurn = runPrep.attachmentMaterialTurn,
            )
            if (voiceNoteFinalized != null) {
                messages = voiceNoteFinalized
                admit(messages)
                emit(GenerationChunk.Messages(messages, contextEpoch))
                emit(GenerationChunk.VoiceNoteTurnStop)
                communityCompleted = true
                break
            }
            if (canStopAtHistoryBudget(historySoftReached, messages)) {
                emit(GenerationChunk.HistoryBudgetStop)
                break
            }
            if (stepIndex == maxSteps - 1) emit(GenerationChunk.ToolStepLimitStop)
        }

        } finally {
            if (screenLease != null) screenRuntime?.releaseTurn(screenLease)
            runPrep.communityTurn?.finish(communityCompleted)
            encounterTurn?.finish()
        }
        if (communityCompleted && conversationId != null && allowObservation && !readOnlyLocalMemory &&
            tools.any { it.name == "orbis_community" && it.isSelected() })
            me.rerere.rikkahub.data.orbis.community.CommunityRuntime.afterTurn(context,assistant.id.toString(),conversationId.toString(),this@GenerationLoop)
    }.orderedGenerationFlow(
        context = Dispatchers.IO + (me.rerere.rikkahub.data.orbis.boundary.BoundaryHost.getIfInitialized()
            ?.requestContext(assistant.id.toString(), conversationId?.toString(), boundaryRecoveryRevision, boundaryWakePermit) ?: kotlin.coroutines.EmptyCoroutineContext),
        canReplacePending = { pending, incoming ->
            pending is GenerationChunk.Messages &&
                pending.isStreamingProgress &&
                incoming is GenerationChunk.Messages &&
                incoming.isStreamingProgress &&
                pending.contextEpoch == incoming.contextEpoch
        },
    )

    private suspend fun prepareGenerationRun(
        settings: Settings,
        assistant: Assistant,
        model: Model,
        messages: List<UIMessage>,
        tools: List<Tool>,
        processingStatus: MutableStateFlow<String?>,
        conversationId: Uuid?,
        allowObservation: Boolean,
        readOnlyLocalMemory: Boolean,
        onGatewayRequest: ((me.rerere.ai.util.OrbisGatewayRequest) -> Unit)?,
        wakeSource: String?,
    ): GenerationRunPrep {
        val hostAddress = HostUserAddress(settings.displaySetting.hostUserAddress)
        val provider = model.findProvider(settings.providers) ?: error("Provider not found")
        val providerImpl = providerManager.getProviderByType(provider)
        val toolTiming = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && settings.toolTimingHintsEnabled && !readOnlyLocalMemory)
            GenerationToolTiming(ToolTiming(android.os.SystemClock::elapsedRealtimeNanos)) else null
        val timelineScopeSupported = me.rerere.rikkahub.data.orbis.observation.modelTimelineScopeSupported(
            assistant.customBodies + model.customBodies)
        val voiceCallPrompt = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && !readOnlyLocalMemory && conversationId != null)
            me.rerere.rikkahub.data.orbis.voice.captureVoiceCallPromptTurn(messages, assistant.id.toString(),
                conversationId.toString(), hostAddress, fastMode = assistant.fastVoiceCallMode) { callId ->
                me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(context).get(callId)
            } else null
        val fastVoiceCallActive = me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && !readOnlyLocalMemory &&
            me.rerere.rikkahub.data.orbis.voice.isFastVoiceCallActive(
                assistant = assistant,
                verifiedVoiceCallTurn = voiceCallPrompt,
            )
        val fastVoiceCallId = if (fastVoiceCallActive) voiceCallPrompt?.callId else null
        val fastVoiceCallVideo = if (fastVoiceCallActive) voiceCallPrompt?.video == true else false
        val effectiveAllowObservation = allowObservation && !fastVoiceCallActive
        val modelReceiptEligible = timelineScopeSupported && me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED &&
            (assistant.orbisModelContinuityEnabled || settings.aiGlobalObservation) &&
            conversationId != null && effectiveAllowObservation && !readOnlyLocalMemory
        val modelReceipt = if (modelReceiptEligible) {
            ModelContinuity.safeModelId(model.modelId)?.let { nativeId ->
                me.rerere.ai.ui.ConfiguredModelReceipt(assistant.id.toString(), conversationId.toString(),
                    provider.id.toString(), nativeId, when(provider) {
                        is me.rerere.ai.provider.ProviderSetting.OpenAI -> "OpenAI compatible"
                        else -> provider::class.simpleName.orEmpty().take(40)
                    })
            }
        } else null
        val modelIdRejectionReason = if (modelReceiptEligible && modelReceipt == null) {
            ModelContinuity.rejectionReason(model.modelId)
        } else null
        val previousModel = modelReceipt?.let { ModelContinuity.previous(messages, it) }
        val observationTurn = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && effectiveAllowObservation && !readOnlyLocalMemory)
            observation?.begin(settings, assistant, conversationId, messages, model.modelId,
                previousModel?.let { it.modelId != modelReceipt.modelId || it.providerId != provider.id.toString() },
                modelIdRejectionReason = modelIdRejectionReason)
            else null
        val modelTimelineTurn = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && effectiveAllowObservation && !readOnlyLocalMemory)
            observation?.modelTimelineTurn(settings, assistant, conversationId, modelReceipt, timelineScopeSupported,
                currentModelRejectionReason = modelIdRejectionReason)
            else null
        var bodyStatusTurn = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && effectiveAllowObservation &&
            !readOnlyLocalMemory && conversationId != null)
            bodyStatus?.begin(assistant.id.toString(), conversationId.toString(), messages, hostAddress, assistant.name) else null
        if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && effectiveAllowObservation && conversationId != null) {
            bodyStatusTurn = bodyStatusTurn.withBodyDriveHistory(assistant, currentOwner = {
                runCatching { org.koin.core.context.GlobalContext.get()
                    .get<me.rerere.rikkahub.data.datastore.SettingsStore>().settingsFlow.value
                    .assistants.firstOrNull { it.id == assistant.id } }.getOrNull()
            }) {
                withContext(Dispatchers.IO) {
                    runCatching { me.rerere.rikkahub.data.orbis.body.BodyDriveDecisionHistory.open(context)
                        .report(assistant.id.toString(), conversationId.toString(), hostAddress) }.getOrNull()
                }
            }
            val wakeupPrivateReport = withContext(Dispatchers.IO) {
                runCatching {
                    me.rerere.rikkahub.data.orbis.pat.OrbisWakeupDecisionStore.open(context)
                        .privateReport(assistant.id.toString(), conversationId.toString())
                }.getOrNull()
            }
            if (wakeupPrivateReport != null) bodyStatusTurn = bodyStatusTurn?.withPrivateReport(wakeupPrivateReport) { true }
                ?: me.rerere.rikkahub.data.orbis.body.BodyStatusTurn(wakeupPrivateReport) { true }
        }
        val communityTurn = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && effectiveAllowObservation && !readOnlyLocalMemory &&
            conversationId != null && tools.any { it.name == "orbis_community" && it.isSelected() })
            me.rerere.rikkahub.data.orbis.community.CommunityRuntime.begin(context,assistant.id.toString()) else null
        val gatewayImageTurn = me.rerere.ai.util.GatewayImageTurn()
        val observedTurnGatewayRequests = java.util.concurrent.CopyOnWriteArrayList<me.rerere.ai.util.OrbisGatewayRequest>()
        val wrappedOnGatewayRequest: ((me.rerere.ai.util.OrbisGatewayRequest) -> Unit)? = { req ->
            observedTurnGatewayRequests += req
            onGatewayRequest?.invoke(req)
        }
        val attachmentMaterialTurn = me.rerere.ai.util.AttachmentMaterialTurn { notice ->
            processingStatus.value = notice
        }
        val voiceHostAddress = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && conversationId != null)
            me.rerere.rikkahub.data.orbis.voice.captureVoiceHostAddressProjection(messages, assistant.id.toString(),
                conversationId.toString(), hostAddress) { callId ->
                me.rerere.rikkahub.data.orbis.voice.OrbisVoiceCallRepository(context).get(callId)
            } else null
        val bodyDriveAddress = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && effectiveAllowObservation && conversationId != null)
            me.rerere.rikkahub.data.orbis.body.captureBodyDriveAddressProjection(messages, assistant.id.toString(),
                conversationId.toString(), hostAddress) { eventId, occurredAt ->
                me.rerere.rikkahub.data.orbis.body.BodyDriveDecisionHistory.open(context)
                    .readExact(assistant.id.toString(), conversationId.toString(), eventId, occurredAt)
            } else null
        val activityResultAddress = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && conversationId != null)
            me.rerere.rikkahub.data.orbis.activities.captureActivityResultAddressProjection(messages,
                assistant.id.toString(), conversationId.toString(), hostAddress) { jobId ->
                withContext(Dispatchers.IO) {
                    me.rerere.rikkahub.data.orbis.workshop.ImageWorkshop.open(context).ledger.get(jobId)
                }
            } else null
        val inputSnapshot = GenerationInputSnapshot(enableUserMessageTime = assistant.enableUserMessageTime,
            modelNotice = if (settings.aiGlobalObservation || fastVoiceCallActive) null else ModelContinuity.notice(modelReceipt, previousModel, hostAddress),
            observation = observationTurn?.report, bodyStatus = bodyStatusTurn?.report, communityHint = communityTurn?.report, modelTimeline = modelTimelineTurn,
            toolInitiative = if (me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED && !readOnlyLocalMemory && !fastVoiceCallActive)
                settings.toolInitiative.prompt else null,
            initialToolNoticeProjection = { toolTiming?.projectInitial(it) ?: it }, voiceCallPrompt = voiceCallPrompt, address = hostAddress,
            hostAddressProjection = { source ->
                val voiced = voiceHostAddress?.project(source) ?: source
                val driven = bodyDriveAddress?.project(voiced) ?: voiced
                val market = me.rerere.rikkahub.data.orbis.market.projectMarketDeliveryAddress(driven, hostAddress)
                activityResultAddress?.project(market) ?: market
            })
        val turnTracker = GenerationTurnTracker(
            turnId = Uuid.random().toString(),
            wakeSource = resolveOrbisWakeSource(messages, wakeSource, readOnlyLocalMemory),
            turnUsage = messages.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }?.turnUsage,
        )
        return GenerationRunPrep(
            hostAddress = hostAddress,
            provider = provider,
            providerImpl = providerImpl,
            toolTiming = toolTiming,
            modelReceipt = modelReceipt,
            observationTurn = observationTurn,
            modelTimelineTurn = modelTimelineTurn,
            bodyStatusTurn = bodyStatusTurn,
            communityTurn = communityTurn,
            gatewayImageTurn = gatewayImageTurn,
            observedTurnGatewayRequests = observedTurnGatewayRequests,
            wrappedOnGatewayRequest = wrappedOnGatewayRequest,
            attachmentMaterialTurn = attachmentMaterialTurn,
            inputSnapshot = inputSnapshot,
            turnTracker = turnTracker,
            fastVoiceCallActive = fastVoiceCallActive,
            fastVoiceCallId = fastVoiceCallId,
            fastVoiceCallVideo = fastVoiceCallVideo,
        )
    }

    private suspend fun generateInternal(
        gatewayImageTurn: me.rerere.ai.util.GatewayImageTurn,
        attachmentMaterialTurn: me.rerere.ai.util.AttachmentMaterialTurn? = null,
        orbisChatVideoTurn: me.rerere.rikkahub.data.model.OrbisChatVideoTurn? = null,
        orbisAnimatedGifTurn: me.rerere.rikkahub.data.model.OrbisAnimatedGifTurn? = null,
        inputSnapshot: GenerationInputSnapshot,
        assistant: Assistant,
        settings: Settings,
        messages: List<UIMessage>,
        onUpdateMessages: suspend (List<UIMessage>) -> Unit,
        transformers: List<MessageTransformer>,
        model: Model,
        providerImpl: Provider<ProviderSetting>,
        provider: ProviderSetting,
        tools: List<Tool>,
        schemaText: String,
        memories: List<AssistantMemory>,
        stream: Boolean,
        processingStatus: MutableStateFlow<String?> = MutableStateFlow(null),
        conversationSystemPrompt: String? = null,
        conversationId: Uuid? = null,
        conversationModeInjectionIds: Set<Uuid> = emptySet(),
        conversationLorebookIds: Set<Uuid> = emptySet(),
        workspaceCwd: String? = null,
        orbisPrompt: OrbisConversationPrompt = OrbisConversationPrompt(),
        compactionControl: ConversationCompactionControl? = null,
        includeCompactionReminder: Boolean = false,
        localMemoryTurn: me.rerere.rikkahub.data.orbis.memory.OrbisMemoryTurn? = null,
        observationTurn: me.rerere.rikkahub.data.orbis.observation.AiObservationTurn? = null,
        modelTimelineTurn: me.rerere.rikkahub.data.orbis.observation.ModelTimelineTurn? = null,
        toolTiming: ToolTiming? = null,
        bodyStatusTurn: me.rerere.rikkahub.data.orbis.body.BodyStatusTurn? = null,
        communityTurn: me.rerere.rikkahub.data.orbis.community.CommunityRuntime.CommunityHintTurn? = null,
        encounterTurn: me.rerere.rikkahub.data.orbis.encounter.EncounterLiveBriefTurn? = null,
        screenShareTurn: me.rerere.rikkahub.data.ai.transformers.ScreenShareTurn? = null,
        maxAutomaticContinuations: Int = 5,
        consultationBusyWaitUntilMillis: Long? = null,
        onGatewayRequest: ((me.rerere.ai.util.OrbisGatewayRequest) -> Unit)? = null,
        requireActiveTurn: () -> Unit = {},
        onPreparedUsage: (Long) -> Unit = {},
        readOnlyPreflight: Boolean = false,
        validateProviderCompletion: ((String?) -> Unit)? = null,
        orbisTurnId: String? = null,
        orbisStepIndex: Int? = null,
        orbisWakeSource: String? = null,
        fastVoiceCallActive: Boolean = false,
        fastVoiceCallId: String? = null,
        resumedApprovalTail: Pair<Uuid, Set<String>>? = null,
    ): UIMessage {
        val hostAddress = HostUserAddress(settings.displaySetting.hostUserAddress)
        val recalled = if (conversationId != null) readRecallState?.invoke(assistant.id, conversationId).orEmpty()
            .associateBy { it.id } else emptyMap()
        fun recallProjection(message: UIMessage): UIMessage {
            val saved = recalled[message.id]
            return message.copy(orbisRecalled = message.orbisRecalled || saved?.orbisRecalled == true,
                orbisQuoteRecalled = message.orbisQuoteRecalled || saved?.orbisQuoteRecalled == true).recallModelInput(hostAddress)
        }
        var initialEstimate: Long? = null
        var initialSelection: GenerationContextSelection? = null
        inputSnapshot.initializeInput {
            // Human display redaction must never erase the owning assistant's tool history.
            // Keep the ordinary context-selection policy; no privacy placeholder is model input.
            val archivedProjection = if(conversationId!=null && me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED) {
                val games = me.rerere.rikkahub.data.orbis.tabletop.gameArchiveProjection(context,assistant.id.toString(),conversationId.toString(),messages)
                val calls = me.rerere.rikkahub.data.orbis.voice.voiceArchiveProjection(context,assistant.id.toString(),conversationId.toString(),games)
                me.rerere.rikkahub.data.ai.segmentarchive.segmentArchiveProjection(context,assistant.id.toString(),conversationId.toString(),calls)
            } else messages
            val voiceScopedProjection = if (fastVoiceCallActive) {
                me.rerere.rikkahub.data.orbis.voice.projectFastVoiceCallContext(archivedProjection, fastVoiceCallId)
            } else {
                archivedProjection
            }
            val selection = GenerationContextSelection(voiceScopedProjection.map(::recallProjection), assistant.contextMessageLimit,
                reasoningExperimentProjection = provider is ProviderSetting.OpenAI && !provider.useResponseApi &&
                    provider.chatGptAccountId == null && provider.includeHistoryReasoning)
            initialSelection = selection
            val readReceipts = if (conversationId != null && !fastVoiceCallActive && me.rerere.rikkahub.BuildConfig.ORBIS_ENABLED)
                me.rerere.rikkahub.data.orbis.readreceipt.humanReadReceiptSnapshot(
                    context, assistant.id, conversationId, orbisPrompt.humanReadReceipts)
                else emptyMap()
            // A changed message-count projection cannot inherit the previous full request's usage.
            if (selection.includesWholeBranch && voiceScopedProjection == messages) {
                initialEstimate = estimateCurrentContext(messages, model.id).tokens
            }
            buildList {
                val system = appendOrbisConversationPrompt(buildString {
                    val effectiveSystemPrompt =
                        if (assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
                            conversationSystemPrompt
                        } else {
                            assistant.systemPrompt
                        }
                    if (effectiveSystemPrompt.isNotBlank()) {
                        append(effectiveSystemPrompt)
                    }

                    // 记忆
                    if (legacyMemoryEnabled(assistant.enableMemory)) {
                        appendLine()
                        append(buildMemoryPrompt(memories = memories))
                    }
                    // 工具prompt
                    tools.forEach { tool ->
                        appendLine()
                        append(tool.systemPrompt(model, messages))
                    }
                }, orbisPrompt)
                if (system.isNotBlank()) {
                    add(UIMessage.system(prompt = system).copy(isSynthetic = true))
                }
                addAll(me.rerere.rikkahub.data.model.projectManualContextAddress(selection.requestMessages(), hostAddress))
            }.let { selected ->
                if (assistant.sendHistoryImages || conversationId == null) selected
                else me.rerere.rikkahub.data.ai.tools.projectHistoryImages(selected, assistant.id, conversationId)
            }.transforms(
                transformers = transformers,
                context = context,
                model = model,
                assistant = assistant,
                settings = settings,
                conversationModeInjectionIds = conversationModeInjectionIds,
                conversationLorebookIds = conversationLorebookIds,
                processingStatus = processingStatus,
                workspaceCwd = workspaceCwd,
            ).projectHumanThoughts(hostAddress).let { projected ->
                me.rerere.rikkahub.data.orbis.readreceipt.projectHumanReadReceipts(
                    projected, readReceipts, orbisPrompt.humanReadReceipts, selection.requestMessages(), hostAddress)
            }.let { projected -> localMemoryTurn?.project(projected) ?: projected }.let { projected ->
                val tail = resumedApprovalTail
                if (tail != null && projected.lastOrNull()?.id == tail.first) {
                    projected.dropLast(1) + normalizeToolContinuationResponseEnvelope(projected.last(), tail.second)
                } else projected
            }.also { projected ->
                // A reversible local pruning projection must not retain the old, larger usage
                // anchor. The snapshot will estimate its actual bounded request plus tools.
                if (shouldResetProjectedUsageEstimate(messages, projected)) initialEstimate = null
            }
        }
        // This runs outside the one-time transform block: tools can cross the threshold mid-wake.
        // Regenerating a historical slice may remind without granting whole-conversation compact.
        val includeHistoryReasoningInEstimate =
            assistant.injectHistoryReasoningIntoContext ||
                (provider is ProviderSetting.OpenAI && !provider.useResponseApi &&
                    provider.chatGptAccountId == null && provider.includeHistoryReasoning)
        val prepared = inputSnapshot.prepareRequest(
            schemaText = schemaText,
            thresholdTokens = compactionControl?.thresholdTokens ?: assistant.compactionThresholdTokens,
            includeCompactionReminder = includeCompactionReminder,
            initialEstimate = initialEstimate,
            includeHistoryReasoningInEstimate = includeHistoryReasoningInEstimate,
        )
        compactionControl?.observeRequestEstimate(prepared.estimatedTokens)
        onPreparedUsage(prepared.estimatedTokens)
        // Reversible tool deletions carry only a compact AI brief receipt (name + outcome)
        // before stripping private undo payloads, never full args/outputs/attachments.
        val resolvedStAudioEnabled = resolveTurnStAudioEnabled(
            videoTurn = orbisChatVideoTurn,
            readOnlyPreflight = readOnlyPreflight,
            assistant = assistant,
            model = model,
            provider = provider,
            messages = prepared.messages,
        )
        val isStAudioRoute = me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient
            .isEligibleStOpenAiRoute(provider = provider, model = model)
        val nativeAudioActive = !readOnlyPreflight &&
            assistant.chatAudioRoute(model, provider, stAudioEnabled = resolvedStAudioEnabled) == ChatAudioRoute.NATIVE
        val callNativeAudioActive = !readOnlyPreflight &&
            assistant.callNativeAudioActive(
                model = model,
                provider = provider,
                stAudioEnabled = resolvedStAudioEnabled,
                isStRoute = isStAudioRoute,
            )
        var activeOrbisChatVideoTurn = orbisChatVideoTurn
        val internalMessages = prepared.messages.map { message ->
            val current = recalled[message.id]
            if (current?.orbisRecalled == true && !message.orbisRecalled ||
                current?.orbisQuoteRecalled == true && !message.orbisQuoteRecalled) recallProjection(message) else message
        }.projectDeletedToolBriefReceipts().let { projected ->
            me.rerere.rikkahub.data.model.projectOrbisNativeAudioForRequest(
                messages = projected,
                nativeAudioEnabled = nativeAudioActive,
                degradeOrdinaryAudioWhenDisabled = provider !is ProviderSetting.Google,
                address = hostAddress,
                callNativeAudioEnabled = callNativeAudioActive,
                isCallNativeAudioPermitted = { _, partCallId ->
                    me.rerere.rikkahub.service.OrbisVoiceCallRuntime.getIfInitialized()
                        ?.permitsLiveCallNativeAudio(
                            assistantId = assistant.id.toString(),
                            conversationId = conversationId?.toString(),
                            callId = partCallId,
                        ) == true
                },
                prepareCombinedWireAudio = { audios ->
                    me.rerere.rikkahub.data.model.prepareAndroidCombinedNativeWireAudio(context, audios)
                },
                prepareWireAudio = { audio ->
                    me.rerere.rikkahub.data.model.prepareAndroidNativeWireAudio(context, audio)
                },
            )
        }.let { projected ->
            val videoTurn = orbisChatVideoTurn ?: run {
                val inspectAvailable = tools.any { it.name == me.rerere.rikkahub.data.ai.tools.ORBIS_VIDEO_INSPECT_TOOL_NAME } &&
                    model.inputModalities.contains(me.rerere.ai.provider.Modality.IMAGE)
                createOrbisChatVideoTurn(
                    messages = projected,
                    readOnlyPreflight = readOnlyPreflight,
                    model = model,
                    provider = provider,
                    settings = settings,
                    assistant = assistant,
                    canInspectMore = inspectAvailable,
                    conversationId = conversationId,
                )
            }
            activeOrbisChatVideoTurn = videoTurn
            videoTurn.project(projected)
        }.let { projected ->
            if (readOnlyPreflight) projected
            else if (orbisAnimatedGifTurn != null) orbisAnimatedGifTurn.project(projected)
            else {
                me.rerere.rikkahub.data.model.projectOrbisAnimatedGifForRequest(
                    messages = projected,
                    modelSupportsImages = model.inputModalities.contains(me.rerere.ai.provider.Modality.IMAGE),
                    expandGif = { img, maxFrames ->
                        me.rerere.rikkahub.data.model.prepareAndroidAnimatedGifKeyFrames(context, img, maxFrames)
                    },
                )
            }
        }.let { projected ->
            me.rerere.rikkahub.data.orbis.encounter.projectEncounterToolFramesForRequest(projected)
        }.map { projected ->
            projected.withoutDeletedToolRecordData()
        }.withVoiceNoteTranscripts(hostAddress).let { projected ->
            val modelIdMap = settings.providers.flatMap { it.models }.associate { it.id to it.modelId }
            val providerHint = when (provider) {
                is ProviderSetting.Google -> "google"
                is ProviderSetting.Claude -> "claude"
                else -> "openai"
            }
            projectHistoryReasoningIntoContext(
                messages = projected,
                enabled = assistant.injectHistoryReasoningIntoContext,
                targetModelId = model.modelId,
                targetModelUuid = model.id,
                targetProviderHint = providerHint,
                modelIdLookup = modelIdMap::get,
                deepSeekReasoningFilter = assistant.deepSeekReasoningFilter,
            )
        }
        modelTimelineTurn?.observe(internalMessages)
        // Resolve expiring frame handles anew for each HTTP attempt; never freeze image bytes
        // into history, the continuation snapshot, or a retry that may outlive their TTL.
        suspend fun providerMessages(): List<UIMessage> {
            // Host-bound identity survives in-turn compaction and message-count projection.
            requireActiveTurn()
            if (readOnlyPreflight) return (localMemoryTurn?.project(internalMessages) ?: internalMessages)
                .let { bodyStatusTurn?.project(it) ?: it }.withMcpModelNames()
            val withObservation = observationTurn?.project(internalMessages) ?: internalMessages
            val withTimeline = modelTimelineTurn?.project(withObservation) ?: withObservation
            val withMemory = localMemoryTurn?.project(withTimeline) ?: withTimeline
            val withBody = (bodyStatusTurn?.project(withMemory) ?: withMemory)
                .let { communityTurn?.project(it) ?: it }
                .let { encounterTurn?.project(it) ?: it }
            val modelSupportsImages = model.inputModalities.contains(me.rerere.ai.provider.Modality.IMAGE)
            return me.rerere.rikkahub.data.ai.transformers.projectOrbisVideoRequestImages(
                context, assistant.id.toString(), withBody,
                modelSupportsImages = modelSupportsImages).let { projected ->
                me.rerere.rikkahub.data.ai.transformers.projectOrbisScreenShareImages(screenShareTurn, projected,
                    modelSupportsImages)
            }.let { projected ->
                me.rerere.rikkahub.data.model.projectOrbisChatVideoInspectHandles(
                    assistantId = assistant.id.toString(),
                    conversationId = conversationId?.toString(),
                    messages = projected,
                    modelSupportsImages = modelSupportsImages,
                )
            }.withMcpModelNames()
        }
        // Publish once per new invocation, not on tool continuations. Counts remain local, never
        // alter prompts/cache keys, and deliberately do not claim upstream delivery or recall.
        if (conversationId != null && !readOnlyPreflight) initialSelection?.let { selection ->
            generationContextReceipts.record(conversationId.toString(),
                selection.receipt(internalMessages, System.currentTimeMillis()))
        }

        var messages: List<UIMessage> = messages
        val params = TextGenerationParams(
            gatewayImageTurn = gatewayImageTurn,
            model = model,
            temperature = assistant.temperature,
            topP = assistant.topP,
            maxTokens = assistant.maxTokens,
            tools = tools,
            reasoningLevel = resolveEffectiveTurnReasoningLevel(
                assistant = assistant,
                voiceCallActive = inputSnapshot.hasVoiceCallPrompt,
                messages = messages,
            ),
            customHeaders = buildList {
                addAll(assistant.customHeaders)
                addAll(model.customHeaders)
            },
            customBody = buildList {
                addAll(assistant.customBodies)
                addAll(model.customBodies)
            },
            sessionId = conversationId?.toString(),
            orbisConversationId = conversationId?.toString(),
            orbisTurnId = orbisTurnId,
            orbisStepIndex = orbisStepIndex,
            orbisWakeSource = orbisWakeSource,
            skipStAutoMemory = fastVoiceCallActive,
            modelIdByUuid = settings.providers.flatMap { it.models }.associate { it.id to it.modelId },
            maxAutomaticContinuations = maxAutomaticContinuations,
            onGatewayRequest = onGatewayRequest,
            onPrefixObservation = if ((me.rerere.rikkahub.BuildConfig.DEBUG ||
                (provider as? ProviderSetting.OpenAI)?.cacheDiagnostics == true ||
                (provider as? ProviderSetting.Claude)?.cacheDiagnostics == true ||
                (provider as? ProviderSetting.Google)?.cacheDiagnostics == true) && !readOnlyPreflight) ({ evidence ->
                LocalPrefixDiagnostics.record(context, evidence)
            }) else null,
            deepSeekReasoningFilter = assistant.deepSeekReasoningFilter,
            enableNativeAudioInput = nativeAudioActive || callNativeAudioActive,
            attachmentMaterialTurn = attachmentMaterialTurn,
            preserveGoogleToolSignaturesForEffectiveRoute = activeOrbisChatVideoTurn?.hasConfirmedStGoogleInlineVideo == true,
        )
        try {
            if (stream) {
                // 每次重试都从本次模型调用开始前的消息快照重新合并，避免将重试响应
                // 追加到已经展示的半截回复后面。预先创建助手消息可让所有尝试复用同一 ID，
                // ChatService 因而会覆盖当前分支，而不是创建新的候选消息。
                val responseBaseMessages =
                    if (messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                        messages
                    } else {
                        messages + UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = emptyList(),
                            modelId = model.id,
                        )
                    }
                var retryCount = 0
                var sawAnyChunk = false
                var screenRequestOutcomeUnknown = false

                while (true) {
                    sawAnyChunk = false
                    val streamChunkHandler = StreamChunkHandler(model)
                    val responseChunkHandler = StreamChunkHandler(model)
                    var attemptResponse = listOf(UIMessage(
                        role = MessageRole.ASSISTANT,
                        parts = emptyList(),
                        modelId = model.id,
                    ))
                    var attemptMessages = responseBaseMessages
                    var completionCount=0;var completionReason:String?=null
                    try {
                        val requestMessages = providerMessages()
                        val attemptStarted = android.os.SystemClock.elapsedRealtimeNanos()
                        providerImpl.streamText(
                            providerSetting = provider,
                            messages = requestMessages,
                            params = params
                        ).collect { chunk ->
                            sawAnyChunk = true
                            if(chunk is me.rerere.ai.ui.StreamChunk.Finish){completionCount++;completionReason=chunk.finishReason}
                            try {
                                if (retryCount > 0) {
                                    processingStatus.value = null
                                }
                                requireBoundedGenerationChunk(chunk)
                                val candidate = streamChunkHandler.handle(attemptMessages, chunk)
                                requireBoundedWorkingMessage(candidate.lastOrNull())
                                attemptResponse = responseChunkHandler.handle(attemptResponse, chunk)
                                onUpdateMessages(candidate)
                                attemptMessages = candidate
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Throwable) {
                                // 下游消息转换或 UI 更新失败不属于网络故障，不能重放模型请求。
                                throw StreamChunkHandlingException(error)
                            }
                        }
                        val attemptElapsed = android.os.SystemClock.elapsedRealtimeNanos() - attemptStarted
                        validateProviderCompletion?.invoke(completionReason.takeIf {completionCount==1})
                        // Only the successful attempt becomes a continuation segment.
                        // A failed partial step is replaced on retry; completed prior
                        // messages and tool results remain in responseBaseMessages.
                        // Also publish an assistant boundary when a clean stream contains no
                        // chunks: silence must not mark the preceding human message as a reply.
                        if (!sawAnyChunk) onUpdateMessages(attemptMessages)
                        val rawResponse = copyGenerationMessage(attemptResponse.last().finishReasoning())
                        toolTiming?.recordSuccessfulResponse(rawResponse.usage?.completionTokens?.toLong(), attemptElapsed)
                        return rawResponse
                    } catch (error: Throwable) {
                        if (error is StreamChunkHandlingException) {
                            throw error.cause ?: error
                        }
                        currentCoroutineContext().ensureActive()
                        val safeError = if (screenShareTurn != null) sanitizeScreenShareFailure(error, screenRequestOutcomeUnknown) else error
                        if (error is IOException) screenRequestOutcomeUnknown = true
                        val busyDelay = consultationBusyDelayMillis(safeError,
                            consultationBusyWaitUntilMillis, System.currentTimeMillis(), sawAnyChunk)
                        if (busyDelay != null) {
                            processingStatus.value = "咨询室正在等待同一网关的当前对话完成…"
                            delay(busyDelay)
                            continue
                        }
                        KnownEmptyCompletionFailure.completionOrNull(safeError, attemptResponse.last())?.let { completed ->
                            // Older ST versions treated silence as a synthetic failure. Complete
                            // normally, preserving this bubble's thinking and prior tool receipts.
                            if (!sawAnyChunk) onUpdateMessages(attemptMessages)
                            toolTiming?.recordSuccessfulResponse(null, 0)
                            return copyGenerationMessage(completed)
                        }
                        retryCount = awaitNetworkRetryOrThrow(
                            error = safeError,
                            retryCount = retryCount,
                            processingStatus = processingStatus,
                            enabled = settings.networkSetting.enableAutoRetry,
                            receivedAnyChunk = sawAnyChunk,
                        )
                    }
                }
            } else {
                var successfulAttemptElapsed = 0L
                val result = try {
                    executeProviderRequestWithRetry(
                        processingStatus = processingStatus,
                        enabled = settings.networkSetting.enableAutoRetry,
                        consultationBusyWaitUntilMillis = consultationBusyWaitUntilMillis,
                        sanitizeScreenFailure = screenShareTurn != null,
                    ) {
                        val requestMessages = providerMessages()
                        val attemptStarted = android.os.SystemClock.elapsedRealtimeNanos()
                        providerImpl.generateText(
                            providerSetting = provider,
                            messages = requestMessages,
                            params = params,
                        ).also { successfulAttemptElapsed = android.os.SystemClock.elapsedRealtimeNanos() - attemptStarted }
                    }
                } catch (error: Throwable) {
                    currentCoroutineContext().ensureActive()
                    KnownEmptyCompletionFailure.completionOrNull(error, null)?.let { completed ->
                        val response = completed.copy(modelId = model.id)
                        val completedMessages = if (messages.lastOrNull()?.role == MessageRole.ASSISTANT) {
                            messages.dropLast(1) + messages.last().finishReasoning()
                        } else messages + response
                        onUpdateMessages(completedMessages)
                        toolTiming?.recordSuccessfulResponse(null, 0)
                        return copyGenerationMessage(response)
                    }
                    throw error
                }
                validateProviderCompletion?.invoke(result.finishReason)
                toolTiming?.recordSuccessfulResponse((result.usage ?: result.message.usage)?.completionTokens?.toLong(), successfulAttemptElapsed)
                messages = messages.handleTextGenerationResult(result = result, model = model)
                onUpdateMessages(messages)
                return copyGenerationMessage(result.message.copy(
                    modelId = model.id,
                    usage = result.usage ?: result.message.usage,
                ).finishReasoning())
            }
        } finally {
            processingStatus.value = null
        }
    }

    private suspend fun <T> executeProviderRequestWithRetry(
        processingStatus: MutableStateFlow<String?>,
        enabled: Boolean,
        consultationBusyWaitUntilMillis: Long? = null,
        sanitizeScreenFailure: Boolean = false,
        block: suspend () -> T,
    ): T {
        var retryCount = 0
        var screenRequestOutcomeUnknown = false
        while (true) {
            try {
                return block()
            } catch (error: Throwable) {
                currentCoroutineContext().ensureActive()
                val safeError = if (sanitizeScreenFailure) sanitizeScreenShareFailure(error, screenRequestOutcomeUnknown) else error
                if (error is IOException) screenRequestOutcomeUnknown = true
                val busyDelay = consultationBusyDelayMillis(safeError,
                    consultationBusyWaitUntilMillis, System.currentTimeMillis(), sawOutput = false)
                if (busyDelay != null) {
                    processingStatus.value = "咨询室正在等待同一网关的当前对话完成…"
                    delay(busyDelay)
                    continue
                }
                retryCount = awaitNetworkRetryOrThrow(
                    error = safeError,
                    retryCount = retryCount,
                    processingStatus = processingStatus,
                    enabled = enabled,
                )
            }
        }
    }

    private suspend fun awaitNetworkRetryOrThrow(
        error: Throwable,
        retryCount: Int,
        processingStatus: MutableStateFlow<String?>,
        enabled: Boolean,
        receivedAnyChunk: Boolean = false,
    ): Int {
        // 用户主动停止生成时，底层连接也可能以 IOException("canceled") 收尾；
        // 先检查协程状态，确保取消不会被当作网络波动重新拉起。
        currentCoroutineContext().ensureActive()
        if (!canAutomaticallyRetryProvider(error, enabled, retryCount, MAX_PROVIDER_NETWORK_RETRIES, receivedAnyChunk)) {
            throw error
        }
        // Policy permits only IO failures, before any response chunk. HTTP 400/402 are not retried.
        val networkError = error as IOException

        val nextRetryCount = retryCount + 1
        val retryDelay = INITIAL_PROVIDER_RETRY_DELAY_MS shl retryCount
        processingStatus.value = context.getString(
            R.string.chat_generation_network_retrying,
            getNetworkErrorMessage(networkError),
            nextRetryCount,
            MAX_PROVIDER_NETWORK_RETRIES,
        )
        Log.w(
            TAG,
            "Provider connection failed, retrying in ${retryDelay}ms " +
                    "($nextRetryCount/$MAX_PROVIDER_NETWORK_RETRIES)",
            error,
        )
        delay(retryDelay)
        return nextRetryCount
    }

    private fun getNetworkErrorMessage(error: IOException): String {
        val messageRes = when (error) {
            is UnknownHostException -> R.string.chat_generation_network_unknown_host
            is SocketTimeoutException -> R.string.chat_generation_network_timeout
            is ConnectException, is NoRouteToHostException -> R.string.chat_generation_network_unreachable
            else -> R.string.chat_generation_network_disconnected
        }
        return context.getString(messageRes)
    }

    private fun maybeTruncateToolOutput(
        toolCallId: String,
        output: List<UIMessagePart>,
        hasShellAccess: Boolean,
    ): List<UIMessagePart> {
        val textParts = output.filterIsInstance<UIMessagePart.Text>()
        val nonTextParts = output.filter { it !is UIMessagePart.Text }
        val totalChars = textParts.sumOf { it.text.length }

        if (totalChars <= MAX_TOOL_OUTPUT_CHARS || !hasShellAccess) return output

        Log.i(TAG, "maybeTruncateToolOutput: truncating tool $toolCallId output ($totalChars chars)")

        val fullText = textParts.joinToString("\n") { it.text }
        val preview = fullText.takeAtCodePointBoundary(TOOL_OUTPUT_PREVIEW_CHARS)

        val fileName = "${toolCallId}.txt"
        val outputDir = File(context.filesDir, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        File(outputDir, fileName).writeText(fullText)

        return listOf(
            UIMessagePart.Text(
                buildString {
                    appendLine("[工具输出共${totalChars}字符，以下为预览]")
                    appendLine("完整输出：/tool_outputs/$fileName")
                    appendLine("读取：`cat /tool_outputs/$fileName`")
                    appendLine("检索：`grep \"pattern\" /tool_outputs/$fileName`")
                    appendLine()
                    append(preview)
                }
            )
        ) + nonTextParts
    }

    private suspend fun resolveTurnStAudioEnabled(
        videoTurn: me.rerere.rikkahub.data.model.OrbisChatVideoTurn?,
        readOnlyPreflight: Boolean,
        assistant: Assistant,
        model: Model,
        provider: ProviderSetting,
        messages: List<UIMessage>,
    ): Boolean? {
        if (readOnlyPreflight) return null
        val wantsChatNative = assistant.chatAudioRoute(model, provider) == ChatAudioRoute.NATIVE
        val wantsCallNative = assistant.callNativeAudioActive(model, provider, stAudioEnabled = true, isStRoute = false)
        if (!wantsChatNative && !wantsCallNative) return null
        if (me.rerere.rikkahub.data.model.findCurrentNativeAudioUserTurnIndices(messages).isEmpty()) return null
        if (!me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(
                provider = provider,
                model = model,
            )
        ) {
            return null
        }
        val resolve: suspend () -> Boolean? = {
            val httpClient = runCatching {
                org.koin.java.KoinJavaComponent.getKoin().get<okhttp3.OkHttpClient>()
            }.getOrElse { okhttp3.OkHttpClient() }
            me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.resolveAudioEnabled(
                client = httpClient,
                provider = provider,
                model = model,
            )
        }
        return if (videoTurn != null) videoTurn.resolveStAudioEnabledOnce(resolve) else resolve()
    }

    private suspend fun createOrbisChatVideoTurn(
        messages: List<UIMessage>,
        readOnlyPreflight: Boolean,
        model: Model,
        provider: ProviderSetting,
        settings: Settings,
        assistant: Assistant,
        canInspectMore: Boolean,
        conversationId: Uuid? = null,
    ): me.rerere.rikkahub.data.model.OrbisChatVideoTurn {
        val hasAnyChatVideo = messages.any { msg -> msg.parts.any { it is UIMessagePart.Video } }
        val openAiVideoRoute = me.rerere.rikkahub.data.model.resolveEffectiveOpenAiVideoRoute(model, assistant)
        val stVideoCapability = if (!readOnlyPreflight &&
            hasAnyChatVideo &&
            !openAiVideoRoute.hasMessagesOverride &&
            !openAiVideoRoute.hasInvalidModelOverride &&
            me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(
                provider = provider,
                model = model,
                effectiveModelIdOverride = openAiVideoRoute.effectiveModelId,
            )
        ) {
            val httpClient = runCatching {
                org.koin.java.KoinJavaComponent.getKoin().get<okhttp3.OkHttpClient>()
            }.getOrElse { okhttp3.OkHttpClient() }
            me.rerere.rikkahub.data.orbis.video.OrbisStVideoCapabilityClient.resolveCapability(
                client = httpClient,
                provider = provider,
                model = model,
                effectiveModelIdOverride = openAiVideoRoute.effectiveModelId,
            )
        } else null
        return me.rerere.rikkahub.data.model.OrbisChatVideoTurn(
            useStVideoUniformText = stVideoCapability != null,
            prepareVideoWithSlot = { messageId, partIndex, video, meta ->
                if (readOnlyPreflight) {
                    me.rerere.rikkahub.data.model.PreparedChatVideoTurnResult.Skipped("预检阶段未展开视频内容")
                } else {
                    val httpClient = runCatching {
                        org.koin.java.KoinJavaComponent.getKoin().get<okhttp3.OkHttpClient>()
                    }.getOrElse { okhttp3.OkHttpClient() }
                    me.rerere.rikkahub.data.model.prepareAndroidChatVideoTurn(
                        context = context,
                        httpClient = httpClient,
                        model = model,
                        provider = provider,
                        settings = settings,
                        assistant = assistant,
                        canInspectMore = canInspectMore,
                        part = video,
                        meta = meta,
                        stVideoCapability = stVideoCapability,
                        conversationId = conversationId,
                        messageId = messageId,
                        partIndex = partIndex,
                    )
                }
            },
        )
    }

    private suspend fun hydrateResumeVideoTurnIfNeeded(
        orbisChatVideoTurn: me.rerere.rikkahub.data.model.OrbisChatVideoTurn,
        toolsToProcess: List<UIMessagePart.Tool>,
        messages: List<UIMessage>,
        assistant: Assistant,
        conversationId: Uuid?,
    ) {
        if (orbisChatVideoTurn.isInitialized ||
            toolsToProcess.none { it.toolName == me.rerere.rikkahub.data.ai.tools.ORBIS_VIDEO_INSPECT_TOOL_NAME }
        ) {
            return
        }
        val recalledResume = if (conversationId != null) {
            readRecallState?.invoke(assistant.id, conversationId).orEmpty().associateBy { it.id }
        } else {
            emptyMap()
        }
        val hydratedResume = messages.map { msg ->
            val saved = recalledResume[msg.id]
            if (saved?.orbisRecalled == true && !msg.orbisRecalled) msg.copy(orbisRecalled = true) else msg
        }
        orbisChatVideoTurn.project(hydratedResume)
    }

    private suspend fun maybeFinishVoiceNoteTurn(
        messages: List<UIMessage>,
        executedTools: List<UIMessagePart.Tool>,
        responseForContinuation: UIMessage?,
        resumedApprovalBatchIds: List<String>?,
        resolvedToolNamesByCallId: Map<String, String>,
        hasPendingCompaction: Boolean,
        emitTerminalEvidence: Boolean,
        conversationId: Uuid?,
        allowObservation: Boolean,
        readOnlyLocalMemory: Boolean,
        provider: ProviderSetting,
        assistant: Assistant,
        model: Model,
        settings: Settings,
        outputTransformers: List<OutputMessageTransformer>,
        outputScope: OutputGenerationScope?,
        privatePresentation: PrivateRoomGenerationPresentation,
        pluginChecks: me.rerere.rikkahub.data.orbis.plugins.PluginResponseChecks?,
        modelReceipt: me.rerere.ai.ui.ConfiguredModelReceipt?,
        observedGatewayRequests: List<me.rerere.ai.util.OrbisGatewayRequest>,
        gatewayImageTurn: me.rerere.ai.util.GatewayImageTurn,
        attachmentMaterialTurn: me.rerere.ai.util.AttachmentMaterialTurn,
    ): List<UIMessage>? {
        val awaitingTopicSummary = conversationId != null && allowObservation && !readOnlyLocalMemory &&
            runCatching {
                me.rerere.rikkahub.data.orbis.market.TopicGames(context, assistant.id.toString(), conversationId.toString())
                    .awaitingSummary(messages)
            }.getOrDefault(false)
        if (awaitingTopicSummary) return null
        val isStGatewayRoute = isStGatewayRouteForVoiceNoteEarlyFinish(
            provider = provider,
            assistant = assistant,
            model = model,
            observedGatewayRequests = observedGatewayRequests,
            gatewayImageTurn = gatewayImageTurn,
            attachmentMaterialTurn = attachmentMaterialTurn,
        )
        // Always gate by the full ordered batch IDs of THIS model response step (or the persisted
        // approval-pause batch IDs on resume). If legacy approval resume has no persisted batch IDs,
        // pass emptySet() so shouldFinishTurnAfterVoiceNoteTools fails closed and continues normally.
        val originalBatchOrderedIds = if (responseForContinuation != null) {
            responseForContinuation.getTools().map { it.toolCallId }.distinct()
        } else {
            resumedApprovalBatchIds.orEmpty().distinct()
        }
        val originalBatchToolCallIds = originalBatchOrderedIds.toSet()
        if (!me.rerere.rikkahub.data.model.shouldFinishTurnAfterVoiceNoteTools(
                executedTools = executedTools,
                currentAssistantMessage = messages.last(),
                hasPendingCompaction = hasPendingCompaction,
                emitTerminalEvidence = emitTerminalEvidence,
                allowEarlyFinishForRoute = !isStGatewayRoute,
                originalBatchToolCallIds = originalBatchToolCallIds,
                resolvedToolNamesByCallId = resolvedToolNamesByCallId,
            )
        ) {
            return null
        }
        suspend fun applyScopedTransform(
            snapshot: List<UIMessage>,
            transform: suspend (List<UIMessage>) -> List<UIMessage>,
        ): List<UIMessage> = outputScope?.apply(snapshot, transform) ?: transform(snapshot)

        var updated = applyScopedTransform(messages) { active ->
            active.visualTransforms(
                transformers = outputTransformers,
                context = context,
                model = model,
                assistant = assistant,
                settings = settings,
            )
        }
        updated = applyScopedTransform(updated) { active ->
            active.onGenerationFinish(
                transformers = outputTransformers,
                context = context,
                model = model,
                assistant = assistant,
                settings = settings,
            )
        }
        updated = updated.dropLast(1) + updated.last().copy(
            finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
            orbisApprovalToolCatalog = null,
            orbisPendingApprovalBatchToolCallIds = null,
            orbisVoiceNoteTurnFinished = true,
            orbisVoiceNoteFinishedToolCallIds = originalBatchOrderedIds,
        )
        updated = privatePresentation.classify(updated, completed = true)
        if (pluginChecks != null && updated.last().getTools().none { !it.isExecuted }) {
            updated = updated.dropLast(1) + pluginChecks.apply(updated.last())
        }
        return ModelContinuity.attachSuccess(updated, modelReceipt, true)
    }

}

/**
 * Identifies ST gateways and unverified custom OpenAI-compatible routes so voice-note
 * `finish_turn=true` keeps normal tool continuation (preserving ST short-term handover and
 * `gateway_lane_idle` even behind a reverse proxy that strips all `X-ST-*` headers or redirects).
 *
 * Returns `false` (allowing 1-call local early finish) ONLY for:
 * - Native non-OpenAI providers (`Claude`, `Google`) with no ST signals, OR
 * - Verified official direct non-ST OpenAI-compatible provider hosts
 *   ([me.rerere.ai.util.isKnownDirectNonStProviderHost]) with no ST signals/headers/peer cache.
 */
internal fun isStGatewayRouteForVoiceNoteEarlyFinish(
    provider: ProviderSetting?,
    assistant: Assistant,
    model: Model,
    observedGatewayRequests: List<me.rerere.ai.util.OrbisGatewayRequest>,
    gatewayImageTurn: me.rerere.ai.util.GatewayImageTurn,
    attachmentMaterialTurn: me.rerere.ai.util.AttachmentMaterialTurn,
): Boolean {
    if (provider == null) return true
    if (observedGatewayRequests.any { it.supportsAutomaticFinish }) return true
    if (gatewayImageTurn.hasStGatewaySignal) return true
    if (attachmentMaterialTurn.resolvedPolicy == me.rerere.ai.util.AttachmentMaterialLayoutPolicy.LIFT_TO_HOST_DATA) {
        return true
    }
    val openAi = provider as? ProviderSetting.OpenAI ?: return false
    val headers = assistant.customHeaders + model.customHeaders
    if (headers.any {
            it.name.equals("X-ST-Source-Kind", ignoreCase = true) ||
                it.name.equals("X-ST-Execution-Profile", ignoreCase = true)
        }
    ) {
        return true
    }
    val endpoint = runCatching {
        val path = if (openAi.useResponseApi) openAi.responsesPath else openAi.chatCompletionsPath
        "${openAi.baseUrl}$path".toHttpUrlOrNull()
    }.getOrNull() ?: return true
    val keys = openAi.apiKey.split(Regex("[\\s,]+")).filter { it.isNotBlank() }.distinct()
    if (keys.any { key -> me.rerere.ai.util.isKnownStGatewayEndpoint(endpoint, "Bearer $key") }) {
        return true
    }
    return !me.rerere.ai.util.isKnownDirectNonStProviderHost(endpoint.host)
}

private class GenerationRunPrep(
    val hostAddress: HostUserAddress,
    val provider: ProviderSetting,
    val providerImpl: Provider<ProviderSetting>,
    val toolTiming: GenerationToolTiming?,
    val modelReceipt: me.rerere.ai.ui.ConfiguredModelReceipt?,
    val observationTurn: me.rerere.rikkahub.data.orbis.observation.AiObservationTurn?,
    val modelTimelineTurn: me.rerere.rikkahub.data.orbis.observation.ModelTimelineTurn?,
    val bodyStatusTurn: me.rerere.rikkahub.data.orbis.body.BodyStatusTurn?,
    val communityTurn: me.rerere.rikkahub.data.orbis.community.CommunityRuntime.CommunityHintTurn?,
    val gatewayImageTurn: me.rerere.ai.util.GatewayImageTurn,
    val observedTurnGatewayRequests: java.util.concurrent.CopyOnWriteArrayList<me.rerere.ai.util.OrbisGatewayRequest>,
    val wrappedOnGatewayRequest: ((me.rerere.ai.util.OrbisGatewayRequest) -> Unit)?,
    val attachmentMaterialTurn: me.rerere.ai.util.AttachmentMaterialTurn,
    val inputSnapshot: GenerationInputSnapshot,
    val turnTracker: GenerationTurnTracker,
    val fastVoiceCallActive: Boolean = false,
    val fastVoiceCallId: String? = null,
    val fastVoiceCallVideo: Boolean = false,
)

private class GenerationTurnTracker(
    val turnId: String,
    val wakeSource: String,
    var turnUsage: me.rerere.ai.core.TurnTokenUsage?,
) {
    fun record(stepUsage: me.rerere.ai.core.TokenUsage?) {
        turnUsage = turnUsage.recordStepUsage(stepUsage, wakeSource)
    }
}

private suspend fun applyCompletedStepMetadata(
    messages: List<UIMessage>,
    turnUsage: me.rerere.ai.core.TurnTokenUsage?,
    privatePresentation: PrivateRoomGenerationPresentation,
    pluginChecks: me.rerere.rikkahub.data.orbis.plugins.PluginResponseChecks?,
    modelReceipt: me.rerere.ai.ui.ConfiguredModelReceipt?,
    responseForContinuation: UIMessage?,
    preparedUsage: Pair<Long, Long>?,
    contextEpoch: Long,
    assistantId: Uuid,
    modelId: Uuid,
    usageConfiguration: String,
): List<UIMessage> {
    var updated = messages.slice(0 until messages.lastIndex) + messages.last().copy(
        finishedAt = Clock.System.now().toLocalDateTime(TimeZone.currentSystemDefault()),
        turnUsage = turnUsage,
    )
    updated = privatePresentation.classify(updated, completed = true)
    if (pluginChecks != null && updated.last().getTools().none { !it.isExecuted }) {
        updated = updated.dropLast(1) + pluginChecks.apply(updated.last())
    }
    updated = ModelContinuity.attachSuccess(
        updated,
        modelReceipt,
        responseForContinuation != null && !generationResponseHasToolParts(responseForContinuation),
    )
    preparedUsage?.let { (tokens, preparedAt) ->
        updated = attachPreparedContextUsage(
            updated,
            tokens,
            preparedAt,
            contextEpoch,
            assistantId,
            modelId,
            usageConfiguration,
        )
    }
    return updated
}

internal fun resolveOrbisWakeSource(
    messages: List<UIMessage>,
    explicitWakeSource: String?,
    readOnlyLocalMemory: Boolean = false,
): String {
    val valid = setOf("human", "sentinel", "geofence", "body_drive", "event", "voice", "hidden_decision")
    explicitWakeSource?.trim()?.takeIf { it in valid }?.let { return it }
    if (readOnlyLocalMemory) return "hidden_decision"
    // A generated opening or periodic camera frame follows the last spoken turn.
    val latestInput = messages.lastOrNull { it.role == MessageRole.USER || it.role == MessageRole.SYSTEM }
    if (latestInput?.isSynthetic == true && latestInput.orbisVoiceCallKind in setOf("opening", "visual")) return "event"
    val latestUser = messages.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic }
        ?: messages.lastOrNull { it.role == MessageRole.USER }
    if (latestUser != null) {
        val ev = latestUser.orbisEvent
        // A post-call archive carries a call id too, but the host requested the summary.
        if (latestUser.orbisVoiceCallKind == "summary_wake" ||
            ev?.source?.startsWith("voice_archive.", ignoreCase = true) == true) return "event"
        if (latestUser.orbisVoiceCallId != null || latestUser.orbisVoiceCallKind != null) return "voice"
        if (ev != null) {
            val src = ev.source.lowercase()
            return when {
                src.startsWith("body_drive.") -> "body_drive"
                src.startsWith("native_sentinel.") -> {
                    val bodyText = latestUser.toText()
                    if (bodyText.contains("位置播报") || bodyText.contains("位置围栏") || bodyText.contains("geofence", ignoreCase = true)) {
                        "geofence"
                    } else {
                        "sentinel"
                    }
                }
                else -> "event"
            }
        }
    }
    return "human"
}

/**
 * Resolves the effective [me.rerere.ai.core.ReasoningLevel] for a generation turn.
 * When the assistant opts into `disableThinkingInVoiceCall` (default false), live voice-call
 * turns (`begin` / `turn`, or an active captured voiceCallPrompt) request `ReasoningLevel.OFF`
 * for faster spoken replies while leaving normal text chat and post-call summaries unchanged.
 */
internal fun resolveEffectiveTurnReasoningLevel(
    assistant: Assistant,
    voiceCallActive: Boolean,
    messages: List<UIMessage>,
): me.rerere.ai.core.ReasoningLevel {
    if (!assistant.disableThinkingInVoiceCall && !assistant.fastVoiceCallMode) return assistant.reasoningLevel
    val isLiveVoiceTurn = me.rerere.rikkahub.data.orbis.voice.isLiveVoiceCallTurn(voiceCallActive, messages)
    return if (isLiveVoiceTurn) me.rerere.ai.core.ReasoningLevel.OFF else assistant.reasoningLevel
}
