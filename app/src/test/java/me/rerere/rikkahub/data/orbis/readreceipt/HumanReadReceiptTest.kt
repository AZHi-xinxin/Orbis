package me.rerere.rikkahub.data.orbis.readreceipt

import kotlinx.serialization.encodeToString
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkahub.data.model.OrbisConversationPrompt
import me.rerere.rikkahub.data.model.appendOrbisConversationPrompt
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class HumanReadReceiptTest {
    private val reply = UIMessage.assistant("今晚还想一起玩什么？")
    private val source = listOf(UIMessage.user("你好"), reply, UIMessage.user("稍后聊"))
    private val receipt = humanReadReceipt(reply, 10)!!
    private val receipts = mapOf(receipt.messageId to receipt)

    @Test fun disabledAndOldSettingsNeverOptIn() {
        assertFalse(JsonInstant.decodeFromString<OrbisConversationPrompt>("{}").humanReadReceipts)
        assertSame(source, projectHumanReadReceipts(source, receipts, false))
        assertSame(source, projectHumanReadReceipts(source, emptyMap(), true))
        assertEquals("system", appendOrbisConversationPrompt("system", OrbisConversationPrompt(humanReadReceipts = true)))
    }

    @Test fun projectionAcknowledgesExactAssistantReplyWithoutChangingHistory() {
        val before = JsonInstant.encodeToString(source)
        val projected = projectHumanReadReceipts(source, receipts, true)
        assertEquals(before, JsonInstant.encodeToString(source))
        assertSame(source.first(), projected.first()); assertSame(source.last(), projected.last())
        assertEquals(reply.id, projected[1].id)
        assertTrue(projected[1].toText().contains(HUMAN_READ_MARKER))
        assertEquals(source.map { it.id }, projected.map { it.id })
        // Projecting a request twice must not append duplicate acknowledgements.
        assertEquals(projected, projectHumanReadReceipts(projected, receipts, true))
    }

    @Test fun editsAndRegeneratedBranchesCannotInheritAnOldReceipt() {
        for (changed in listOf(reply.copy(id = Uuid.random()), reply.copy(parts = listOf(UIMessagePart.Text("改过的回复"))),
            reply.copy(orbisRecalled = true))) {
            assertEquals(listOf(changed), projectHumanReadReceipts(listOf(changed), receipts, true))
        }
    }

    @Test fun toolsRemainIntactAndOnlyPublicAssistantRepliesCanBeMarked() {
        val tool = UIMessagePart.Tool("id", "example", "{}", listOf(UIMessagePart.Text("private payload")), approvalState = ToolApprovalState.Auto)
        val withTool = reply.copy(parts = listOf(tool, reply.parts.single()))
        val record = humanReadReceipt(withTool, 1)!!
        assertEquals(listOf(tool), projectHumanReadReceipts(listOf(withTool), mapOf(record.messageId to record), true).single().getTools())
        for (ineligible in listOf(UIMessage.user("human"), UIMessage.system("system"), reply.copy(isSynthetic = true),
            reply.copy(parts = listOf(tool)), reply.copy(orbisVoiceCallId = "call", orbisVoiceCallKind = "turn"),
            reply.copy(parts = listOf(UIMessagePart.Reasoning("hidden thinking"))))) {
            assertNull(humanReadReceipt(ineligible, 1))
        }
        assertFalse(JsonInstant.encodeToString(record).contains("private payload"))
    }

    @Test fun selectingHistoryNeverResurrectsExcludedReceiptedMessages() {
        val selected = listOf(source.last())
        assertEquals(selected, projectHumanReadReceipts(selected, receipts, true))
    }
}
