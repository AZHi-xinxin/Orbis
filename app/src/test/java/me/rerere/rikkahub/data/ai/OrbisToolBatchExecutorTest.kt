package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACT_TOOL_NAME
import me.rerere.rikkahub.data.orbis.agentwork.AgentRunTrace
import me.rerere.rikkahub.data.orbis.agentwork.AgentTaskStore
import me.rerere.rikkahub.data.orbis.agentwork.DEFERRED_CALL_TOOL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.uuid.Uuid

class OrbisToolBatchExecutorTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun makeToolDef(
        name: String,
        concurrencySafe: Boolean = false,
        needsApproval: Boolean = false,
        isSelected: () -> Boolean = { true },
        isApprovalCurrent: () -> Boolean = { true },
    ): Tool = Tool(
        name = name,
        description = name,
        parameters = { null },
        concurrencySafe = concurrencySafe,
        needsApproval = { needsApproval },
        isSelected = isSelected,
        isApprovalCurrent = isApprovalCurrent,
        execute = { listOf(UIMessagePart.Text("ok:$name")) },
    )

    private fun makeToolPart(
        id: String,
        name: String,
        input: String = """{"q":"$id"}""",
        approvalState: ToolApprovalState = ToolApprovalState.Auto,
        output: List<UIMessagePart> = emptyList(),
    ): UIMessagePart.Tool = UIMessagePart.Tool(
        toolCallId = id,
        toolName = name,
        input = input,
        output = output,
        approvalState = approvalState,
    )

    @Test
    fun partitionGroupsConsecutiveSafeReadsAndRespectsBarriersAndDeferredProxy() {
        val readA = makeToolDef("read_a", concurrencySafe = true)
        val readB = makeToolDef("read_b", concurrencySafe = true)
        val writeW = makeToolDef("write_w", concurrencySafe = false)
        val approvedRead = makeToolDef("read_need_approval", concurrencySafe = true, needsApproval = true)
        val proxy = makeToolDef(DEFERRED_CALL_TOOL, concurrencySafe = false)
        val compact = makeToolDef(COMPACT_TOOL_NAME, concurrencySafe = true)

        val advertised = listOf(readA, writeW, approvedRead, proxy, compact)
        val fullCatalog = listOf(readA, readB, writeW, approvedRead, proxy, compact)

        val calls = listOf(
            makeToolPart("c1", "read_a"),
            makeToolPart("c2", DEFERRED_CALL_TOOL, """{"name":"read_b","arguments":{"q":"2"}}"""),
            makeToolPart("c3", "write_w"),
            makeToolPart("c4", "read_a"),
            makeToolPart("c5", "read_need_approval"),
            makeToolPart("c6", "read_a"),
            makeToolPart("c7", "read_a"),
            makeToolPart("c8", COMPACT_TOOL_NAME),
            makeToolPart("c9", DEFERRED_CALL_TOOL, """{"name":"write_w","arguments":{}}"""),
        )

        val batches = partitionToolExecutionBatches(
            toolsToProcess = calls,
            advertisedTools = advertised,
            fullCatalog = fullCatalog,
            json = json,
            compactionControlActive = true,
            allowConcurrentReadBatch = true,
        )

        assertEquals(7, batches.size)
        val run1 = batches[0] as ToolExecutionBatch.ConcurrentReadRun
        assertEquals(listOf("c1", "c2"), run1.items.map { it.tool.toolCallId })
        assertEquals(listOf("read_a", "read_b"), run1.items.map { it.toolDef.name })

        assertEquals("c3", (batches[1] as ToolExecutionBatch.SequentialSingle).tool.toolCallId)
        assertEquals("c4", (batches[2] as ToolExecutionBatch.SequentialSingle).tool.toolCallId)
        assertEquals("c5", (batches[3] as ToolExecutionBatch.SequentialSingle).tool.toolCallId)

        val run2 = batches[4] as ToolExecutionBatch.ConcurrentReadRun
        assertEquals(listOf("c6", "c7"), run2.items.map { it.tool.toolCallId })

        assertEquals("c8", (batches[5] as ToolExecutionBatch.SequentialSingle).tool.toolCallId)
        assertEquals("c9", (batches[6] as ToolExecutionBatch.SequentialSingle).tool.toolCallId)

        // When durable checkpoints / stopOnUnknownToolOutcome disallow concurrency, everything is sequential.
        val durableBatches = partitionToolExecutionBatches(
            toolsToProcess = calls.take(2),
            advertisedTools = advertised,
            fullCatalog = fullCatalog,
            json = json,
            compactionControlActive = false,
            allowConcurrentReadBatch = false,
        )
        assertTrue(durableBatches.all { it is ToolExecutionBatch.SequentialSingle })
    }

    @Test
    fun executeConcurrentReadRunCapsConcurrencyAtTwoAndPreservesOrderOnOutOfOrderCompletion() = runBlocking(Dispatchers.Default) {
        val toolDef = makeToolDef("search_web", concurrencySafe = true)
        val items = listOf(
            ConcurrentReadToolItem(makeToolPart("c0", "search_web"), toolDef, buildJsonObject { put("delayMs", JsonPrimitive(220)) }),
            ConcurrentReadToolItem(makeToolPart("c1", "search_web"), toolDef, buildJsonObject { put("delayMs", JsonPrimitive(40)) }),
            ConcurrentReadToolItem(makeToolPart("c2", "search_web"), toolDef, buildJsonObject { put("delayMs", JsonPrimitive(80)) }),
        )

        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)
        val finishOrder = Collections.synchronizedList(mutableListOf<String>())

        val startMs = System.currentTimeMillis()
        val outcomes = executeConcurrentReadRun(
            items = items,
            maxConcurrency = ORBIS_PARALLEL_READ_TOOL_MAX_CONCURRENCY,
            requireActiveTurn = {},
            checkAgentTraceRunnable = {},
            beginTiming = { null },
            finishTiming = { null },
            dispatch = { item ->
                val active = inFlight.incrementAndGet()
                maxInFlight.accumulateAndGet(active, ::maxOf)
                try {
                    val delayMs = (item.args as JsonObject)["delayMs"]!!.toString().toLong()
                    delay(delayMs)
                    finishOrder += item.tool.toolCallId
                    listOf(UIMessagePart.Text("result:${item.tool.toolCallId}"))
                } finally {
                    inFlight.decrementAndGet()
                }
            },
        )
        val elapsedMs = System.currentTimeMillis() - startMs

        assertEquals(2, maxInFlight.get())
        // c0 (220ms) always finishes last while c1/c2 complete much earlier, proving out-of-order completion.
        assertEquals("c0", finishOrder.last())
        assertEquals(setOf("c0", "c1", "c2"), finishOrder.toSet())
        assertTrue("Expected concurrent speedup (< 320ms), got ${elapsedMs}ms", elapsedMs < 320L)

        // Returned outcomes must strictly preserve the original [c0, c1, c2] order.
        val texts = outcomes.map { ((it as ConcurrentToolDispatchOutcome.Succeeded).rawResult.single() as UIMessagePart.Text).text }
        assertEquals(listOf("result:c0", "result:c1", "result:c2"), texts)
    }

    @Test
    fun executeConcurrentReadRunIsolatesSingleFailureAndRechecksSelectionAfterPermit() = runBlocking(Dispatchers.Default) {
        val c2Selected = AtomicBoolean(true)
        val def0 = makeToolDef("read_0", concurrencySafe = true)
        val def1 = makeToolDef("read_1", concurrencySafe = true)
        val def2 = makeToolDef("read_2", concurrencySafe = true, isSelected = { c2Selected.get() })
        val c2Dispatched = AtomicBoolean(false)

        val items = listOf(
            ConcurrentReadToolItem(makeToolPart("c0", "read_0"), def0, buildJsonObject {}),
            ConcurrentReadToolItem(makeToolPart("c1", "read_1"), def1, buildJsonObject {}),
            ConcurrentReadToolItem(makeToolPart("c2", "read_2"), def2, buildJsonObject {}),
        )

        val bothHoldingPermits = CompletableDeferred<Unit>()
        val started = AtomicInteger(0)

        val outcomes = executeConcurrentReadRun(
            items = items,
            maxConcurrency = 2,
            requireActiveTurn = {},
            checkAgentTraceRunnable = {},
            beginTiming = { null },
            finishTiming = { null },
            dispatch = { item ->
                when (item.tool.toolCallId) {
                    "c0" -> {
                        if (started.incrementAndGet() == 2) bothHoldingPermits.complete(Unit)
                        bothHoldingPermits.await()
                        // Revoke c2 while it is still queued for a semaphore permit.
                        c2Selected.set(false)
                        error("transient read_0 error")
                    }
                    "c1" -> {
                        if (started.incrementAndGet() == 2) bothHoldingPermits.complete(Unit)
                        bothHoldingPermits.await()
                        delay(40)
                        listOf(UIMessagePart.Text("ok:c1"))
                    }
                    else -> {
                        c2Dispatched.set(true)
                        listOf(UIMessagePart.Text("should_not_run"))
                    }
                }
            },
        )

        assertTrue(outcomes[0] is ConcurrentToolDispatchOutcome.Failed)
        val ok1 = outcomes[1] as ConcurrentToolDispatchOutcome.Succeeded
        assertEquals("ok:c1", (ok1.rawResult.single() as UIMessagePart.Text).text)
        assertTrue(outcomes[2] is ConcurrentToolDispatchOutcome.ApprovalUnavailable)
        assertFalse("Queued c2 must not dispatch after post-permit isSelected() became false", c2Dispatched.get())
    }

    @Test
    fun cancelWithTwoRunningAndOneQueuedAbortsInFlightAndNeverStartsThird() = runBlocking(Dispatchers.Default) {
        val toolDef = makeToolDef("search_web", concurrencySafe = true)
        val items = listOf(
            ConcurrentReadToolItem(makeToolPart("c0", "search_web"), toolDef, buildJsonObject {}),
            ConcurrentReadToolItem(makeToolPart("c1", "search_web"), toolDef, buildJsonObject {}),
            ConcurrentReadToolItem(makeToolPart("c2", "search_web"), toolDef, buildJsonObject {}),
        )

        val twoStarted = CompletableDeferred<Unit>()
        val startedCount = AtomicInteger(0)
        val cancelledCount = AtomicInteger(0)
        val thirdStarted = AtomicBoolean(false)

        val batchJob = async {
            executeConcurrentReadRun(
                items = items,
                maxConcurrency = 2,
                requireActiveTurn = {},
                checkAgentTraceRunnable = {},
                beginTiming = { null },
                finishTiming = { null },
                dispatch = { item ->
                    if (item.tool.toolCallId == "c2") {
                        thirdStarted.set(true)
                        return@executeConcurrentReadRun listOf(UIMessagePart.Text("unexpected"))
                    }
                    if (startedCount.incrementAndGet() == 2) twoStarted.complete(Unit)
                    try {
                        delay(10_000L)
                        listOf(UIMessagePart.Text("late"))
                    } catch (e: CancellationException) {
                        cancelledCount.incrementAndGet()
                        throw e
                    }
                },
            )
        }

        withTimeout(2_000L) { twoStarted.await() }
        delay(30) // Let c2 queue behind Semaphore(2).
        batchJob.cancel(CancellationException("user_stop"))

        val threwCancel = withTimeout(2_000L) {
            try {
                batchJob.await()
                false
            } catch (_: CancellationException) {
                true
            }
        }

        assertTrue("Batch job must propagate CancellationException", threwCancel)
        assertEquals("Both in-flight calls must observe cancellation", 2, cancelledCount.get())
        assertFalse("Queued 3rd call must NEVER start after cancellation", thirdStarted.get())
    }

    @Test
    fun runConcurrentReadBatchRecordsAgentTraceReceiptsAndEmitsInOriginalOrder() = runBlocking(Dispatchers.Default) {
        val tempDir = Files.createTempDirectory("orbis-tool-batch-test").toFile()
        try {
            val conversationId = Uuid.random().toString()
            val store = AgentTaskStore(tempDir)
            val created = store.create(
                conversation = conversationId,
                title = "Parallel read check",
                steps = listOf(me.rerere.rikkahub.data.orbis.agentwork.AgentStep("step 1", "pending")),
                state = "active",
                summary = "",
            )
            val trace = AgentRunTrace(store, conversationId)

            val toolDef = makeToolDef("orbis_help", concurrencySafe = true)
            val p0 = makeToolPart("call-0", "orbis_help")
            val p1 = makeToolPart("call-1", "orbis_help")
            val assistantMsg = UIMessage.assistant("").copy(parts = listOf(p0, p1))
            val baseMessages = listOf(assistantMsg)
            val executedTools = mutableListOf<UIMessagePart.Tool>()
            val resolvedNames = mutableMapOf<String, String>()
            val emittedSnapshots = mutableListOf<List<UIMessage>>()

            fun withCurrent(): List<UIMessage> {
                val byId = executedTools.associateBy { it.toolCallId }
                return baseMessages.dropLast(1) + baseMessages.last().copy(
                    parts = baseMessages.last().parts.map { part ->
                        if (part is UIMessagePart.Tool) byId[part.toolCallId] ?: part else part
                    }
                )
            }

            val batch = ToolExecutionBatch.ConcurrentReadRun(
                items = listOf(
                    ConcurrentReadToolItem(p0, toolDef, buildJsonObject {}),
                    ConcurrentReadToolItem(p1, toolDef, buildJsonObject {}),
                )
            )

            runConcurrentReadBatchInGenerationLoop(
                batch = batch,
                messageId = assistantMsg.id,
                hasShellAccess = false,
                agentTrace = trace,
                toolTiming = null,
                resolvedToolNamesByCallId = resolvedNames,
                executedTools = executedTools,
                withCurrentToolResults = ::withCurrent,
                requireActiveTurn = {},
                persistToolImages = { it },
                maybeTruncateToolOutput = { _, out, _ -> out },
                admit = {},
                emitMessages = { emittedSnapshots += it },
                executeTool = { _, _, callId ->
                    if (callId == "call-0") delay(120) else delay(20)
                    listOf(UIMessagePart.Text("""{"ok":true,"id":"$callId"}"""))
                },
                logTag = "TestBatch",
            )

            assertEquals(listOf("call-0", "call-1"), executedTools.map { it.toolCallId })
            assertEquals(2, emittedSnapshots.size)
            val finalTask = store.list().first { it.id == created.id }
            assertEquals(2, finalTask.receipts.size)
            assertTrue(finalTask.receipts.all { it.state == "returned" })
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
