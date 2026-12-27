package me.rerere.rikkahub.ui.components.message

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.compactionDisplayRows
import me.rerere.rikkahub.data.ai.compaction.prepareCompaction
import org.junit.Assert.*
import org.junit.Test

class CompactionReasoningLabelTest {
    private val source = List(300) { UIMessage.user("source $it") }

    @Test fun plainSummaryAndLastResponseHaveLocalEmptyThoughtOnlyInPairedMode() {
        val response = UIMessage.assistant("正文内容")
        for (keep in listOf(250, 300)) {
            for (useLast in listOf(false, true)) {
                val args = buildJsonObject {
                    if (useLast) put("use_last_message", true) else put("summary", "正文内容")
                    put("keep_recent", keep)
                }
                val plain = prepareCompaction(args, source, response, pairedSummaryEnabled = false)
                assertNull(plain.summary.compactionDisplayRows())
                val paired = prepareCompaction(args, source, response, pairedSummaryEnabled = true)
                assertEquals(keep, paired.keepRecent)
                val row = paired.summary.compactionDisplayRows()!!.single()
                val thought = row.first() as UIMessagePart.Reasoning
                assertTrue(thought.reasoning.isEmpty())
                assertEquals("上下文整理摘要", thought.blankReasoningLabel())
                assertEquals("正文内容", (row.last() as UIMessagePart.Text).text)
            }
        }
    }

    @Test fun blankSegmentIsDistinctFromProviderReasoningAndKeepsOtherRows() {
        val args = Json.parseToJsonElement(
            """{"segments":[{"thought":" ","summary":"第一段"},{"thought":"有想法","summary":"第二段"}],"keep_recent":7}"""
        )
        val summary = prepareCompaction(args, source, null, pairedSummaryEnabled = true).summary
        val rows = summary.compactionDisplayRows()!!
        assertEquals(2, rows.size)
        assertEquals("上下文整理摘要", (rows[0][0] as UIMessagePart.Reasoning).blankReasoningLabel())
        assertEquals("有想法", (rows[1][0] as UIMessagePart.Reasoning).reasoning)
        assertEquals(summary.parts, rows.flatten())
        assertEquals("服务未返回思考文本", UIMessagePart.Reasoning(" ").blankReasoningLabel())
    }
}
