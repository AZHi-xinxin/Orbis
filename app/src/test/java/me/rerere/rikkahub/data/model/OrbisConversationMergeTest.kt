package me.rerere.rikkahub.data.model

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.ai.compaction.isCompactionSummary
import me.rerere.rikkahub.data.orbis.ConversationMergeRollbackRecord
import me.rerere.rikkahub.data.orbis.ConversationMergeRollbackSummary
import me.rerere.rikkahub.data.orbis.OrbisConversationMergeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import kotlin.uuid.Uuid

class OrbisConversationMergeTest {

    private fun ts(day: Int, hour: Int, minute: Int): LocalDateTime =
        LocalDateTime(2026, 12, day, hour, minute, 0)

    private fun userNode(text: String, at: LocalDateTime): MessageNode =
        UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text(text)),
            createdAt = at,
        ).toMessageNode()

    private fun assistantNode(
        text: String,
        at: LocalDateTime,
        compactionSummary: Boolean = false,
        voiceCallId: String? = null,
    ): MessageNode = UIMessage(
        role = MessageRole.ASSISTANT,
        parts = listOf(
            UIMessagePart.Text(
                text = text,
                metadata = if (compactionSummary) {
                    JsonObject(mapOf(COMPACTION_SUMMARY_MARKER to JsonPrimitive(true)))
                } else null,
            )
        ),
        createdAt = at,
        orbisVoiceCallId = voiceCallId,
        orbisVoiceCallKind = voiceCallId?.let { "summary" },
    ).toMessageNode()

    @Test
    fun mergeInterleavesAtomicTurnsWithoutSplittingUserAssistantPairs() {
        val assistantId = Uuid.random()
        // Primary turn 1: user at 10:00, assistant reply at 10:05
        // Secondary turn: user at 10:02 (right in the middle of primary's reply!), assistant at 10:03
        // Primary turn 2: user at 10:10, assistant at 10:11
        val pU1 = userNode("P-U1", ts(9, 10, 0))
        val pA1 = assistantNode("P-A1", ts(9, 10, 5))
        val pU2 = userNode("P-U2", ts(9, 10, 10))
        val pA2 = assistantNode("P-A2", ts(9, 10, 11))

        val sU1 = userNode("S-U1", ts(9, 10, 2))
        val sA1 = assistantNode("S-A1", ts(9, 10, 3), voiceCallId = "call-1")

        val primary = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "沈止戈♥",
            messageNodes = listOf(pU1, pA1, pU2, pA2),
        )
        val secondary = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "测试gemini模型",
            messageNodes = listOf(sU1, sA1),
        )

        val plan = buildMergedConversationNodes(primary, secondary, Instant.parse("2026-12-09T20:00:00Z"))
        val texts = plan.mergedNodes.map { it.currentMessage.toText() }
        // P-U1+P-A1 stays glued together (start 10:00), followed by S-U1+S-A1 (start 10:02), then P-U2+P-A2 (start 10:10)
        assertEquals(listOf("P-U1", "P-A1", "S-U1", "S-A1", "P-U2", "P-A2"), texts)
        assertEquals(2, plan.addedNodeCount)
        assertEquals(0, plan.insertedBeforePrimarySummaryCount)
        assertEquals(2, plan.insertedAfterPrimarySummaryCount)

        // Primary node IDs stay intact; secondary nodes get fresh UUIDs & stripped host tags
        assertEquals(pU1.id, plan.mergedNodes[0].id)
        assertEquals(pA1.id, plan.mergedNodes[1].id)
        assertNotEquals(sU1.id, plan.mergedNodes[2].id)
        assertNotEquals(sA1.id, plan.mergedNodes[3].id)
        assertNotEquals(sU1.currentMessage.id, plan.mergedNodes[2].currentMessage.id)
        assertNull(plan.mergedNodes[3].currentMessage.orbisVoiceCallId)
        assertTrue(plan.mergedNodes[3].currentMessage.usageContextInvalidated)
    }

    @Test
    fun mergeInsertsOlderSecondaryTurnsBeforePrimaryCompactionSummaryAndStripsSecondarySummaryMarker() {
        val assistantId = Uuid.random()
        // Primary compacted on Dec 8 12:00 keeping recent turns starting Dec 8 11:30
        val pSummary = assistantNode("主窗压缩摘要（截至12月8日）", ts(8, 12, 0), compactionSummary = true)
        val pRecentU = userNode("主窗近期问题", ts(8, 11, 30))
        val pRecentA = assistantNode("主窗近期回复", ts(8, 11, 31))
        val pLateU = userNode("主窗晚些问题", ts(9, 9, 0))
        val pLateA = assistantNode("主窗晚些回复", ts(9, 9, 1))

        // Secondary has:
        // 1) its own compaction summary from Dec 2
        // 2) an old turn from Dec 3 (WAY before primary's compaction summary!)
        // 3) a newer turn from Dec 8 18:00 (after primary's compaction summary)
        val sOldSummary = assistantNode("被合并窗旧摘要", ts(2, 10, 0), compactionSummary = true)
        val sOldU = userNode("很久之前的提问", ts(3, 15, 0))
        val sOldA = assistantNode("很久之前的回答", ts(3, 15, 1))
        val sMidU = userNode("12月8日晚提问", ts(8, 18, 0))
        val sMidA = assistantNode("12月8日晚回答", ts(8, 18, 1))

        val primary = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "主窗",
            messageNodes = listOf(pSummary, pRecentU, pRecentA, pLateU, pLateA),
        )
        val secondary = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "旧窗",
            messageNodes = listOf(sOldSummary, sOldU, sOldA, sMidU, sMidA),
        )

        val plan = buildMergedConversationNodes(primary, secondary)
        val texts = plan.mergedNodes.map { it.currentMessage.toText() }

        assertEquals(
            listOf(
                "被合并窗旧摘要",
                "很久之前的提问",
                "很久之前的回答",
                "主窗压缩摘要（截至12月8日）",
                "主窗近期问题",
                "主窗近期回复",
                "12月8日晚提问",
                "12月8日晚回答",
                "主窗晚些问题",
                "主窗晚些回复",
            ),
            texts,
        )
        assertEquals(3, plan.insertedBeforePrimarySummaryCount)
        assertEquals(2, plan.insertedAfterPrimarySummaryCount)

        // Only primary's summary keeps isCompactionSummary() == true; secondary's marker is stripped
        val summaryIndices = plan.mergedNodes.mapIndexedNotNull { idx, node ->
            idx.takeIf { node.currentMessage.isCompactionSummary() }
        }
        assertEquals(listOf(3), summaryIndices)
        assertFalse(plan.mergedNodes[0].currentMessage.isCompactionSummary())
    }

    @Test
    fun repeatedMergeOnAlreadyMergedWindowPreservesFullChronology() {
        val assistantId = Uuid.random()
        val pSummary = assistantNode("主窗摘要", ts(8, 10, 0), compactionSummary = true)
        val pAfterU = userNode("主窗新问", ts(9, 10, 0))
        val pAfterA = assistantNode("主窗新答", ts(9, 10, 1))
        val primary = Conversation(Uuid.random(), assistantId, "主窗", listOf(pSummary, pAfterU, pAfterA))

        val bOldU = userNode("B-Dec5", ts(5, 8, 0))
        val bOldA = assistantNode("B-Dec5-A", ts(5, 8, 1))
        val windowB = Conversation(Uuid.random(), assistantId, "窗B", listOf(bOldU, bOldA))

        val firstPlan = buildMergedConversationNodes(primary, windowB)
        val primaryAfterFirst = primary.copy(messageNodes = firstPlan.mergedNodes, compactionEpoch = 1)

        val cOlderU = userNode("C-Dec1", ts(1, 8, 0))
        val cOlderA = assistantNode("C-Dec1-A", ts(1, 8, 1))
        val cNewerU = userNode("C-Dec10", ts(10, 8, 0))
        val cNewerA = assistantNode("C-Dec10-A", ts(10, 8, 1))
        val windowC = Conversation(Uuid.random(), assistantId, "窗C", listOf(cOlderU, cOlderA, cNewerU, cNewerA))

        val secondPlan = buildMergedConversationNodes(primaryAfterFirst, windowC)
        assertEquals(
            listOf("C-Dec1", "C-Dec1-A", "B-Dec5", "B-Dec5-A", "主窗摘要", "主窗新问", "主窗新答", "C-Dec10", "C-Dec10-A"),
            secondPlan.mergedNodes.map { it.currentMessage.toText() },
        )
    }

    @Test
    fun primaryBackupCopiesOnlyChatHistoryAndDropsPerWindowSettings() {
        val assistantId = Uuid.random()
        val folderId = Uuid.random()
        val modeId = Uuid.random()
        val loreId = Uuid.random()
        val primary = Conversation(
            id = Uuid.random(),
            assistantId = assistantId,
            title = "沈止戈♥",
            messageNodes = listOf(userNode("你好", ts(9, 12, 0))),
            isPinned = true,
            customSystemPrompt = "主窗专属提示词",
            orbisPrompt = OrbisConversationPrompt(text = "主窗上下文规则"),
            modeInjectionIds = setOf(modeId),
            lorebookIds = setOf(loreId),
            workspaceCwd = "/work/custom",
            folderId = folderId,
            compactionEpoch = 7,
        )

        val backup = createMergePrimaryBackup(primary, Instant.parse("2026-12-09T20:10:00Z"))
        assertNotEquals(primary.id, backup.id)
        assertEquals(primary.assistantId, backup.assistantId)
        assertEquals("沈止戈♥ · 合并前备份", backup.title)
        assertEquals(1, backup.messageNodes.size)
        assertEquals("你好", backup.messageNodes[0].currentMessage.toText())
        assertNotEquals(primary.messageNodes[0].id, backup.messageNodes[0].id)

        // All special per-window settings must remain ONLY on primary, never copied to backup
        assertFalse(backup.isPinned)
        assertNull(backup.customSystemPrompt)
        assertEquals(OrbisConversationPrompt(), backup.orbisPrompt)
        assertTrue(backup.modeInjectionIds.isEmpty())
        assertTrue(backup.lorebookIds.isEmpty())
        assertNull(backup.workspaceCwd)
        assertNull(backup.folderId)
        assertEquals(0L, backup.compactionEpoch)
    }

    @Test
    fun rollbackStoreAllowsUndoBeforeNewDialogueAndAutoInvalidatesAfterAnyNewMessage() {
        var backingText: String? = null
        val store = OrbisConversationMergeStore(read = { backingText }, write = { backingText = it })

        val assistantId = Uuid.random()
        val primaryId = Uuid.random()
        val secondaryId = Uuid.random()
        val preNodes = listOf(userNode("原始消息", ts(9, 10, 0)))
        val mergedNodes = preNodes + listOf(userNode("并入消息", ts(9, 10, 5)))
        val mergedConv = Conversation(
            id = primaryId,
            assistantId = assistantId,
            title = "主窗",
            messageNodes = mergedNodes,
            compactionEpoch = 3L,
        )

        val summary = ConversationMergeRollbackSummary(
            primaryConversationId = primaryId.toString(),
            secondaryConversationId = secondaryId.toString(),
            assistantId = assistantId.toString(),
            primaryTitleAtMerge = "主窗",
            secondaryTitleAtMerge = "副窗",
            mergedAtEpochMillis = 1796846000000L,
            addedNodeCount = 1,
            primaryEpochAfterMerge = 3L,
            postMergeNodeIds = mergedNodes.map { it.id.toString() },
            postMergeFingerprint = compactionNodeFingerprint(mergedNodes),
            stoppedSentinelRuleIds = listOf("rule-1"),
        )
        store.put(
            ConversationMergeRollbackRecord(
                summary = summary,
                preMergePrimaryNodes = preNodes,
                preMergePrimaryUpdateAtEpochMillis = 1796845000000L,
            )
        )

        // Reload from persisted JSON to verify full roundtrip
        val reloaded = OrbisConversationMergeStore(read = { backingText }, write = { backingText = it })
        val eligible = reloaded.getEligibleOrPrune(mergedConv)
        assertNotNull(eligible)
        assertEquals(1, eligible!!.preMergePrimaryNodes.size)
        assertEquals("原始消息", eligible.preMergePrimaryNodes[0].currentMessage.toText())

        // Once ANY new dialogue is injected, rollback must immediately become ineligible and prune
        val afterNewDialogue = mergedConv.copy(
            messageNodes = mergedNodes + listOf(userNode("合并后的新发言", ts(9, 10, 10)))
        )
        assertFalse(OrbisConversationMergeStore.isEligibleForRollback(afterNewDialogue, summary))
        assertNull(reloaded.getEligibleOrPrune(afterNewDialogue))
        assertNull(reloaded.get(primaryId))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsCrossAssistantMerge() {
        val c1 = Conversation(Uuid.random(), Uuid.random(), "A", listOf(userNode("hi", ts(9, 10, 0))))
        val c2 = Conversation(Uuid.random(), Uuid.random(), "B", listOf(userNode("yo", ts(9, 10, 1))))
        buildMergedConversationNodes(c1, c2)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsEmptySecondaryMerge() {
        val aid = Uuid.random()
        val c1 = Conversation(Uuid.random(), aid, "A", listOf(userNode("hi", ts(9, 10, 0))))
        val c2 = Conversation(Uuid.random(), aid, "B", emptyList())
        buildMergedConversationNodes(c1, c2)
    }
}
