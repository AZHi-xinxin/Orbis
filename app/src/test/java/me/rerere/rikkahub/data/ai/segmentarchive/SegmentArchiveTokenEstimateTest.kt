package me.rerere.rikkahub.data.ai.segmentarchive

import me.rerere.ai.ui.UIMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentArchiveTokenEstimateTest {

    @Test
    fun estimatesSavingsForActiveAndColdArchives() {
        val sourceMessages = listOf(
            UIMessage.user("这是一段比较长的原始对话内容，用来验证局部归档前后预计节省的 Token 数量估算。".repeat(8)),
            UIMessage.assistant("这是助手的完整回复，包含较多的细节描述和展开说明，用来模拟真实的上下文占用。".repeat(8)),
        )
        val sourceJson = segmentArchiveJson.encodeToString(sourceMessages)
        val active = SegmentArchiveRecord(
            id = "seg-1",
            requestId = "req-1",
            assistantId = "a1",
            conversationId = "c1",
            title = "测试归档",
            summary = "一句话简短摘要。",
            sourceMessageIds = sourceMessages.map { it.id.toString() },
            sourceMessageDigests = emptyMap(),
            sourceDigest = "d1",
            sourceMessagesJson = sourceJson,
            approximateCharacters = 1200L,
            toolCallCount = 0,
            createdAtMs = 1_000L,
            coldArchived = false,
        )
        val activeEst = active.estimateTokenSavings()
        assertTrue(activeEst.sourceTokens > activeEst.replacementTokens)
        assertEquals(activeEst.sourceTokens - activeEst.replacementTokens, activeEst.savedTokens)

        val cold = active.copy(coldArchived = true)
        val coldEst = cold.estimateTokenSavings()
        assertEquals(0L, coldEst.replacementTokens)
        assertEquals(coldEst.sourceTokens, coldEst.savedTokens)
        assertTrue(coldEst.savedTokens > activeEst.savedTokens)
    }

    @Test
    fun clampsNonNegativeWhenSummaryExceedsSource() {
        val tiny = SegmentArchiveRecord(
            id = "seg-2",
            requestId = "req-2",
            assistantId = "a1",
            conversationId = "c1",
            title = "短原文",
            summary = "比原文更长的摘要内容".repeat(20),
            sourceMessageIds = listOf("m1"),
            sourceMessageDigests = emptyMap(),
            sourceDigest = "d2",
            sourceMessagesJson = "",
            approximateCharacters = 10L,
            toolCallCount = 0,
            createdAtMs = 1_000L,
        )
        val est = tiny.estimateTokenSavings()
        assertEquals(0L, est.savedTokens)
    }
}
