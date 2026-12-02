package me.rerere.rikkahub.data.orbis.external

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.orbis.OrbisInboxEvent
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ExternalAssistantReplyBoundaryTest {
    private val event = OrbisInboxEvent(id = Uuid.random().toString(), eventId = "input-id",
        source = externalChatSource("window", "http", "sensor"), text = "external input", wake = true,
        assistantId = "owner", conversationId = "window", receivedAt = 1000, state = "replied",
        externalChat = ExternalChatDelivery("input-id", "synthetic-fingerprint", "http",
            listOf(UIMessagePart.Text("external input"))))
    private val input = UIMessage(id = Uuid.parse(event.id), role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(event.text)),
        orbisEvent = OrbisEventMetadata(event.id, event.source, event.eventId, event.receivedAt))
    private fun appended() = UIMessage.assistant("EXTERNAL ALREADY GENERATED").copy(
        orbisExternalAssistant = ExternalAssistantMetadata("vps", "append-id", 2000))

    @Test fun appendedAssistantTerminatesEarlierReceiptInsteadOfOnlyBeingFilteredOut() {
        val own = UIMessage.assistant("OWN REPLY")
        val result = externalChatResult(event, listOf(input, own, appended(),
            UIMessage.assistant("LATER UNRELATED REPLY")))
        assertEquals(listOf(own.id.toString()), result.replies.map { it.id })
        assertEquals("OWN REPLY", result.text)
    }

    @Test fun recalledOrEmptyExternalAppendStillDefinesAnIndependentBoundary() {
        listOf(appended().copy(orbisRecalled = true), appended().copy(parts = emptyList())).forEach { boundary ->
            val result = externalChatResult(event, listOf(input, boundary, UIMessage.assistant("LATER")))
            assertTrue(result.replies.isEmpty())
            assertEquals("", result.text)
        }
    }

    @Test fun ordinaryMultiPartReplyAndNextHumanOrExternalInputRetainExistingBehavior() {
        val first = UIMessage.assistant("ONE")
        val second = UIMessage.assistant("TWO")
        listOf(UIMessage.user("human"), input.copy(id = Uuid.random())).forEach { nextInput ->
            val result = externalChatResult(event, listOf(appended(), input, first, second, nextInput,
                UIMessage.assistant("UNRELATED")))
            assertEquals("ONE\nTWO", result.text)
            assertEquals(listOf(first.id.toString(), second.id.toString()), result.replies.map { it.id })
        }
    }
}
