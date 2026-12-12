package me.rerere.rikkahub.data.orbis.health

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

class MiFitnessSummaryProjectionTest {
    private val day = LocalDate.parse("2026-11-25")
    private val now = Instant.parse("2026-11-25T23:00:00Z")

    private fun parse(kind: String, raw: String, zone: ZoneId = ZoneId.of("America/Los_Angeles")): MiFitnessBatch {
        val row = JSONObject().put("kind", kind)
            .put("date", day.atStartOfDay().toEpochSecond(ZoneOffset.UTC))
            .put("updated", now.minusSeconds(60).toEpochMilli())
            .put("data", projectMiFitnessSummary(kind, raw))
        return parseMiFitnessData(JSONObject().put("binding", "a".repeat(64))
            .put("rows", JSONArray().put(row)).toString(), day, day, zone, now)
    }

    @Test fun projectionKeepsOnlyExistingHeartFieldsAndNulls() {
        val projected = projectMiFitnessSummary("HR", """{
            "latestHrRecord":{"bpm":81,"dbTime":1795640400,"sid":"hidden-device"},
            "avgHr":79,"minHr":62,"maxHr":104,"restHr":null,
            "abnormalFibRecords":["hidden-diagnosis"],"extra":{"token":"hidden-token"}
        }""")
        assertEquals(setOf("bpm", "sample", "average", "minimum", "maximum", "resting"), projected.keys().asSequence().toSet())
        assertEquals(81, projected.getInt("bpm"))
        assertTrue(projected.isNull("resting"))
        assertFalse(projected.toString().contains("hidden"))
        val values = parse("HR", """{"avgHr":79,"minHr":62,"maxHr":104,"restHr":null}""").days.getValue(day.toString())
        assertEquals(setOf("averageHeart", "minimumHeart", "maximumHeart"), values.keys)
        assertTrue(values.values.all { it.measuredAt == null })
    }

    @Test fun missingLatestRecordAndRestingRateKeepOtherStatistics() {
        for (latest in listOf("", ",\"latestHrRecord\":null", ",\"latestHrRecord\":{}")) {
            val values = parse("HR", "{\"avgHr\":78,\"maxHr\":110$latest}").days.getValue(day.toString())
            assertEquals("78", values.getValue("averageHeart").value.content)
            assertFalse(values.containsKey("heartRate"))
            assertFalse(values.containsKey("restingHeart"))
        }
    }

    @Test fun heterogeneousNapFirstSegmentsKeepLongestSleepAndUtcDayInNegativeZone() {
        val nightStart = Instant.parse("2026-11-25T08:00:00Z").epochSecond
        val nightEnd = Instant.parse("2026-11-25T14:00:00Z").epochSecond
        val napStart = Instant.parse("2026-11-25T20:00:00Z").epochSecond
        val napEnd = Instant.parse("2026-11-25T20:30:00Z").epochSecond
        val raw = """{"total_duration":390,"avg_spo2":99,"segment_details":[
            {"bedtime":$napStart,"wake_up_time":$napEnd,"duration":30,"is_uncomplete":false},
            {"bedtime":$nightStart,"wake_up_time":$nightEnd,"duration":360,"is_uncomplete":0,
             "avg_hr":65,"items":[{"state":"unknown-private-state"}]}
        ]}"""
        val projected = projectMiFitnessSummary("SLEEP", raw)
        assertEquals(0, projected.getJSONArray("segments").getJSONObject(0).getInt("incomplete"))
        assertFalse(projected.toString().contains("state"))
        assertFalse(projected.toString().contains("avg_hr"))
        val batch = parse("SLEEP", raw)
        assertEquals(setOf("2026-11-25"), batch.days.keys)
        val values = batch.days.getValue(day.toString())
        assertEquals("390", values.getValue("sleepMinutes").value.content)
        assertEquals("00:00", values.getValue("bedtime").value.content)
        assertEquals("06:00", values.getValue("wakeTime").value.content)
        assertEquals(napEnd * 1000, values.getValue("sleepMinutes").measuredAt)
    }

    @Test fun incompleteBooleanAndNumericFlagsRetainExistingSleepSelection() {
        for (flag in listOf("true", "1")) {
            val raw = """{"total_duration":60,"segment_details":[
                {"bedtime":1795608000,"wake_up_time":1795611600,"duration":60,"is_uncomplete":false},
                {"bedtime":1795615200,"wake_up_time":1795617000,"duration":30,"is_uncomplete":$flag}
            ]}"""
            val segments = projectMiFitnessSummary("SLEEP", raw).getJSONArray("segments")
            assertEquals(0, segments.getJSONObject(0).getInt("incomplete"))
            assertEquals(1, segments.getJSONObject(1).getInt("incomplete"))
            assertEquals("60", parse("SLEEP", raw).days.getValue(day.toString()).getValue("sleepMinutes").value.content)
        }
        for (raw in listOf("{}", "{\"segment_details\":null,\"total_duration\":null}")) {
            assertEquals(0, projectMiFitnessSummary("SLEEP", raw).getJSONArray("segments").length())
            assertTrue(parse("SLEEP", raw).days.isEmpty())
        }
    }

    @Test fun malformedJsonAndUnexpectedStructuresRemainFormatErrors() {
        for (raw in listOf("{invalid", "{'steps':1}", "{\"steps\":1} trailing", "[]", "{\"steps\":[1]}")) {
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                projectMiFitnessSummary("STEP", raw)
            }.message)
        }
        assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
            projectMiFitnessSummary("SLEEP", "{\"segment_details\":{}}")
        }.message)
    }

    @Test fun rawValueLimitCountsUtf8BytesAndDiscardsUnneededLargeFields() {
        val prefix = "{\"steps\":42,\"unused\":\""
        val suffix = "\"}"
        val bounded = prefix + "x".repeat(MI_FITNESS_MAX_RAW_VALUE_BYTES - prefix.length - suffix.length) + suffix
        assertEquals(42, projectMiFitnessSummary("STEP", bounded).getInt("steps"))
        for (raw in listOf(bounded + " ", prefix + "中".repeat(MI_FITNESS_MAX_RAW_VALUE_BYTES / 2) + suffix)) {
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                projectMiFitnessSummary("STEP", raw)
            }.message)
        }
    }

    @Test fun unusedNestedFieldsStillRequireValidJsonLiterals() {
        for (literal in listOf("NaN", "Infinity", "foo", "+1", "01", "1.", ".1", "TRUE", "NULL")) {
            assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
                projectMiFitnessSummary("STEP", "{\"steps\":1234,\"unused\":{\"items\":[$literal]}}")
            }.message)
        }
        val valid = """{"steps":1234,"unused":{"items":[null,true,false,-0,1.5,-1.5e+3,"NaN"]}}"""
        assertEquals(1234, projectMiFitnessSummary("STEP", valid).getInt("steps"))
    }

    @Test fun missingStepsAreEmptyAndNumericStringsPreserveExistingMeaning() {
        assertTrue(parse("STEP", "{\"steps\":null}").days.isEmpty())
        assertEquals("1234", parse("STEP", "{\"steps\":\"1234\"}").days.getValue(day.toString()).getValue("steps").value.content)
        assertEquals("health_mi_format", assertThrows(IllegalStateException::class.java) {
            projectMiFitnessSummary("SPO2", "{}")
        }.message)
    }
}
