package me.rerere.rikkahub.data.orbis.body

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.bodyTool
import me.rerere.rikkahub.data.orbis.activities.ActivityStorage
import me.rerere.rikkahub.data.orbis.cloudtools.CloudToolInvocationContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class BodyDeviceRulesTest {
    private class MemoryStorage : ActivityStorage {
        var text: String? = null
        override fun read(): String? = text
        override fun write(text: String) { this.text = text }
    }

    private fun min(m: Long): Long = m * 60_000L

    @Test
    fun zeroDeviceBindings_matchesLegacyBodyTimeExactly() {
        val def = BodyDefinition(
            dimensions = listOf(BodyDimension("d1", "状态", scope = "persistent", baseline = 50.0, halfLifeMinutes = 60.0)),
            absence = BodyAbsence(graceMinutes = 10, capHours = 12, perHour = mapOf("d1" to 20.0)),
            triggerMode = "auto",
        )
        val memA = MemoryStorage()
        val memB = MemoryStorage()
        var wall = 1_000_000L
        val tl = BodyDeviceTimeline.EMPTY
            .record(wall, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF, BodyDeviceMotion.STILL))
        val repoNoDevice = BodyRepository(memA, { BodyClock("p", 0, wall) })
        val repoWithTimeline = BodyRepository(memB, { BodyClock("p", 0, wall) }, { tl })
        for (r in listOf(repoNoDevice, repoWithTimeline)) {
            r.define(def, 0, "d")
            r.activate(r.snapshot().revision, "a")
            r.setRunning(true)
            r.human("c1", "m1", "hi", false)
        }
        wall += min(180)
        val vA = BodyRules.values(repoNoDevice.viewSnapshot().snapshot, "c1", def).getValue("d1")
        val vB = BodyRules.values(repoWithTimeline.viewSnapshot().snapshot, "c1", def).getValue("d1")
        assertEquals(vA, vB, 1e-12)
        // Also ensure unused optional fields are omitted from persisted JSON
        assertFalse(memA.text!!.contains("deviceEffects"))
        assertFalse(memA.text!!.contains("deviceEvents"))
    }

    @Test
    fun multiStateToOneDimension_andOneStateToMultiDimensions_noArtificialBindingCap() {
        val dims = (1..8).map { i ->
            BodyDimension("dim_$i", "维度$i", scope = "persistent", baseline = 50.0, min = 0.0, max = 100.0, halfLifeMinutes = 240.0)
        }
        val effects = mutableListOf<BodyDeviceEffect>()
        // 1) Bind 4 distinct phone states + 4 duration phases onto dim_1 (positive and negative rates)
        effects += BodyDeviceEffect("e_off_1", "dim_1", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), afterMinutes = 0.0, untilMinutes = 30.0), mode = BodyDeviceEffectMode.ADD, perHour = 12.0)
        effects += BodyDeviceEffect("e_off_2", "dim_1", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), afterMinutes = 30.0), mode = BodyDeviceEffectMode.ADD, perHour = 3.0)
        effects += BodyDeviceEffect("e_orbis", "dim_1", BodyDeviceCondition(listOf(BodyDeviceScreen.UNLOCKED_ORBIS)), mode = BodyDeviceEffectMode.ADD, perHour = -18.0)
        effects += BodyDeviceEffect("e_other", "dim_1", BodyDeviceCondition(listOf(BodyDeviceScreen.UNLOCKED_OTHER)), mode = BodyDeviceEffectMode.ADD, perHour = 24.0)
        // 2) Bind one state (screen_off) onto all 8 dimensions + 40 extra rules to verify no artificial binding cap
        dims.forEachIndexed { idx, dim ->
            effects += BodyDeviceEffect(
                id = "shared_off_${idx + 1}",
                dimension = dim.id,
                condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), charging = true),
                mode = BodyDeviceEffectMode.ADD,
                perHour = if (idx % 2 == 0) 6.0 else -6.0,
            )
        }
        repeat(40) { i ->
            effects += BodyDeviceEffect(
                id = "extra_$i",
                dimension = "dim_${(i % 8) + 1}",
                condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_ON_LOCKED), afterMinutes = i.toDouble(), untilMinutes = (i + 1).toDouble()),
                mode = BodyDeviceEffectMode.ADD,
                perHour = 1.0,
            )
        }
        val def = BodyDefinition(dimensions = dims, deviceEffects = effects, triggerMode = "auto")
        BodyRules.validate(def)
        assertTrue(def.deviceEffects.size > 50)

        val t0 = 10_000_000L
        val timeline = BodyDeviceTimeline.EMPTY
            .record(t0, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_OTHER, charging = false))
            .record(t0 + min(30), BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF, charging = true))
            .record(t0 + min(90), BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, charging = false))

        var wall = t0
        val repo = BodyRepository(MemoryStorage(), { BodyClock("p", 0, wall) }, { timeline })
        repo.define(def, 0, "d")
        repo.activate(repo.snapshot().revision, "a")
        repo.setRunning(true)

        // During unlocked_other (+24/h) dim_1 rises
        wall = t0 + min(30)
        val vAfterOther = BodyRules.values(repo.viewSnapshot().snapshot, "c1", def).getValue("dim_1")
        assertTrue("dim_1 should rise under unlocked_other: $vAfterOther", vAfterOther > 60.0)

        // During screen_off + charging: dim_3 rises (+6/h) while dim_2 falls (-6/h) simultaneously
        wall = t0 + min(90)
        val afterOff = BodyRules.values(repo.viewSnapshot().snapshot, "c1", def)
        assertTrue("dim_3 should increase: ${afterOff["dim_3"]}", afterOff.getValue("dim_3") > 53.0)
        assertTrue("dim_2 should decrease: ${afterOff["dim_2"]}", afterOff.getValue("dim_2") < 47.0)

        // During unlocked_orbis (-18/h) dim_1 falls back
        wall = t0 + min(150)
        val vAfterOrbis = BodyRules.values(repo.viewSnapshot().snapshot, "c1", def).getValue("dim_1")
        assertTrue("dim_1 should drop under unlocked_orbis: $vAfterOrbis vs ${afterOff["dim_1"]}", vAfterOrbis < afterOff.getValue("dim_1"))
    }

    @Test
    fun valueSegmentedProgressBar_exactAnalyticalSettlementMatchesStepByStepRefresh() {
        val def = BodyDefinition(
            dimensions = listOf(
                BodyDimension("mood", "心情", scope = "persistent", baseline = 50.0, min = 0.0, max = 100.0, halfLifeMinutes = 180.0),
            ),
            deviceEffects = listOf(
                // [0, 65): fast climb +45/h; [65, 85): gentle climb +12/h; [85, 100]: cool down -5/h (creates sliding equilibrium at 85!)
                BodyDeviceEffect("seg1", "mood", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF)), mode = BodyDeviceEffectMode.ADD, perHour = 45.0, minValue = 0.0, maxValue = 65.0),
                BodyDeviceEffect("seg2", "mood", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF)), mode = BodyDeviceEffectMode.ADD, perHour = 12.0, minValue = 65.0, maxValue = 85.0),
                BodyDeviceEffect("seg3", "mood", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF)), mode = BodyDeviceEffectMode.ADD, perHour = -5.0, minValue = 85.0, maxValue = 100.0, maxInclusive = true),
            ),
            triggerMode = "auto",
        )
        val t0 = 5_000_000L
        val timeline = BodyDeviceTimeline.EMPTY.record(t0, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF))

        var wallSmall = t0
        val small = BodyRepository(MemoryStorage(), { BodyClock("p", 0, wallSmall) }, { timeline })
        var wallLarge = t0
        val large = BodyRepository(MemoryStorage(), { BodyClock("p", 0, wallLarge) }, { timeline })

        for (r in listOf(small, large)) {
            r.define(def, 0, "d")
            r.activate(r.snapshot().revision, "a")
            r.setRunning(true)
        }

        // Refresh every 1 minute for 240 minutes vs settle once at 240 minutes
        for (m in 1L..240L) {
            wallSmall = t0 + min(m)
            small.refresh()
        }
        wallLarge = t0 + min(240L)
        large.refresh()

        val vSmall = small.snapshot().snapshot.persistent.getValue("mood")
        val vLarge = large.snapshot().snapshot.persistent.getValue("mood")
        assertEquals("Frequent refresh and one late settlement must match across value segments", vSmall, vLarge, 1e-6)
        // Must cross 65 (seg1 -> seg2) and not exceed the 85 sliding cap
        assertTrue("Expected value above 65 and <= 85, got $vLarge", vLarge > 65.0 && vLarge <= 85.0 + 1e-6)
    }

    @Test
    fun azhiThreeTierScenario_expressedPurelyViaObjectiveCustomRules_passesAllThreeCriteria() {
        val t0 = 20_000_000L
        val owner = UUID.randomUUID().toString()
        val chat = UUID.randomUUID().toString()
        val def = BodyDefinition(
            dimensions = listOf(
                BodyDimension("desire", "思念", scope = "persistent", baseline = 20.0, min = 0.0, max = 100.0, halfLifeMinutes = 1440.0),
            ),
            rules = listOf(
                BodyRule("return", deltas = mapOf("desire" to -5.0)),
            ),
            absence = BodyAbsence(graceMinutes = 0, capHours = 24, perHour = mapOf("desire" to 12.0)),
            deviceEffects = listOf(
                BodyDeviceEffect(
                    id = "dimmed_slow",
                    dimension = "desire",
                    condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), afterMinutes = 0.0, untilMinutes = 30.0),
                    mode = BodyDeviceEffectMode.MULTIPLY_ABSENCE,
                    factor = 0.5,
                ),
                BodyDeviceEffect(
                    id = "sleeping_slow",
                    dimension = "desire",
                    condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), motion = BodyDeviceMotion.STILL, afterMinutes = 30.0),
                    mode = BodyDeviceEffectMode.MULTIPLY_ABSENCE,
                    factor = 0.15,
                ),
            ),
            deviceEvents = listOf(
                BodyDeviceEvent(
                    id = "morning_return",
                    trigger = BodyDeviceEventTrigger.ON_ENTER,
                    condition = BodyDeviceCondition(listOf(BodyDeviceScreen.UNLOCKED_ORBIS)),
                    afterCondition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), motion = BodyDeviceMotion.STILL, afterMinutes = 30.0),
                    event = "return",
                    cooldownMinutes = 30,
                ),
            ),
            triggerMode = "auto",
        )

        var timeline = BodyDeviceTimeline.EMPTY
            .record(t0, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS))
            .record(t0 + min(1), BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF, BodyDeviceMotion.STILL))

        var wall = t0
        val repo = BodyRepository(MemoryStorage(), { BodyClock("p", 0, wall) }, { timeline })
        repo.define(def, 0, "d")
        repo.activate(repo.snapshot().revision, "a")
        repo.setRunning(true)
        repo.human(chat, "h1", "晚安", false)

        // Drive rule with AI-custom devicePolicies: dimmed x2, sleeping x8 + 240min floor
        var driveJson: String? = null
        val driveStore = BodyDriveStore({ driveJson }, { driveJson = it })
        val driveRule = BodyDriveRule(
            id = UUID.randomUUID().toString(),
            assistantId = owner,
            conversationId = chat,
            dimension = "desire",
            threshold = 22.0,
            prompt = "night check",
            cooldownMinutes = 30,
            rearm = "after_cooldown",
            devicePolicies = listOf(
                BodyDriveDevicePolicy("p_dim", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), afterMinutes = 0.0, untilMinutes = 30.0), cooldownMultiplier = 2.0),
                BodyDriveDevicePolicy("p_sleep", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), motion = BodyDeviceMotion.STILL, afterMinutes = 30.0), cooldownMultiplier = 8.0, minCooldownMinutes = 240),
            ),
        )
        driveStore.put(driveRule, driveStore.snapshot().revision, def)

        // Simulate 8 hours (480 minutes) overnight checking every 15 minutes
        var nightWakes = 0
        val startVal = BodyRules.values(repo.viewSnapshot().snapshot, chat, def).getValue("desire")
        for (m in 15L..480L step 15L) {
            wall = t0 + min(1) + min(m)
            val v = BodyRules.values(repo.viewSnapshot().snapshot, chat, def).getValue("desire")
            val r = driveStore.list(owner, chat).single()
            if (r.isDue(v, wall, timeline)) {
                val claims = driveStore.reserveBatch(listOf(r), mapOf("desire" to v), wall, timeline)
                if (claims.isNotEmpty()) {
                    driveStore.finishBatch(claims, "accepted")
                    nightWakes++
                }
            }
        }
        val morningValBeforeReturn = BodyRules.values(repo.viewSnapshot().snapshot, chat, def).getValue("desire")

        // Criterion 1: 8-hour night wakes <= 2
        assertTrue("Expected <= 2 night wakes, got $nightWakes", nightWakes <= 2)
        // Criterion 2: value did NOT zero out and STILL grew slowly (much slower than unscaled 12/h * 8h = +96)
        assertTrue("Value should still grow slowly overnight ($startVal -> $morningValBeforeReturn)", morningValBeforeReturn > startVal + 5.0)
        assertTrue("Value should grow much slower than unscaled daytime rate ($morningValBeforeReturn)", morningValBeforeReturn < 50.0)

        // Criterion 3: Morning multi-hop unlock (screen_on_locked -> unlocked_other -> unlocked_orbis) triggers `return` ONCE
        val wakeBase = t0 + min(482)
        timeline = timeline
            .record(wakeBase, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_ON_LOCKED, BodyDeviceMotion.UNKNOWN))
            .record(wakeBase + 2_000L, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_OTHER, BodyDeviceMotion.UNKNOWN))
            .record(wakeBase + 8_000L, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, BodyDeviceMotion.UNKNOWN))
        wall = wakeBase + 8_000L
        assertEquals(1, repo.syncDeviceEvents(chat))
        assertTrue(repo.snapshot().logs.any { it.event == "return" && it.conversation == chat })
        // Re-evaluating right away or switching apps briefly and returning must NOT double-fire `return`
        assertEquals(0, repo.syncDeviceEvents(chat))
        timeline = timeline
            .record(wakeBase + 60_000L, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_OTHER))
            .record(wakeBase + 90_000L, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS))
        wall = wakeBase + 90_000L
        assertEquals(0, repo.syncDeviceEvents(chat))
    }

    @Test
    fun bodyTool_acceptsCustomDeviceRulesAndExposesReadOnlyDeviceState() = runBlocking {
        val t0 = 1_000_000L
        val tl = BodyDeviceTimeline.EMPTY.record(t0, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, BodyDeviceMotion.UNKNOWN, charging = true, inCall = false))
        val repo = BodyRepository(MemoryStorage(), { BodyClock("p", 0, t0) }, { tl })
        val tool = bodyTool(conversation = "chat1", enabled = { true }, open = { repo })
        val inv = CloudToolInvocationContext(toolCallId = "call1", messageId = "msg1", conversationId = "chat1")

        val stateRes = kotlinx.coroutines.withContext(inv) {
            tool.execute(buildJsonObject { put("action", "state") })
        }.filterIsInstance<UIMessagePart.Text>().single().text
        val parsed = BodyRules.json.parseToJsonElement(stateRes).jsonObject
        assertTrue(parsed["ok"]!!.jsonPrimitive.boolean)
        val device = parsed["device"]!!.jsonObject
        assertEquals("unlocked_orbis", device["screen"]!!.jsonPrimitive.content)
        assertEquals("unknown", device["motion"]!!.jsonPrimitive.content)
        assertTrue(device["charging"]!!.jsonPrimitive.boolean)

        val draftRes = kotlinx.coroutines.withContext(
            CloudToolInvocationContext(toolCallId = "call2", messageId = "msg1", conversationId = "chat1")
        ) {
            tool.execute(BodyRules.json.parseToJsonElement(
                """
                {
                  "action": "draft",
                  "expected_revision": 0,
                  "definition": {
                    "triggerMode": "auto",
                    "dimensions": [{"id":"calm","label":"平静","scope":"persistent","baseline":50,"min":0,"max":100,"maxDelta":10,"halfLifeMinutes":120}],
                    "rules": [{"event":"back","deltas":{"calm":5}}],
                    "deviceEffects": [{
                      "id": "e1",
                      "dimension": "calm",
                      "condition": {"states":["screen_off","screen_on_locked"],"afterMinutes":15},
                      "mode": "add",
                      "perHour": 4.0,
                      "minValue": 0,
                      "maxValue": 80
                    }],
                    "deviceEvents": [{
                      "id": "ev1",
                      "trigger": "on_enter",
                      "condition": {"states":["unlocked_orbis"]},
                      "afterCondition": {"states":["screen_off"],"afterMinutes":15},
                      "event": "back",
                      "cooldownMinutes": 10
                    }]
                  }
                }
                """.trimIndent()
            ) as JsonObject)
        }.filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(draftRes, BodyRules.json.parseToJsonElement(draftRes).jsonObject["ok"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun drivePolicy_suppressesWithoutClearingArmedOrValues() {
        val t0 = 5_000_000L
        val tl = BodyDeviceTimeline.EMPTY.record(t0, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF, BodyDeviceMotion.STILL))
        val rule = BodyDriveRule(
            id = UUID.randomUUID().toString(),
            assistantId = UUID.randomUUID().toString(),
            conversationId = UUID.randomUUID().toString(),
            dimension = "energy",
            threshold = 60.0,
            prompt = "check",
            devicePolicies = listOf(
                BodyDriveDevicePolicy(
                    id = "quiet_in_call",
                    condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), motion = BodyDeviceMotion.STILL, afterMinutes = 30.0),
                    suppress = true,
                )
            ),
        )
        // Before 30 minutes: due normally
        assertTrue(rule.isDue(75.0, t0 + min(20), tl))
        // After 30 minutes: suppressed cleanly
        assertFalse(rule.isDue(75.0, t0 + min(40), tl))
        // Once screen turns on (exits condition): immediately due again with armed intact!
        val tlAwake = tl.record(t0 + min(45), BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS))
        assertTrue(rule.isDue(75.0, t0 + min(46), tlAwake))
    }

    @Test
    fun compoundAndChargingThreshold_andStackedMultiplyAbsence_distinguishTravelFromOvernightCharge() {
        val t0 = 30_000_000L
        val def = BodyDefinition(
            dimensions = listOf(
                BodyDimension("desire", "思念", scope = "persistent", baseline = 20.0, min = 0.0, max = 100.0, halfLifeMinutes = 1440.0),
            ),
            absence = BodyAbsence(graceMinutes = 0, capHours = 24, perHour = mapOf("desire" to 12.0)),
            deviceEffects = listOf(
                // Compound AND: screen_off + charging=true + afterMinutes=120 -> x0.15
                BodyDeviceEffect(
                    id = "sleep_charge",
                    dimension = "desire",
                    condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), charging = true, afterMinutes = 120.0),
                    mode = BodyDeviceEffectMode.MULTIPLY_ABSENCE,
                    factor = 0.15,
                ),
                // Stacked optional factor: screen_off + motion=still + charging=true + afterMinutes=120 -> x0.7 (total 0.105x)
                BodyDeviceEffect(
                    id = "sleep_still_stack",
                    dimension = "desire",
                    condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF), motion = BodyDeviceMotion.STILL, charging = true, afterMinutes = 120.0),
                    mode = BodyDeviceEffectMode.MULTIPLY_ABSENCE,
                    factor = 0.7,
                ),
            ),
            triggerMode = "auto",
        )
        // Travel: 4h screen_off + still, NOT charging -> neither charging rule fires (full 12/h)
        val travelTl = BodyDeviceTimeline.EMPTY
            .record(t0, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF, BodyDeviceMotion.STILL, charging = false))
        // Overnight charge: 4h screen_off + still + charging=true -> after 2h stacks to 0.15 * 0.7 = 0.105x
        val chargeTl = BodyDeviceTimeline.EMPTY
            .record(t0, BodyDeviceSnapshot(BodyDeviceScreen.SCREEN_OFF, BodyDeviceMotion.STILL, charging = true))

        var wall = t0
        val travelRepo = BodyRepository(MemoryStorage(), { BodyClock("p", 0, wall) }, { travelTl })
        val chargeRepo = BodyRepository(MemoryStorage(), { BodyClock("p", 0, wall) }, { chargeTl })
        for (r in listOf(travelRepo, chargeRepo)) {
            r.define(def, 0, "d")
            r.activate(r.snapshot().revision, "a")
            r.setRunning(true)
            r.human("c1", "h1", "hi", false)
        }
        wall = t0 + min(240)
        val vTravel = BodyRules.values(travelRepo.viewSnapshot().snapshot, "c1", def).getValue("desire")
        val vCharge = BodyRules.values(chargeRepo.viewSnapshot().snapshot, "c1", def).getValue("desire")
        assertTrue("Travel (not charging) should keep full absence rate ($vTravel vs $vCharge)", vTravel > vCharge + 15.0)
        // Exact check: first 2h identical (12/h), last 2h charge runs at 12 * 0.105 = 1.26/h
        assertTrue("Stacked factor should slow last 2h to ~1.26/h, got $vCharge", vCharge < 46.0)
    }

    @Test
    fun parseBodyDriveRule_andValidation_rejectInvalidDeviceSpecs() {
        val owner = UUID.randomUUID().toString()
        val chat = UUID.randomUUID().toString()
        val id = UUID.randomUUID().toString()
        val parsed = parseBodyDriveRule(
            BodyRules.json.parseToJsonElement(
                """
                {
                  "dimension": "desire",
                  "threshold": 50,
                  "prompt": "check",
                  "cooldownMinutes": 30,
                  "rearm": "after_cooldown",
                  "devicePolicies": [{
                    "id": "night_charge",
                    "condition": {"states": ["screen_off"], "charging": true, "afterMinutes": 120},
                    "cooldownMultiplier": 8.0,
                    "minCooldownMinutes": 240
                  }]
                }
                """.trimIndent()
            ) as JsonObject,
            owner,
            chat,
            id,
        )
        assertEquals(1, parsed.devicePolicies.size)
        assertEquals(true, parsed.devicePolicies.single().condition.charging)
        assertEquals(120.0, parsed.devicePolicies.single().condition.afterMinutes, 1e-9)

        // Reject invalid multiplier
        val err = runCatching {
            parseBodyDriveRule(
                BodyRules.json.parseToJsonElement(
                    """
                    {
                      "dimension": "desire",
                      "threshold": 50,
                      "prompt": "check",
                      "devicePolicies": [{
                        "id": "bad",
                        "condition": {"states": ["screen_off"]},
                        "cooldownMultiplier": 0.0
                      }]
                    }
                    """.trimIndent()
                ) as JsonObject,
                owner,
                chat,
                id,
            )
        }.exceptionOrNull()
        assertEquals("body_drive_policy_invalid", err?.message)

        // Reject on_exit with afterCondition and reversed value range
        val dim = BodyDimension("d1", "状态", scope = "persistent", baseline = 50.0, min = 0.0, max = 100.0, halfLifeMinutes = 60.0)
        val rangeErr = runCatching {
            BodyDeviceRules.validateEffects(
                listOf(BodyDeviceEffect("bad_rng", "d1", BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF)), minValue = 80.0, maxValue = 20.0)),
                listOf(dim),
            )
        }.exceptionOrNull()
        assertEquals("body_device_effect_range_invalid", rangeErr?.message)

        val exitErr = runCatching {
            BodyDeviceRules.validateEvents(
                listOf(
                    BodyDeviceEvent(
                        id = "bad_exit",
                        trigger = BodyDeviceEventTrigger.ON_EXIT,
                        condition = BodyDeviceCondition(listOf(BodyDeviceScreen.SCREEN_OFF)),
                        afterCondition = BodyDeviceCondition(listOf(BodyDeviceScreen.UNLOCKED_ORBIS)),
                        event = "ev",
                    )
                ),
                listOf(BodyRule("ev", mapOf("d1" to 1.0))),
            )
        }.exceptionOrNull()
        assertEquals("body_device_event_invalid", exitErr?.message)
    }

    @Test
    fun onExitDeviceEvent_firesOnceWithCooldown() {
        val t0 = 40_000_000L
        val def = BodyDefinition(
            dimensions = listOf(BodyDimension("calm", "平静", scope = "persistent", baseline = 50.0, halfLifeMinutes = 120.0)),
            rules = listOf(BodyRule("call_end", mapOf("calm" to 4.0))),
            deviceEvents = listOf(
                BodyDeviceEvent(
                    id = "after_call",
                    trigger = BodyDeviceEventTrigger.ON_EXIT,
                    condition = BodyDeviceCondition(listOf(BodyDeviceScreen.UNLOCKED_ORBIS, BodyDeviceScreen.SCREEN_OFF), inCall = true),
                    event = "call_end",
                    cooldownMinutes = 60,
                )
            ),
            triggerMode = "auto",
        )
        var tl = BodyDeviceTimeline.EMPTY
            .record(t0, BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, inCall = true))
            .record(t0 + min(10), BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, inCall = false))
        var wall = t0 + min(10)
        val repo = BodyRepository(MemoryStorage(), { BodyClock("p", 0, wall) }, { tl })
        repo.define(def, 0, "d")
        repo.activate(repo.snapshot().revision, "a")
        repo.setRunning(true)
        // Move past effectiveAt
        tl = tl
            .record(t0 + min(15), BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, inCall = true))
            .record(t0 + min(25), BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, inCall = false))
        wall = t0 + min(25)
        assertEquals(1, repo.syncDeviceEvents("c1"))
        assertEquals(0, repo.syncDeviceEvents("c1"))
        // Another call ends within 60-min cooldown -> suppressed
        tl = tl
            .record(t0 + min(30), BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, inCall = true))
            .record(t0 + min(35), BodyDeviceSnapshot(BodyDeviceScreen.UNLOCKED_ORBIS, inCall = false))
        wall = t0 + min(35)
        assertEquals(0, repo.syncDeviceEvents("c1"))
    }
}
