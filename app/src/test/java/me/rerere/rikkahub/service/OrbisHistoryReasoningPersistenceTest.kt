package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.REASONING_SCRUB_EXCLUDED_KEY
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.checkpoint.GenerationCheckpointException
import me.rerere.rikkahub.data.ai.checkpoint.GenerationCheckpointJournal
import me.rerere.rikkahub.data.ai.checkpoint.GenerationCheckpointStore
import me.rerere.rikkahub.data.ai.checkpoint.HumanContinuationJournal
import me.rerere.rikkahub.data.ai.tools.applyHistoricalReasoningReplace
import me.rerere.rikkahub.data.ai.tools.applyHistoricalReasoningRestore
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.ORBIS_ORIGINAL_REASONING_KEY
import me.rerere.rikkahub.data.model.ORBIS_REASONING_EDITED_KEY
import me.rerere.rikkahub.data.model.OrbisToolRecordEdit
import me.rerere.rikkahub.data.model.preserveHistoricalReasoningEdits
import me.rerere.rikkahub.data.model.preserveMessageRecalls
import me.rerere.rikkahub.data.model.preserveToolRecordEdits
import me.rerere.rikkahub.data.model.reasoningEditRevision
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.model.withCommittedHistoricalReasoningEdits
import me.rerere.rikkahub.data.model.withMessageRecall
import me.rerere.rikkahub.data.model.withToolRecordEdit
import me.rerere.rikkahub.data.model.withoutHistoricalReasoningEdits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant
import kotlin.uuid.Uuid

@OptIn(ExperimentalCoroutinesApi::class)
class OrbisHistoryReasoningPersistenceTest {
    private val finishedAt = LocalDateTime(2026, 12, 17, 18, 0, 0)
    private val createdInstant = Instant.fromEpochMilliseconds(1_766_000_000_000L)
    private val finishedInstant = Instant.fromEpochMilliseconds(1_766_000_005_000L)

    private class MemoryCheckpointStore : GenerationCheckpointStore {
        val values = mutableMapOf<Uuid, ByteArray>()
        override fun read(conversationId: Uuid) = values[conversationId]?.copyOf()
        override fun writeAtomic(conversationId: Uuid, bytes: ByteArray) {
            values[conversationId] = bytes.copyOf()
        }
        override fun delete(conversationId: Uuid) {
            values.remove(conversationId)
        }
    }

    private fun dsAssistantMessage(
        id: Uuid = Uuid.random(),
        reasoningParts: List<UIMessagePart.Reasoning>,
        replyText: String = "回复正文",
        includeExecutedTool: Boolean = false,
    ): UIMessage {
        val parts = buildList<UIMessagePart> {
            reasoningParts.forEachIndexed { idx, r ->
                add(r)
                if (includeExecutedTool && idx == 0) {
                    add(
                        UIMessagePart.Tool(
                            toolCallId = "call-$id",
                            toolName = "orbis_memory",
                            input = "{}",
                            output = listOf(UIMessagePart.Text("ok")),
                        )
                    )
                }
            }
            add(UIMessagePart.Text(replyText))
        }
        return UIMessage(
            id = id,
            role = MessageRole.ASSISTANT,
            parts = parts,
            finishedAt = finishedAt,
        )
    }

    private fun reasoning(text: String, meta: kotlinx.serialization.json.JsonObject? = null) =
        UIMessagePart.Reasoning(
            reasoning = text,
            createdAt = createdInstant,
            finishedAt = finishedInstant,
            metadata = meta,
        )

    @Test
    fun `monotonic revision and exact original projection survive replace, re-replace, restore, and legacy edits`() {
        val origMeta = buildJsonObject {
            put("thoughtSignature", "sig-abc-123")
            put(REASONING_SCRUB_EXCLUDED_KEY, true)
            put("custom", "keep-order")
        }
        val origMsg = dsAssistantMessage(
            reasoningParts = listOf(reasoning("原始自然思考", origMeta)),
        )
        val origPart = origMsg.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(0L, origPart.reasoningEditRevision())

        val rep1 = applyHistoricalReasoningReplace(origMsg, 0, "改写思考 v1", editedByModel = "gemini-4-carbon", reason = "修正漂移")
        val p1 = rep1.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(1L, p1.reasoningEditRevision())
        assertEquals(origPart, p1.withoutHistoricalReasoningEdits())
        assertFalse(p1.metadata?.containsKey("thoughtSignature") == true)
        assertFalse(p1.metadata?.containsKey(REASONING_SCRUB_EXCLUDED_KEY) == true)

        val rep2 = applyHistoricalReasoningReplace(rep1, 0, "改写思考 v2", editedByModel = "gemini-4-carbon")
        val p2 = rep2.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(2L, p2.reasoningEditRevision())
        assertEquals(origPart, p2.withoutHistoricalReasoningEdits())

        val restored = applyHistoricalReasoningRestore(rep2, 0)
        val p3 = restored.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(3L, p3.reasoningEditRevision())
        assertEquals("原始自然思考", p3.reasoning)
        assertEquals("sig-abc-123", (p3.metadata?.get("thoughtSignature") as? JsonPrimitive)?.content)
        assertEquals(origPart, p3.withoutHistoricalReasoningEdits())

        // Re-replace after restore continues monotonic revision (3 -> 4) and keeps exact pre-edit projection.
        val rep3 = applyHistoricalReasoningReplace(restored, 0, "改写思考 v3")
        val p4 = rep3.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(4L, p4.reasoningEditRevision())
        assertEquals(origPart, p4.withoutHistoricalReasoningEdits())

        // Legacy edited part without explicit revision key counts as revision 1 and upgrades cleanly.
        val legacyMsg = dsAssistantMessage(
            id = origMsg.id,
            reasoningParts = listOf(
                reasoning(
                    "旧版改写",
                    buildJsonObject {
                        put(ORBIS_ORIGINAL_REASONING_KEY, "旧版原文")
                        put(ORBIS_REASONING_EDITED_KEY, true)
                    },
                )
            ),
        )
        val legacyPart = legacyMsg.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals(1L, legacyPart.reasoningEditRevision())
        val upgraded = applyHistoricalReasoningReplace(legacyMsg, 0, "新版再次改写")
        assertEquals(2L, upgraded.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoningEditRevision())
    }

    @Test
    fun `stale full-state snapshots preserve 57 multi-part reasoning edits and restorations and compose with tool edits and recalls`() {
        val assistantId = Uuid.random()
        val nodes = buildList<MessageNode> {
            repeat(19) { idx ->
                add(UIMessage.user("问题 $idx").toMessageNode())
                add(
                    dsAssistantMessage(
                        reasoningParts = listOf(
                            reasoning("旧思考-$idx-0"),
                            reasoning("旧思考-$idx-1"),
                            reasoning("旧思考-$idx-2"),
                        ),
                        replyText = "回复 $idx",
                        includeExecutedTool = (idx == 0),
                    ).toMessageNode()
                )
            }
        }
        val staleBaseline = Conversation(id = Uuid.random(), assistantId = assistantId, title = "主窗", messageNodes = nodes)

        // Commit 57 replacements across all 19 DS assistant messages, plus a tool-record deletion on message 0,
        // and restore part 1 of message 18 (rev 2 > rev 1 > rev 0).
        var committed = staleBaseline
        val updatedNodes = committed.messageNodes.mapIndexed { nodeIdx, node ->
            if (node.currentMessage.role != MessageRole.ASSISTANT) return@mapIndexed node
            val msgIdx = nodeIdx / 2
            var edited = node.currentMessage
            for (partIdx in 0..2) {
                edited = applyHistoricalReasoningReplace(edited, partIdx, "自然新思考-$msgIdx-$partIdx", editedByModel = "gemini-4-carbon")
            }
            if (msgIdx == 0) {
                edited = edited.withToolRecordEdit(
                    OrbisToolRecordEdit(edited.id, "call-${edited.id}", restore = false),
                    finishedAt,
                )
            }
            if (msgIdx == 18) {
                edited = applyHistoricalReasoningRestore(edited, 1)
            }
            node.copy(messages = listOf(edited))
        }
        committed = committed.copy(messageNodes = updatedNodes)

        // Simulate stale pre-edit snapshot saving through ConversationRepository.updateConversation pipeline:
        // preserveHistoricalReasoningEdits -> preserveToolRecordEdits -> preserveMessageRecalls.
        val mergedNodes = staleBaseline.messageNodes.zip(committed.messageNodes).map { (staleNode, committedNode) ->
            preserveToolRecordEdits(preserveHistoricalReasoningEdits(staleNode, committedNode), committedNode)
        }
        val merged = staleBaseline.copy(messageNodes = mergedNodes)

        var totalAssistantChecked = 0
        merged.messageNodes.forEachIndexed { nodeIdx, node ->
            if (node.currentMessage.role != MessageRole.ASSISTANT) return@forEachIndexed
            val msgIdx = nodeIdx / 2
            totalAssistantChecked++
            val parts = node.currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>()
            assertEquals(3, parts.size)
            assertEquals("自然新思考-$msgIdx-0", parts[0].reasoning)
            if (msgIdx == 18) {
                assertEquals("旧思考-18-1", parts[1].reasoning)
                assertEquals(2L, parts[1].reasoningEditRevision())
            } else {
                assertEquals("自然新思考-$msgIdx-1", parts[1].reasoning)
                assertEquals(1L, parts[1].reasoningEditRevision())
            }
            assertEquals("自然新思考-$msgIdx-2", parts[2].reasoning)
            if (msgIdx == 0) {
                assertEquals(1L, node.currentMessage.toolRecordRevision)
                assertEquals(1, node.currentMessage.deletedToolRecords.size)
            }
        }
        assertEquals(19, totalAssistantChecked)

        // Also ensure recall wins over stale un-recalled snapshot when combined with historical reasoning edits.
        val targetMsgId = committed.messageNodes[3].currentMessage.id
        val recalledCommitted = committed.withMessageRecall(targetMsgId, MessageRole.ASSISTANT)
        val mergedWithRecall = preserveMessageRecalls(
            preserveHistoricalReasoningEdits(staleBaseline.messageNodes[3], recalledCommitted.messageNodes[3]),
            recalledCommitted.messageNodes[3],
        )
        assertTrue(mergedWithRecall.currentMessage.orbisRecalled)
    }

    @Test
    fun `GenerationCheckpointJournal allows authorized in-turn prefix reasoning edits and restore while rejecting tampering`() {
        val store = MemoryCheckpointStore()
        val journal = GenerationCheckpointJournal(store)
        val histMsg = dsAssistantMessage(
            reasoningParts = listOf(
                reasoning("原始思考A", buildJsonObject { put("thoughtSignature", "sig-a") }),
                reasoning("原始思考B"),
            ),
            replyText = "历史回复",
        )
        val user2 = UIMessage.user("帮我把上面那条思考链改成自然的").toMessageNode()
        val baseline = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "主窗",
            messageNodes = listOf(
                UIMessage.user("早安").toMessageNode(),
                histMsg.toMessageNode(),
                user2,
            ),
        )
        val handle = journal.begin(baseline)
        val newReply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("已经改好了")), finishedAt = finishedAt).toMessageNode()
        journal.checkpoint(handle, baseline.assistantId, baseline.compactionEpoch, listOf(user2, newReply))

        // Mid-turn replace on prefix message (both parts)
        val edited1 = applyHistoricalReasoningReplace(histMsg, 0, "自然思考A'", editedByModel = "gemini-4-carbon")
        val edited2 = applyHistoricalReasoningReplace(edited1, 1, "自然思考B'", editedByModel = "gemini-4-carbon")
        val roomAfterEdit = baseline.copy(
            messageNodes = listOf(baseline.messageNodes[0], MessageNode(baseline.messageNodes[1].id, listOf(edited2)), user2, newReply),
        )
        // Recovery before final commit keeps committed prefix reasoning edits intact!
        val roomBeforeTailSave = baseline.copy(
            messageNodes = listOf(baseline.messageNodes[0], MessageNode(baseline.messageNodes[1].id, listOf(edited2)), user2),
        )
        val recovered = journal.recover(roomBeforeTailSave)
        assertNotNull(recovered)
        assertEquals(
            listOf("自然思考A'", "自然思考B'"),
            recovered!!.conversation.messageNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning },
        )

        // Restore part 1 mid-turn and finalize turn: clearAfterDurableCommit must succeed!
        val restoredPart1 = applyHistoricalReasoningRestore(edited2, 1)
        val finalRoom = roomAfterEdit.copy(
            messageNodes = listOf(baseline.messageNodes[0], MessageNode(baseline.messageNodes[1].id, listOf(restoredPart1)), user2, newReply),
        )
        journal.clearAfterDurableCommit(handle, finalRoom)
        assertFalse(journal.hasCheckpoint(baseline.id))

        // Tampering check: unauthorized mutation of prose or raw reasoning without matching backup MUST STILL FAIL.
        val handle2 = journal.begin(baseline)
        val tamperedProse = baseline.copy(
            messageNodes = listOf(
                baseline.messageNodes[0],
                MessageNode(
                    baseline.messageNodes[1].id,
                    listOf(histMsg.copy(parts = histMsg.parts.dropLast(1) + UIMessagePart.Text("被篡改的正文"))),
                ),
                user2,
            ),
        )
        val proseErr = runCatching { journal.clearAfterDurableCommit(handle2, tamperedProse) }.exceptionOrNull()
        assertTrue(proseErr is GenerationCheckpointException && proseErr.code == "database_prefix_changed")

        val tamperedRawReasoning = baseline.copy(
            messageNodes = listOf(
                baseline.messageNodes[0],
                MessageNode(
                    baseline.messageNodes[1].id,
                    listOf(histMsg.copy(parts = listOf(reasoning("无备份篡改思考A"), reasoning("原始思考B"), UIMessagePart.Text("历史回复")))),
                ),
                user2,
            ),
        )
        val rawErr = runCatching { journal.clearAfterDurableCommit(handle2, tamperedRawReasoning) }.exceptionOrNull()
        assertTrue(rawErr is GenerationCheckpointException && rawErr.code == "database_prefix_changed")
    }

    @Test
    fun `HumanContinuationLane and HumanContinuationJournal preserve mid-turn reasoning edits across publish, compaction, recall, and persistence`() = runTest {
        val histMsg = dsAssistantMessage(
            reasoningParts = listOf(reasoning("旧思考0"), reasoning("旧思考1")),
            replyText = "旧回复",
        )
        val baseConv = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "续聊窗",
            messageNodes = listOf(
                UIMessage.user("第一句").toMessageNode(),
                histMsg.toMessageNode(),
            ),
        )

        val lane = HumanContinuationLane(baseConv, backgroundScope, { true }, { error("unexpected failure: $it") })
        val waiting = CompletableDeferred<Unit>()
        var owner = -1L
        var frozen = baseConv
        lane.send(UIMessage.user("请改写上面思考链")) { snapshot, turn, _ ->
            frozen = snapshot
            owner = turn
            waiting.await()
        }
        runCurrent()

        // 1. Mid-turn replace part 0, then part 1
        val editedPart0 = applyHistoricalReasoningReplace(histMsg, 0, "新自然思考0", editedByModel = "gemini-4-carbon")
        assertTrue(lane.acceptHistoricalMessagePatch(histMsg.id, editedPart0))
        val editedBoth = applyHistoricalReasoningReplace(editedPart0, 1, "新自然思考1", editedByModel = "gemini-4-carbon")
        assertTrue(lane.acceptHistoricalMessagePatch(histMsg.id, editedBoth))

        // 2. Subsequent streaming chunk from stale pre-edit frozen snapshot MUST NOT overwrite edits!
        val staleWithReply = frozen.copy(
            messageNodes = frozen.messageNodes + UIMessage.assistant("已改写完成").toMessageNode(),
        )
        lane.publish(owner, staleWithReply)
        val visibleParts = lane.state.value.messageNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(listOf("新自然思考0", "新自然思考1"), visibleParts.map { it.reasoning })
        assertEquals("已改写完成", lane.state.value.currentMessages.last().toText())

        // 3. enrichMessages & captureCompaction stay consistent with patched history!
        val captured = lane.captureCompaction(owner, staleWithReply.currentMessages)
        assertEquals(
            listOf("新自然思考0", "新自然思考1"),
            captured.messageNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().map { it.reasoning },
        )

        // 4. Restore part 0 mid-turn (rev 2 > rev 1) -> subsequent stale publish preserves the restore!
        val restoredPart0 = applyHistoricalReasoningRestore(editedBoth, 0)
        assertTrue(lane.acceptHistoricalMessagePatch(histMsg.id, restoredPart0))
        lane.publish(owner, staleWithReply)
        val afterRestoreParts = lane.state.value.messageNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>()
        assertEquals(listOf("旧思考0", "新自然思考1"), afterRestoreParts.map { it.reasoning })
        assertEquals(2L, afterRestoreParts[0].reasoningEditRevision())

        // 5. Recall after reasoning patch must NOT be undone by cached patch on next publish!
        lane.acceptRecall(histMsg.id, MessageRole.ASSISTANT)
        lane.publish(owner, staleWithReply)
        assertTrue(lane.state.value.messageNodes[1].currentMessage.orbisRecalled)

        waiting.complete(Unit)
        runCurrent()
    }

    @Test
    fun `HumanContinuationJournal and commitHumanContinuationSnapshot handle mid-turn reasoning edits and reject unpersisted downgrades`() = runBlocking {
        val histMsg = dsAssistantMessage(
            reasoningParts = listOf(reasoning("原思考")),
            replyText = "原回复",
        )
        val base = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "续聊持久化",
            messageNodes = listOf(
                UIMessage.user("早").toMessageNode(),
                histMsg.toMessageNode(),
                UIMessage.user("改思考链").toMessageNode(),
            ),
        )
        val journalStore = MemoryCheckpointStore()
        val hcJournal = HumanContinuationJournal(journalStore)
        val runId = Uuid.random()
        val continuedBeforeEdit = base.copy(
            messageNodes = base.messageNodes + UIMessage.assistant("正在改").toMessageNode(),
        )
        hcJournal.checkpoint(runId, base, continuedBeforeEdit)

        // Room commits historical reasoning edit mid-turn (prefix node index 1 advances rev 0 -> 1).
        val editedMsg = applyHistoricalReasoningReplace(histMsg, 0, "自然新思考", editedByModel = "gemini-4-carbon")
        val roomAfterEdit = base.copy(
            messageNodes = listOf(base.messageNodes[0], MessageNode(base.messageNodes[1].id, listOf(editedMsg)), base.messageNodes[2]),
        )
        val snapshotAfterEdit = continuedBeforeEdit.copy(
            messageNodes = listOf(
                base.messageNodes[0],
                MessageNode(base.messageNodes[1].id, listOf(editedMsg)),
                base.messageNodes[2],
                continuedBeforeEdit.messageNodes[3],
            ),
        )

        // HumanContinuationJournal accepts checkpoint with edited prefix, recovers keeping edit, and clears when committed.
        hcJournal.checkpoint(runId, base, snapshotAfterEdit)
        val recovered = hcJournal.recover(roomAfterEdit)
        assertNotNull(recovered)
        assertEquals("自然新思考", recovered!!.snapshot.messageNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertTrue(hcJournal.clearCommitted(runId, snapshotAfterEdit))

        // commitHumanContinuationSnapshot succeeds when Room already advanced rev 0 -> 1 relative to expected baseline!
        var roomState = roomAfterEdit
        val committed = commitHumanContinuationSnapshot(
            expected = base,
            snapshot = continuedBeforeEdit, // even a stale snapshot without the edit must preserve Room's rev 1!
            read = { roomState },
            proveInFlightBaseline = { _, _ -> false },
            commit = { expected, candidate ->
                if (expected == roomState) {
                    roomState = candidate
                    candidate
                } else null
            },
        )
        assertNotNull(committed)
        assertEquals(
            "自然新思考",
            committed!!.messageNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning,
        )

        // sameDurableGenerationSnapshot MUST return false if visible has rev 2 while stored only has rev 1 (cannot skip commit).
        val editedV2 = applyHistoricalReasoningReplace(editedMsg, 0, "自然新思考 v2")
        val visibleV2 = committed.copy(
            messageNodes = committed.messageNodes.mapIndexed { idx, node ->
                if (idx == 1) node.copy(messages = listOf(editedV2)) else node
            },
        )
        assertFalse(sameDurableGenerationSnapshot(visibleV2, committed))
        assertTrue(sameDurableGenerationSnapshot(committed, visibleV2))
        assertEquals(
            "自然新思考 v2",
            withCommittedHistoricalReasoningEdits(committed, visibleV2)
                .messageNodes[1].currentMessage.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning,
        )

        // Tampered prefix without valid backup must STILL fail HumanContinuationJournal recovery.
        val runId2 = Uuid.random()
        hcJournal.checkpoint(runId2, base, continuedBeforeEdit)
        val tampered = base.copy(
            messageNodes = listOf(
                base.messageNodes[0],
                MessageNode(base.messageNodes[1].id, listOf(UIMessage.assistant("完全伪造"))),
                base.messageNodes[2],
            ),
        )
        assertNull(runCatching { hcJournal.recover(tampered) }.getOrNull())
    }
}
