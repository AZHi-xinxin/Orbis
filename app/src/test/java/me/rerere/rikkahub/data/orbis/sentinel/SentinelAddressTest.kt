package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class SentinelAddressTest {
    private fun rule() = OrbisSentinelRule(id = "address-rule",
        assistantId = "00000000-0000-4000-8000-000000000001",
        conversationId = "00000000-0000-4000-8000-000000000002",
        type = OrbisSentinelType.CHAT_IDLE, prompt = "  用户回来了吗？\n用户的原文  ",
        thresholdMs = 120_000, enabled = true, createdAtMs = 1_000)

    @Test fun legacyStateKeepsDefaultAndRuleOverrideSurvivesGlobalOff() {
        val old = Json.decodeFromString<OrbisSentinelState>("{}").addressSettings
        assertEquals("用户", sentinelAddress(rule(), old))
        val custom = SentinelAddressSettings(true, "昕昕")
        assertEquals("昕昕", sentinelAddress(rule(), custom))
        assertEquals("小猫", sentinelAddress(rule().copy(customAddress = "小猫"), custom))
        assertEquals("小猫", sentinelAddress(rule().copy(customAddress = "小猫"), custom.copy(enabled = false)))
        assertEquals("用户", sentinelAddress(rule().copy(customAddress = "用户"), custom))
    }

    @Test fun outgoingTemplatesUseAddressWhileSavedPromptAndFactsRemainExact() {
        val rule = rule(); val original = rule.prompt
        val text = sentinelWakeText(rule, emittedAtMs = 2_000, addressSettings = SentinelAddressSettings(true, "昕昕"))
        assertTrue(text.contains("  昕昕回来了吗？\n昕昕的原文  "))
        assertEquals(original, rule.prompt)
        val fact = "原始观察数据：用户名字段、用户输入的文件名"
        assertTrue(sentinelWakeText(rule.copy(type = OrbisSentinelType.SCREEN_OBSERVATION, prompt = ""), fact,
            emittedAtMs = 2_000, addressSettings = SentinelAddressSettings(true, "昕昕")).contains(fact))
        val literal = "A$\\用户"
        assertEquals(literal + literal, renderSentinelAddressTemplate("用户用户", literal))
    }

    @Test fun globalAndRuleAddressEditsNeverRewriteFrozenOutboxOrMoveSchedule() {
        var persisted: String? = null
        val store = OrbisSentinelRuleStore(read = { persisted }, write = { persisted = it }, lock = Any())
        val rule = store.create(rule())
        store.reserveFire(rule.id, "event", 2_000)
        store.stageEventText(rule.id, "event", "用户原始待发正文")
        val before = store.refresh()
        store.setHumanAddress(true, "昕昕")
        assertEquals(before.copy(addressSettings = SentinelAddressSettings(true, "昕昕")), store.refresh())
        store.setRuleAddress(rule.id, rule.binding, "小猫")
        assertEquals(before.rules.single().copy(customAddress = "小猫"), store.get(rule.id))
        assertEquals(before.executions, store.refresh().executions)
        assertEquals("用户原始待发正文", store.get(rule.id)!!.pendingText)
        val reopened = OrbisSentinelRuleStore(read = { persisted }, write = { persisted = it }, lock = Any())
        assertEquals("小猫", sentinelAddress(reopened.get(rule.id), reopened.refresh().addressSettings))
        reopened.setRuleAddress(rule.id, rule.binding, null)
        assertEquals("昕昕", sentinelAddress(reopened.get(rule.id), reopened.refresh().addressSettings))
    }

    @Test fun rejectedValuesAndForeignOwnershipMakeNoWrites() {
        var persisted: String? = null
        val store = OrbisSentinelRuleStore(read = { persisted }, write = { persisted = it }, lock = Any())
        val rule = store.create(rule()); val before = persisted
        for (name in listOf("", "   ", "a\nb", "a\rb", "a\tb", "a\u2028b", "字".repeat(41))) {
            assertTrue(runCatching { store.setHumanAddress(true, name) }.isFailure)
            assertEquals(before, persisted)
        }
        assertTrue(runCatching { store.setRuleAddress(rule.id, rule.binding.copy(assistantId = rule.conversationId), "小猫") }.isFailure)
        assertEquals(before, persisted)
        validateSentinelAddress("🐱".repeat(40))
    }

    @Test fun locationSubjectChangesButPlaceNamesAndRecordedFactsDoNot() {
        val trip = SentinelTrip("trip", "rule", "session", origin = "用户之家", destination = "用户中心")
        val job = SentinelLocationJob("event", "rule", "trip", "initial", 1_000, 1_000)
        assertEquals("定位已确认昕昕离开「用户之家」，当前对话中尚未核对到报备。", sentinelLocationFacts(job, trip, "昕昕"))
        assertEquals("小猫已到达「用户中心」。", sentinelLocationFacts(job.copy(kind = "arrival"), trip, "小猫"))
        assertEquals("用户已到达「用户中心」。", sentinelLocationFacts(job.copy(kind = "arrival"), trip))
        assertEquals("用户之家", trip.origin)
    }

    @Test fun failedPersistenceNeverPublishesSavedPreference() {
        var persisted: String? = null
        var refuse = false
        val store = OrbisSentinelRuleStore(read = { persisted }, write = { if (refuse) error("synthetic_io") else persisted = it }, lock = Any())
        store.create(rule()); val before = store.state.value
        refuse = true
        assertTrue(runCatching { store.setHumanAddress(true, "昕昕") }.isFailure)
        assertEquals(before, store.state.value)
    }
}
