package me.rerere.rikkahub.data.orbis.body

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.HostUserAddress
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class BodyDriveAddressProjectionTest {
    private val owner = "00000000-0000-4000-8000-000000000001"
    private val window = "00000000-0000-4000-8000-000000000002"
    private val eventId = "00000000-0000-4000-8000-000000000003"
    private val ruleId = "00000000-0000-4000-8000-000000000004"
    private val reminder = "人类写的用户原文\n不要改称谓。"
    private val record = BodyDriveDecisionMemory(eventId, owner, window, 100, "CONTINUE",
        listOf(BodyDriveReminder(ruleId, reminder)))
    private fun message(text: String = bodyDriveActionPrompt(reminder)) = UIMessage.user(text).copy(
        orbisEvent = OrbisEventMetadata("receipt", "body_drive.$ruleId", eventId, 101, occurredAt = 100))
    private val address = HostUserAddress("昕昕")

    @Test fun currentAndHistoricalAcceptedEventsKeepRawEnvelopeWhileRequestUsesAddress() = runBlocking {
        for (origin in listOf("live", "existing_receipt")) {
            val old = message()
            val projection = captureBodyDriveAddressProjection(listOf(old), owner, window, address) { _, _ -> record.copy(origin = origin) }!!
            val wire = projection.project(listOf(old)).single()
            assertTrue(wire.toText().contains("若与昕昕交流"))
            assertTrue(wire.toText().contains(reminder))
            assertTrue(wire.toText().endsWith("当前阶段：正常行动。"))
            assertEquals(bodyDriveActionPrompt(reminder), old.toText())
            assertEquals(old.orbisEvent, wire.orbisEvent)
            assertSame(wire, projection.project(listOf(wire)).single())
        }
    }

    @Test fun sourceScopeDecisionTimeAndExactBodyMustAllMatch() = runBlocking {
        val old = message()
        val foreign = listOf(record.copy(assistantId = window), record.copy(conversationId = owner),
            record.copy(decision = "NO_ACTION"), record.copy(at = 99),
            record.copy(reminders = listOf(BodyDriveReminder(eventId, reminder))))
        for (evidence in foreign) assertNull(captureBodyDriveAddressProjection(listOf(old), owner, window, address) { _, _ -> evidence })
        assertNull(captureBodyDriveAddressProjection(listOf(message(bodyDriveActionPrompt(reminder) + "\n人类附言")), owner, window, address) { _, _ -> record })
        assertNull(captureBodyDriveAddressProjection(listOf(UIMessage.user(old.toText())), owner, window, address) { _, _ -> error("no evidence lookup") })
    }

    @Test fun exactMultiRuleReceiptAndEditedMetadataRemainIsolated() = runBlocking {
        val second = BodyDriveReminder("00000000-0000-4000-8000-000000000005", "第二份人类原文")
        val records = record.copy(reminders = record.reminders + second)
        val prompt = "以下 2 条私人驱动同轮触发，合并提醒一次；请综合决定是否行动。\n\n" +
            records.reminders.joinToString("\n\n") { "[驱动 ${it.ruleId}]\n${it.prompt}" }
        val old = message(bodyDriveActionPrompt(prompt))
        val projection = captureBodyDriveAddressProjection(listOf(old), owner, window, address) { _, _ -> records }!!
        assertTrue(projection.project(listOf(old)).single().toText().contains(prompt))
        val modified = old.copy(orbisEvent = old.orbisEvent!!.copy(source = "external_chat.untrusted"))
        assertSame(modified, projection.project(listOf(modified)).single())
        val external = UIMessagePart.Text("人类与用户均为外部观察")
        val decorated = old.copy(parts = listOf(external) + old.parts)
        assertEquals(external, projection.project(listOf(decorated)).single().parts.first())
    }

    @Test fun unsetPreferenceAndUnreadableReceiptDoNotBlockTextAndCancellationPropagates() = runBlocking {
        val old = message()
        assertNull(captureBodyDriveAddressProjection(listOf(old), owner, window, HostUserAddress()) { _, _ -> error("no read") })
        assertNull(captureBodyDriveAddressProjection(listOf(old), owner, window, address) { _, _ -> error("synthetic_io") })
        try {
            captureBodyDriveAddressProjection(listOf(old), owner, window, address) { _, _ -> throw CancellationException("synthetic") }
            fail("must propagate cancellation")
        } catch (_: CancellationException) { }
    }

    @Test fun directLookupUsesExactEventTimeAndDeduplicatesWithoutPoisoningOtherKeys() = runBlocking {
        val valid = message()
        val wrongTime = valid.copy(id = kotlin.uuid.Uuid.random(), orbisEvent = valid.orbisEvent!!.copy(occurredAt = 99))
        val missingTime = valid.copy(id = kotlin.uuid.Uuid.random(), orbisEvent = valid.orbisEvent!!.copy(occurredAt = null))
        val lookups = mutableListOf<Pair<String, Long>>()
        val projection = captureBodyDriveAddressProjection(listOf(wrongTime, valid, valid, missingTime), owner, window, address) { id, at ->
            lookups += id to at
            record.takeIf { it.eventId == id && it.at == at }
        }!!
        assertEquals(listOf(eventId to 99L, eventId to 100L), lookups)
        assertSame(wrongTime, projection.project(listOf(wrongTime)).single())
        assertSame(missingTime, projection.project(listOf(missingTime)).single())
        assertTrue(projection.project(listOf(valid)).single().toText().contains("若与昕昕交流"))
    }
}
