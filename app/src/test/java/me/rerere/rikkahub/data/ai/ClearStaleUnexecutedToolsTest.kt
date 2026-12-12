package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ClearStaleUnexecutedToolsTest {
    @Test fun `clears buried historical unexecuted tools across all nodes without deleting messages`() {
        val pendingTool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "orbis_schedule",
            input = "{}",
            output = emptyList(),
            approvalState = ToolApprovalState.Pending,
        )
        val interruptedTool = UIMessagePart.Tool(
            toolCallId = "call-2",
            toolName = "afdian_ping",
            input = "{}",
            output = emptyList(),
            approvalState = ToolApprovalState.Auto,
        )
        val doneTool = UIMessagePart.Tool(
            toolCallId = "call-3",
            toolName = "orbis_stickers",
            input = "{}",
            output = listOf(UIMessagePart.Text("{\"ok\":true}")),
            approvalState = ToolApprovalState.Auto,
        )
        val oldAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Text("旧回复"), pendingTool, doneTool),
        )
        val newerUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("后来又发了好多条消息")),
        )
        val newerAssistant = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(interruptedTool, UIMessagePart.Text("卡住的回复")),
        )
        val latestUser = UIMessage(
            role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("最新一条消息")),
        )
        val convo = Conversation(
            id = Uuid.random(),
            assistantId = Uuid.random(),
            title = "老窗口",
            messageNodes = listOf(
                MessageNode(messages = listOf(oldAssistant)),
                MessageNode(messages = listOf(newerUser)),
                MessageNode(messages = listOf(newerAssistant)),
                MessageNode(messages = listOf(latestUser)),
            ),
        )

        val (cleaned, clearedCount) = convo.clearStaleUnexecutedTools()
        assertEquals(2, clearedCount)
        assertEquals(4, cleaned.messageNodes.size)
        assertTrue(cleaned.currentMessages.none { msg -> msg.getTools().any { !it.isExecuted } })
        // Original texts and already-executed tool output stay untouched
        assertEquals("旧回复", cleaned.currentMessages[0].parts.filterIsInstance<UIMessagePart.Text>().first().text)
        val keptDoneTool = cleaned.currentMessages[0].getTools().first { it.toolCallId == "call-3" }
        assertEquals(doneTool.output, keptDoneTool.output)
        // Running a second time is a clean no-op
        val (second, secondCount) = cleaned.clearStaleUnexecutedTools()
        assertEquals(0, secondCount)
        assertSame(cleaned, second)
    }
}
