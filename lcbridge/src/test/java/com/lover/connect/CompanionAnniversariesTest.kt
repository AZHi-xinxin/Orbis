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
        assertEquals("2020-02-29 · 第 367 天 · 距 2 周年还有 364 天", anniversaryDisplay(item, day("2021-03-01")))
        assertEquals("2020-02-29 · 还有 1 天开始", anniversaryDisplay(item, day("2020-02-28")))
    }

    @Test fun countupDisplayShowsNextAnnualMilestoneAndAnniversaryDayClearly() {
        val moved = AnniversaryItem("搬家到Orbis", "2026-11-10", "countup")
        assertEquals("2026-11-10 · 第 46 天 · 距 1 周年还有 320 天", anniversaryDisplay(moved, day("2026-12-25")))
        assertEquals("2026-11-10 · 第 366 天 · 今天满 1 周年", anniversaryDisplay(moved, day("2027-11-10")))
        assertEquals("2026-11-10 · 第 367 天 · 距 2 周年还有 365 天", anniversaryDisplay(moved, day("2027-11-11")))

        // Leap day countup maps to Feb 28 in non-leap year and Feb 29 in leap year.
        val leap = AnniversaryItem("闰年纪念", "2020-02-29", "countup")
        assertEquals("2020-02-29 · 第 366 天 · 今天满 1 周年", anniversaryDisplay(leap, day("2021-02-28")))
        assertEquals("2020-02-29 · 第 1462 天 · 今天满 4 周年", anniversaryDisplay(leap, day("2024-02-29")))

        // Extreme year 9999 does not crash.
        val farFuture = AnniversaryItem("极远", "9999-01-01", "countup")
        assertEquals("9999-01-01 · 第 1 天", anniversaryDisplay(farFuture, day("9999-01-01")))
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

    @Test fun advanceCountdownRemindersMatchCountdownAndCountupMilestonesWithoutMutatingLegacyRows() {
        val f = Fixture()
        assertTrue(f.store.set("生日", "2000-12-30", "countdown", repeatYearly = true, reminderDays = listOf(7, 1, 0, 30, 7)).ok)
        assertTrue(f.store.set("在一起", "2024-12-30", "countup", reminderDays = listOf(7, 0)).ok)
        assertTrue(f.store.set("不提醒项", "2026-12-30", "countdown").ok)

        val saved = f.store.snapshot().items
        assertEquals(listOf(30, 7, 1, 0), saved[0].reminderDays)
        assertEquals(listOf(7, 0), saved[1].reminderDays)
        assertEquals(emptyList<Int>(), saved[2].reminderDays)

        // 7 days before 2026-12-30 -> both countdown and countup 2-year milestone hit
        val due7 = dueAnniversaryReminders(saved, day("2026-12-23"))
        assertEquals(2, due7.size)
        assertEquals("在一起", due7[0].name)
        assertEquals(7, due7[0].daysRemaining)
        assertEquals(2, due7[0].yearsMilestone)
        assertEquals("生日", due7[1].name)
        assertEquals(7, due7[1].daysRemaining)
        assertNull(due7[1].yearsMilestone)

        // Non-matching day -> zero reminders
        assertTrue(dueAnniversaryReminders(saved, day("2026-12-25")).isEmpty())

        // Invalid reminder days rejected cleanly
        assertFalse(f.store.set("坏天数", "2026-12-30", reminderDays = listOf(-1)).ok)
        assertFalse(f.store.set("超限天数", "2026-12-30", reminderDays = listOf(400)).ok)
        assertFalse(f.store.set("太多节点", "2026-12-30", reminderDays = (0..12).toList()).ok)

        // Edit can clear reminder days
        val first = f.store.snapshot().items[0]
        assertTrue(f.store.edit(0, first, reminderDays = emptyList()).ok)
        assertEquals(emptyList<Int>(), f.store.snapshot().items[0].reminderDays)
    }

    @Test fun setJsonCreatesUpdatesPinsRespectsLimitAndPreservesOmittedFields() {
        val f = Fixture()
        val today = day("2026-12-25")
        val createArgs = org.json.JSONObject()
            .put("name", "相遇纪念日")
            .put("date", "2024-7-10")
            .put("type", "countup")
            .put("repeat_yearly", true)
            .put("reminder_days", JSONArray(listOf(7, 1, 0)))
            .put("pinned", true)
        val created = org.json.JSONObject(f.store.setJson(createArgs, today))
        assertTrue(created.getBoolean("ok"))
        assertEquals("completed", created.getString("outcome"))
        assertTrue(created.getBoolean("changed"))
        assertEquals("2024-07-10", created.getJSONObject("item").getString("date"))
        assertTrue(created.getJSONObject("item").getBoolean("pinned"))
        assertTrue(f.store.query(today).contains("已置顶"))
        assertTrue(f.store.query(today).contains("提前 7 天"))

        // Updating only reminder_days preserves type, repeat_yearly, and pinned.
        val updateArgs = org.json.JSONObject()
            .put("name", "相遇纪念日")
            .put("date", "2024-07-10")
            .put("reminder_days", JSONArray(listOf(15, 0)))
        val updated = org.json.JSONObject(f.store.setJson(updateArgs, today))
        assertTrue(updated.getBoolean("ok"))
        val item = f.store.snapshot().items.single()
        assertEquals("countup", item.type)
        assertTrue(item.repeatYearly)
        assertTrue(item.pinned)
        assertEquals(listOf(15, 0), item.reminderDays)

        // Pin cap of 3 is enforced on set() / setJson().
        assertTrue(f.store.set("二", "2026-01-02", pinned = true).ok)
        assertTrue(f.store.set("三", "2026-01-03", pinned = true).ok)
        val fourthPinned = org.json.JSONObject(f.store.setJson(
            org.json.JSONObject().put("name", "四").put("date", "2026-01-04").put("pinned", true),
            today,
        ))
        assertFalse(fourthPinned.getBoolean("ok"))
        assertEquals("anniversary_pins_full", fourthPinned.getJSONObject("error").getString("code"))
        assertEquals("not_started", fourthPinned.getString("outcome"))
    }

    @Test fun unconfirmedCommitRemainsUnknownOnSameArgsRetryAndRecoversOnlyAfterConfirmedWrite() {
        val f = Fixture()
        f.commit = false
        val today = day("2026-12-25")
        val args = org.json.JSONObject().put("name", "重要日子").put("date", "2026-12-25")

        val first = org.json.JSONObject(f.store.setJson(args, today))
        assertFalse(first.getBoolean("ok"))
        assertEquals("unknown", first.getString("outcome"))
        assertEquals("anniversary_save_unknown", first.getJSONObject("error").getString("code"))
        assertEquals(1, f.writes)
        assertTrue(f.store.snapshot().unconfirmed)
        assertTrue(f.store.query(today).contains("尚未确认落盘"))

        // Immediate same-arg retry while commit still fails MUST NOT falsely report completed/changed=false!
        val second = org.json.JSONObject(f.store.setJson(args, today))
        assertFalse(second.getBoolean("ok"))
        assertEquals("unknown", second.getString("outcome"))
        assertEquals("anniversary_save_unknown", second.getJSONObject("error").getString("code"))
        assertEquals(2, f.writes)

        // Once underlying write succeeds, same-arg retry confirms durability and clears unconfirmed warning.
        f.commit = true
        val third = org.json.JSONObject(f.store.setJson(args, today))
        assertTrue(third.getBoolean("ok"))
        assertEquals("completed", third.getString("outcome"))
        assertEquals(3, f.writes)
        assertFalse(f.store.snapshot().unconfirmed)
        assertFalse(f.store.query(today).contains("尚未确认落盘"))

        // Reload on a fresh store instance sees the confirmed persisted record cleanly.
        val reloaded = CompanionAnniversaries({ f.raw }) { true }
        assertEquals(1, reloaded.snapshot().items.size)
        assertFalse(reloaded.snapshot().unconfirmed)
    }

    @Test fun newlineNamesAreRejectedOnWriteAndLegacyNewlinesRenderSingleLineInQuery() {
        val f = Fixture()
        val today = day("2026-12-25")
        val bad = org.json.JSONObject(f.store.setJson(
            org.json.JSONObject().put("name", "A\n- B").put("date", "2026-12-25"),
            today,
        ))
        assertFalse(bad.getBoolean("ok"))
        assertEquals("anniversary_arguments_invalid", bad.getJSONObject("error").getString("code"))
        assertEquals(0, f.writes)

        // Legacy persisted entry with embedded newline stays readable and collapses to one line in query() and due reminders.
        val legacy = Fixture("""[{"name":"A\n- B","date":"2026-12-25","type":"countdown","reminder_days":[0]}]""")
        val lines = legacy.store.query(today).lines()
        assertEquals(2, lines.size) // header + single item line
        assertTrue(lines[1].startsWith("A - B："))
        val due = dueAnniversaryReminders(legacy.store.snapshot().items, today)
        assertEquals(1, due.size)
        assertEquals("A - B", due.single().name)
    }

    @Test fun throwingReadIsCaughtInSnapshotAndSetJsonWithoutOverwritingData() {
        var writes = 0
        val throwingStore = CompanionAnniversaries(
            read = { throw ClassCastException("wrong pref type") },
            write = { writes++; true },
        )
        val snap = throwingStore.snapshot()
        assertEquals("anniversary_data_invalid", snap.error)
        assertTrue(snap.items.isEmpty())

        val setResp = org.json.JSONObject(throwingStore.setJson(
            org.json.JSONObject().put("name", "纪念日").put("date", "2026-12-25"),
            day("2026-12-25"),
        ))
        assertFalse(setResp.getBoolean("ok"))
        assertEquals("not_started", setResp.getString("outcome"))
        assertEquals("anniversary_data_invalid", setResp.getJSONObject("error").getString("code"))
        assertEquals(0, writes)
    }
}
