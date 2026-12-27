package me.rerere.rikkahub.data.orbis

import com.lover.connect.DueAnniversaryReminder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.ai.tools.executeCharacterTool
import me.rerere.rikkahub.data.orbis.character.*
import me.rerere.rikkahub.data.orbis.schedule.OrbisScheduleDraft
import me.rerere.rikkahub.data.orbis.schedule.OrbisScheduleEntry
import me.rerere.rikkahub.data.orbis.schedule.OrbisScheduleKind
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

class TodayCareNoteTest {
    @get:Rule val folder = TemporaryFolder()
    private val today = LocalDate.of(2026, 12, 23)

    @Test
    fun `aggregates today AI note alarms schedules and anniversaries into concise lines and expires stale AI note`() {
        val schedule = OrbisScheduleEntry(
            id = "sch-1",
            details = OrbisScheduleDraft(
                kind = OrbisScheduleKind.DATE,
                title = "去医院复查",
                important = true,
                allDay = false,
                startTime = "14:00",
                endTime = "15:00",
                date = "2026-12-23",
            ),
            createdAt = 1L,
            updatedAt = 1L,
        )
        val alarm = TodayAlarmBrief(hour = 8, minute = 30, message = "吃早饭", triggerAtMs = 100L)
        val ann = DueAnniversaryReminder("生日", "2000-12-30", "countdown", LocalDate.of(2026, 12, 30), 7)

        val fresh = buildTodayCareSummary(
            today = today,
            aiNote = "今天降温记得戴手套",
            aiNoteDate = "2026-12-23",
            alarms = listOf(alarm),
            schedules = listOf(schedule),
            anniversaries = listOf(ann),
            showOnWidget = true,
        )
        assertFalse(fresh.isEmpty)
        assertEquals(4, fresh.lines.size)
        assertTrue(fresh.lines[0].contains("今天降温记得戴手套"))
        assertTrue(fresh.lines[1].contains("08:30 吃早饭"))
        assertTrue(fresh.lines[2].contains("★14:00 去医院复查"))
        assertTrue(fresh.lines[3].contains("生日 还有7天"))
        assertTrue(fresh.widgetText().length <= 120)

        // Yesterday's AI note expires automatically
        val stale = buildTodayCareSummary(
            today = today,
            aiNote = "昨天的叮嘱",
            aiNoteDate = "2026-12-22",
            alarms = emptyList(),
            schedules = emptyList(),
            anniversaries = emptyList(),
        )
        assertTrue(stale.isEmpty)
        assertNull(stale.aiNote)
    }

    @Test
    fun `orbis_character set_today_note updates note with date and asset-only export strips private todayNote`() {
        val owner = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val store = CharacterStore(folder.root, owner)
        val bytes = "synthetic-test-pixels".toByteArray()
        val asset = CharacterAsset("calm", CharacterAssetKind.EXPRESSION, "calm", characterSha(bytes), 100, 100)
        store.install(
            CharacterDraft(
                CharacterPack(sha256 = characterSha(bytes), width = 100, height = 100),
                CharacterInteractions(),
                bytes,
                CharacterPresentation(assets = listOf(asset)),
                mapOf(asset.sha256 to bytes),
            ),
            0,
        )
        val fixedNow = Instant.parse("2026-12-23T12:00:00Z").toEpochMilli()
        val expectedDate = Instant.ofEpochMilli(fixedNow).atZone(ZoneId.systemDefault()).toLocalDate().toString()
        val res = executeCharacterTool(
            store,
            Json.parseToJsonElement("""{"action":"set_today_note","text":"记得多喝温水","expected_revision":1}"""),
            fixedNow,
        )
        assertEquals("记得多喝温水", res.getValue("today_note").jsonPrimitive.content)
        assertEquals(expectedDate, res.getValue("today_note_date").jsonPrimitive.content)
        assertEquals("记得多喝温水", store.read().presentation.todayNote)

        // Export with includeLines=false must strip todayNote so private notes never leak
        val out = ByteArrayOutputStream()
        store.export(out, includeLines = false)
        val imported = CharacterArchive.read(out.toByteArray().inputStream())
        assertEquals("", imported.presentation?.todayNote)
        assertEquals("", imported.presentation?.todayNoteDate)
    }
}
