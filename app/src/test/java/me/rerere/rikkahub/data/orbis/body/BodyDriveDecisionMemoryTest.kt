package me.rerere.rikkahub.data.orbis.body

import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class BodyDriveDecisionMemoryTest {
    private val owner = UUID.randomUUID().toString()
    private val window = UUID.randomUUID().toString()
    private fun record(at: Long, decision: String = "NO_ACTION") = BodyDriveDecisionMemory(
        UUID.randomUUID().toString(), owner, window, at, decision,
        listOf(BodyDriveReminder(UUID.randomUUID().toString(), "Synthetic private reminder $at")))

    @Test fun onlyRealTerminalChoicesBecomeMemories() {
        assertThrows(IllegalArgumentException::class.java) { record(1000, "unknown") }
        val quiet = record(1000)
        val continued = record(2000, "CONTINUE")
        val report = bodyDriveMemoryReport(listOf(continued, quiet))!!
        assertTrue(report.contains("我选择保持安静"))
        assertTrue(report.contains("我选择继续行动"))
        assertFalse(report.contains("已完成行动"))
        assertTrue(report.contains(quiet.eventId.replace("-", "").take(12)))
    }
    @Test fun recentProjectionIsBoundedAndDoesNotRewriteSourceMessages() {
        val records = (1L..20L).map { record(it * 1000) }
        val report = bodyDriveMemoryReport(records)!!
        assertFalse(report.contains(records.first().eventId.replace("-", "").take(12)))
        assertTrue(report.contains(records.last().eventId.replace("-", "").take(12)))
        assertEquals(8, Regex("我选择保持安静").findAll(report).count())
        var enabled = true
        val turn = BodyStatusTurn("CURRENT_BODY", { enabled }).withPrivateReport(report)
        val source = listOf(UIMessage.user("HUMAN_ONLY"))
        val projected = turn.project(source)
        assertFalse(source.toString().contains("我的私人驱动经历"))
        assertTrue(projected.toString().contains("我的私人驱动经历"))
        assertTrue(projected.toString().contains("CURRENT_BODY"))
        enabled = false
        assertEquals(source, turn.project(projected))
    }
}
