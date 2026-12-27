package me.rerere.rikkahub.data.ai.transformers

import com.lover.connect.DueAnniversaryReminder
import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class AnniversaryReminderTransformerTest {
    private val utc = ZoneId.of("UTC")
    private val today = LocalDate.of(2026, 12, 23)
    private val due = listOf(
        DueAnniversaryReminder(
            name = "生日",
            date = "2000-12-30",
            type = "countdown",
            occurrence = LocalDate.of(2026, 12, 30),
            daysRemaining = 7,
        ),
    )

    @Test
    fun `anchors reminder once before first human turn of today and stays stable across later turns`() {
        val yesterdayUser = UIMessage.user("昨晚好").copy(createdAt = LocalDateTime(2026, 12, 22, 22, 0, 0))
        val yesterdayAi = UIMessage.assistant("晚安").copy(createdAt = LocalDateTime(2026, 12, 22, 22, 1, 0))
        val todayUser1 = UIMessage.user("早安呀").copy(createdAt = LocalDateTime(2026, 12, 23, 8, 30, 0))
        val todayAi1 = UIMessage.assistant("早安").copy(createdAt = LocalDateTime(2026, 12, 23, 8, 31, 0))
        val todayUser2 = UIMessage.user("中午吃什么").copy(createdAt = LocalDateTime(2026, 12, 23, 12, 0, 0))

        val turn1 = applyAnniversaryReminder(listOf(yesterdayUser, yesterdayAi, todayUser1), due, today, utc)
        assertEquals(4, turn1.size)
        assertTrue(turn1[2].isSynthetic)
        assertTrue((turn1[2].parts.single() as UIMessagePart.Text).text.contains("生日"))
        assertTrue((turn1[2].parts.single() as UIMessagePart.Text).text.contains("还有 7 天"))
        assertEquals(todayUser1, turn1[3])

        // Second turn of today: reminder stays anchored at index 2 (KV-cache prefix identical!)
        val turn2 = applyAnniversaryReminder(
            listOf(yesterdayUser, yesterdayAi, todayUser1, todayAi1, todayUser2),
            due,
            today,
            utc,
        )
        assertEquals(6, turn2.size)
        assertEquals(turn1[2].parts, turn2[2].parts)
        assertEquals(1, turn2.count { it.isSynthetic && (it.parts.firstOrNull() as? UIMessagePart.Text)?.text?.contains("<anniversary_reminder>") == true })
    }

    @Test
    fun `does not inject when reminder list is empty or no message was sent today`() {
        val yesterdayUser = UIMessage.user("昨天").copy(createdAt = LocalDateTime(2026, 12, 22, 20, 0, 0))
        assertEquals(listOf(yesterdayUser), applyAnniversaryReminder(listOf(yesterdayUser), due, today, utc))

        val todayUser = UIMessage.user("今天").copy(createdAt = LocalDateTime(2026, 12, 23, 9, 0, 0))
        assertEquals(listOf(todayUser), applyAnniversaryReminder(listOf(todayUser), emptyList(), today, utc))
    }

    @Test
    fun `ignores sentinel event USER messages and enforces assistant companion permission gate`() {
        val sentinelUser = UIMessage.user("哨兵提醒").copy(
            createdAt = LocalDateTime(2026, 12, 23, 7, 0, 0),
            orbisEvent = me.rerere.ai.ui.OrbisEventMetadata(
                recordId = "rec-1",
                source = "native_sentinel.rule-1",
                eventId = "ev-1",
                receivedAt = 1000L,
            ),
        )
        // Before any real human speaks today, sentinel USER wake must NOT trigger anniversary injection
        assertEquals(listOf(sentinelUser), applyAnniversaryReminder(listOf(sentinelUser), due, today, utc))

        // Assistant-level gate matches LocalToolOption.CompanionDevice + stoppedToolGroups + boundary
        val assistantWithCompanion = me.rerere.rikkahub.data.model.Assistant(
            name = "A",
            localTools = listOf(me.rerere.rikkahub.data.ai.tools.local.LocalToolOption.CompanionDevice),
        )
        val assistantWithoutCompanion = me.rerere.rikkahub.data.model.Assistant(
            name = "B",
            localTools = emptyList(),
        )
        assertTrue(assistantPermitsAnniversaryReminders(assistantWithCompanion, boundaryPermitsAnniversaryTool = true))
        assertFalse(assistantPermitsAnniversaryReminders(assistantWithCompanion, boundaryPermitsAnniversaryTool = false))
        assertFalse(assistantPermitsAnniversaryReminders(assistantWithoutCompanion, boundaryPermitsAnniversaryTool = true))
        assertFalse(
            assistantPermitsAnniversaryReminders(
                assistantWithCompanion.copy(stoppedToolGroups = setOf("companion")),
                boundaryPermitsAnniversaryTool = true,
            )
        )
    }

    @Test
    fun `sanitizes legacy embedded newline in anniversary name to a single bullet line`() {
        val legacyDue = listOf(
            DueAnniversaryReminder(
                name = "A\n- B",
                date = "2026-12-23",
                type = "countdown",
                occurrence = LocalDate.of(2026, 12, 23),
                daysRemaining = 0,
            ),
        )
        val block = formatAnniversaryReminderBlock(legacyDue, today)
        val bulletLines = block.lines().filter { it.startsWith("- ") }
        assertEquals(1, bulletLines.size)
        assertTrue(bulletLines.single().startsWith("- A - B（2026-12-23）"))
    }
}
