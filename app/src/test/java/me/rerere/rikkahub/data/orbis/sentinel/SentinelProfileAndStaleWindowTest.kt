package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisSentinelTools
import me.rerere.rikkahub.data.orbis.body.BodyDefinition
import me.rerere.rikkahub.data.orbis.body.BodyDimension
import me.rerere.rikkahub.data.orbis.body.BodyDriveRule
import me.rerere.rikkahub.data.orbis.body.BodyDriveStore
import me.rerere.rikkahub.ui.pages.orbis.buildSentinelProfileGroupSummaries
import me.rerere.rikkahub.ui.pages.orbis.findStaleWindowSentinelSummaries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class SentinelProfileAndStaleWindowTest {

    private val aiA = UUID.randomUUID().toString()
    private val aiB = UUID.randomUUID().toString()
    private val oldWin = UUID.randomUUID().toString()
    private val mainWin = UUID.randomUUID().toString()
    private val otherWin = UUID.randomUUID().toString()

    @Test
    fun switchProfileGroupIsMutuallyExclusivePreservesUntaggedAndIsolatesAssistants() {
        var disk: String? = null
        val store = OrbisSentinelRuleStore(read = { disk }, write = { disk = it })
        val now = 1_798_000_000_000L

        val early1 = store.create(
            OrbisSentinelRule(
                assistantId = aiA, conversationId = mainWin, type = OrbisSentinelType.RITUAL,
                name = "早起问安", prompt = "早安", dailyAtLocal = "07:00",
                enabled = true, createdAtMs = now, profileGroup = "早睡套组",
            )
        )
        val late1 = store.create(
            OrbisSentinelRule(
                assistantId = aiA, conversationId = mainWin, type = OrbisSentinelType.RITUAL,
                name = "熬夜问安", prompt = "中午好", dailyAtLocal = "11:00",
                enabled = false, createdAtMs = now, profileGroup = "熬夜套组",
            )
        )
        val alwaysOn = store.create(
            OrbisSentinelRule(
                assistantId = aiA, conversationId = mainWin, type = OrbisSentinelType.LOW_BATTERY,
                name = "低电量常驻", prompt = "", enabled = true, createdAtMs = now,
                profileGroup = null,
            )
        )
        val otherAiRule = store.create(
            OrbisSentinelRule(
                assistantId = aiB, conversationId = otherWin, type = OrbisSentinelType.RITUAL,
                name = "其他助手早睡", prompt = "早安", dailyAtLocal = "07:30",
                enabled = true, createdAtMs = now, profileGroup = "早睡套组",
            )
        )

        val result = store.switchProfileGroup(aiA, "熬夜套组", now + 10_000L)
        assertEquals("熬夜套组", result.activeGroup)
        assertEquals(1, result.enabledCount)
        assertEquals(1, result.disabledCount)
        assertEquals(1, result.untouchedCount)
        assertTrue(result.skippedExpiredOnceIds.isEmpty())

        assertFalse(store.get(early1.id)!!.enabled)
        assertTrue(store.get(late1.id)!!.enabled)
        assertTrue("Untagged rule must stay enabled", store.get(alwaysOn.id)!!.enabled)
        assertTrue("Other assistant rule must not be affected", store.get(otherAiRule.id)!!.enabled)

        // Legacy rules without profileGroup omit the field on disk and still reload cleanly.
        assertFalse(disk!!.contains("\"profileGroup\":null"))
        val reopened = OrbisSentinelRuleStore(read = { disk }, write = { disk = it })
        assertEquals("熬夜套组", reopened.get(late1.id)!!.profileGroup)
        assertNull(reopened.get(alwaysOn.id)!!.profileGroup)

        // Invalid profileGroup with newline must be rejected.
        assertThrows(IllegalArgumentException::class.java) {
            store.create(
                OrbisSentinelRule(
                    assistantId = aiA, conversationId = mainWin, type = OrbisSentinelType.RITUAL,
                    name = "坏套组", prompt = "hi", dailyAtLocal = "08:00",
                    enabled = true, createdAtMs = now, profileGroup = "bad\nline",
                )
            )
        }
    }

    @Test
    fun sentinelToolsExposeProfileGroupAndSummaryInList() = runBlocking {
        var disk: String? = null
        val store = OrbisSentinelRuleStore(read = { disk }, write = { disk = it })
        val tools = createOrbisSentinelTools(store, aiA, mainWin).associateBy { it.name }

        val createdText = tools.getValue("orbis_sentinel_create").execute(
            buildJsonObject {
                put("type", "ritual")
                put("name", "工作日早安")
                put("daily_at_local", "07:30")
                put("prompt", "该起床了")
                put("profile_group", "工作日")
            }
        ).filterIsInstance<UIMessagePart.Text>().single().text
        val created = Json.parseToJsonElement(createdText).jsonObject
        val ruleId = created["rule"]!!.jsonObject["rule_id"]!!.jsonPrimitive.content
        assertEquals("工作日", created["rule"]!!.jsonObject["profile_group"]!!.jsonPrimitive.content)

        val listedText = tools.getValue("orbis_sentinel_list").execute(buildJsonObject {})
            .filterIsInstance<UIMessagePart.Text>().single().text
        val listed = Json.parseToJsonElement(listedText).jsonObject
        assertEquals(1, listed["profile_groups"]!!.jsonObject["工作日"]!!.jsonObject["enabled"]!!.jsonPrimitive.content.toInt())

        // Clearing profile_group with empty string works cleanly.
        val updatedText = tools.getValue("orbis_sentinel_update").execute(
            buildJsonObject {
                put("rule_id", ruleId)
                put("profile_group", "")
            }
        ).filterIsInstance<UIMessagePart.Text>().single().text
        val updatedRule = Json.parseToJsonElement(updatedText).jsonObject["rule"]!!.jsonObject
        assertFalse("profile_group" in updatedRule)
    }

    @Test
    fun staleWindowAndProfileGroupPresentationHelpersFilterAccurately() {
        val staleRule = OrbisSentinelRule(
            assistantId = aiA, conversationId = oldWin, type = OrbisSentinelType.RITUAL,
            name = "旧窗早安", prompt = "hi", dailyAtLocal = "08:00", enabled = true, profileGroup = "早睡",
        )
        val disabledStale = OrbisSentinelRule(
            assistantId = aiA, conversationId = oldWin, type = OrbisSentinelType.RITUAL,
            name = "已停用旧窗", prompt = "hi", dailyAtLocal = "09:00", enabled = false, profileGroup = "熬夜",
        )
        val pluginStale = OrbisSentinelRule(
            assistantId = aiA, conversationId = oldWin, type = OrbisSentinelType.RITUAL,
            name = "插件规则", prompt = "hi", dailyAtLocal = "10:00", enabled = true,
            plugin = OrbisSentinelPlugin("p", "h", "perm"),
        )
        val mainRule = OrbisSentinelRule(
            assistantId = aiA, conversationId = mainWin, type = OrbisSentinelType.RITUAL,
            name = "主窗规则", prompt = "hi", dailyAtLocal = "11:00", enabled = true, profileGroup = "早睡",
        )

        val stale = findStaleWindowSentinelSummaries(
            rules = listOf(staleRule, disabledStale, pluginStale, mainRule),
            primaryConversationByAssistant = mapOf(aiA to mainWin),
        )
        assertEquals(1, stale.size)
        assertEquals(listOf(staleRule.id), stale.single().staleRules.map { it.id })

        val profiles = buildSentinelProfileGroupSummaries(listOf(staleRule, disabledStale, mainRule))
        val aiGroups = profiles.getValue(aiA).associateBy { it.groupName }
        assertEquals(2, aiGroups.getValue("早睡").enabledCount)
        assertTrue(aiGroups.getValue("早睡").allEnabled)
        assertEquals(0, aiGroups.getValue("熬夜").enabledCount)
        assertFalse(aiGroups.getValue("熬夜").allEnabled)
    }

    @Test
    fun bodyDriveStoreRebindConversationMigratesOnlyOwnedEnabledDrivesAtomically() {
        var disk: String? = null
        val store = BodyDriveStore(read = { disk }, write = { disk = it })
        val def = BodyDefinition(listOf(BodyDimension("energy", "精力")))

        val activeOld = store.put(
            BodyDriveRule(
                id = UUID.randomUUID().toString(), assistantId = aiA, conversationId = oldWin,
                dimension = "energy", threshold = 70.0, prompt = "秘密驱动正文", enabled = true,
            ),
            expected = 0,
            definition = def,
        )
        val disabledOld = store.put(
            BodyDriveRule(
                id = UUID.randomUUID().toString(), assistantId = aiA, conversationId = oldWin,
                dimension = "energy", threshold = 80.0, prompt = "停用驱动", enabled = false,
            ),
            expected = 1,
            definition = def,
        )
        val foreignDrive = store.put(
            BodyDriveRule(
                id = UUID.randomUUID().toString(), assistantId = aiB, conversationId = oldWin,
                dimension = "energy", threshold = 60.0, prompt = "别家助手驱动", enabled = true,
            ),
            expected = 2,
            definition = def,
        )

        val moved = store.rebindConversation(owner = aiA, targetConversationId = mainWin, enabledOnly = true)
        assertEquals(1, moved)
        assertEquals(mainWin, store.get(activeOld.id)!!.conversationId)
        assertEquals("秘密驱动正文", store.get(activeOld.id)!!.prompt)
        assertEquals(oldWin, store.get(disabledOld.id)!!.conversationId)
        assertEquals(oldWin, store.get(foreignDrive.id)!!.conversationId)
    }

    @Test
    fun bodyDriveRebindPreservesAfterResetDisarmedStateAndSupportsRuleIdScoping() {
        var disk: String? = null
        val store = BodyDriveStore(read = { disk }, write = { disk = it })
        val def = BodyDefinition(listOf(BodyDimension("energy", "精力")))
        val now = 1_800_000_000_000L

        val drive = store.put(
            BodyDriveRule(
                id = UUID.randomUUID().toString(), assistantId = aiA, conversationId = oldWin,
                dimension = "energy", threshold = 70.0, prompt = "累了想歇会儿",
                rearm = "after_reset", cooldownMinutes = 0, enabled = true,
            ),
            expected = 0,
            definition = def,
        )
        val extraOld = store.put(
            BodyDriveRule(
                id = UUID.randomUUID().toString(), assistantId = aiA, conversationId = oldWin,
                dimension = "energy", threshold = 85.0, prompt = "新增的另一条",
                rearm = "after_reset", cooldownMinutes = 0, enabled = true,
            ),
            expected = 1,
            definition = def,
        )

        // Fire at value 80 -> armed becomes false.
        val reserved = store.reserve(drive.id, 80.0, now)
        assertTrue(reserved != null)
        assertTrue(store.finish(reserved!!, "accepted"))
        assertFalse(store.get(drive.id)!!.armed)
        assertEquals(null, store.reserve(drive.id, 80.0, now + 200L))

        // Hardening #4 (Axu 15360): migrate ONLY drive.id -> preserves armed=false AND leaves extraOld untouched!
        val moved = store.rebindConversation(
            owner = aiA,
            targetConversationId = mainWin,
            enabledOnly = true,
            ruleIds = setOf(drive.id),
        )
        assertEquals(1, moved)
        assertEquals(mainWin, store.get(drive.id)!!.conversationId)
        assertEquals(oldWin, store.get(extraOld.id)!!.conversationId)
        assertFalse("Migration must preserve disarmed after_reset state", store.get(drive.id)!!.armed)
        assertEquals(
            "Same value 80 after migration must NOT re-fire immediately",
            null,
            store.reserve(drive.id, 80.0, now + 300L),
        )
        // Dropping below threshold (50 < 70) rearms it, then crossing 80 again may fire!
        assertEquals(null, store.reserve(drive.id, 50.0, now + 350L))
        assertTrue(store.get(drive.id)!!.armed)
        assertTrue(store.reserve(drive.id, 80.0, now + 400L) != null)
    }

    @Test
    fun switchProfileGroupPreflightRejectsMissingOrAllExpiredOnceWithoutDisablingActiveGroup() {
        var disk: String? = null
        val store = OrbisSentinelRuleStore(read = { disk }, write = { disk = it })
        val now = 1_800_000_000_000L

        val activeA = store.create(
            OrbisSentinelRule(
                assistantId = aiA, conversationId = mainWin, type = OrbisSentinelType.RITUAL,
                name = "套组A有效", prompt = "hi", dailyAtLocal = "08:00",
                enabled = true, createdAtMs = now, profileGroup = "套组A",
            )
        )
        // Group B has ONLY an unfired ONCE rule whose dueAtMs already expired while disabled!
        val expiredOnceB = store.create(
            OrbisSentinelRule(
                assistantId = aiA, conversationId = mainWin, type = OrbisSentinelType.ONCE,
                name = "套组B过期一次性", prompt = "late", dueAtMs = now + 5_000L,
                enabled = false, createdAtMs = now, profileGroup = "套组B",
            )
        )
        val later = now + 60_000L

        // 1. Switch to non-existent group -> clean no-op, activeA remains enabled!
        val missingRes = store.switchProfileGroup(aiA, "不存在的套组", later)
        assertFalse(missingRes.switched)
        assertEquals(0, missingRes.enabledCount)
        assertEquals(0, missingRes.disabledCount)
        assertTrue(store.get(activeA.id)!!.enabled)

        // 2. Switch to group B whose only rule is an expired ONCE -> clean no-op, activeA remains enabled!
        val expiredRes = store.switchProfileGroup(aiA, "套组B", later)
        assertFalse(expiredRes.switched)
        assertEquals(0, expiredRes.enabledCount)
        assertEquals(0, expiredRes.disabledCount)
        assertEquals(listOf(expiredOnceB.id), expiredRes.skippedExpiredOnceIds)
        assertTrue("Active group A must NOT be disabled when target group has only expired ONCE", store.get(activeA.id)!!.enabled)
        assertFalse(store.get(expiredOnceB.id)!!.enabled)
    }
}
