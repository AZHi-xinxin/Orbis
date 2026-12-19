package me.rerere.rikkahub.data.ai.reasoning

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    val batch: OrbisReasoningUndoBatch,
    val partial: Boolean = false,
)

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

    suspend fun run(
        settings: Settings,
        initialConversation: Conversation,
        scope: OrbisReasoningOptimizeScope,
        includeAllHistory: Boolean = false,
        recentCount: Int = ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT,
        specificMessageIds: List<Uuid> = emptyList(),
        readLatestConversation: suspend () -> Conversation?,
        commitMessageTransform: suspend (Uuid, (UIMessage) -> UIMessage) -> UIMessage,
        onProgress: (OrbisReasoningOptimizationProgress) -> Unit = {},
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
        val plan = planReasoningOptimizationTargets(
            conversation = initialConversation,
            activeModelId = originalModel.modelId,
            modelIdLookup = modelIdMap::get,
            scope = effectiveScope,
            recentCount = recentCount,
            specificMessageIds = specificMessageIds,
        )
        check(!plan.isEmpty) {
            when {
                plan.skippedSignedOrForeignCount > 0 ->
                    "当前范围内没有可整理的本模型思考链（已自动跳过 ${plan.skippedSignedOrForeignCount} 条带加密签名或跨模型记录）。"
                plan.skippedAlreadyEditedCount > 0 || plan.skippedToolOrSentinelCount > 0 ->
                    "当前窗口的日常思考链已整理过（如需全部重整，请勾选「包含全部本模型历史」）。"
                else -> "当前范围内没有需要整理的思考链。"
            }
        }

        val batches = partitionOptimizationBatches(plan.targets)
        val memories = if (!legacyMemoryEnabled(originalAssistant.enableMemory)) {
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
        var completedTargetMessages = 0
        var partial = false

        try {
            for ((batchIdx, batchTargets) in batches.withIndex()) {
                currentCoroutineContext().ensureActive()
                onProgress(
                    OrbisReasoningOptimizationProgress(
                        completedMessages = completedTargetMessages,
                        totalMessages = plan.totalMessageCount,
                        currentBatch = batchIdx + 1,
                        totalBatches = batches.size,
                        statusText = "正在由 ${originalAssistant.name} 整理思考链（第 ${batchIdx + 1}/${batches.size} 批，已完成 $completedTargetMessages/${plan.totalMessageCount} 条）…",
                    )
                )

                val latestConv = readLatestConversation() ?: initialConversation
                val history = sanitizedShadowHistory(latestConv)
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
                    conversationLorebookIds = latestConv.lorebookIds,
                    workspaceCwd = latestConv.workspaceCwd,
                    inputTransformers = listOf(
                        OrbisContextPruningTransformer(
                            me.rerere.rikkahub.data.ai.contextpruning.AndroidContextPruning.open(
                                context,
                                originalAssistant.id,
                                latestConv.id,
                            )
                        ),
                        TimeReminderTransformer,
                        PromptInjectionTransformer,
                        PlaceholderTransformer,
                        OrbisEventTransformer,
                        templateTransformer,
                        WorkspaceReminderTransformer(workspaceRepo),
                        OrbisQuotedReplyTransformer,
                        OrbisUserMessageTimeTransformer,
                    ),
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

                // Commit validated edits for this batch immediately so subsequent batches observe
                // the freshly naturalized thoughts AND partial progress survives cancellation.
                val editsByMsg = parsedEdits.groupBy { it.messageId }
                for (target in batchTargets) {
                    val msgEdits = editsByMsg[target.messageId].orEmpty()
                    if (msgEdits.isEmpty()) continue
                    var capturedBefore: UIMessage? = null
                    val updated = commitMessageTransform(target.messageId) { currentMsg ->
                        capturedBefore = currentMsg
                        applyShadowPolishEditsToMessage(
                            message = currentMsg,
                            edits = msgEdits,
                            editorModelId = originalModel.modelId,
                            reason = "当前 AI 整理思考链",
                        )
                    }
                    val before = capturedBefore
                    if (before != null) {
                        for (edit in msgEdits) {
                            captureReasoningUndoEntry(before, updated, edit.partIndex)?.let { entry ->
                                allUndoEntries.add(entry)
                            }
                        }
                    }
                    optimizedMsgIds.add(target.messageId)
                    optimizedPartsCount += msgEdits.size
                }
                completedTargetMessages += batchTargets.size
            }
        } catch (cancelled: CancellationException) {
            if (allUndoEntries.isEmpty()) throw cancelled
            partial = true
        }

        check(allUndoEntries.isNotEmpty()) {
            "本轮整理未能生成有效的思考链替换内容，请稍后重试。"
        }

        val undoBatch = OrbisReasoningUndoBatch(
            batchId = Uuid.random().toString(),
            conversationId = initialConversation.id,
            createdAtMs = System.currentTimeMillis(),
            scope = effectiveScope,
            includeAllHistory = includeAllHistory,
            recentCount = recentCount,
            requestedMessageIds = specificMessageIds.ifEmpty { plan.targets.map { it.messageId } },
            entries = allUndoEntries,
            optimizedMessageCount = optimizedMsgIds.size,
            optimizedPartCount = optimizedPartsCount,
            skippedCount = plan.skippedSignedOrForeignCount,
            undone = false,
        )
        return OrbisReasoningOptimizationRunResult(batch = undoBatch, partial = partial)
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
