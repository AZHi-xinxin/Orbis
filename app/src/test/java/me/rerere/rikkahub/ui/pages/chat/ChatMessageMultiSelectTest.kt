package me.rerere.rikkahub.ui.pages.chat

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.providers.openai.withManualReasoningScrubExcluded
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatMessageMultiSelectTest {

    private fun node(
        role: MessageRole = MessageRole.ASSISTANT,
        text: String = "正文",
        reasoning: String? = null,
        finished: Boolean = true,
        favorite: Boolean = false,
        scrubExcluded: Boolean = false,
        signedReasoning: Boolean = false,
    ): MessageNode {
        val parts = buildList<UIMessagePart> {
            if (reasoning != null) {
                add(
                    UIMessagePart.Reasoning(
                        reasoning = reasoning,
                        metadata = if (signedReasoning) buildJsonObject { put("thoughtSignature", "sig-abc") } else null,
                    )
                )
            }
            if (text.isNotEmpty()) {
                add(UIMessagePart.Text(text))
            }
        }
        var msg = UIMessage(
            role = role,
            parts = parts,
            finishedAt = if (finished) LocalDateTime(2026, 12, 18, 12, 0, 0) else null,
        )
        if (scrubExcluded) {
            msg = msg.withManualReasoningScrubExcluded(true)
        }
        return MessageNode(messages = listOf(msg), selectIndex = 0, isFavorite = favorite)
    }

    @Test
    fun `toggle updates anchor and selectRangeTo selects full contiguous span in both directions`() {
        val ids = List(8) { Uuid.random() }
        var state = ChatMessageSelectionState().enter(ids[6])
        assertTrue(state.active)
        assertEquals(setOf(ids[6]), state.selectedNodeIds)
        assertEquals(ids[6], state.anchorNodeId)

        // Select upward from index 6 to index 2
        state = state.selectRangeTo(ids, ids[2])
        assertEquals(setOf(ids[2], ids[3], ids[4], ids[5], ids[6]), state.selectedNodeIds)
        assertEquals(ids[2], state.anchorNodeId)

        // Toggle off index 2 -> anchor falls back cleanly
        state = state.toggle(ids[2])
        assertFalse(ids[2] in state.selectedNodeIds)
        assertNotNull(state.anchorNodeId)

        // Start fresh at index 1 and select downward to index 4
        var down = ChatMessageSelectionState().enter(ids[1])
        down = down.selectRangeTo(ids, ids[4])
        assertEquals(setOf(ids[1], ids[2], ids[3], ids[4]), down.selectedNodeIds)
        assertEquals(ids[4], down.anchorNodeId)
    }

    @Test
    fun `computeSelectHereCandidate handles off-screen up, off-screen down, on-screen anchor, and already-selected spans`() {
        val ids = List(10) { Uuid.random() }

        // 1. Anchor at bottom (8), user scrolled up so visible is [1, 2, 3] -> DOWN pill targeting 1 (+7 unselected: 1..7)
        val scrolledUp = ChatMessageSelectionState().enter(ids[8])
        val upCand = computeSelectHereCandidate(ids, ids.subList(1, 4), scrolledUp)
        assertNotNull(upCand)
        assertEquals(SelectHereDirection.DOWN, upCand!!.direction)
        assertEquals(ids[1], upCand.targetNodeId)
        assertEquals(7, upCand.additionalCount)

        // 2. Anchor at top (1), user scrolled down so visible is [6, 7, 8] -> UP pill targeting 8 (+7 unselected: 2..8)
        val scrolledDown = ChatMessageSelectionState().enter(ids[1])
        val downCand = computeSelectHereCandidate(ids, ids.subList(6, 9), scrolledDown)
        assertNotNull(downCand)
        assertEquals(SelectHereDirection.UP, downCand!!.direction)
        assertEquals(ids[8], downCand.targetNodeId)
        assertEquals(7, downCand.additionalCount)

        // 3. Anchor on screen at index 7, visible [5, 6, 7] (matches WeChat layout where bottom rows are checked)
        val onScreen = ChatMessageSelectionState().enterWithMultiple(listOf(ids[6], ids[7]), anchor = ids[7])
        val onScreenCand = computeSelectHereCandidate(ids, ids.subList(5, 8), onScreen)
        assertNotNull(onScreenCand)
        assertEquals(SelectHereDirection.DOWN, onScreenCand!!.direction)
        assertEquals(ids[5], onScreenCand.targetNodeId)
        assertEquals(1, onScreenCand.additionalCount)

        // 4. Once everything in range is selected, pill disappears cleanly
        val afterTap = onScreen.selectRangeTo(ids, ids[5])
        assertNull(computeSelectHereCandidate(ids, ids.subList(5, 8), afterTap))
    }

    @Test
    fun `summarizeSelectedMessages distinguishes optimizable, signed, scrub-excluded and favorites`() {
        val nUser = node(role = MessageRole.USER, text = "你好", favorite = true)
        val nPlainDs = node(role = MessageRole.ASSISTANT, text = "我在", reasoning = "自然想一下", favorite = true, scrubExcluded = true)
        val nSignedGemini = node(role = MessageRole.ASSISTANT, text = "签名回复", reasoning = "gemini thought", signedReasoning = true, favorite = true)
        val nUnfinished = node(role = MessageRole.ASSISTANT, text = "半截", reasoning = "还在想", finished = false, favorite = false)

        val allNodes = listOf(nUser, nPlainDs, nSignedGemini, nUnfinished)
        val summary = summarizeSelectedMessages(allNodes, setOf(nUser.id, nPlainDs.id, nSignedGemini.id))

        assertEquals(3, summary.selectedCount)
        // Both finished assistant messages with reasoning (including signed Gemini) are optimizable; signatures are safely backed up & stripped on edit
        assertEquals(listOf(nPlainDs.currentMessage.id, nSignedGemini.currentMessage.id), summary.optimizableMessageIds)
        // Scrub toggleable includes both finished assistant messages with reasoning
        assertEquals(listOf(nPlainDs.currentMessage.id, nSignedGemini.currentMessage.id), summary.scrubToggleableMessageIds)
        assertFalse(summary.allScrubExcluded)
        assertTrue(summary.allFavorited)
        assertTrue(summary.hasCopyableText)

        // When only scrubbed node is selected -> allScrubExcluded = true
        val onlyScrubbed = summarizeSelectedMessages(allNodes, setOf(nPlainDs.id))
        assertTrue(onlyScrubbed.allScrubExcluded)
    }

    @Test
    fun `formatSelectedMessagesForCopy produces clean single and multi-message transcripts`() {
        val n1 = node(role = MessageRole.USER, text = "今晚吃什么？")
        val n2 = node(role = MessageRole.ASSISTANT, text = "先喝碗热汤吧。", reasoning = "隐藏思考不应复制到正文")

        assertEquals("今晚吃什么？", formatSelectedMessagesForCopy(listOf(n1), "伙伴", "我"))
        val multi = formatSelectedMessagesForCopy(listOf(n1, n2), "伙伴", "小星")
        assertEquals("小星：\n今晚吃什么？\n\n伙伴：\n先喝碗热汤吧。", multi)
    }
}
