package me.rerere.rikkahub.ui.hooks

import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ChatInputStateMultiTextTest {

    @Test
    fun contiguousAssistantTextPartsMergeIntoSingleEditableBlockPreservingLeadingTool() {
        val tool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "mcp__ST__remember_memory",
            input = "{}",
            output = listOf(UIMessagePart.Text("ok")),
        )
        val state = ChatInputState()
        state.editingMessage = Uuid.random()
        state.setContents(
            listOf(
                tool,
                UIMessagePart.Text("第一遍正文（多两天）"),
                UIMessagePart.Text("第二遍正文"),
            )
        )

        assertEquals(1, state.editingTextSegmentCount)
        assertEquals("第一遍正文（多两天）\n\n第二遍正文", state.textContent.text.toString())

        state.setMessageText("只保留一遍正文")
        val saved = state.getContents()
        assertEquals(2, saved.size)
        assertEquals(tool, saved[0])
        assertEquals("只保留一遍正文", (saved[1] as UIMessagePart.Text).text)
    }

    @Test
    fun toolSeparatedTextRunsAllowSwitchingEditingAndClearingEarlierSegment() {
        val tool = UIMessagePart.Tool(
            toolCallId = "call-2",
            toolName = "mcp__ST__remember_memory",
            input = "{}",
            output = listOf(UIMessagePart.Text("ok")),
        )
        val state = ChatInputState()
        state.editingMessage = Uuid.random()
        state.setContents(
            listOf(
                UIMessagePart.Text("工具前第一段"),
                tool,
                UIMessagePart.Text("工具后第二段A"),
                UIMessagePart.Text("工具后第二段B"),
            )
        )

        assertEquals(2, state.editingTextSegmentCount)
        assertEquals(1, state.activeEditingTextSegmentIndex)
        assertEquals("工具后第二段A\n\n工具后第二段B", state.textContent.text.toString())

        // Trim duplicate from segment 2, switch to segment 1, and clear segment 1 completely.
        state.setMessageText("工具后只留一段")
        state.selectEditingTextSegment(0)
        assertEquals(0, state.activeEditingTextSegmentIndex)
        assertEquals("工具前第一段", state.textContent.text.toString())
        state.setMessageText("")
        assertTrue(state.isEditingTextSegmentBlank(0))
        assertFalse("Other non-blank segment keeps input saveable", state.isEmpty())

        val saved = state.getContents()
        assertEquals(2, saved.size)
        assertEquals(tool, saved[0])
        assertEquals("工具后只留一段", (saved[1] as UIMessagePart.Text).text)
    }
}
