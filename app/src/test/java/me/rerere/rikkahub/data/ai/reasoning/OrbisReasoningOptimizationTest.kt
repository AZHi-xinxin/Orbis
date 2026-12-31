package me.rerere.rikkahub.data.ai.reasoning

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
import me.rerere.ai.util.ModelReasoningFamily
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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun `planner enables cross-model optimization across all families, signed parts, filters, and archive exclusions`() {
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
        val archivedDs = assistantMessage("归档前的旧思考", "归档前的旧正文")
        val normal2 = assistantMessage("我应该短一点回复她", "别着凉")

        val conv = buildConversation(
            UIMessage.user("归档前"), archivedDs,
            UIMessage.user("好冷"), normal1,
            UIMessage.user("在吗"), alreadyEdited,
            UIMessage.user("查天气"), toolTurn,
            sentinelUser, sentinelReply,
            UIMessage.user("换模型"), geminiSigned,
            UIMessage.user("刚洗完澡"), normal2,
        )

        // When switched to Gemini, default one-tap optimizes BOTH unedited DS and Gemini (even signed!) in active context.
        val defaultPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "gemini-2.5-pro",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            excludedMessageIds = setOf(archivedDs.id),
        )
        assertEquals(listOf(normal1.id, geminiSigned.id, normal2.id), defaultPlan.targets.map { it.messageId })
        assertEquals(2, defaultPlan.skippedToolOrSentinelCount)
        assertEquals(1, defaultPlan.skippedAlreadyEditedCount)
        assertEquals(1, defaultPlan.skippedArchivedCount)
        assertEquals(0, defaultPlan.skippedSignedOrForeignCount)
        assertEquals(1, defaultPlan.signedPartCount)
        assertEquals(
            mapOf(ModelReasoningFamily.DEEPSEEK to 2, ModelReasoningFamily.GEMINI to 1),
            defaultPlan.familyMessageCounts,
        )

        // Deep wash under Gemini includes ALL active-context messages across DS + Gemini (edited, tool, sentinel, signed), still excluding archived.
        val allPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "gemini-2.5-pro",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_ALL,
            excludedMessageIds = setOf(archivedDs.id),
        )
        assertEquals(
            listOf(normal1.id, alreadyEdited.id, toolTurn.id, sentinelReply.id, geminiSigned.id, normal2.id),
            allPlan.targets.map { it.messageId },
        )
        assertEquals(1, allPlan.skippedArchivedCount)
        assertEquals(1, allPlan.signedPartCount)
        assertEquals(
            mapOf(ModelReasoningFamily.DEEPSEEK to 5, ModelReasoningFamily.GEMINI to 1),
            allPlan.familyMessageCounts,
        )

        // DEEPSEEK_ONLY filter under Gemini targets ONLY DeepSeek turns (including edited/tool/sentinel when CONVERSATION_ALL).
        val dsOnlyPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "gemini-2.5-pro",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_ALL,
            targetModelFilter = OrbisReasoningTargetModelFilter.DEEPSEEK_ONLY,
            excludedMessageIds = setOf(archivedDs.id),
        )
        assertEquals(
            listOf(normal1.id, alreadyEdited.id, toolTurn.id, sentinelReply.id, normal2.id),
            dsOnlyPlan.targets.map { it.messageId },
        )
        assertEquals(1, dsOnlyPlan.skippedSignedOrForeignCount)
        assertEquals(mapOf(ModelReasoningFamily.DEEPSEEK to 5), dsOnlyPlan.familyMessageCounts)

        val recentPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.RECENT,
            recentCount = 2,
        )
        assertEquals(listOf(geminiSigned.id, normal2.id), recentPlan.targets.map { it.messageId })
        assertEquals(1, recentPlan.signedPartCount)

        // Explicit selection includes any chosen message—including signed Gemini, tool turns, edited turns, or archived turns.
        assertTrue(geminiSigned.canOptimizeHistoricalReasoning())
        val specificPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES,
            specificMessageIds = listOf(toolTurn.id, geminiSigned.id, alreadyEdited.id, archivedDs.id),
            excludedMessageIds = setOf(archivedDs.id),
        )
        assertEquals(listOf(archivedDs.id, alreadyEdited.id, toolTurn.id, geminiSigned.id), specificPlan.targets.map { it.messageId })
        assertEquals(1, specificPlan.signedPartCount)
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
        assertTrue(prompt.contains("不要跳过或漏掉清单里的任何一条"))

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
    fun `shadow polish strips all 6 upstream cryptographic metadata keys and undo restores every key losslessly`() {
        val signedMeta = buildJsonObject {
            put("thoughtSignature", "sig-google")
            put("google_chat_completions_thought_signature", "sig-google-cc")
            put("signature", "sig-claude")
            put("encrypted_content", "enc-openai")
            put("reasoning_id", "rs_12345")
            put("openrouter_reasoning_details", buildJsonArray { add(JsonPrimitive("detail-1")) })
            put("custom_keep", "stay")
        }
        val original = assistantMessage(
            reasoning = "带上游签名的原思考",
            text = "正文不变",
            modelId = geminiModelUuid,
            reasoningMetadata = signedMeta,
        )
        val edited = applyShadowPolishEditsToMessage(
            message = original,
            edits = listOf(ParsedPolishEdit(original.id, 0, "整理后的自然心声")),
            editorModelId = "gemini-2.5-pro",
        )
        val editedPart = edited.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        val liveMeta = editedPart.metadata!!
        for (key in listOf(
            "thoughtSignature",
            "google_chat_completions_thought_signature",
            "signature",
            "encrypted_content",
            "reasoning_id",
            "openrouter_reasoning_details",
        )) {
            assertFalse("Expected $key stripped from live metadata", key in liveMeta)
        }
        assertEquals(JsonPrimitive("stay"), liveMeta["custom_keep"])
        assertFalse(editedPart.hasCryptographicSignatureMetadata())
        assertEquals(original, edited.withoutHistoricalReasoningEdits())

        val undoEntry = captureReasoningUndoEntry(original, edited, partIndex = 0)!!
        val undone = applyReasoningUndoEntriesToMessage(edited, listOf(undoEntry))
        val undonePart = undone.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        val restoredMeta = undonePart.metadata!!
        assertEquals("带上游签名的原思考", undonePart.reasoning)
        assertEquals(JsonPrimitive("sig-google"), restoredMeta["thoughtSignature"])
        assertEquals(JsonPrimitive("sig-google-cc"), restoredMeta["google_chat_completions_thought_signature"])
        assertEquals(JsonPrimitive("sig-claude"), restoredMeta["signature"])
        assertEquals(JsonPrimitive("enc-openai"), restoredMeta["encrypted_content"])
        assertEquals(JsonPrimitive("rs_12345"), restoredMeta["reasoning_id"])
        assertTrue("openrouter_reasoning_details" in restoredMeta)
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

    @Test
    fun `resume checkpoint store persists, filters stale or deleted messages, checks owner, and expires after 24h`() {
        var rawDisk: String? = null
        val store = OrbisReasoningResumeCheckpointStore(
            read = { rawDisk },
            write = { rawDisk = it },
        )
        val convId = Uuid.random().toString()
        val assistantId = Uuid.random().toString()
        val otherAssistantId = Uuid.random().toString()
        val m1 = Uuid.random().toString()
        val m2 = Uuid.random().toString()
        val m3 = Uuid.random().toString()
        val now = 1_798_100_000_000L

        val cp = OrbisReasoningResumeCheckpoint(
            conversationId = convId,
            assistantId = assistantId,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_ALL,
            includeAllHistory = true,
            originalTotalMessages = 5,
            completedMessageIds = listOf(m1, m1),
            remainingMessageIds = listOf(m2, m3, m2),
            updatedAtMs = now,
        )
        store.save(cp, nowMs = now)
        assertNotNull(rawDisk)

        // Exact owner + eligible messages -> deduplicated remaining IDs.
        val loaded = store.get(convId, expectedAssistantId = assistantId, nowMs = now + 10_000L, eligibleMessageIds = setOf(m2, m3))
        assertNotNull(loaded)
        assertEquals(listOf(m1), loaded!!.completedMessageIds)
        assertEquals(listOf(m2, m3), loaded.remainingMessageIds)
        assertEquals(5, loaded.originalTotalMessages)
        assertEquals(true, loaded.includeAllHistory)

        // If one remaining message was recalled/deleted, only still-eligible remaining IDs survive.
        val filtered = store.get(convId, expectedAssistantId = assistantId, nowMs = now + 20_000L, eligibleMessageIds = setOf(m3))
        assertEquals(listOf(m3), filtered?.remainingMessageIds)

        // If no remaining messages remain eligible, get returns null.
        assertNull(store.get(convId, expectedAssistantId = assistantId, nowMs = now + 20_000L, eligibleMessageIds = emptySet()))

        // Owner mismatch returns null.
        assertNull(store.get(convId, expectedAssistantId = otherAssistantId, nowMs = now + 20_000L))

        // Expired after 24h returns null.
        assertNull(store.get(convId, expectedAssistantId = assistantId, nowMs = now + OrbisReasoningResumeCheckpointStore.DEFAULT_MAX_AGE_MS + 1L))

        // Explicit clear removes the conversation checkpoint.
        store.clear(convId, nowMs = now + 30_000L)
        assertNull(store.get(convId, expectedAssistantId = assistantId, nowMs = now + 30_000L))
    }

    @Test
    fun `mergeReasoningUndoBatches preserves earliest pre-optimization state and latest revision across resumed passes`() {
        val convId = Uuid.random()
        val m1 = Uuid.random()
        val m2 = Uuid.random()
        val m3 = Uuid.random()

        val firstPass = OrbisReasoningUndoBatch(
            batchId = "b1",
            conversationId = convId,
            createdAtMs = 1_000L,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_ALL,
            includeAllHistory = true,
            recentCount = 6,
            requestedMessageIds = listOf(m1, m2, m3),
            entries = listOf(
                OrbisReasoningUndoEntry(m1, 0, "orig-1", null, afterRevision = 1L),
                OrbisReasoningUndoEntry(m2, 0, "orig-2", null, afterRevision = 1L),
            ),
            optimizedMessageCount = 2,
            optimizedPartCount = 2,
        )
        val resumedPass = OrbisReasoningUndoBatch(
            batchId = "b2",
            conversationId = convId,
            createdAtMs = 2_000L,
            scope = OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES,
            includeAllHistory = true,
            recentCount = 6,
            requestedMessageIds = listOf(m2, m3),
            entries = listOf(
                OrbisReasoningUndoEntry(m2, 0, "mid-2", null, afterRevision = 2L),
                OrbisReasoningUndoEntry(m3, 0, "orig-3", null, afterRevision = 1L),
            ),
            optimizedMessageCount = 2,
            optimizedPartCount = 2,
        )

        val merged = mergeReasoningUndoBatches(firstPass, resumedPass)
        assertEquals(OrbisReasoningOptimizeScope.CONVERSATION_ALL, merged.scope)
        assertEquals(3, merged.optimizedMessageCount)
        assertEquals(3, merged.optimizedPartCount)
        val m2Entry = merged.entries.single { it.messageId == m2 }
        assertEquals("orig-2", m2Entry.beforeReasoning)
        assertEquals(2L, m2Entry.afterRevision)

        // Undone previous batch is not merged into a fresh pass.
        val afterUndo = mergeReasoningUndoBatches(firstPass.copy(undone = true), resumedPass)
        assertEquals(2, afterUndo.optimizedMessageCount)
        assertEquals("mid-2", afterUndo.entries.single { it.messageId == m2 }.beforeReasoning)

        // UI state hasResumableProgress only when stopped with non-empty remaining IDs.
        val cp = OrbisReasoningResumeCheckpoint(
            conversationId = convId.toString(),
            assistantId = Uuid.random().toString(),
            scope = OrbisReasoningOptimizeScope.CONVERSATION_ALL,
            originalTotalMessages = 3,
            completedMessageIds = listOf(m1.toString()),
            remainingMessageIds = listOf(m2.toString(), m3.toString()),
            updatedAtMs = 1_000L,
        )
        assertFalse(OrbisReasoningOptimizationUiState(isRunning = true, resumeCheckpoint = cp).hasResumableProgress)
        assertTrue(OrbisReasoningOptimizationUiState(isRunning = false, resumeCheckpoint = cp).hasResumableProgress)
        assertFalse(OrbisReasoningOptimizationUiState(isRunning = false, resumeCheckpoint = cp.copy(remainingMessageIds = emptyList())).hasResumableProgress)
        // Dismissing only the banner preserves resumable progress and undo batch in the context card.
        val dismissedBanner = OrbisReasoningOptimizationUiState(
            isRunning = false,
            lastBatch = merged,
            resumeCheckpoint = cp,
            bannerDismissed = true,
            coldRestoredUndoUnavailable = false,
        )
        assertTrue(dismissedBanner.hasResumableProgress)
        assertNotNull(dismissedBanner.lastBatch)
        assertTrue(dismissedBanner.bannerDismissed)
    }

    @Test
    fun `resume scope intersection never expands to manually edited parts, archived turns, or off-branch turns`() {
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        // Message M1 has two reasoning parts: part 0 already manually edited (rev=1), part 1 unedited (rev=0).
        val m1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(
                    reasoning = "人工微调过的第一段心声",
                    metadata = buildJsonObject {
                        put(ORBIS_REASONING_EDITED_KEY, true)
                        put(ORBIS_ORIGINAL_REASONING_KEY, "原始第一段")
                        put(me.rerere.rikkahub.data.model.ORBIS_REASONING_EDIT_REVISION_KEY, 1L)
                    },
                ),
                UIMessagePart.Reasoning(reasoning = "未整理的第二段心声"),
                UIMessagePart.Text("正文保持不动"),
            ),
            modelId = dsModelUuid,
            finishedAt = finishedTime,
        )
        val m2 = assistantMessage("第二条待整理思考", "第二条正文")
        val m3 = assistantMessage("第三条待整理思考", "第三条正文")
        val altBranchReply = assistantMessage("另一分支的回复", "分支正文")

        val conv = Conversation(
            id = convId,
            assistantId = assistantId,
            messageNodes = listOf(
                MessageNode(messages = listOf(UIMessage.user("轮1")), selectIndex = 0),
                MessageNode(messages = listOf(m1), selectIndex = 0),
                MessageNode(messages = listOf(UIMessage.user("轮2")), selectIndex = 0),
                MessageNode(messages = listOf(m2), selectIndex = 0),
                MessageNode(messages = listOf(UIMessage.user("轮3")), selectIndex = 0),
                MessageNode(messages = listOf(m3, altBranchReply), selectIndex = 0),
            ),
        )

        // Initial CONVERSATION_DEFAULT plan selects ONLY part 1 of M1, plus M2 and M3.
        val initialPlan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
        )
        assertEquals(listOf(m1.id, m2.id, m3.id), initialPlan.targets.map { it.messageId })
        assertEquals(listOf(1), initialPlan.targets.first { it.messageId == m1.id }.parts.map { it.partIndex })

        val tracker = OrbisReasoningBatchProgressTracker(initialPlan.targets)
        val cp = checkNotNull(
            tracker.buildCheckpoint(
                conversationId = convId,
                assistantId = assistantId,
                scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
                includeAllHistory = false,
                recentCount = ORBIS_REASONING_OPTIMIZE_DEFAULT_RECENT,
                targetModelFilter = OrbisReasoningTargetModelFilter.ALL_MODELS,
                originalTotalMessages = initialPlan.totalMessageCount,
                nowMs = 1_000L,
            )
        )
        assertEquals(OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT, cp.scope)

        // Resuming with original scope + allowlist keeps M1 strictly at [1] (never expands to [0, 1]).
        val resumedUnchanged = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = cp.scope,
            targetModelFilter = cp.targetModelFilter,
            resumeAllowlist = cp.toAllowlist(),
        )
        assertEquals(listOf(1), resumedUnchanged.targets.first { it.messageId == m1.id }.parts.map { it.partIndex })

        // During pause: (a) human manually edits M1 part 1 (bumping rev 0->1), (b) M2 gets archived, (c) M3 switches to alt branch.
        val m1HumanEdited = applyShadowPolishEditsToMessage(
            message = m1,
            edits = listOf(ParsedPolishEdit(m1.id, 1, "人工在暂停期间修改的第二段")),
            editorModelId = "human",
            reason = "手动编辑",
        )
        val mutatedConv = conv.copy(
            messageNodes = conv.messageNodes.mapIndexed { idx, node ->
                when (idx) {
                    1 -> node.copy(messages = listOf(m1HumanEdited))
                    5 -> node.copy(selectIndex = 1) // switches off m3 onto altBranchReply
                    else -> node
                }
            }
        )
        val resumedAfterMutations = planReasoningOptimizationTargets(
            conversation = mutatedConv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = cp.scope,
            targetModelFilter = cp.targetModelFilter,
            excludedMessageIds = setOf(m2.id),
            resumeAllowlist = cp.toAllowlist(),
        )
        assertTrue(resumedAfterMutations.isEmpty)
        assertNull(
            reconcileReasoningResumeCheckpoint(
                checkpoint = cp,
                conversation = mutatedConv,
                activeModelId = "deepseek-v4-flash-vision-exp",
                modelIdLookup = ::lookupModel,
                excludedMessageIds = setOf(m2.id),
            )
        )
    }

    @Test
    fun `partial batch tracker and crash reconciliation track per-part progress honestly without marking missing targets done`() {
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        val msgA = assistantMessage("A 原思考", "A 正文")
        val msgB = assistantMessage("B 原思考", "B 正文")
        val msgMulti = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning(reasoning = "多段0"),
                UIMessagePart.Reasoning(reasoning = "多段1"),
                UIMessagePart.Text("多段正文"),
            ),
            modelId = dsModelUuid,
            finishedAt = finishedTime,
        )
        val conv = Conversation(
            id = convId,
            assistantId = assistantId,
            messageNodes = listOf(
                MessageNode(messages = listOf(UIMessage.user("1")), selectIndex = 0),
                MessageNode(messages = listOf(msgA), selectIndex = 0),
                MessageNode(messages = listOf(UIMessage.user("2")), selectIndex = 0),
                MessageNode(messages = listOf(msgB), selectIndex = 0),
                MessageNode(messages = listOf(UIMessage.user("3")), selectIndex = 0),
                MessageNode(messages = listOf(msgMulti), selectIndex = 0),
            ),
        )
        val plan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4-flash-vision-exp",
            modelIdLookup = ::lookupModel,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
        )
        val tracker = OrbisReasoningBatchProgressTracker(plan.targets)

        // Initial persisted checkpoint BEFORE any commit (covers crash-after-DB-commit before checkpoint flush).
        val runId = "run-123456"
        val stalePreCommitCp = checkNotNull(
            tracker.buildCheckpoint(
                conversationId = convId,
                assistantId = assistantId,
                scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
                includeAllHistory = false,
                recentCount = 6,
                targetModelFilter = OrbisReasoningTargetModelFilter.ALL_MODELS,
                originalTotalMessages = 3,
                nowMs = 1_000L,
                runId = runId,
            )
        )

        // Simulate partial batch response: only A (part 0) and msgMulti (part 0 only; missing part 1) committed; B missing.
        assertTrue(tracker.recordCommittedParts(msgA.id, listOf(0)))
        assertFalse(tracker.recordCommittedParts(msgMulti.id, listOf(0)))
        assertEquals(1, tracker.completedInRunCount)
        assertEquals(1, tracker.totalCompletedCount)
        assertEquals(2, tracker.remainingTargetCount) // B and msgMulti (part 1) remain!

        val partialCp = checkNotNull(
            tracker.buildCheckpoint(
                conversationId = convId,
                assistantId = assistantId,
                scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
                includeAllHistory = false,
                recentCount = 6,
                targetModelFilter = OrbisReasoningTargetModelFilter.ALL_MODELS,
                originalTotalMessages = 3,
                nowMs = 2_000L,
                runId = runId,
            )
        )
        assertEquals(listOf(msgA.id.toString()), partialCp.completedMessageIds)
        assertEquals(listOf(msgB.id.toString(), msgMulti.id.toString()), partialCp.remainingMessageIds)
        assertEquals(listOf(1), partialCp.remainingTargets.first { it.messageId == msgMulti.id.toString() }.partIndices)

        // Case A: Crash right after THIS run committed A to DB (matching runId stamped), while disk holds stalePreCommitCp.
        val msgACommitted = applyShadowPolishEditsToMessage(
            message = msgA,
            edits = listOf(ParsedPolishEdit(msgA.id, 0, "A 已落库整理")),
            editorModelId = "deepseek-v4-flash-vision-exp",
            optimizeRunId = runId,
        )
        val convAfterCrash = conv.copy(
            messageNodes = conv.messageNodes.mapIndexed { idx, node ->
                if (idx == 1) node.copy(messages = listOf(msgACommitted)) else node
            }
        )
        val reconciled = checkNotNull(
            reconcileReasoningResumeCheckpoint(
                checkpoint = stalePreCommitCp,
                conversation = convAfterCrash,
                activeModelId = "deepseek-v4-flash-vision-exp",
                modelIdLookup = ::lookupModel,
            )
        )
        assertEquals(listOf(msgA.id.toString()), reconciled.completedMessageIds)
        assertEquals(listOf(msgB.id.toString(), msgMulti.id.toString()), reconciled.remainingMessageIds)
        assertEquals(3, reconciled.originalTotalMessages)

        // Case B: Another window externally modified A (no matching runId) while disk holds stalePreCommitCp ->
        // MUST NOT inflate completedMessageIds (stays 0, recorded in skippedExternalMessageIds instead!).
        val msgAExternalEdit = applyShadowPolishEditsToMessage(
            message = msgA,
            edits = listOf(ParsedPolishEdit(msgA.id, 0, "另窗手动修改 A")),
            editorModelId = "other-window",
            optimizeRunId = null,
        )
        val convAfterExternal = conv.copy(
            messageNodes = conv.messageNodes.mapIndexed { idx, node ->
                if (idx == 1) node.copy(messages = listOf(msgAExternalEdit)) else node
            }
        )
        val reconciledExternal = checkNotNull(
            reconcileReasoningResumeCheckpoint(
                checkpoint = stalePreCommitCp,
                conversation = convAfterExternal,
                activeModelId = "deepseek-v4-flash-vision-exp",
                modelIdLookup = ::lookupModel,
            )
        )
        assertTrue(reconciledExternal.completedMessageIds.isEmpty())
        assertEquals(listOf(msgA.id.toString()), reconciledExternal.skippedExternalMessageIds)
        assertEquals(listOf(msgB.id.toString(), msgMulti.id.toString()), reconciledExternal.remainingMessageIds)
    }

    @Test
    fun `coordinator handles pre-dispatch cancel, identity-checked release, undo exclusion, and generation-serialized store`() = runBlocking {
        // Controlled single-queue dispatcher so we can cancel BEFORE the coroutine body ever runs.
        class ManualQueueDispatcher : CoroutineDispatcher() {
            val queue = ArrayDeque<Runnable>()
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queue.addLast(block)
            }
            fun drain() {
                while (queue.isNotEmpty()) queue.removeFirst().run()
            }
        }

        val dispatcher = ManualQueueDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val coordinator = OrbisReasoningOptimizationCoordinator()
        var rawDisk: String? = null
        val store = OrbisReasoningResumeCheckpointStore(read = { rawDisk }, write = { rawDisk = it })
        val convId = Uuid.random()
        val convKey = convId.toString()

        // 1. Pre-dispatch cancellation: job queued on dispatcher, cancelled BEFORE drain() -> busy MUST release!
        var releasedA = 0
        var bodyRanA = false
        val jobA = coordinator.launchBackgroundOptimization(
            conversationId = convId,
            allocateGeneration = { store.bumpGeneration(convKey) },
            scope = scope,
            onRegisteredBeforeStart = {},
            onReleased = { _, _ -> releasedA++ },
        ) {
            bodyRanA = true
        }
        assertNotNull(jobA)
        assertTrue(coordinator.isActive(convId))
        assertTrue(coordinator.cancelActiveOptimization(convId))
        // Drain the dispatcher: the cancelled continuation completes WITHOUT entering the body,
        // yet invokeOnCompletion still releases the busy flag and runs onReleased exactly once.
        dispatcher.drain()
        assertFalse("Cancelled pre-dispatch body should never execute", bodyRanA)
        assertFalse("Pre-dispatch cancel must release busy flag even though body never entered", coordinator.isActive(convId))
        assertEquals(1, releasedA)

        // 2. Task B starts immediately after A; stale A releaseByIdentity cannot remove B, and contended UNDO does not bump gen.
        val gateB = CompletableDeferred<Unit>()
        var genB = -1L
        val jobB = coordinator.launchBackgroundOptimization(
            conversationId = convId,
            allocateGeneration = { store.bumpGeneration(convKey) },
            scope = scope,
            onRegisteredBeforeStart = { gen -> genB = gen },
            onReleased = { _, _ -> },
        ) {
            gateB.await()
        }
        assertNotNull(jobB)
        assertEquals(2L, genB)
        assertFalse(coordinator.releaseByIdentity(convId, 1L, jobA!!))
        assertTrue(coordinator.isActive(convId))

        // Contended inline UNDO while OPTIMIZING is active -> rejected AND does not bump generation.
        val contendedUndoJob = Job()
        assertNull(
            coordinator.tryClaimInlineTask(
                conversationId = convId,
                job = contendedUndoJob,
                kind = OrbisReasoningTaskKind.UNDOING,
                allocateGeneration = { store.bumpGeneration(convKey) },
            )
        )
        assertEquals(2L, store.currentGeneration(convKey))

        // Complete B cleanly.
        gateB.complete(Unit)
        dispatcher.drain()
        assertFalse(coordinator.isActive(convId))

        // 3. UNDOING and OPTIMIZING are mutually exclusive.
        val undoJob = Job()
        val undoGen = coordinator.tryClaimInlineTask(
            conversationId = convId,
            job = undoJob,
            kind = OrbisReasoningTaskKind.UNDOING,
            allocateGeneration = { store.bumpGeneration(convKey) },
        )
        assertEquals(3L, undoGen)
        assertTrue(coordinator.isUndoing(convId))
        assertNull(
            coordinator.launchBackgroundOptimization(
                conversationId = convId,
                allocateGeneration = { store.bumpGeneration(convKey) },
                scope = scope,
                onRegisteredBeforeStart = {},
                onReleased = { _, _ -> },
            ) {}
        )
        assertTrue(coordinator.releaseByIdentity(convId, undoGen!!, undoJob))
        assertFalse(coordinator.isActive(convId))

        // 4. Serialized generation check: stale gen clearIfGeneration cannot wipe newer gen's saved checkpoint.
        val freshGen = store.bumpGeneration(convKey)
        val cp = OrbisReasoningResumeCheckpoint(
            conversationId = convKey,
            assistantId = Uuid.random().toString(),
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            remainingMessageIds = listOf(Uuid.random().toString()),
            updatedAtMs = 5_000L,
        )
        assertTrue(store.saveIfGeneration(cp, freshGen, nowMs = 5_000L))
        assertFalse(store.clearIfGeneration(convKey, undoGen, nowMs = 6_000L))
        assertNotNull(store.getIfGeneration(convKey, freshGen, nowMs = 6_000L))
        assertTrue(store.clearIfGeneration(convKey, freshGen, nowMs = 7_000L))
        assertNull(store.getIfGeneration(convKey, freshGen, nowMs = 7_000L))
    }

    @Test
    fun `cas polish and undo preserve newer concurrent revisions, tool reports partial and propagates cancel, and transient read error never wipes other conversations`() = runBlocking {
        // 1. Polish CAS: other window edits part 0 from rev 0 -> rev 1 while model is running.
        //    Expected rev=0 polish MUST preserve rev=1 untouched, skip undo capture, and not count completion!
        val original = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("原始段0"),
                UIMessagePart.Reasoning("原始段1"),
                UIMessagePart.Text("正文"),
            ),
            modelId = dsModelUuid,
            finishedAt = finishedTime,
        )
        val concurrentOtherWindow = applyShadowPolishEditsToMessage(
            message = original,
            edits = listOf(ParsedPolishEdit(original.id, 0, "另窗最新修改段0")),
            editorModelId = "other-window",
        )
        val casPolish = applyShadowPolishEditsWithCas(
            message = concurrentOtherWindow,
            edits = listOf(
                ParsedPolishEdit(original.id, 0, "旧整理结果不应覆盖段0"),
                ParsedPolishEdit(original.id, 1, "正常整理段1"),
            ),
            editorModelId = "deepseek-v4",
            expectedRevisions = mapOf(0 to 0L, 1 to 0L),
            optimizeRunId = "run-cas",
        )
        assertEquals(listOf(1), casPolish.appliedPartIndices)
        assertEquals(listOf(0), casPolish.skippedConflictPartIndices)
        val partsAfterPolish = casPolish.message.parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals("另窗最新修改段0", partsAfterPolish[0].reasoning)
        assertEquals(1L, partsAfterPolish[0].reasoningEditRevision())
        assertEquals("正常整理段1", partsAfterPolish[1].reasoning)
        assertEquals(1L, partsAfterPolish[1].reasoningEditRevision())
        // Skipped part 0 has unchanged revision -> captureReasoningUndoEntry returns null.
        assertNull(captureReasoningUndoEntry(concurrentOtherWindow, casPolish.message, partIndex = 0))
        val undoPart1 = checkNotNull(captureReasoningUndoEntry(concurrentOtherWindow, casPolish.message, partIndex = 1))

        // 2. Undo CAS: after polish wrote rev 1 on part 1, another edit updates part 1 to rev 2.
        //    Undoing rev 1 MUST keep rev 2 untouched!
        val subsequentRev2 = applyShadowPolishEditsToMessage(
            message = casPolish.message,
            edits = listOf(ParsedPolishEdit(original.id, 1, "后续手动改到rev2")),
            editorModelId = "manual",
        )
        val undoConflict = applyReasoningUndoEntriesWithCas(subsequentRev2, listOf(undoPart1))
        assertTrue(undoConflict.restoredPartIndices.isEmpty())
        assertEquals(listOf(1), undoConflict.skippedConflictPartIndices)
        assertEquals(
            "后续手动改到rev2",
            undoConflict.message.parts.filterIsInstance<UIMessagePart.Reasoning>()[1].reasoning,
        )
        assertEquals(2L, undoConflict.message.parts.filterIsInstance<UIMessagePart.Reasoning>()[1].reasoningEditRevision())

        // 3. Tool partial receipt & explicit CancellationException propagation.
        val convId = Uuid.random()
        val partialTool = createOrbisReasoningOptimizeTool(
            executor = OrbisReasoningOptimizeExecutor { scope, includeAll, recentCount, ids ->
                OrbisReasoningUndoBatch(
                    batchId = "b-part",
                    conversationId = convId,
                    createdAtMs = 1L,
                    scope = scope,
                    includeAllHistory = includeAll,
                    recentCount = recentCount,
                    requestedMessageIds = ids,
                    entries = emptyList(),
                    optimizedMessageCount = 1,
                    optimizedPartCount = 1,
                    totalPlannedMessages = 2,
                    remainingMessageCount = 1,
                    partial = true,
                )
            }
        )
        val partialJson = partialTool.execute(buildJsonObject { put("scope", "recent") })
            .filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(partialJson.contains("\"status\":\"partial\""))
        assertTrue(partialJson.contains("\"completed_messages\":1"))
        assertTrue(partialJson.contains("\"remaining_messages\":1"))
        assertTrue(partialJson.contains("\"resumable\":true"))

        val cancelTool = createOrbisReasoningOptimizeTool(
            executor = OrbisReasoningOptimizeExecutor { _, _, _, _ ->
                throw CancellationException("explicit_cancel")
            }
        )
        val cancelThrown = runCatching { cancelTool.execute(buildJsonObject { put("scope", "recent") }) }.exceptionOrNull()
        assertTrue("CancellationException must propagate, got $cancelThrown", cancelThrown is CancellationException)

        // 4. Checkpoint store transient read error MUST NOT overwrite another conversation's entry!
        var rawDisk: String? = null
        var failReads = false
        val store = OrbisReasoningResumeCheckpointStore(
            read = {
                if (failReads) throw java.io.IOException("transient_read_error")
                rawDisk
            },
            write = { rawDisk = it },
        )
        val convA = Uuid.random().toString()
        val convB = Uuid.random().toString()
        val cpA = OrbisReasoningResumeCheckpoint(
            conversationId = convA,
            assistantId = Uuid.random().toString(),
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            remainingMessageIds = listOf(Uuid.random().toString()),
            updatedAtMs = 10_000L,
        )
        val cpB = OrbisReasoningResumeCheckpoint(
            conversationId = convB,
            assistantId = Uuid.random().toString(),
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            remainingMessageIds = listOf(Uuid.random().toString()),
            updatedAtMs = 10_000L,
        )
        val genA = store.bumpGeneration(convA)
        val genB = store.bumpGeneration(convB)
        assertTrue(store.saveIfGeneration(cpA, genA, nowMs = 10_000L))
        failReads = true
        assertFalse("Save during transient read failure must fail without wiping convA", store.saveIfGeneration(cpB, genB, nowMs = 11_000L))
        failReads = false
        assertNotNull("convA checkpoint must survive failed save of convB", store.getIfGeneration(convA, genA, nowMs = 12_000L))
        assertNull(store.getIfGeneration(convB, genB, nowMs = 12_000L))
    }

    @Test
    fun round3ColdRestoreReadFailureMultiPartPartialAndZeroWriteCommit() = runBlocking {
        // 1. Priority 1: Cold restore transient IOException MUST return ReadFailed and NEVER wipe convA or convB!
        var rawDisk: String? = null
        var failNextRead = false
        val store = OrbisReasoningResumeCheckpointStore(
            read = {
                if (failNextRead) {
                    failNextRead = false
                    throw java.io.IOException("transient_cold_read_error")
                }
                rawDisk
            },
            write = { rawDisk = it },
        )
        val assistantA = Uuid.random().toString()
        val assistantB = Uuid.random().toString()
        val convA = Uuid.random().toString()
        val convB = Uuid.random().toString()
        val cpA = OrbisReasoningResumeCheckpoint(
            conversationId = convA,
            assistantId = assistantA,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            remainingMessageIds = listOf(Uuid.random().toString()),
            updatedAtMs = 20_000L,
        )
        val cpB = OrbisReasoningResumeCheckpoint(
            conversationId = convB,
            assistantId = assistantB,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 3,
            remainingMessageIds = listOf(Uuid.random().toString()),
            updatedAtMs = 20_000L,
        )
        val genA = store.bumpGeneration(convA)
        val genB = store.bumpGeneration(convB)
        assertTrue(store.saveIfGeneration(cpA, genA, nowMs = 20_000L))
        assertTrue(store.saveIfGeneration(cpB, genB, nowMs = 20_000L))

        failNextRead = true
        val failedLookup = store.lookupIfGeneration(convA, genA, expectedAssistantId = assistantA, nowMs = 21_000L)
        assertTrue("Expected ReadFailed on transient IOException, got $failedLookup", failedLookup is ReasoningCheckpointLookupResult.ReadFailed)
        // Caller sees ReadFailed -> must NOT call clearIfGeneration -> next read recovers convA AND convB intact!
        val recoveredA = store.lookupIfGeneration(convA, genA, expectedAssistantId = assistantA, nowMs = 22_000L)
        val recoveredB = store.lookupIfGeneration(convB, genB, expectedAssistantId = assistantB, nowMs = 22_000L)
        assertTrue("convA must still be recoverable after transient ReadFailed, got $recoveredA", recoveredA is ReasoningCheckpointLookupResult.Found)
        assertTrue("convB must remain intact, got $recoveredB", recoveredB is ReasoningCheckpointLookupResult.Found)
        assertEquals(
            ReasoningCheckpointLookupResult.InvalidOrStale,
            store.lookupIfGeneration(convA, genA, expectedAssistantId = Uuid.random().toString(), nowMs = 22_000L),
        )
        assertEquals(
            ReasoningCheckpointLookupResult.Missing,
            store.lookupIfGeneration(Uuid.random().toString(), 0L, nowMs = 22_000L),
        )

        // 2. Bullet 1: Multi-part message A (parts 0 & 1): only part 0 commits -> completed=0, touched=1, remaining=1, status=partial.
        val msgA = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("思考段0"),
                UIMessagePart.Reasoning("思考段1"),
                UIMessagePart.Text("正文"),
            ),
            finishedAt = LocalDateTime(2026, 12, 24, 12, 0, 0),
        )
        val msgB = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("消息B思考"), UIMessagePart.Text("B正文")),
            finishedAt = LocalDateTime(2026, 12, 24, 12, 1, 0),
        )
        val convId = Uuid.random()
        val assistantAUuid = Uuid.parse(assistantA)
        val tracker = OrbisReasoningBatchProgressTracker(
            plannedTargets = listOf(
                OrbisReasoningOptimizeTarget(
                    messageId = msgA.id,
                    messageIndex = 0,
                    precedingUserPreview = "",
                    assistantTextPreview = "正文",
                    parts = listOf(
                        OrbisReasoningOptimizePartTarget(0, "思考段0", emptyList(), false, 0L),
                        OrbisReasoningOptimizePartTarget(1, "思考段1", emptyList(), false, 0L),
                    ),
                    isToolTurn = false,
                    isSentinelTurn = false,
                    modelFamily = ModelReasoningFamily.DEEPSEEK,
                ),
                OrbisReasoningOptimizeTarget(
                    messageId = msgB.id,
                    messageIndex = 1,
                    precedingUserPreview = "",
                    assistantTextPreview = "B正文",
                    parts = listOf(
                        OrbisReasoningOptimizePartTarget(0, "消息B思考", emptyList(), false, 0L),
                    ),
                    isToolTurn = false,
                    isSentinelTurn = false,
                    modelFamily = ModelReasoningFamily.DEEPSEEK,
                ),
            ),
            priorCompletedIds = emptyList(),
            priorSkippedExternalIds = emptyList(),
        )
        assertFalse(tracker.recordCommittedParts(msgA.id, committedPartIndices = setOf(0)))
        assertEquals(0, tracker.completedInRunCount)
        assertEquals(2, tracker.remainingTargetCount)
        val cpPartial = tracker.buildCheckpoint(
            conversationId = convId,
            assistantId = assistantAUuid,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            includeAllHistory = false,
            recentCount = 20,
            targetModelFilter = OrbisReasoningTargetModelFilter.ALL_MODELS,
            originalTotalMessages = 2,
            runId = "run-partial-1",
            nowMs = 30_000L,
        )!!
        assertEquals(emptyList<String>(), cpPartial.completedMessageIds)
        assertEquals(listOf(1), cpPartial.remainingTargets.first { it.messageId == msgA.id.toString() }.partIndices)

        // Tool output distinguishes completed_messages=0 vs touched_messages=1 and reports status="partial".
        val partialMultiTool = createOrbisReasoningOptimizeTool(
            executor = OrbisReasoningOptimizeExecutor { scope, includeAll, recentCount, ids ->
                OrbisReasoningUndoBatch(
                    batchId = "b-mp",
                    conversationId = convId,
                    createdAtMs = 30_000L,
                    scope = scope,
                    includeAllHistory = includeAll,
                    recentCount = recentCount,
                    requestedMessageIds = ids,
                    entries = emptyList(),
                    optimizedMessageCount = 1,
                    completedMessageCount = 0,
                    optimizedPartCount = 1,
                    totalPlannedMessages = 1,
                    remainingMessageCount = 1,
                    partial = true,
                )
            },
        )
        val mpJson = partialMultiTool.execute(buildJsonObject { put("scope", "recent") })
            .filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(mpJson.contains("\"status\":\"partial\""))
        assertTrue(mpJson.contains("\"completed_messages\":0"))
        assertTrue(mpJson.contains("\"touched_messages\":1"))
        assertTrue(mpJson.contains("\"total_messages\":1"))
        assertTrue(mpJson.contains("\"remaining_messages\":1"))

        // 3. Bullet 1: Part 0 externally edited while part 1 committed -> completed & skippedExternal stay strictly disjoint,
        //    and tool reports status="partial" with skipped_conflict_parts=1!
        val msgAAfterExternalPart0 = applyShadowPolishEditsToMessage(
            message = msgA,
            edits = listOf(ParsedPolishEdit(msgA.id, 0, "用户手改段0")),
            editorModelId = "manual",
        )
        val msgAMixed = applyShadowPolishEditsWithCas(
            message = msgAAfterExternalPart0,
            edits = listOf(ParsedPolishEdit(msgA.id, 1, "整理后段1")),
            editorModelId = "deepseek-v4",
            expectedRevisions = mapOf(1 to 0L),
            optimizeRunId = "run-partial-1",
        ).message
        val cpMixed = OrbisReasoningResumeCheckpoint(
            conversationId = convId.toString(),
            assistantId = assistantA,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            completedMessageIds = emptyList(),
            remainingMessageIds = listOf(msgA.id.toString(), msgB.id.toString()),
            remainingTargets = listOf(
                OrbisReasoningResumeTargetSpec(msgA.id.toString(), listOf(0, 1), mapOf(0 to 0L, 1 to 0L)),
                OrbisReasoningResumeTargetSpec(msgB.id.toString(), listOf(0), mapOf(0 to 0L)),
            ),
            runId = "run-partial-1",
            updatedAtMs = 31_000L,
        )
        val convMixed = Conversation(
            id = convId,
            assistantId = assistantAUuid,
            title = "mixed",
            messageNodes = listOf(
                MessageNode(messages = listOf(msgAMixed), selectIndex = 0),
                MessageNode(messages = listOf(msgB), selectIndex = 0),
            ),
        )
        val reconciledMixed = reconcileReasoningResumeCheckpoint(
            checkpoint = cpMixed,
            conversation = convMixed,
            activeModelId = "deepseek-v4",
        )!!
        assertTrue(
            "completedMessageIds and skippedExternalMessageIds must be disjoint: $reconciledMixed",
            reconciledMixed.completedMessageIds.intersect(reconciledMixed.skippedExternalMessageIds.toSet()).isEmpty(),
        )
        assertTrue(msgA.id.toString() in reconciledMixed.skippedExternalMessageIds)
        assertFalse(msgA.id.toString() in reconciledMixed.completedMessageIds)

        val conflictTool = createOrbisReasoningOptimizeTool(
            executor = OrbisReasoningOptimizeExecutor { scope, includeAll, recentCount, ids ->
                OrbisReasoningUndoBatch(
                    batchId = "b-conflict",
                    conversationId = convId,
                    createdAtMs = 31_000L,
                    scope = scope,
                    includeAllHistory = includeAll,
                    recentCount = recentCount,
                    requestedMessageIds = ids,
                    entries = emptyList(),
                    optimizedMessageCount = 1,
                    completedMessageCount = 0,
                    optimizedPartCount = 1,
                    skippedConflictPartCount = 1,
                    totalPlannedMessages = 1,
                    remainingMessageCount = 0,
                    partial = true,
                )
            },
        )
        val conflictJson = conflictTool.execute(buildJsonObject { put("scope", "recent") })
            .filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue("Conflict-skipped batch must report status=partial: $conflictJson", conflictJson.contains("\"status\":\"partial\""))
        assertTrue(conflictJson.contains("\"skipped_conflict_parts\":1"))

        // 4. Bullet 2: All-conflict CAS commit produces appliedPartIndices = empty (0 writes -> onPartsCommitted not fired).
        val allEditedMsg = applyShadowPolishEditsToMessage(
            message = msgA,
            edits = listOf(
                ParsedPolishEdit(msgA.id, 0, "手改0"),
                ParsedPolishEdit(msgA.id, 1, "手改1"),
            ),
            editorModelId = "manual",
        )
        val casZero = applyShadowPolishEditsWithCas(
            message = allEditedMsg,
            edits = listOf(
                ParsedPolishEdit(allEditedMsg.id, 0, "旧基线润色0"),
                ParsedPolishEdit(allEditedMsg.id, 1, "旧基线润色1"),
            ),
            expectedRevisions = mapOf(0 to 0L, 1 to 0L),
            editorModelId = "m1",
            optimizeRunId = "run-zero",
        )
        assertTrue(casZero.appliedPartIndices.isEmpty())
        assertEquals(listOf(0, 1), casZero.skippedConflictPartIndices)
    }

    @Test
    fun round4ColdRestoreRetryDiscardFailureResumeWarnAndMixedConflictSummary() {
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        val msgA = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("A段0"), UIMessagePart.Reasoning("A段1"), UIMessagePart.Text("A正文")),
            finishedAt = LocalDateTime(2026, 12, 24, 13, 0, 0),
        )
        val msgB = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("B段0"), UIMessagePart.Text("B正文")),
            finishedAt = LocalDateTime(2026, 12, 24, 13, 1, 0),
        )
        val validCp = OrbisReasoningResumeCheckpoint(
            conversationId = convId.toString(),
            assistantId = assistantId.toString(),
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            completedMessageIds = listOf(msgA.id.toString()),
            remainingMessageIds = listOf(msgB.id.toString()),
            remainingTargets = listOf(
                OrbisReasoningResumeTargetSpec(msgB.id.toString(), listOf(0), mapOf(0 to 0L)),
            ),
            updatedAtMs = 40_000L,
        )

        // 1. Priority ②: Cold restore first hits ReadFailed -> same-generation retry recovers valid checkpoint!
        var stateMap = emptyMap<Uuid, OrbisReasoningOptimizationUiState>()
        stateMap = applyColdRestoreCheckpointState(
            currentMap = stateMap,
            conversationId = convId,
            generationMatches = true,
            isRunning = false,
            decision = ColdRestoreStateDecision.MarkReadFailed,
        )
        assertTrue(stateMap[convId]?.checkpointReadFailed == true)
        assertNotNull(stateMap[convId]?.checkpointPersistenceWarning)
        assertNull(stateMap[convId]?.resumeCheckpoint)

        // Same-generation retry succeeds -> replaces checkpointReadFailed placeholder cleanly!
        val recoveredMap = applyColdRestoreCheckpointState(
            currentMap = stateMap,
            conversationId = convId,
            generationMatches = true,
            isRunning = false,
            decision = ColdRestoreStateDecision.Restored(validCp),
        )
        val recovered = recoveredMap[convId]!!
        assertFalse(recovered.checkpointReadFailed)
        assertNull(recovered.checkpointPersistenceWarning)
        assertEquals(validCp, recovered.resumeCheckpoint)
        assertTrue(recovered.hasResumableProgress)

        // Same-generation retry confirming Missing/Invalid clears the stale read-failure warning.
        val clearedReadFailMap = applyColdRestoreCheckpointState(
            currentMap = stateMap,
            conversationId = convId,
            generationMatches = true,
            isRunning = false,
            decision = ColdRestoreStateDecision.ClearReadFailure,
        )
        assertNull(clearedReadFailMap[convId])

        // Generation mismatch or running task MUST NOT overwrite state.
        val staleGenMap = applyColdRestoreCheckpointState(
            currentMap = stateMap,
            conversationId = convId,
            generationMatches = false,
            isRunning = false,
            decision = ColdRestoreStateDecision.Restored(validCp),
        )
        assertTrue(staleGenMap[convId]?.checkpointReadFailed == true)

        // 2. Priority ③: Discard disk-clear failure restores checkpoint + surfaces actionable warning!
        val prevWithCp = recovered
        val afterOptimisticDiscard = emptyMap<Uuid, OrbisReasoningOptimizationUiState>()
        val afterDiskFail = applyReasoningDiscardDiskResult(
            currentMap = afterOptimisticDiscard,
            conversationId = convId,
            previousState = prevWithCp,
            diskCleared = false,
            generationMatches = true,
            isRunning = false,
        )
        assertEquals(validCp, afterDiskFail[convId]?.resumeCheckpoint)
        assertTrue(afterDiskFail[convId]?.checkpointPersistenceWarning?.contains("清盘失败") == true)
        // If disk clear succeeded, stale map stays cleanly empty.
        assertEquals(
            afterOptimisticDiscard,
            applyReasoningDiscardDiskResult(afterOptimisticDiscard, convId, prevWithCp, diskCleared = true, generationMatches = true, isRunning = false),
        )

        // 3. Extra 2: Mixed conflict reconciliation preserves originalTotalMessages=2 (A skipped external + B remaining).
        val msgAPart0Edited = applyShadowPolishEditsToMessage(
            message = msgA,
            edits = listOf(ParsedPolishEdit(msgA.id, 0, "外部手改A0")),
            editorModelId = "manual",
        )
        val msgAMixed = applyShadowPolishEditsWithCas(
            message = msgAPart0Edited,
            edits = listOf(ParsedPolishEdit(msgA.id, 1, "本次润色A1")),
            editorModelId = "deepseek-v4",
            expectedRevisions = mapOf(1 to 0L),
            optimizeRunId = "run-r4",
        ).message
        val cpBeforeReconcile = OrbisReasoningResumeCheckpoint(
            conversationId = convId.toString(),
            assistantId = assistantId.toString(),
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            completedMessageIds = emptyList(),
            remainingMessageIds = listOf(msgA.id.toString(), msgB.id.toString()),
            remainingTargets = listOf(
                OrbisReasoningResumeTargetSpec(msgA.id.toString(), listOf(0, 1), mapOf(0 to 0L, 1 to 0L)),
                OrbisReasoningResumeTargetSpec(msgB.id.toString(), listOf(0), mapOf(0 to 0L)),
            ),
            runId = "run-r4",
            updatedAtMs = 41_000L,
        )
        val convMixed = Conversation(
            id = convId,
            assistantId = assistantId,
            title = "r4-mixed",
            messageNodes = listOf(
                MessageNode(messages = listOf(msgAMixed), selectIndex = 0),
                MessageNode(messages = listOf(msgB), selectIndex = 0),
            ),
        )
        val reconciledMixed = reconcileReasoningResumeCheckpoint(cpBeforeReconcile, convMixed, activeModelId = "deepseek-v4")!!
        assertEquals("Total must stay 2 when A is skippedExternal and B remains", 2, reconciledMixed.originalTotalMessages)
        assertEquals(listOf(msgA.id.toString()), reconciledMixed.skippedExternalMessageIds)
        assertEquals(listOf(msgB.id.toString()), reconciledMixed.remainingMessageIds)

        // 4. Extra 2: Mixed conflict terminal UI summary reports partial completion (0/1), NOT full 1/1!
        val partialBatch = OrbisReasoningUndoBatch(
            batchId = "b-r4",
            conversationId = convId,
            createdAtMs = 42_000L,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            includeAllHistory = false,
            recentCount = 20,
            requestedMessageIds = listOf(msgA.id),
            entries = emptyList(),
            optimizedMessageCount = 1,
            completedMessageCount = 0,
            optimizedPartCount = 1,
            skippedConflictPartCount = 1,
            totalPlannedMessages = 1,
            remainingMessageCount = 0,
            partial = true,
        )
        val terminalSummary = summarizeReasoningTerminalUiState(
            cp = null,
            mergedBatch = partialBatch,
            resultError = null,
            resultCancelled = false,
            incompleteTargetCount = 0,
            resultSkippedConflictParts = 1,
            persistWarn = null,
        )
        assertEquals(1, terminalSummary.totalMessages)
        assertEquals(0, terminalSummary.completedMessages)
        assertTrue("Expected partial conflict summary, got ${terminalSummary.statusText}", terminalSummary.statusText!!.contains("部分完成"))
        assertTrue(terminalSummary.statusText.contains("0/1"))
        assertTrue(terminalSummary.statusText.contains("1 段因已被修改而跳过"))
    }

    @Test
    fun round5DeduplicatedTotalColdResumedSummaryAndUndoDiskCleanupRetry() {
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        val msgA = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("A0"), UIMessagePart.Reasoning("A1"), UIMessagePart.Text("A正文")),
            finishedAt = LocalDateTime(2026, 12, 24, 14, 0, 0),
        )
        val msgB = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("B0"), UIMessagePart.Text("B正文")),
            finishedAt = LocalDateTime(2026, 12, 24, 14, 1, 0),
        )

        // 1. A part 0 manually edited, A part 1 + B still remaining -> deduplicated total MUST be 2 (NOT 3)!
        val msgAPart0Manual = applyShadowPolishEditsToMessage(
            message = msgA,
            edits = listOf(ParsedPolishEdit(msgA.id, 0, "外部手改A0")),
            editorModelId = "manual",
        )
        val cpOverlap = OrbisReasoningResumeCheckpoint(
            conversationId = convId.toString(),
            assistantId = assistantId.toString(),
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            originalTotalMessages = 2,
            completedMessageIds = emptyList(),
            remainingMessageIds = listOf(msgA.id.toString(), msgB.id.toString()),
            remainingTargets = listOf(
                OrbisReasoningResumeTargetSpec(msgA.id.toString(), listOf(0, 1), mapOf(0 to 0L, 1 to 0L)),
                OrbisReasoningResumeTargetSpec(msgB.id.toString(), listOf(0), mapOf(0 to 0L)),
            ),
            runId = "run-r5",
            updatedAtMs = 50_000L,
        )
        val convOverlap = Conversation(
            id = convId,
            assistantId = assistantId,
            title = "r5-overlap",
            messageNodes = listOf(
                MessageNode(messages = listOf(msgAPart0Manual), selectIndex = 0),
                MessageNode(messages = listOf(msgB), selectIndex = 0),
            ),
        )
        val reconciledOverlap = reconcileReasoningResumeCheckpoint(cpOverlap, convOverlap, activeModelId = "deepseek-v4")!!
        assertEquals("Overlapping skippedExternal + remaining for msgA must deduplicate total to 2", 2, reconciledOverlap.originalTotalMessages)
        assertEquals(listOf(msgA.id.toString()), reconciledOverlap.skippedExternalMessageIds)
        assertEquals(listOf(msgA.id.toString(), msgB.id.toString()), reconciledOverlap.remainingMessageIds)
        assertEquals(listOf(1), reconciledOverlap.remainingTargets.first { it.messageId == msgA.id.toString() }.partIndices)

        // 2. Cold restart + resume final batch B:
        //    (a) A completed before restart, B completed now -> full-task 2/2 while undo batch only holds B (1).
        val batchBOnly = OrbisReasoningUndoBatch(
            batchId = "b-r5-b",
            conversationId = convId,
            createdAtMs = 51_000L,
            scope = OrbisReasoningOptimizeScope.CONVERSATION_DEFAULT,
            includeAllHistory = false,
            recentCount = 20,
            requestedMessageIds = listOf(msgA.id, msgB.id),
            entries = emptyList(),
            optimizedMessageCount = 1,
            completedMessageCount = 1,
            optimizedPartCount = 1,
            totalPlannedMessages = 2,
            remainingMessageCount = 0,
            partial = false,
        )
        val fullDoneSummary = summarizeReasoningTerminalUiState(
            cp = null,
            mergedBatch = batchBOnly,
            resultError = null,
            resultCancelled = false,
            incompleteTargetCount = 0,
            resultSkippedConflictParts = 0,
            persistWarn = null,
            resultTotalPlanned = 2,
            resultTotalCompleted = 2,
            resultSkippedExternalMessages = 0,
        )
        assertEquals(2, fullDoneSummary.totalMessages)
        assertEquals(2, fullDoneSummary.completedMessages)
        assertTrue(fullDoneSummary.statusText!!.contains("全程完成 2/2 条"))
        assertTrue(fullDoneSummary.statusText.contains("本轮写入 1 条"))

        //    (b) A skipped external before restart, B completed now -> partial 1/2 explicitly mentioning 1 skipped!
        val skippedPriorSummary = summarizeReasoningTerminalUiState(
            cp = null,
            mergedBatch = batchBOnly.copy(partial = true),
            resultError = null,
            resultCancelled = false,
            incompleteTargetCount = 0,
            resultSkippedConflictParts = 0,
            persistWarn = null,
            resultTotalPlanned = 2,
            resultTotalCompleted = 1,
            resultSkippedExternalMessages = 1,
        )
        assertEquals(2, skippedPriorSummary.totalMessages)
        assertEquals(1, skippedPriorSummary.completedMessages)
        assertTrue(skippedPriorSummary.statusText!!.contains("部分完成"))
        assertTrue(skippedPriorSummary.statusText.contains("1/2"))
        assertTrue(skippedPriorSummary.statusText.contains("另有 1 条含外部改动已跳过"))

        // 3. Undo succeeded in DB but failed disk cleanup -> retry-clear entry clears warning without enabling resume!
        val undoneWithCleanupFail = OrbisReasoningOptimizationUiState(
            isRunning = false,
            conversationId = convId,
            statusText = "已撤回上次思考链优化（已恢复 1 条）",
            lastBatch = batchBOnly.copy(undone = true),
            resumeCheckpoint = null,
            checkpointPersistenceWarning = "旧断点文件清理失败",
            checkpointDiskCleanupFailed = true,
        )
        assertFalse(undoneWithCleanupFail.hasResumableProgress)
        val mapInit = mapOf(convId to undoneWithCleanupFail)
        val mapStillFailed = applyReasoningDiskCleanupRetryResult(
            currentMap = mapInit,
            conversationId = convId,
            diskCleared = false,
            generationMatches = true,
            isRunning = false,
        )
        assertTrue(mapStillFailed[convId]!!.checkpointDiskCleanupFailed)
        assertFalse(mapStillFailed[convId]!!.hasResumableProgress)
        assertNull(mapStillFailed[convId]!!.resumeCheckpoint)

        val mapCleaned = applyReasoningDiskCleanupRetryResult(
            currentMap = mapStillFailed,
            conversationId = convId,
            diskCleared = true,
            generationMatches = true,
            isRunning = false,
        )
        assertFalse(mapCleaned[convId]!!.checkpointDiskCleanupFailed)
        assertNull(mapCleaned[convId]!!.checkpointPersistenceWarning)
        assertNull(mapCleaned[convId]!!.resumeCheckpoint)
        assertTrue(mapCleaned[convId]!!.lastBatch!!.undone)
    }

    @Test
    fun lightweightContextModeSelectsOnlyNearbyMessagesAndCompactsTools() {
        val convId = Uuid.random()
        val assistantId = Uuid.random()
        val messages = (0 until 12).map { i ->
            val role = if (i % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT
            val parts = buildList {
                if (role == MessageRole.ASSISTANT) {
                    add(UIMessagePart.Reasoning("第 $i 轮原始思考"))
                    if (i == 5) {
                        add(
                            UIMessagePart.Tool(
                                toolCallId = "call-$i",
                                toolName = "memory_search",
                                input = """{"q":"huge"}""",
                                output = listOf(UIMessagePart.Text("X".repeat(5000))),
                            )
                        )
                    }
                }
                add(UIMessagePart.Text("消息 #$i"))
            }
            UIMessage(
                role = role,
                parts = parts,
                finishedAt = LocalDateTime(2026, 12, 30, 10, i, 0),
            )
        }
        val conv = Conversation(
            id = convId,
            assistantId = assistantId,
            title = "lightweight-test",
            messageNodes = messages.map { MessageNode(messages = listOf(it), selectIndex = 0) },
        )
        val plan = planReasoningOptimizationTargets(
            conversation = conv,
            activeModelId = "deepseek-v4",
            scope = OrbisReasoningOptimizeScope.SPECIFIC_MESSAGES,
            specificMessageIds = setOf(messages[5].id),
        )
        assertEquals(1, plan.targets.size)

        val lightweight = buildLightweightShadowHistory(conv, plan.targets, nearbyRadius = 2)
        // Only indices 3, 4, 5, 6, 7 are kept; messages 0..2 and 8..11 are excluded.
        assertEquals(listOf(messages[3].id, messages[4].id, messages[5].id, messages[6].id, messages[7].id), lightweight.map { it.id })
        // Bulky tool output on target message #5 is collapsed to a concise 1-line stub.
        val targetCompact = lightweight.first { it.id == messages[5].id }
        assertTrue(targetCompact.parts.none { it is UIMessagePart.Tool })
        assertTrue(targetCompact.parts.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("memory_search") && it.text.length < 60 })
        assertTrue(targetCompact.parts.filterIsInstance<UIMessagePart.Reasoning>().any { it.reasoning == "第 5 轮原始思考" })

        // Backwards compatibility: old checkpoint JSON without contextMode defaults to FULL_CONTEXT;
        // new checkpoint with LIGHTWEIGHT_NEARBY round-trips cleanly.
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val legacyJson = """{"conversationId":"$convId","assistantId":"$assistantId","scope":"CONVERSATION_DEFAULT","originalTotalMessages":2,"updatedAtMs":123}"""
        val decodedLegacy = json.decodeFromString<OrbisReasoningResumeCheckpoint>(legacyJson)
        assertEquals(OrbisReasoningContextMode.FULL_CONTEXT, decodedLegacy.contextMode)

        val lightCp = decodedLegacy.copy(contextMode = OrbisReasoningContextMode.LIGHTWEIGHT_NEARBY)
        val roundTripped = json.decodeFromString<OrbisReasoningResumeCheckpoint>(json.encodeToString(lightCp))
        assertEquals(OrbisReasoningContextMode.LIGHTWEIGHT_NEARBY, roundTripped.contextMode)
    }
}
