package me.rerere.rikkahub.data.orbis.sentinel

import me.rerere.ai.ui.HostUserAddress
import org.junit.Assert.*
import org.junit.Test

class SentinelHostUserAddressTest {
    private val address = HostUserAddress("昕昕")
    private fun rule() = OrbisSentinelRule(assistantId = "assistant", conversationId = "conversation",
        type = OrbisSentinelType.CHAT_IDLE, prompt = "  人类、用户都是这份提醒的原文。\n不要改。  ")

    @Test fun proactiveDecisionTemplatesChangeButAuthoredReminderIsByteExact() {
        val reminder = rule().prompt
        for (bodyDrive in listOf(false, true)) {
            val text = proactiveDecisionPrompt(reminder, bodyDrive, address)
            assertTrue(text.contains("<reminder_data>$reminder</reminder_data>"))
            assertTrue(text.contains(if (bodyDrive) "与昕昕的约定" else "已由昕昕启用的提醒"))
            val host = text.substringBefore("<reminder_data>") + text.substringAfter("</reminder_data>")
            assertFalse(host.contains("人类")); assertTrue(host.contains("昕昕"))
            assertTrue(proactiveDecisionPrompt(reminder, bodyDrive).contains(if (bodyDrive) "与人类的约定" else "已由人类启用的提醒"))
        }
    }

    @Test fun globalFallbackDoesNotRewriteAuthoredRulesOrObservationData() {
        val rule = rule()
        assertTrue(sentinelWakeText(rule, emittedAtMs = 100, hostAddress = address).contains(rule.prompt))
        val observation = "用户字段、人类照片墙是外部观察原文"
        assertTrue(sentinelWakeText(rule.copy(type = OrbisSentinelType.SCREEN_OBSERVATION), observation,
            emittedAtMs = 100, hostAddress = address).contains(observation))
        assertEquals("昕昕", sentinelHostAddress(rule, SentinelAddressSettings(), address).human)
        assertEquals("用户", sentinelAddress(rule, SentinelAddressSettings()))
    }

    @Test fun explicitSentinelAddressWinsOverGlobalFallbackWithoutChangingSavedValues() {
        val rule = rule().copy(customAddress = "小猫")
        assertEquals("小猫", sentinelHostAddress(rule, SentinelAddressSettings(true, "宝贝"), address).human)
        assertEquals("宝贝", sentinelHostAddress(rule.copy(customAddress = null), SentinelAddressSettings(true, "宝贝"), address).user)
        assertEquals("用户", sentinelHostAddress(rule.copy(customAddress = "用户"), SentinelAddressSettings(), address).user)
        assertEquals("小猫", rule.customAddress)
    }

    @Test fun onlyUneditedHostTopicTemplateUsesGlobalAddress() {
        val topic = rule().copy(topicReminder = true, prompt = TOPIC_REMINDER_PROMPT)
        assertTrue(sentinelWakeText(topic, emittedAtMs = 100, hostAddress = address).contains("带回来和昕昕一起玩"))
        val edited = topic.copy(prompt = TOPIC_REMINDER_PROMPT + "\n人类写的补充")
        assertTrue(sentinelWakeText(edited, emittedAtMs = 100, hostAddress = address).contains(edited.prompt))
        assertEquals(TOPIC_REMINDER_PROMPT, topic.prompt)
    }

    @Test fun locationLabelsAndLegacyDefaultArePreserved() {
        val trip = SentinelTrip("trip", "rule", "session", origin = "人类之家", destination = "用户中心")
        val job = SentinelLocationJob("event", "rule", "trip", "initial", 1_000, 1_000)
        assertEquals("定位已确认昕昕离开「人类之家」，当前对话中尚未核对到报备。",
            sentinelLocationFacts(job, trip, address.user, address))
        assertTrue(sentinelLocationFacts(job.copy(kind = "distance"), trip, address.user, address).startsWith("昕昕仍在外且已越过昕昕设定的距离"))
        assertTrue(sentinelLocationFacts(job.copy(kind = "arrival"), trip, address.user, address).contains("用户中心"))
        assertTrue(sentinelLocationFacts(job.copy(kind = "distance"), trip).startsWith("用户仍在外且已越过人类设定的距离"))
    }
}
