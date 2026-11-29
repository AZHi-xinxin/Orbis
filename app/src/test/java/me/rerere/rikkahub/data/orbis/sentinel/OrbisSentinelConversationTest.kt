package me.rerere.rikkahub.data.orbis.sentinel

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ConsultationConversationBinding
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisSentinelConversationTest {
    private val assistant = Uuid.parse("11111111-1111-4111-8111-111111111111")
    private val conversation = Conversation(
        id = Uuid.parse("22222222-2222-4222-8222-222222222222"),
        assistantId = assistant, messageNodes = emptyList(),
    )
    private fun rule(type: OrbisSentinelType) = OrbisSentinelRule(
        assistantId = assistant.toString(), conversationId = conversation.id.toString(), type = type,
    )

    @Test fun `clock and device polling survives an unreadable huge history`() = runBlocking {
        val independent = OrbisSentinelType.entries - setOf(OrbisSentinelType.CHAT_IDLE, OrbisSentinelType.AGREEMENT)
        for (type in independent) {
            val target = readSentinelConversation(rule(type),
                { id, owner -> assertEquals(conversation.id, id); assertEquals(assistant, owner); conversation },
                { throw IOException("history too large or currently unavailable") })
            assertEquals(conversation, target)
        }
        val clock = rule(OrbisSentinelType.ONCE).copy(dueAtMs = 2_000, createdAtMs = 1_000,
            updatedAtMs = 1_000, scheduleSinceMs = 1_000)
        assertEquals(OrbisSentinelCondition.DUE, sentinelCondition(clock, OrbisSentinelObservation(2_001)))
    }

    @Test fun `sixty nine rules deserialize long chat only for activity conditions`() = runBlocking {
        val full = conversation.copy(messageNodes = listOf(UIMessage(role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("synthetic game history ".repeat(100_000)))).toMessageNode()))
        val encoded = JsonInstant.encodeToString(full)
        var historyReads = 0
        var summaryReads = 0
        val types = List(67) { OrbisSentinelType.ONCE } + listOf(OrbisSentinelType.CHAT_IDLE, OrbisSentinelType.AGREEMENT)
        for (type in types) {
            val actual = readSentinelConversation(rule(type), { _, _ -> summaryReads++; conversation }, {
                historyReads++; JsonInstant.decodeFromString<Conversation>(encoded)
            })
            assertNotNull(actual)
            if (type in setOf(OrbisSentinelType.CHAT_IDLE, OrbisSentinelType.AGREEMENT)) assertEquals(full, actual)
            else assertTrue(actual!!.messageNodes.isEmpty())
        }
        assertEquals(2, historyReads)
        assertEquals(67, summaryReads)
        println("synthetic_history_chars=${encoded.length}; rules=69; history_reads=$historyReads; summary_reads=$summaryReads")
    }

    @Test fun `departure report checks still read history while arrival needs only owner`() = runBlocking {
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("我已经到学校了")))
        val full = conversation.copy(messageNodes = listOf(message.toMessageNode()))
        for (kind in OrbisSentinelLocationStore.CHECKS) {
            val target = readSentinelConversation(rule(OrbisSentinelType.GEOFENCE),
                { _, _ -> error("report checks must not use empty history") }, { full },
                needsHistory = kind in OrbisSentinelLocationStore.CHECKS)
            assertEquals(full, target)
            assertTrue(sentinelHumanReported(target!!.currentMessages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().map { it.text }))
        }
        assertEquals(conversation, readSentinelConversation(rule(OrbisSentinelType.GEOFENCE),
            { _, _ -> conversation }, { error("arrival must not read game history") }, needsHistory = false))
    }

    @Test fun `missing wrong owner wrong window and consultation targets remain rejected`() = runBlocking {
        val invalid = listOf(null, conversation.copy(assistantId = Uuid.random()),
            conversation.copy(id = Uuid.random()), conversation.copy(consultation = ConsultationConversationBinding("synthetic", "test")))
        for (candidate in invalid) for (history in listOf(false, true)) {
            assertNull(readSentinelConversation(rule(OrbisSentinelType.ONCE), { _, _ -> candidate }, { candidate }, history))
        }
    }

    @Test fun `new reads observe compaction deletion and changes without cached stale facts`() = runBlocking {
        var current: Conversation? = conversation.copy(messageNodes = listOf(UIMessage(role = MessageRole.USER,
            parts = listOf(UIMessagePart.Text("before"))).toMessageNode()))
        suspend fun read() = readSentinelConversation(rule(OrbisSentinelType.AGREEMENT),
            { _, _ -> error("activity requires history") }, { current })
        assertEquals(current, read())
        current = conversation.copy(compactionEpoch = 1)
        assertEquals(current, read())
        current = null
        assertNull(read())
    }

    @Test fun `failed or cancelled activity reads never become empty history`() = runBlocking {
        for (failure in listOf(IOException("synthetic read failure"), CancellationException("synthetic cancellation"))) {
            try {
                readSentinelConversation(rule(OrbisSentinelType.CHAT_IDLE), { _, _ -> conversation }, { throw failure })
                fail("must propagate unavailable activity facts")
            } catch (actual: Exception) { assertSame(failure, actual) }
        }
    }
}
