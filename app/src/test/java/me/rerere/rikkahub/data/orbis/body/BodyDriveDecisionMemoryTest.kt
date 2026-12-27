package me.rerere.rikkahub.data.orbis.body

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Assistant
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

    @Test fun legacyEnabledProfilesKeepHistoryAndAnExplicitOptOutSurvivesReload() {
        val old = Json.decodeFromString<Assistant>("""{"orbisBodyEnabled":true}""")
        assertTrue(old.orbisBodyDriveHistoryAutoInject)
        val disabled = old.copy(orbisBodyDriveHistoryAutoInject = false)
        val restored = Json.decodeFromString<Assistant>(Json.encodeToString(Assistant.serializer(), disabled))
        assertFalse(restored.orbisBodyDriveHistoryAutoInject)
        assertTrue(restored.orbisBodyEnabled)
    }

    @Test fun disabledStaleAndWrongOwnerRequestsSkipHistoryReadsAndKeepBodyReport() = runBlocking {
        val owner = Assistant(orbisBodyEnabled = true)
        val off = owner.copy(orbisBodyDriveHistoryAutoInject = false)
        val base = BodyStatusTurn("NUMBER 70\nCONDITION") { true }
        for ((snapshot, live) in listOf(
            off to owner, owner to off, owner to null,
            owner to Assistant(orbisBodyEnabled = true), owner to owner.copy(orbisBodyEnabled = false),
            owner.copy(orbisBodyEnabled = false) to owner,
        )) {
            val result = base.withBodyDriveHistory(snapshot, { live }) { error("unexpected history read") }
            assertSame(base, result)
            assertEquals("NUMBER 70\nCONDITION", result!!.report)
        }
    }

    @Test fun onlyDriveSectionIsRevokedAndItStaysOutOfToolRetries() = runBlocking {
        val owner = Assistant(orbisBodyEnabled = true)
        var live = owner
        val body = BodyStatusTurn("CONDITION") { true }
        val turn = body.withBodyDriveHistory(owner, { live }) { "DRIVE" }!!
            .withPrivateReport("OTHER_WAKE") { true }
        val source = listOf(UIMessage.user("hello"))
        val first = turn.project(source)
        assertEquals("CONDITION\n\nDRIVE\n\nOTHER_WAKE", turn.report)
        live = owner.copy(orbisBodyDriveHistoryAutoInject = false)
        val next = turn.project(first)
        assertEquals(projectBodyStatus(source, "CONDITION\n\nOTHER_WAKE"), next)
        live = owner
        assertEquals(next, turn.project(first))
        assertEquals("CONDITION\n\nDRIVE", body.withBodyDriveHistory(owner, { live }) { "DRIVE" }!!.report)
    }

    @Test fun hiddenDecisionCanUseHistoryAloneAndRechecksConsentAfterLoading() = runBlocking {
        val owner = Assistant(orbisBodyEnabled = true)
        var live = owner
        val empty: BodyStatusTurn? = null
        assertEquals("DRIVE", empty.withBodyDriveHistory(owner, { live }) { "DRIVE" }!!.report)
        assertNull(empty.withBodyDriveHistory(owner, { live }) {
            live = owner.copy(orbisBodyDriveHistoryAutoInject = false)
            "DRIVE"
        })
        assertNull(empty.withBodyDriveHistory(live, { live }) { error("unexpected history read") })
    }
}
