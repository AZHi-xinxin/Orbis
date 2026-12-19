package me.rerere.rikkahub.data.ai.reasoning

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.AppliedCompaction
import me.rerere.rikkahub.data.ai.compaction.ConversationCompactionControl
import me.rerere.rikkahub.data.ai.compaction.ENHANCED_SUSTAINED_COMPACTION_GUIDANCE
import me.rerere.rikkahub.data.ai.compaction.compactionError
import me.rerere.rikkahub.data.ai.tools.ORBIS_ORIGINAL_REASONING_KEY
import me.rerere.rikkahub.data.ai.tools.ORBIS_REASONING_EDITED_KEY
import me.rerere.rikkahub.data.ai.tools.ORBIS_REASONING_OPTIMIZE_TOOL_NAME
import me.rerere.rikkahub.data.ai.tools.OrbisReasoningOptimizeExecutor
import me.rerere.rikkahub.data.ai.tools.createOrbisReasoningOptimizeTool
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.reasoningEditRevision
import me.rerere.rikkahub.data.model.withoutHistoricalReasoningEdits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisReasoningOptimizationTest {

    private val dsModelUuid = Uuid.parse("11111111-1111-4111-8111-111111111111")
    private val geminiModelUuid = Uuid.parse("22222222-2222-4222-8222-222222222222")
    private val finishedTime = LocalDateTime(2026, 12, 18, 15, 0, 0)

    private fun lookupModel(id: Uuid): String? = when (id) {
        dsModelUuid -> "deepseek-v4-flash-vision-exp"
        geminiModelUuid -> "gemini-2.5-pro"
        else -> null
    }

    private fun assistantMessage(
        reasoning: String,
        text: String,
        modelId: Uuid = dsModelUuid,
        reasoningMetadata: JsonObject? = null,
        extraTool: String? = null,
        finished: Boolean = true,
    ): UIMessage {
        val parts = mutableListOf<UIMessagePart>()
        parts += UIMessagePart.Reasoning(reasoning = reasoning, metadata = reasoningMetadata)
        if (extraTool != null) {
            parts += UIMessagePart.Tool(
                toolCallId = "tc-${Uuid.random()}",
                toolName = extraTool,
                input = "{}",
                output = listOf(UIMessagePart.Text("ok")),
            )
        }
        parts += UIMessagePart.Text(text)
        return UIMessage(
            role = MessageRole.ASSISTANT,
            parts = parts,
            modelId = modelId,
            finishedAt = if (finished) finishedTime else null,
        )
    }

    private fun buildConversation(vararg messages: UIMessage): Conversation =
        Conversation(
            assistantId = Uuid.random(),
            messageNodes = messages.map { MessageNode(messages = listOf(it), selectIndex = 0) },
        )

    @Test
    fun `planner respects default vs all vs recent vs specific scopes and always skips signed reasoning`() {
        val normal1 = assistantMessage("我该回应：冷就回家", "快回家暖暖")
        val alreadyEdited = assistantMessage(
            reasoning = "已经自然化的心声",
            text = "在呢",
            reasoningMetadata = buildJsonObject {
                put(ORBIS_REASONING_EDITED_KEY, true)
                put(ORBIS_ORIGINAL_REASONING_KEY, "旧机器思考")
            },
        )
        val toolTurn = assistantMessage("先调用天气工具", "今天零下六度", extraTool = "search_web")
        val sentinelUser = UIMessage.user("【位置播报唤醒】到家了").copy(
            orbisEvent = OrbisEventMetadata("r1", "sentinel", "e1", 100L),
        )
        val sentinelReply = assistantMessage("位置播报说她到家了", "灯点上了")
        val geminiSigned = assistantMessage(
            reasoning = "**Thinking**",
            text = "Gemini reply",
            modelId = geminiModelUuid,
            reasoningMetadata = buildJsonObject { put("thoughtSignature", "sig-abc") },
        )
        val normal2 = assistantMessage("我应该短一点回复她", "别着凉")

        val conv = buildConversation(
            UIMessage.user("好冷"), normal1,
            UIMessage.user("在吗"), alreadyEdited,
            UIMessage.user("查天气"), toolTurn,
            sentinelUser, sentinelReply,
            UIMessage.user("换模型"), geminiSigned,
            UIMessage.user("刚洗完澡"), normal2,
        )

        val defaultPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
        )
        assertEquals(listOf(normal1.id, normal2.id), defaultPlan.targets.map { it.messageId })
        assertEquals(2, defaultPlan.skippedToolOrSentinelCount)
        assertEquals(1, defaultPlan.skippedAlreadyEditedCount)
        assertEquals(1, defaultPlan.skippedSignedOrForeignCount)

        val allPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_ALL,
        )
        assertEquals(
            listOf(normal1.id, alreadyEdited.id, toolTurn.id, sentinelReply.id, normal2.id),
            allPlan.targets.map { it.messageId },
        )
        assertEquals(1, allPlan.skippedSignedOrForeignCount)

        val recentPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.RECENT,
            recentCount = 2,
        )
        assertEquals(listOf(sentinelReply.id, normal2.id), recentPlan.targets.map { it.messageId })

        // Explicit selection includes tool/edited turns if chosen, still skips cryptographically signed parts.
        val specificPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES,
            specificMessageIds = listOf(toolTurn.id, geminiSigned.id, alreadyEdited.id),
        )
        assertEquals(listOf(alreadyEdited.id, toolTurn.id), specificPlan.targets.map { it.messageId })
        assertEquals(1, specificPlan.skippedSignedOrForeignCount)
    }

    @Test
    fun `prompt builds rich natural guidance without private names and parser handles tool and fenced JSON`() {
        val m1 = assistantMessage("我该回：快吹头发", "快把头发吹干")
        val m2 = assistantMessage("短。日常。", "早点睡")
        val conv = buildConversation(UIMessage.user("洗完澡了"), m1, UIMessage.user("晚安"), m2)
        val plan = planReasoningOptimizationTargets(conv, "deepseek-v4-flash-vision-exp", ::lookupModel, OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT)
        val batches = partitionOptimizationBatches(plan.targets, maxMessagesPerBatch = 1)
        assertEquals(2, batches.size)

        val prompt = buildShadowReasoningPolishPrompt(plan.targets, batchIndex = 0, totalBatches = 1, useToolCommit = true)
        assertTrue(prompt.contains("两三句到五六句"))
        assertTrue(prompt.contains(ORBIS_REASONING_POLISH_COMMIT_TOOL_NAME))
        assertTrue(prompt.contains(m1.id.toString()))
        assertTrue(prompt.contains("绝不改动正文"))

        val unknownId = Uuid.random()
        val fenced = """
            好的，这是整理结果：
            ```json
            {"edits":[
              {"message_id":"${m1.id}","part_index":0,"reasoning":"洗完澡暖和过来了就好，头发湿着躺下最容易着凉。"},
              {"message_id":"$unknownId","part_index":0,"reasoning":"不应被接受的陌生消息"},
              {"message_id":"${m2.id}","part_index":0,"reasoning":"折腾了一整天，快闭眼踏实睡吧。"}
            ]}
            ```
        """.trimIndent()
        val parsed = parsePolishEditsPayload(fenced, plan.targets)
        assertEquals(2, parsed.size)
        assertEquals(m1.id, parsed[0].messageId)
        assertEquals(m2.id, parsed[1].messageId)
    }

    @Test
    fun `shadow polish edit and undo preserve exact pre-batch state, monotonic revisions, and checkpoint hash invariance`() {
        val original = assistantMessage(
            reasoning = "原版机器腹稿：短。日常。",
            text = "早点休息",
            reasoningMetadata = buildJsonObject { put("import_source", "deepseek") },
        )
        val edited = applyShadowPolishEditsToMessage(
            message = original,
            edits = listOf(ParsedPolishEdit(original.id, 0, "忙活了一天总算能歇下来了，快早点躺下暖暖手脚。")),
            editorModelId = "deepseek-v4-flash-vision-exp",
        )
        val editedPart = edited.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("忙活了一天总算能歇下来了，快早点躺下暖暖手脚。", editedPart.reasoning)
        assertEquals(1L, editedPart.reasoningEditRevision())
        assertEquals(original, edited.withoutHistoricalReasoningEdits())

        val undoEntry = captureReasoningUndoEntry(original, edited, partIndex = 0)!!
        val undone = applyReasoningUndoEntriesToMessage(edited, listOf(undoEntry))
        val undonePart = undone.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("原版机器腹稿：短。日常。", undonePart.reasoning)
        assertEquals(2L, undonePart.reasoningEditRevision())
        // Checkpoint projection still collapses back to exact original pre-edit reasoning & metadata!
        assertEquals(original, undone.withoutHistoricalReasoningEdits())
    }

    @Test
    fun `sustained compaction guidance appends rich human-centered prompt only when enabled`() {
        val baseControl = ConversationCompactionControl(
            thresholdTokens = 100_000,
            readMessages = { emptyList() },
            readHistory = { "[]" },
            commit = { _, _ -> AppliedCompaction(emptyList(), 1L) },
            pairedSummaryEnabled = true,
            enhancedCompactionGuidance = false,
        )
        val enhancedControl = ConversationCompactionControl(
            thresholdTokens = 100_000,
            readMessages = { emptyList() },
            readHistory = { "[]" },
            commit = { _, _ -> AppliedCompaction(emptyList(), 1L) },
            pairedSummaryEnabled = true,
            enhancedCompactionGuidance = true,
        )
        assertFalse(baseControl.tools().first().description.contains(ENHANCED_SUSTAINED_COMPACTION_GUIDANCE))
        assertTrue(enhancedControl.tools().first().description.contains(ENHANCED_SUSTAINED_COMPACTION_GUIDANCE))
        assertTrue(compactionError("empty", pairedSummaryEnabled = true, enhancedCompactionGuidance = true)
            .contains("先站稳位置"))
        assertTrue(ENHANCED_SUSTAINED_COMPACTION_GUIDANCE.contains("压缩前先核实对方的名字"))
        assertTrue(ENHANCED_SUSTAINED_COMPACTION_GUIDANCE.contains("原字保留"))
    }

    @Test
    fun `orbis_reasoning_optimize tool enforces non-rememberable approval and validates scope arguments`() = runBlocking {
        var invokedScope: OrbisReasoningOptimizeScope? = null
        var invokedCount = -1
        val convId = Uuid.random()
        val tool = createOrbisReasoningOptimizeTool(
            executor = OrbisReasoningOptimizeExecutor { scope, includeAll, recentCount, ids ->
                invokedScope = scope
                invokedCount = recentCount
                OrbisReasoningUndoBatch(
                    batchId = "batch-1",
                    conversationId = convId,
                    createdAtMs = 1L,
                    scope = scope,
                    includeAllHistory = includeAll,
                    recentCount = recentCount,
                    requestedMessageIds = ids,
                    entries = emptyList(),
                    optimizedMessageCount = 4,
                    optimizedPartCount = 6,
                )
            }
        )
        assertEquals(ORBIS_REASONING_OPTIMIZE_TOOL_NAME, tool.name)
        assertTrue(tool.needsApproval(JsonObject(emptyMap())))
        assertFalse(tool.hostApproval!!.rememberable)

        val okOut = tool.execute(buildJsonObject {
            put("scope", "recent")
            put("recent_count", 5)
        }).filterIsInstance<UIMessagePart.Text>().single().text
        assertEquals(OrbisReasoningOptimizeScope.RECENT, invokedScope)
        assertEquals(5, invokedCount)
        assertTrue(okOut.contains("\"status\":\"completed\""))
        assertTrue(okOut.contains("\"optimized_messages\":4"))

        val badOut = tool.execute(buildJsonObject {
            put("scope", "message_ids")
            put("message_ids", buildJsonArray { add(JsonPrimitive("not-a-uuid")) })
        }).filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(badOut.contains("\"status\":\"rejected\""))
    }
}
