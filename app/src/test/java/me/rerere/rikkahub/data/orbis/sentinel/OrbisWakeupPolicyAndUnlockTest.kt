package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisSentinelTools
import me.rerere.rikkahub.data.orbis.body.BodyDeviceScreen
import me.rerere.rikkahub.data.orbis.body.BodyDeviceSegment
import me.rerere.rikkahub.data.orbis.body.BodyDeviceSnapshot
import me.rerere.rikkahub.data.orbis.body.BodyDeviceTimeline
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.UUID

class OrbisWakeupPolicyAndUnlockTest {

    private val assistantId = UUID.randomUUID().toString()
    private val conversationId = UUID.randomUUID().toString()

    private fun memoryStore(): OrbisSentinelRuleStore {
        var raw: String? = null
        return OrbisSentinelRuleStore(read = { raw }, write = { raw = it }, lock = Any())
    }

    @Test
    fun screenUnlockDetectsMultiHopUnlockAfterLongScreenOffAndDedups() {
        val base = 1_760_000_000_000L
        val timeline = BodyDeviceTimeline(
            segments = listOf(
                BodyDeviceSegment(base, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF)),
                // 35 minutes later: lock screen turns on briefly before unlock
                BodyDeviceSegment(base + 35 * 60_000L, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_ON_LOCKED)),
                BodyDeviceSegment(base + 35 * 60_000L + 4_000L, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS)),
            )
        )
        val unlockAt = base + 35 * 60_000L + 4_000L
        val now = unlockAt + 10_000L

        // Meets 30-min requirement
        assertEquals(
            unlockAt,
            detectRecentScreenUnlock(timeline, minScreenOffMs = 30 * 60_000L, baselineMs = base, lastOccurrenceKey = null, nowMs = now),
        )
        // Fails 40-min requirement
        assertNull(
            detectRecentScreenUnlock(timeline, minScreenOffMs = 40 * 60_000L, baselineMs = base, lastOccurrenceKey = null, nowMs = now),
        )
        // Deduped when already fired for this exact unlock
        assertNull(
            detectRecentScreenUnlock(timeline, minScreenOffMs = 30 * 60_000L, baselineMs = base, lastOccurrenceKey = "unlock:$unlockAt", nowMs = now),
        )
        // Stale unlock > 10 minutes old does not fire
        assertNull(
            detectRecentScreenUnlock(timeline, minScreenOffMs = 30 * 60_000L, baselineMs = base, lastOccurrenceKey = null, nowMs = unlockAt + 12 * 60_000L),
        )
    }

    @Test
    fun deadlinesRespectAllThreeConditionsAndPatToggle() {
        val zone = ZoneId.of("Asia/Shanghai")
        val now = ZonedDateTime.of(2026, 12, 13, 19, 0, 0, 0, zone).toInstant().toEpochMilli()

        // 1. Consecutive quiet limit
        val cfgQuiet = SentinelRefusalConfig(deadlineMaxConsecutiveQuiet = 3)
        assertNull(evaluateWakeupDeadline(cfgQuiet, now, zone, now - 3_600_000L, 0L, consecutiveQuietCount = 2, patCountsForDeadline = false, lastForcedDaytimeDate = null))
        assertEquals(
            "max_consecutive_quiet",
            evaluateWakeupDeadline(cfgQuiet, now, zone, now - 3_600_000L, 0L, consecutiveQuietCount = 3, patCountsForDeadline = false, lastForcedDaytimeDate = null)?.code,
        )

        // 2. Max silence hours + patCountsForDeadline toggle
        val cfgSilence = SentinelRefusalConfig(deadlineMaxSilenceHours = 6.0)
        val spokeAgo = now - 8 * 3_600_000L
        val patAgo = now - 2 * 3_600_000L
        assertEquals(
            "max_silence_hours",
            evaluateWakeupDeadline(cfgSilence, now, zone, spokeAgo, patAgo, consecutiveQuietCount = 0, patCountsForDeadline = false, lastForcedDaytimeDate = null)?.code,
        )
        assertNull(
            evaluateWakeupDeadline(cfgSilence, now, zone, spokeAgo, patAgo, consecutiveQuietCount = 0, patCountsForDeadline = true, lastForcedDaytimeDate = null),
        )

        // 3. Daytime window empty (09:00-18:00), now is 19:00
        val cfgDaytime = SentinelRefusalConfig(deadlineDaytimeWindowStart = "09:00", deadlineDaytimeWindowEnd = "18:00")
        val beforeWindow = ZonedDateTime.of(2026, 12, 13, 8, 30, 0, 0, zone).toInstant().toEpochMilli()
        val hit = evaluateWakeupDeadline(cfgDaytime, now, zone, beforeWindow, 0L, 0, false, lastForcedDaytimeDate = null)
        assertEquals("daytime_window_empty", hit?.code)
        // Already forced today -> deduped
        assertNull(evaluateWakeupDeadline(cfgDaytime, now, zone, beforeWindow, 0L, 0, false, lastForcedDaytimeDate = hit!!.dateKey))
        // Spoke inside daytime window -> not triggered
        val insideWindow = ZonedDateTime.of(2026, 12, 13, 14, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertNull(evaluateWakeupDeadline(cfgDaytime, now, zone, insideWindow, 0L, 0, false, lastForcedDaytimeDate = null))
    }

    @Test
    fun conflictProtectionDelaysPauseAndRelaxationAndSupportsWithdrawal() = runBlocking {
        val store = memoryStore()
        var clock = 1_760_000_000_000L
        val tools = createOrbisSentinelTools(
            store = store,
            assistantId = assistantId,
            conversationId = conversationId,
            now = { clock },
            humanWakeupMode = { OrbisWakeupRefusalMode.CAN_REFUSE },
            globalStaleAlertHours = { 24.0 },
        ).associateBy { it.name }

        // Create agreement rule with 120-min conflict protection and 12h silence deadline
        val createRes = tools["orbis_sentinel_create"]!!.execute(buildJsonObject {
            put("type", "agreement")
            put("name", "日常约定")
            put("prompt", "想看看你在干嘛")
            put("duration_seconds", 1800)
            put("deadline_max_silence_hours", 12.0)
            put("conflict_protection_delay_minutes", 120)
        })
        val ruleId = Json.parseToJsonElement((createRes.single() as UIMessagePart.Text).text)
            .jsonObject["rule"]!!.jsonObject["rule_id"]!!.jsonPrimitive.content

        // Pausing triggers conflict protection delay instead of immediate disable
        val pauseRes = tools["orbis_sentinel_pause"]!!.execute(buildJsonObject { put("rule_id", ruleId) })
        val pauseJson = Json.parseToJsonElement((pauseRes.single() as UIMessagePart.Text).text).jsonObject
        assertEquals(true, pauseJson["delayed_by_conflict_protection"]?.jsonPrimitive?.boolean)
        assertTrue(store.get(ruleId)!!.enabled)
        assertNotNull(store.get(ruleId)!!.pendingRelaxation)

        // Cancel pending relaxation before delay elapses
        clock += 30 * 60_000L
        tools["orbis_sentinel_update"]!!.execute(buildJsonObject {
            put("rule_id", ruleId)
            put("cancel_pending_relaxation", true)
        })
        assertNull(store.get(ruleId)!!.pendingRelaxation)
        assertTrue(store.get(ruleId)!!.enabled)

        // Loosening deadline (12h -> 24h) triggers delay; advancing clock past 120m applies it
        val relaxRes = tools["orbis_sentinel_update"]!!.execute(buildJsonObject {
            put("rule_id", ruleId)
            put("deadline_max_silence_hours", 24.0)
        })
        val relaxJson = Json.parseToJsonElement((relaxRes.single() as UIMessagePart.Text).text).jsonObject
        assertEquals(true, relaxJson["delayed_by_conflict_protection"]?.jsonPrimitive?.boolean)
        assertEquals(12.0, store.get(ruleId)!!.refusalConfig!!.deadlineMaxSilenceHours!!, 0.001)

        clock += 121 * 60_000L
        assertEquals(1, store.applyDueRelaxations(clock))
        assertNull(store.get(ruleId)!!.pendingRelaxation)
        assertEquals(24.0, store.get(ruleId)!!.refusalConfig!!.deadlineMaxSilenceHours!!, 0.001)
    }

    @Test
    fun hiddenJudgmentParserEnforcesAllowedChoicesAndFormatsFacts() {
        val tier2 = setOf(HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.PAT)
        val tier3 = setOf(HiddenWakeupChoice.CONTINUE, HiddenWakeupChoice.PAT, HiddenWakeupChoice.NO_ACTION)

        assertEquals(HiddenWakeupChoice.CONTINUE, parseHiddenWakeupChoice("CONTINUE", tier2))
        assertEquals(HiddenWakeupChoice.PAT, parseHiddenWakeupChoice(" pat \n", tier2))
        // Tier 2 strictly disallows NO_ACTION
        assertNull(parseHiddenWakeupChoice("NO_ACTION", tier2))
        assertEquals(HiddenWakeupChoice.NO_ACTION, parseHiddenWakeupChoice("NO_ACTION", tier3))

        val facts = HiddenJudgmentFacts(
            nowMs = 1_760_000_000_000L,
            screenState = BodyDeviceScreen.UNLOCKED_OTHER,
            charging = true,
            lastHumanMessageMs = 1_760_000_000_000L - 95 * 60_000L,
            inQuietHours = false,
            consecutiveQuietCount = 2,
            recentAiPats = listOf(RecentAiPatSnippet(1_760_000_000_000L - 3_600_000L, "human", "别熬夜")),
            spokeSinceLastHuman = 1,
            patSinceLastHuman = 2,
            quietSinceLastHuman = 3,
            humanWakeupMode = OrbisWakeupRefusalMode.CAN_REFUSE,
            allowedChoices = tier3,
            sourceKind = "screen_unlock",
        )
        val prompt = wakeupHiddenJudgmentPrompt("她刚拿起手机", facts)
        assertTrue(prompt.contains("已解锁（在别的应用中）"))
        assertTrue(prompt.contains("正在充电"))
        assertTrue(prompt.contains("别熬夜"))
        assertTrue(prompt.contains("CONTINUE"))
        assertTrue(prompt.contains("PAT"))
        assertTrue(prompt.contains("NO_ACTION"))
    }
}
