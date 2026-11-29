package me.rerere.rikkahub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.db.MessageNodeBudget
import me.rerere.rikkahub.data.db.MessageNodeCapacityException
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test

class GenerationHistoryAdmissionTest {
    private fun tool(input: String = "{}") = UIMessagePart.Tool(toolCallId = "fixture", toolName = "gallery_append", input = input)
    private fun message(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())

    @Test fun `full admission catches large nested tool output missed by cheap working check`() {
        val before = Conversation(assistantId = kotlin.uuid.Uuid.parse("00000000-0000-0000-0000-000000000001"), messageNodes = listOf(UIMessage.user("short human").toMessageNode()))
        val oversized = message(tool().copy(output = listOf(UIMessagePart.Text("中".repeat(280_000)))))
        requireBoundedWorkingMessage(oversized) // Deliberately cheap; it is NOT a storage gate.
        assertThrows(MessageNodeCapacityException::class.java) {
            admitGenerationConversation(before.updateCurrentMessages(before.currentMessages + oversized), 0)
        }
        assertEquals(1, before.messageNodes.size)
        assertEquals("short human", before.currentMessages.single().toText())
    }

    @Test fun `regeneration counts saved alternative even when request omitted the old reply`() {
        val before = Conversation(assistantId = kotlin.uuid.Uuid.parse("00000000-0000-0000-0000-000000000001"), messageNodes = listOf(UIMessage.user("request").toMessageNode(),
            UIMessage.assistant("a".repeat(400 * 1024)).toMessageNode()))
        val replacement = UIMessage.assistant("b".repeat(330 * 1024))
        val candidate = before.updateCurrentMessages(listOf(before.currentMessages.first(), replacement))
        assertEquals(2, candidate.messageNodes.last().messages.size)
        assertThrows(MessageNodeCapacityException::class.java) { admitGenerationConversation(candidate, 0) }
        assertEquals(1, before.messageNodes.last().messages.size)
    }

    @Test fun `turn aggregate is bounded while unchanged prefix and suffix stay outside its budget`() {
        val safeNode = UIMessage.assistant("x".repeat(500 * 1024)).toMessageNode()
        val candidate = Conversation(assistantId = kotlin.uuid.Uuid.parse("00000000-0000-0000-0000-000000000001"), messageNodes = List(13) { safeNode.copy(id = kotlin.uuid.Uuid.random()) })
        val failure = assertThrows(MessageNodeCapacityException::class.java) { admitGenerationConversation(candidate, 0) }
        assertEquals("generation_tail_capacity", failure.code)
        assertFalse(admitGenerationConversation(candidate, 11, 1))
        assertFalse(admitGenerationConversation(candidate, 13))
    }

    @Test fun `rejected output never contaminates the next short input projection`() {
        val before = Conversation(assistantId = kotlin.uuid.Uuid.parse("00000000-0000-0000-0000-000000000001"), messageNodes = listOf(UIMessage.user("request").toMessageNode(),
            message(tool().copy(output = listOf(UIMessagePart.Text("saved receipt")))).toMessageNode()))
        var visible = before
        val excessive = before.currentMessages.last().copy(parts = listOf(tool().copy(
            output = listOf(UIMessagePart.Text("x".repeat(800 * 1024))))))
        assertThrows(MessageNodeCapacityException::class.java) {
            val candidate = visible.updateCurrentMessages(visible.currentMessages.dropLast(1) + excessive)
            admitGenerationConversation(candidate, 1)
            visible = candidate
        }
        assertSame(before, visible)
        val next = visible.copy(messageNodes = visible.messageNodes + UIMessage.user("continue").toMessageNode())
        assertFalse(admitGenerationConversation(next, next.messageNodes.lastIndex))
        next.messageNodes.forEach { MessageNodeBudget.encodeNode(it.messages) }
        assertEquals("saved receipt", (next.currentMessages[1].getTools().single().output.single() as UIMessagePart.Text).text)
    }

    @Test fun `oversized single stream argument is refused before merging history`() {
        val huge = "x".repeat(MessageNodeBudget.MAX_GENERATION_NODE_BYTES + 1)
        for (chunk in listOf(StreamChunk.ToolCallDelta("tool", inputDelta = huge),
            StreamChunk.TextDelta("text", huge), StreamChunk.ReasoningDelta("reason", huge),
            StreamChunk.ServerToolInputDelta("server", huge))) {
            assertThrows(MessageNodeCapacityException::class.java) { requireBoundedGenerationChunk(chunk) }
        }
    }

    @Test fun `multiple argument chunks and mixed text share one working message bound`() {
        val chunk = "x".repeat(32 * 1024)
        requireBoundedGenerationChunk(StreamChunk.ToolCallDelta("tool", inputDelta = chunk))
        requireBoundedWorkingMessage(message(tool(chunk)))
        assertThrows(MessageNodeCapacityException::class.java) {
            requireBoundedWorkingMessage(message(*List(23) { tool(chunk).copy(toolCallId = "$it") }.toTypedArray()))
        }
        assertThrows(MessageNodeCapacityException::class.java) {
            requireBoundedWorkingMessage(message(UIMessagePart.Text(chunk.repeat(12)), UIMessagePart.Reasoning(chunk.repeat(11))))
        }
    }

    @Test fun `soft pause only after completed tools never pending approval or unknown outcome`() {
        assertFalse(canStopAtHistoryBudget(true, listOf(UIMessage.user("human"))))
        assertFalse(canStopAtHistoryBudget(true, listOf(message(tool()))))
        assertFalse(canStopAtHistoryBudget(true, listOf(message(tool().copy(approvalState = ToolApprovalState.Pending)))))
        val completed = message(tool().copy(output = listOf(UIMessagePart.Text("durable result"))))
        assertFalse(canStopAtHistoryBudget(false, listOf(completed)))
        assertTrue(canStopAtHistoryBudget(true, listOf(completed)))
        assertTrue(canStopAtHistoryBudget(true, listOf(UIMessage.assistant("finished text"))))
        assertFalse(canStopAtHistoryBudget(true, emptyList()))
    }
}
