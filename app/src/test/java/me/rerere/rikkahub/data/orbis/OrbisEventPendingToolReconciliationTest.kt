package me.rerere.rikkahub.data.orbis

import kotlin.uuid.Uuid
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisEventPendingToolReconciliationTest {
    private val convId = "864cd0c6-36c6-3591-be73-19e517c2992a"
    private val otherConvId = "11111111-1111-4111-8111-111111111111"
    private val assistantId = "3d47790c-c415-4b90-9388-751128adb0a0"
    private val workshopSource = "image_workshop.208a3d9b-36c2-4b18-a4f1-4e01efc41100"
    private val finishedAt = LocalDateTime(2026, 11, 3, 0, 52, 0)

    private fun newInbox(): OrbisEventInbox {
        var backing: String? = null
        return OrbisEventInbox(read = { backing }, write = { backing = it })
    }

    private fun acceptPendingToolEvent(
        inbox: OrbisEventInbox,
        conversationId: String = convId,
        source: String = workshopSource,
        eventId: String = "result-208a3d9b-36c2-4b18-a4f1-4e01efc41100",
        receivedAt: Long = 1793638275636L,
    ): OrbisInboxEvent {
        val binding = OrbisEventBinding(assistantId, conversationId, enabled = true)
        inbox.bind(setOf(source), binding)
        val (accepted, _) = inbox.accept(
            OrbisIncomingEvent(event_id = eventId, source = source, text = "workshop result", wake = true),
            expected = binding,
            now = receivedAt,
            independentDelivery = true,
        )
        inbox.mark(accepted.id, "pending_tool", now = receivedAt + 36_932L)
        return checkNotNull(inbox.get(accepted.id))
    }

    private fun pendingToolPart(callId: String = "call-1") = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = "workspace_shell",
        input = """{"cmd":"echo hi"}""",
        output = emptyList(),
        approvalState = ToolApprovalState.Pending,
    )

    private fun executedToolPart(callId: String = "call-1") = UIMessagePart.Tool(
        toolCallId = callId,
        toolName = "workspace_shell",
        input = """{"cmd":"echo hi"}""",
        output = listOf(UIMessagePart.Text("ok")),
        approvalState = ToolApprovalState.Approved,
    )

    @Test
    fun owningOrbisEventRecordIdFindsTurnOwnerEvenAfterLaterUserMessages() {
        val evId = Uuid.random().toString()
        val toolMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(pendingToolPart()),
        )
        val messages = listOf(
            UIMessage.user("earlier human"),
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("workshop done")),
                orbisEvent = OrbisEventMetadata(evId, workshopSource, "result-1", 1000L),
            ),
            toolMsg,
            UIMessage.user("later human message"),
            UIMessage.assistant("later reply"),
        )
        assertEquals(evId, owningOrbisEventRecordId(messages, toolMsg.id))
        assertNull(owningOrbisEventRecordId(messages, messages.last().id))
        assertNull(owningOrbisEventRecordId(messages, Uuid.random()))
    }

    @Test
    fun genuineLivePendingToolIsPreservedAndActiveGenerationIsSkipped() {
        val inbox = newInbox()
        val ev = acceptPendingToolEvent(inbox)
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("workshop done")),
                orbisEvent = OrbisEventMetadata(ev.id, workshopSource, ev.eventId, ev.receivedAt),
            ),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(pendingToolPart())),
        )

        assertTrue(reconcileStalePendingToolInboxEvents(inbox, convId, messages, hasActiveJob = false).isEmpty())
        assertEquals("pending_tool", inbox.get(ev.id)?.state)

        // Even if the turn were gone, never reconcile while a generation job is active.
        assertTrue(reconcileStalePendingToolInboxEvents(inbox, convId, emptyList(), hasActiveJob = true).isEmpty())
        assertEquals("pending_tool", inbox.get(ev.id)?.state)
    }

    @Test
    fun completedContinuationApprovalConvergesStuckPendingToolToReplied() {
        val inbox = newInbox()
        val ev = acceptPendingToolEvent(inbox)
        val listenerEvents = mutableListOf<OrbisInboxEvent>()
        inbox.addStatusListener { listenerEvents.add(it) }

        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("workshop done")),
                orbisEvent = OrbisEventMetadata(ev.id, workshopSource, ev.eventId, ev.receivedAt),
            ),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(executedToolPart(), UIMessagePart.Text("图片已经整理好了")),
                finishedAt = finishedAt,
            ),
        )

        val settled = reconcileStalePendingToolInboxEvents(inbox, convId, messages, hasActiveJob = false, nowMs = 1798893700000L)
        assertEquals(1, settled.size)
        assertEquals("replied", inbox.get(ev.id)?.state)
        assertNull(inbox.get(ev.id)?.error)
        assertEquals(listOf("replied"), listenerEvents.map { it.state })
    }

    @Test
    fun orphanedOrCompactedZombiePendingToolConvergesToUnknownWithoutTouchingOtherConversationsOrStates() {
        val inbox = newInbox()
        val zombie = acceptPendingToolEvent(inbox, conversationId = convId)
        val otherConvPending = acceptPendingToolEvent(
            inbox,
            conversationId = otherConvId,
            source = "image_workshop.99999999-9999-4999-8999-999999999999",
            eventId = "result-other",
        )
        val sentinelBinding = OrbisEventBinding(assistantId, convId, enabled = true)
        inbox.bind(setOf("rikka_sentinel"), sentinelBinding)
        val (activeGenerating, _) = inbox.accept(
            OrbisIncomingEvent(event_id = "techhub.live", source = "rikka_sentinel", text = "ping", wake = true),
            expected = sentinelBinding,
            now = 1798893600000L,
            independentDelivery = true,
        )
        inbox.mark(activeGenerating.id, "generating", now = 1798893601000L)

        // Target conversation has moved on (turn compacted/cleared, zero pending tools).
        val currentMessages = listOf(
            UIMessage.user("最近聊天"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("收到")), finishedAt = finishedAt),
        )

        val settled = reconcileStalePendingToolInboxEvents(
            inbox = inbox,
            conversationId = convId,
            messages = currentMessages,
            hasActiveJob = false,
            reason = "stale_pending_tool_reconciled",
            nowMs = 1798893700000L,
        )

        assertEquals(listOf(zombie.id), settled.map { it.id })
        assertEquals("unknown", inbox.get(zombie.id)?.state)
        assertEquals("stale_pending_tool_reconciled", inbox.get(zombie.id)?.error)
        assertEquals("pending_tool", inbox.get(otherConvPending.id)?.state)
        assertEquals("generating", inbox.get(activeGenerating.id)?.state)
    }

    @Test
    fun clearedOrInterruptedPendingToolTurnsConvergeWithSpecifiedReason() {
        val inbox = newInbox()
        val ev = acceptPendingToolEvent(inbox)
        // Tool was marked interrupted/failed with no finished assistant reply.
        val interruptedTool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "workspace_shell",
            input = """{"cmd":"echo hi"}""",
            output = listOf(UIMessagePart.Text("interrupted")),
            approvalState = ToolApprovalState.Denied("interrupted"),
        )
        val messages = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("workshop done")),
                orbisEvent = OrbisEventMetadata(ev.id, workshopSource, ev.eventId, ev.receivedAt),
            ),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(interruptedTool)),
        )

        val settled = reconcileStalePendingToolInboxEvents(
            inbox = inbox,
            conversationId = convId,
            messages = messages,
            hasActiveJob = false,
            reason = "stale_pending_tool_cleared",
            nowMs = 1798893700000L,
        )
        assertEquals(1, settled.size)
        assertEquals("unknown", inbox.get(ev.id)?.state)
        assertEquals("stale_pending_tool_cleared", inbox.get(ev.id)?.error)
    }
}
