package com.lover.connect

import java.time.LocalDate
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class CompanionAnniversariesTest {
    private fun day(value: String) = LocalDate.parse(value)
    private fun birthday(date: String, yearly: Boolean = true) = AnniversaryItem("生日", date, "countdown", repeatYearly = yearly)
    private class Fixture(initial: String? = null) {
        var raw: String? = initial
        var writes = 0
        var commit = true
        val store = CompanionAnniversaries({ raw }) { writes++; raw = it; commit }
    }

    @Test fun annualCountdownIncludesTodayAndRollsOnlyOnNextCalendarDay() {
        val item = birthday("1998-12-31")
        assertEquals(0L, anniversaryTiming(item, day("2026-12-31")).days)
        assertEquals(day("2026-12-31"), anniversaryTiming(item, day("2026-12-31")).occurrence)
        assertEquals(364L, anniversaryTiming(item, day("2027-01-01")).days)
        assertEquals(day("2027-12-31"), anniversaryTiming(item, day("2027-01-01")).occurrence)
        assertTrue(anniversaryDisplay(item, day("2026-12-31")).contains("就是今天（0 天）"))
    }

    @Test fun newYearAndLeapYearDoNotUseFixed365OrElapsedHours() {
        assertEquals(1L, anniversaryTiming(birthday("2000-01-01"), day("2026-12-31")).days)
        assertEquals(365L, anniversaryTiming(birthday("2000-03-01"), day("2023-03-02")).days)
        assertEquals(1L, anniversaryTiming(birthday("2026-03-09", false), day("2026-03-08")).days)
    }

    @Test fun february29IsFebruary28OnlyInNonLeapYears() {
        val item = birthday("2000-02-29")
        assertEquals(day("2027-02-28"), anniversaryTiming(item, day("2027-02-27")).occurrence)
        assertEquals(0L, anniversaryTiming(item, day("2027-02-28")).days)
        assertEquals(day("2028-02-29"), anniversaryTiming(item, day("2027-03-01")).occurrence)
        assertEquals(1L, anniversaryTiming(item, day("2028-02-28")).days)
        assertEquals(0L, anniversaryTiming(item, day("2028-02-29")).days)
        assertEquals(day("2029-02-28"), anniversaryTiming(item, day("2028-03-01")).occurrence)
    }

    @Test fun annualScheduleDoesNotStartBeforeItsOriginalYear() {
        assertEquals(day("2030-07-10"), anniversaryTiming(birthday("2030-07-10"), day("2026-07-10")).occurrence)
    }

    @Test fun countupKeepsDayOneAndNeverResetsWithDormantYearlyPreference() {
        val item = AnniversaryItem("在一起", "2020-02-29", "countup", repeatYearly = true)
        assertEquals(1L, anniversaryTiming(item, day("2020-02-29")).days)
        assertEquals(367L, anniversaryTiming(item, day("2021-03-01")).days)
        assertEquals("2020-02-29 · 第 367 天", anniversaryDisplay(item, day("2021-03-01")))
        assertEquals("2020-02-29 · 还有 1 天开始", anniversaryDisplay(item, day("2020-02-28")))
    }

    @Test fun missingYearlyFieldLeavesOldCountdownAsFullDateAndDoesNotWrite() {
        val original = """[{"name":"旧生日","date":"2000-02-29","type":"countdown","extra":{"keep":7}}]"""
        val f = Fixture(original)
        val item = f.store.snapshot().items.single()
        assertFalse(item.repeatYearly)
        assertTrue(anniversaryDisplay(item, day("2026-12-02")).contains("已过"))
        assertEquals(day("2000-02-29"), anniversaryTiming(item, day("2026-12-02")).occurrence)
        f.store.query(day("2026-12-02"))
        assertEquals(original, f.raw)
        assertEquals(0, f.writes)
    }

    @Test fun UIAndToolQueryUseTheSameDateAndWordsForAllModes() {
        val f = Fixture()
        assertTrue(f.store.set("生日", "2000-2-29", repeatYearly = true).ok)
        assertTrue(f.store.set("在一起", "2020-01-01", "countup").ok)
        assertTrue(f.store.set("一次约定", "2027-01-01").ok)
        val today = day("2027-02-28")
        val query = f.store.query(today)
        f.store.snapshot().items.forEach { assertTrue(query.contains("${it.name}：${anniversaryDisplay(it, today)}")) }
        assertTrue(query.contains("本机日期 2027-02-28"))
    }

    @Test fun setIsIdempotentAndMissingFieldsPreserveExistingPreferenceAndPin() {
        val f = Fixture("""[{"name":"生日","date":"2000-2-29","type":"countdown","repeat_yearly":true,"pinned":true,"unknown":{"x":[1,2]}}]""")
        val first = f.store.set("生日", "2000-02-29")
        assertTrue(first.ok); assertFalse(first.changed); assertEquals(0, f.writes)
        assertTrue(first.item!!.repeatYearly); assertTrue(first.item!!.pinned)
        val second = f.store.set("生日", "2000-02-29", "countup")
        assertTrue(second.ok); assertTrue(second.item!!.repeatYearly)
        val obj = JSONArray(f.raw!!).getJSONObject(0)
        assertEquals(2, obj.getJSONObject("unknown").getJSONArray("x").getInt(1))
        assertEquals("2000-2-29", obj.getString("date"))
        assertFalse(anniversaryDisplay(second.item!!, day("2026-12-02")).contains("每年重复"))
        assertTrue(f.store.set("生日", "2000-02-29", "countdown").item!!.repeatYearly)
        val before = f.raw
        assertFalse(f.store.set("生日", "2000-2-29", "countdown", true).changed)
        assertEquals(before, f.raw)
    }

    @Test fun newEntriesDefaultOneOffAndRepeatedRequestsDoNotDuplicate() {
        val f = Fixture()
        assertTrue(f.store.set("  生日  ", "2000-2-29").ok)
        val item = f.store.snapshot().items.single()
        assertEquals("生日", item.name); assertEquals("2000-02-29", item.date)
        assertEquals("countdown", item.type); assertFalse(item.repeatYearly)
        assertTrue(f.store.set("生日", "2000-02-29").ok)
        assertEquals(1, f.store.snapshot().items.size); assertEquals(1, f.writes)
    }

    @Test fun duplicateLegacyIdentityIsNotGuessedAndPhoneDeletesOnlySelectedRow() {
        val f = Fixture("""[{"name":"生日","date":"2000-2-29","a":1},{"name":"生日","date":"2000-02-29","a":2}]""")
        assertEquals("anniversary_ambiguous", f.store.set("生日", "2000-02-29", repeatYearly = true).error)
        assertEquals(0, f.writes)
        assertTrue(f.store.edit(1, f.store.snapshot().items[1], delete = true).ok)
        assertEquals(1, JSONArray(f.raw!!).length())
        assertEquals(1, JSONArray(f.raw!!).getJSONObject(0).getInt("a"))
    }

    @Test fun staleUIEditCannotOverwriteNewSaveAndOtherFreshRowsSurvive() {
        val f = Fixture()
        f.store.set("生日", "2000-02-29")
        val displayed = f.store.snapshot().items.single()
        f.store.set("生日", "2000-02-29", repeatYearly = true)
        assertEquals("anniversary_changed", f.store.edit(0, displayed, pinned = true).error)
        f.store.set("其它记录", "2027-01-01")
        val current = f.store.snapshot().items[0]
        assertTrue(f.store.edit(0, current, pinned = true).ok)
        assertEquals(2, f.store.snapshot().items.size)
        assertTrue(f.store.snapshot().items[0].repeatYearly)
    }

    @Test fun changedUnknownFieldsAlsoInvalidateAStaleDisplayedRow() {
        val f = Fixture("""[{"name":"生日","date":"2000-02-29","custom":1}]""")
        val displayed = f.store.snapshot().items.single()
        f.raw = """[{"name":"生日","date":"2000-02-29","custom":2}]"""
        assertEquals("anniversary_changed", f.store.edit(0, displayed, delete = true).error)
        assertEquals(0, f.writes)
        assertEquals(2, JSONArray(f.raw!!).getJSONObject(0).getInt("custom"))
    }

    @Test fun pinLimitAndUnknownFieldsSurviveYearlyToggle() {
        val f = Fixture("""[{"name":"一","date":"2000-01-01","pinned":true},{"name":"二","date":"2000-01-02","pinned":true},{"name":"三","date":"2000-01-03","pinned":true},{"name":"四","date":"2000-01-04","custom":4}]""")
        val fourth = f.store.snapshot().items[3]
        assertEquals("anniversary_pins_full", f.store.edit(3, fourth, pinned = true).error)
        assertTrue(f.store.edit(3, fourth, repeatYearly = true).ok)
        assertEquals(4, JSONArray(f.raw!!).getJSONObject(3).getInt("custom"))
        assertEquals(3, f.store.snapshot().items.count { it.pinned })
    }

    @Test fun malformedStoreNeverBecomesEmptyReplacement() {
        for (bad in listOf("", "[", "[] extra", "{}", """[{"name":"旧","date":"2026-02-30"}]""", """[{"name":"旧","date":"2026-02-28","repeat_yearly":"true"}]""")) {
            val f = Fixture(bad)
            assertEquals("anniversary_data_invalid", f.store.snapshot().error)
            assertFalse(f.store.set("新", "2026-01-01").ok)
            assertTrue(f.store.query(day("2026-12-02")).startsWith("纪念日解析失败"))
            assertEquals(bad, f.raw); assertEquals(0, f.writes)
        }
    }

    @Test fun invalidWritesDoNotTouchValidRecordsAndFailedCommitIsUnknown() {
        val f = Fixture("[]")
        for (badDate in listOf("2026-02-29", "0000-01-01", "10000-01-01", "not-a-date"))
            assertFalse(f.store.set("生日", badDate).ok)
        assertFalse(f.store.set(" ", "2026-01-01").ok)
        assertFalse(f.store.set("生日", "2026-01-01", "annual").ok)
        assertEquals(0, f.writes)
        f.commit = false
        val result = f.store.set("生日", "2026-01-01")
        assertFalse(result.ok); assertEquals("unknown", result.outcome)
        assertEquals("anniversary_save_unknown", result.error)
        assertEquals(1, f.writes)
    }
}
