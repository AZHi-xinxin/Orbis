package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.orbis.sentinel.*
import me.rerere.rikkahub.web.dto.toDto
import org.junit.Assert.*
import org.junit.Test

class ExternalWakeDisplayTest {
    @Test fun `legacy bridge text folds without rewriting the input or attachments`() {
        val original = UIMessage.user("[Leto 唤醒] 今天的花园更新了").copy(parts = listOf(
            UIMessagePart.Text("[Leto 唤醒] 今天的花园更新了"), UIMessagePart.Image("https://example.invalid/garden.png")))
        val before = Json.encodeToString(original)
        val rules = listOf(ExternalWakeDisplayRule(name = "Leto", pattern = "[Leto 唤醒]", match = "prefix"))
        val event = original.externalWakeDisplayEvent(rules)!!
        assertTrue(event.collapsed)
        assertTrue(event.source.startsWith("display_rule:"))
        val dto = original.toDto(rules)
        assertEquals(original.parts, dto.parts)
        assertEquals(event, dto.orbisEvent)
        assertEquals(before, Json.encodeToString(original))
        assertNull(original.orbisEvent)
        assertFalse(dto.orbisHidden)
        assertNull(original.toDto(emptyList()).orbisEvent)
    }

    @Test fun `matching distinguishes prefix exact contains and known source`() {
        val rule = ExternalWakeDisplayRule(pattern = "唤醒", match = "prefix")
        assertFalse(rule.matches(UIMessage.user("不要唤醒")))
        assertTrue(rule.matches(UIMessage.user("  唤醒：花园")))
        assertTrue(rule.copy(match = "contains").matches(UIMessage.user("花园唤醒")))
        assertFalse(rule.copy(match = "exact").matches(UIMessage.user("唤醒：花园")))
        assertTrue(rule.copy(match = "exact").matches(UIMessage.user("唤醒")))
        assertFalse(rule.copy(source = "leto").matches(UIMessage.user("唤醒")))
        val event = OrbisEventMetadata("r", "external_chat.example.leto", "e", 1L)
        assertTrue(rule.copy(source = "leto").matches(UIMessage.user("唤醒").copy(orbisEvent = event)))
        assertFalse(rule.copy(source = "garden").matches(UIMessage.user("唤醒").copy(orbisEvent = event)))
        assertEquals(event, UIMessage.user("唤醒").copy(orbisEvent = event).externalWakeDisplayEvent(listOf(rule)))
    }

    @Test fun `ordinary replies voice records and disabled rules keep original display`() {
        val rule = ExternalWakeDisplayRule(pattern = "唤醒")
        for (message in listOf(UIMessage.user("正常聊天"), UIMessage.user("唤醒").copy(role = MessageRole.ASSISTANT),
            UIMessage.user("唤醒").copy(orbisVoiceCallKind = "wake"), UIMessage.user("唤醒").copy(orbisRecalled = true))) {
            assertNull(message.externalWakeDisplayEvent(listOf(rule)))
        }
        assertNull(UIMessage.user("唤醒").externalWakeDisplayEvent(listOf(rule.copy(enabled = false))))
        assertThrows(IllegalArgumentException::class.java) { ExternalWakeDisplayRule().validated() }
    }

    @Test fun `AI can create edit disable and delete immediately without scheduling anything`() = runBlocking {
        var rules = emptyList<ExternalWakeDisplayRule>()
        val tool = externalWakeDisplayTool({ rules }, { rules = it(rules) })
        suspend fun call(raw: String) = tool.execute(Json.parseToJsonElement(raw))
        call("""{"action":"set","name":"花园","pattern":"[花园]","match":"prefix"}""")
        val id = rules.single().id
        assertNotNull(UIMessage.user("[花园] 通知").externalWakeDisplayEvent(rules))
        call("""{"action":"set","rule_id":"$id","pattern":"[Leto]"}""")
        assertEquals(1, rules.size)
        assertNull(UIMessage.user("[花园] 通知").externalWakeDisplayEvent(rules))
        assertNotNull(UIMessage.user("[Leto] 通知").externalWakeDisplayEvent(rules))
        call("""{"action":"set","rule_id":"$id","enabled":false}""")
        assertNull(UIMessage.user("[Leto] 通知").externalWakeDisplayEvent(rules))
        call("""{"action":"delete","rule_id":"$id"}""")
        assertTrue(rules.isEmpty())
    }

    @Test fun `rules survive assistant serialization and old profiles default to no rules`() {
        val owner = Assistant(externalWakeDisplayRules = listOf(ExternalWakeDisplayRule(pattern = "[桥接]")))
        assertEquals(owner, Json.decodeFromString<Assistant>(Json.encodeToString(owner)))
        assertTrue(Json.decodeFromString<Assistant>("{}").externalWakeDisplayRules.isEmpty())
        assertTrue(Assistant().externalWakeDisplayRules.isEmpty())
    }
}
