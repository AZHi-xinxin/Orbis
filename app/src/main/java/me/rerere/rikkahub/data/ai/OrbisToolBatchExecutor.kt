package me.rerere.rikkahub.data.ai

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.approval.approvalInputFingerprint
import me.rerere.rikkahub.data.ai.approval.awaitHostApproval
import me.rerere.rikkahub.data.ai.compaction.COMPACT_TOOL_NAME
import me.rerere.rikkahub.data.db.MessageNodeCapacityException
import me.rerere.rikkahub.data.files.hasInlineImageParts
import me.rerere.rikkahub.data.orbis.agentwork.AgentRunTrace
import me.rerere.rikkahub.data.orbis.agentwork.ResolvedToolInvocation
import me.rerere.rikkahub.data.orbis.agentwork.resolveEffectiveToolInvocation
import java.security.MessageDigest

internal const val ORBIS_PARALLEL_READ_TOOL_MAX_CONCURRENCY = 2

internal data class ConcurrentReadToolItem(
    val tool: UIMessagePart.Tool,
    val toolDef: Tool,
    val args: JsonElement,
)

internal sealed interface ToolExecutionBatch {
    data class SequentialSingle(val tool: UIMessagePart.Tool) : ToolExecutionBatch
    data class ConcurrentReadRun(val items: List<ConcurrentReadToolItem>) : ToolExecutionBatch
}

internal sealed interface ConcurrentToolDispatchOutcome {
    data class Succeeded(
        val rawResult: List<UIMessagePart>,
        val timingStart: ToolTimingStart?,
        val dispatchTiming: ToolTimingFacts?,
    ) : ConcurrentToolDispatchOutcome

    data class Failed(
        val failure: Throwable,
        val executionStarted: Boolean,
        val timingStart: ToolTimingStart?,
        val dispatchTiming: ToolTimingFacts?,
    ) : ConcurrentToolDispatchOutcome

    data object ApprovalUnavailable : ConcurrentToolDispatchOutcome
    data object ApprovalNowRequired : ConcurrentToolDispatchOutcome
}

/**
 * Partitions a single model turn's tool calls while preserving their exact returned order.
 * Consecutive explicitly opt-in (`concurrencySafe == true`), Auto-state, non-approval pure-read
 * calls form a bounded concurrent run; any write, approval-required, `compact`, MCP, plugin,
 * unknown, invalid-JSON, duplicate-id, or already-executed call acts as a sequential barrier.
 */
internal fun partitionToolExecutionBatches(
    toolsToProcess: List<UIMessagePart.Tool>,
    advertisedTools: List<Tool>,
    fullCatalog: List<Tool>,
    json: Json,
    compactionControlActive: Boolean,
    allowConcurrentReadBatch: Boolean,
): List<ToolExecutionBatch> {
    if (!allowConcurrentReadBatch || toolsToProcess.size < 2) {
        return toolsToProcess.map { ToolExecutionBatch.SequentialSingle(it) }
    }
    val batches = mutableListOf<ToolExecutionBatch>()
    val currentRun = mutableListOf<ConcurrentReadToolItem>()
    fun flushCurrentRun() {
        when (currentRun.size) {
            0 -> Unit
            1 -> batches += ToolExecutionBatch.SequentialSingle(currentRun[0].tool)
            else -> batches += ToolExecutionBatch.ConcurrentReadRun(currentRun.toList())
        }
        currentRun.clear()
    }

    for (tool in toolsToProcess) {
        val candidate = tryQualifyConcurrentReadTool(
            tool = tool,
            advertisedTools = advertisedTools,
            fullCatalog = fullCatalog,
            json = json,
            compactionControlActive = compactionControlActive,
            seenCallIdsInRun = currentRun.mapTo(mutableSetOf()) { it.tool.toolCallId },
        )
        if (candidate != null) {
            currentRun += candidate
        } else {
            flushCurrentRun()
            batches += ToolExecutionBatch.SequentialSingle(tool)
        }
    }
    flushCurrentRun()
    return batches
}

private fun tryQualifyConcurrentReadTool(
    tool: UIMessagePart.Tool,
    advertisedTools: List<Tool>,
    fullCatalog: List<Tool>,
    json: Json,
    compactionControlActive: Boolean,
    seenCallIdsInRun: Set<String>,
): ConcurrentReadToolItem? {
    if (tool.isExecuted) return null
    if (tool.approvalState !is ToolApprovalState.Auto) return null
    if (tool.toolName == COMPACT_TOOL_NAME && compactionControlActive) return null
    if (tool.toolCallId in seenCallIdsInRun) return null

    val resolved = resolveEffectiveToolInvocation(
        toolCall = tool,
        advertisedTools = advertisedTools,
        fullCatalog = fullCatalog,
        json = json,
    )
    if (resolved !is ResolvedToolInvocation.Target) return null
    val toolDef = resolved.definition
    if (!toolDef.concurrencySafe) return null
    if (!toolDef.isSelected() || !toolDef.isApprovalCurrent()) return null

    val approvalArgs = if (resolved.isDeferredProxy) resolved.arguments else tool.inputAsJson()
    if (toolDef.needsApproval(approvalArgs)) return null

    val args = if (resolved.isDeferredProxy) {
        resolved.arguments
    } else {
        runCatching {
            json.parseToJsonElement(tool.input.ifBlank { "{}" })
        }.getOrNull() ?: return null
    }
    return ConcurrentReadToolItem(tool = tool, toolDef = toolDef, args = args)
}

/**
 * Executes a bounded concurrent read-only run (`maxConcurrency = 2` by default).
 * Re-checks active turn, agent task runnability, tool selection, and approval right after
 * acquiring a semaphore permit so paused/revoked or cancelled queued calls never start.
 * Always returns outcomes in the exact input order.
 */
internal suspend fun executeConcurrentReadRun(
    items: List<ConcurrentReadToolItem>,
    maxConcurrency: Int = ORBIS_PARALLEL_READ_TOOL_MAX_CONCURRENCY,
    requireActiveTurn: () -> Unit,
    checkAgentTraceRunnable: () -> Unit,
    beginTiming: () -> ToolTimingStart?,
    finishTiming: (ToolTimingStart?) -> ToolTimingFacts?,
    dispatch: suspend (ConcurrentReadToolItem) -> List<UIMessagePart>,
): List<ConcurrentToolDispatchOutcome> = coroutineScope {
    val semaphore = Semaphore(maxConcurrency.coerceAtLeast(1))
    val deferreds = ArrayList<Deferred<ConcurrentToolDispatchOutcome>>(items.size)
    for (item in items) {
        semaphore.acquire()
        var handedOff = false
        try {
            val deferred = async(start = CoroutineStart.ATOMIC) {
                try {
                    currentCoroutineContext().ensureActive()
                    requireActiveTurn()
                    checkAgentTraceRunnable()
                    if (!item.toolDef.isSelected() || !item.toolDef.isApprovalCurrent()) {
                        return@async ConcurrentToolDispatchOutcome.ApprovalUnavailable
                    }
                    if (item.toolDef.needsApproval(item.args)) {
                        return@async ConcurrentToolDispatchOutcome.ApprovalNowRequired
                    }
                    var timingStart: ToolTimingStart? = null
                    try {
                        timingStart = beginTiming()
                        val rawResult = dispatch(item)
                        ConcurrentToolDispatchOutcome.Succeeded(
                            rawResult = rawResult,
                            timingStart = timingStart,
                            dispatchTiming = finishTiming(timingStart),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (durability: GenerationDurabilityException) {
                        throw durability
                    } catch (failure: Throwable) {
                        ConcurrentToolDispatchOutcome.Failed(
                            failure = failure,
                            executionStarted = true,
                            timingStart = timingStart,
                            dispatchTiming = finishTiming(timingStart),
                        )
                    }
                } finally {
                    semaphore.release()
                }
            }
            handedOff = true
            deferreds += deferred
        } finally {
            if (!handedOff) semaphore.release()
        }
    }
    deferreds.awaitAll()
}

private data class ClaimedConcurrentItem(
    val item: ConcurrentReadToolItem,
    val traceCallId: String,
    val taskId: String?,
    val preClaimRejection: ToolRejectedBeforeExecutionException? = null,
)

private fun toolTraceCallId(messageId: String, toolCallId: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest("$messageId/$toolCallId".toByteArray())
        .joinToString("") { "%02x".format(it) }

/**
 * Full main-collector wrapper for a [ToolExecutionBatch.ConcurrentReadRun] inside [GenerationLoop].
 * Keeps all AgentRunTrace claim/receipt writes, image persistence, truncation, admission,
 * tool timing recording, and Flow message emissions strictly sequential on the main collector
 * in the model's exact returned order, while running only pure-read tool dispatches concurrently
 * up to [ORBIS_PARALLEL_READ_TOOL_MAX_CONCURRENCY].
 */
internal suspend fun runConcurrentReadBatchInGenerationLoop(
    batch: ToolExecutionBatch.ConcurrentReadRun,
    messageId: kotlin.uuid.Uuid,
    hasShellAccess: Boolean,
    agentTrace: AgentRunTrace?,
    toolTiming: GenerationToolTiming?,
    resolvedToolNamesByCallId: MutableMap<String, String>,
    executedTools: MutableList<UIMessagePart.Tool>,
    withCurrentToolResults: () -> List<UIMessage>,
    requireActiveTurn: () -> Unit,
    persistToolImages: suspend (List<UIMessagePart>) -> List<UIMessagePart>,
    maybeTruncateToolOutput: suspend (String, List<UIMessagePart>, Boolean) -> List<UIMessagePart>,
    admit: suspend (List<UIMessage>) -> Unit,
    emitMessages: suspend (List<UIMessage>) -> Unit,
    executeTool: suspend (Tool, JsonElement, String) -> List<UIMessagePart>,
    logTag: String,
) {
    requireActiveTurn()
    agentTrace?.check()
    val messageIdText = messageId.toString()

    // 1. Sequential pre-claim on the main collector coroutine in original order.
    val claimed = ArrayList<ClaimedConcurrentItem>(batch.items.size)
    try {
        for (item in batch.items) {
            requireActiveTurn()
            resolvedToolNamesByCallId[item.tool.toolCallId] = item.toolDef.name
            val traceCallId = toolTraceCallId(messageIdText, item.tool.toolCallId)
            val entry = try {
                val taskId = agentTrace?.beginClaim(traceCallId, item.toolDef.name)
                ClaimedConcurrentItem(item = item, traceCallId = traceCallId, taskId = taskId)
            } catch (rejected: ToolRejectedBeforeExecutionException) {
                ClaimedConcurrentItem(
                    item = item,
                    traceCallId = traceCallId,
                    taskId = null,
                    preClaimRejection = rejected,
                )
            }
            claimed += entry
        }
    } catch (e: Throwable) {
        for (entry in claimed) {
            if (entry.taskId != null) {
                runCatching {
                    agentTrace?.finishReceipt(entry.taskId, entry.traceCallId, entry.item.toolDef.name, null, e)
                }
            }
        }
        throw e
    }

    val dispatchEntries = claimed.filter { it.preClaimRejection == null }
    runCatching {
        Log.i(
            logTag,
            "generateText: executing ${dispatchEntries.size} concurrency-safe read tools (max=$ORBIS_PARALLEL_READ_TOOL_MAX_CONCURRENCY): " +
                dispatchEntries.joinToString(",") { it.item.toolDef.name },
        )
    }

    // 2. Bounded concurrent dispatch of pure-read tools only.
    val outcomesByCallId: Map<String, ConcurrentToolDispatchOutcome> = if (dispatchEntries.isEmpty()) {
        emptyMap()
    } else {
        try {
            val outcomes = executeConcurrentReadRun(
                items = dispatchEntries.map { it.item },
                maxConcurrency = ORBIS_PARALLEL_READ_TOOL_MAX_CONCURRENCY,
                requireActiveTurn = requireActiveTurn,
                checkAgentTraceRunnable = { agentTrace?.check() },
                beginTiming = { toolTiming?.clock?.beginTool() },
                finishTiming = { start -> toolTiming?.clock?.finishTool(start, ToolTimingOutcome.COMPLETED) },
                dispatch = { item -> executeTool(item.toolDef, item.args, item.tool.toolCallId) },
            )
            dispatchEntries.indices.associate { idx ->
                dispatchEntries[idx].item.tool.toolCallId to outcomes[idx]
            }
        } catch (e: Throwable) {
            for (entry in dispatchEntries) {
                if (entry.taskId != null) {
                    runCatching {
                        agentTrace?.finishReceipt(entry.taskId, entry.traceCallId, entry.item.toolDef.name, null, e)
                    }
                }
            }
            throw e
        }
    }

    // 3. Sequential receipt finalization, admission, timing, and UI emission in original order.
    for (entry in claimed) {
        val item = entry.item
        val tool = item.tool
        val toolDef = item.toolDef
        val outcome: ConcurrentToolDispatchOutcome = entry.preClaimRejection?.let { rejected ->
            ConcurrentToolDispatchOutcome.Failed(
                failure = rejected,
                executionStarted = false,
                timingStart = null,
                dispatchTiming = null,
            )
        } ?: outcomesByCallId.getValue(tool.toolCallId)

        var timingStart: ToolTimingStart? = null
        var timingOutcome = ToolTimingOutcome.NOT_EXECUTED
        var dispatchTiming: ToolTimingFacts? = null
        val completed: UIMessagePart.Tool = when (outcome) {
            is ConcurrentToolDispatchOutcome.Succeeded -> {
                agentTrace?.finishReceipt(entry.taskId, entry.traceCallId, toolDef.name, outcome.rawResult, null)
                val result = if (outcome.rawResult.hasInlineImageParts()) {
                    persistToolImages(outcome.rawResult)
                } else {
                    outcome.rawResult
                }
                timingStart = outcome.timingStart
                dispatchTiming = outcome.dispatchTiming
                timingOutcome = if (timingStart == null) ToolTimingOutcome.NOT_EXECUTED else ToolTimingOutcome.COMPLETED
                val finalizedOutput = me.rerere.rikkahub.ui.components.message.appendOrbisOrderCardHostHint(
                    if (keepCompleteToolOutput(toolDef.name)) result
                    else maybeTruncateToolOutput(tool.toolCallId, result, hasShellAccess)
                )
                val produced = tool.copy(
                    hostApproval = toolDef.hostApproval,
                    approvalInputFingerprint = approvalInputFingerprint(tool.input),
                ).withGenerationToolOutput(
                    output = finalizedOutput,
                )
                val previous = withCurrentToolResults()
                admit(previous.dropLast(1) + previous.last().copy(parts = previous.last().parts.map {
                    if (it is UIMessagePart.Tool && it.toolCallId == produced.toolCallId) produced else it
                }))
                produced
            }

            ConcurrentToolDispatchOutcome.ApprovalUnavailable -> {
                val unavailable = tool.unavailableApprovalFailure(toolDef.name)
                agentTrace?.finishReceipt(
                    entry.taskId,
                    entry.traceCallId,
                    toolDef.name,
                    listOf(UIMessagePart.Text("{\"status\":\"failed\",\"reason\":\"approval_unavailable\"}")),
                    null,
                )
                unavailable
            }

            ConcurrentToolDispatchOutcome.ApprovalNowRequired -> {
                agentTrace?.finishReceipt(
                    entry.taskId,
                    entry.traceCallId,
                    toolDef.name,
                    listOf(UIMessagePart.Text("{\"status\":\"failed\",\"reason\":\"approval_required\"}")),
                    null,
                )
                tool.awaitHostApproval(toolDef)
            }

            is ConcurrentToolDispatchOutcome.Failed -> {
                agentTrace?.finishReceipt(entry.taskId, entry.traceCallId, toolDef.name, null, outcome.failure)
                if (outcome.failure is MessageNodeCapacityException) throw outcome.failure
                timingStart = outcome.timingStart
                dispatchTiming = outcome.dispatchTiming
                timingOutcome = if (timingStart == null) ToolTimingOutcome.NOT_EXECUTED else ToolTimingOutcome.FAILED
                runCatching { Log.w(logTag, "Tool failed (${outcome.failure.javaClass.simpleName}); private details withheld") }
                tool.copy(
                    output = listOf(
                        UIMessagePart.Text(
                            generationToolFailurePayload(outcome.failure).toString()
                        )
                    )
                )
            }
        }

        executedTools += completed
        if (!completed.isPending) {
            toolTiming?.let { timing ->
                timing.record(
                    messageId,
                    tool.toolCallId,
                    timing.clock.finishTool(timingStart, timingOutcome)
                        .copy(toolElapsedNanos = dispatchTiming?.toolElapsedNanos),
                )
            }
        }
        emitMessages(withCurrentToolResults())
    }
}
