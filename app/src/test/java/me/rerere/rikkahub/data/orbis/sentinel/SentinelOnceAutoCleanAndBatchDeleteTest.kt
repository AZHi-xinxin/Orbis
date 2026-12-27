package me.rerere.rikkahub.data.orbis.sentinel

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createOrbisSentinelTools
import me.rerere.rikkahub.ui.pages.orbis.cleanableSentinelReasonLabel
import me.rerere.rikkahub.ui.pages.orbis.findCleanableSentinelRules
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class SentinelOnceAutoCleanAndBatchDeleteTest {
    private val assistantId = "11111111-1111-1111-1111-111111111111"
    private val convId = "22222222-2222-2222-2222-222222222222"
    private val binding = OrbisSentinelBinding(assistantId, convId)

    private fun newStore(): OrbisSentinelRuleStore {
        var raw: String? = null
        return OrbisSentinelRuleStore(read = { raw }, write = { raw = it }, lock = Any())
    }

    private fun onceRule(
        id: String = UUID.randomUUID().toString(),
        dueAt: Long = 20_000L,
        enabled: Boolean = true,
        autoDeleteAfterFire: Boolean = false,
        name: String = "提醒喝水",
    ) = OrbisSentinelRule(
        id = id,
        assistantId = assistantId,
        conversationId = convId,
        type = OrbisSentinelType.ONCE,
        name = name,
        prompt = "该喝水啦",
        enabled = enabled,
        dueAtMs = dueAt,
        createdAtMs = 10_000L,
        updatedAtMs = 10_000L,
        scheduleSinceMs = 10_000L,
        autoDeleteAfterFire = autoDeleteAfterFire,
    )

    @Test
    fun `once rule stays disabled by default and auto-removes when human global toggle is enabled while keeping execution receipt`() {
        val store = newStore()
        val keepRule = store.create(onceRule(name = "保留一次"))
        val res1 = store.reserveFire(keepRule.id, "ev-keep-1", 20_500L)!!
        store.stageEventText(keepRule.id, res1.rule.pendingEventId!!, "该喝水啦")
        store.completeFire(keepRule.id, res1.rule.pendingEventId!!, 20_600L)
        assertNotNull(store.get(keepRule.id))
        assertFalse(store.get(keepRule.id)!!.enabled)

        // Enable human autoCleanCompletedOnce: completeFire defers physical removal until delivery settles
        // so sentinelMayDeliver() stays true for notification & queued wake delivery!
        store.setAutoCleanCompletedOnce(true)
        val autoRule = store.create(onceRule(name = "自动清理一次"))
        val res2 = store.reserveFire(autoRule.id, "ev-auto-2", 20_700L)!!
        store.stageEventText(autoRule.id, res2.rule.pendingEventId!!, "该喝水啦")
        val settled = store.completeFire(autoRule.id, res2.rule.pendingEventId!!, 20_800L)
        assertFalse(settled.enabled)
        assertEquals(20_800L, settled.lastAcceptedAtMs)
        assertEquals("ev-auto-2", settled.pendingAutoDeleteEventId)
        val pendingDeliveryEvent = me.rerere.rikkahub.data.orbis.OrbisInboxEvent(
            id = "rec-1",
            source = "native_sentinel.${autoRule.id}",
            eventId = "ev-auto-2",
            assistantId = assistantId,
            conversationId = convId,
            text = "该喝水啦",
            wake = true,
            receivedAt = 20_800L,
            occurredAt = 20_700L,
        )
        assertTrue("mayDeliver MUST stay true until delivery finishes", sentinelMayDeliver(store.refresh(), pendingDeliveryEvent))
        // Once delivery completes, finalizeAutoClean removes the rule while keeping execution history
        assertTrue(store.finalizeAutoClean(autoRule.id, "ev-auto-2"))
        assertNull("Completed ONCE rule should be removed after delivery completes", store.get(autoRule.id))
        val receipts = store.executions(ruleId = autoRule.id)
        assertEquals(1, receipts.size)
        assertEquals(OrbisSentinelExecutionStatus.ACCEPTED, receipts.single().status)
    }

    @Test
    fun `per-rule autoDeleteAfterFire defers deletion until delivery settles and keeps rule if fire was skipped`() {
        val store = newStore()
        val skippedOnce = store.create(onceRule(autoDeleteAfterFire = true, name = "被跳过"))
        val r1 = store.reserveFire(skippedOnce.id, "ev-skip-1", 20_500L)!!
        store.stageEventText(skippedOnce.id, r1.rule.pendingEventId!!, "该喝水啦")
        store.completeFire(skippedOnce.id, r1.rule.pendingEventId!!, 20_600L, skippedReason = "wake_reply_in_progress")
        assertNotNull("Skipped ONCE rule stays visible so error can be inspected", store.get(skippedOnce.id))
        assertNull(store.get(skippedOnce.id)!!.pendingAutoDeleteEventId)

        val acceptedOnce = store.create(onceRule(autoDeleteAfterFire = true, name = "成功触发"))
        val r2 = store.reserveFire(acceptedOnce.id, "ev-ok-2", 20_700L)!!
        store.stageEventText(acceptedOnce.id, r2.rule.pendingEventId!!, "该喝水啦")
        store.completeFire(acceptedOnce.id, r2.rule.pendingEventId!!, 20_800L)
        assertEquals("ev-ok-2", store.get(acceptedOnce.id)!!.pendingAutoDeleteEventId)
        val okEvent = me.rerere.rikkahub.data.orbis.OrbisInboxEvent(
            id = "rec-2",
            source = "native_sentinel.${acceptedOnce.id}",
            eventId = "ev-ok-2",
            assistantId = assistantId,
            conversationId = convId,
            text = "该喝水啦",
            wake = true,
            receivedAt = 20_800L,
            occurredAt = 20_700L,
        )
        assertTrue(sentinelMayDeliver(store.refresh(), okEvent))
        // Pausing master switch while pendingAutoDelete is active still blocks delivery!
        store.setHumanEnabled(false, 20_850L)
        assertFalse(sentinelMayDeliver(store.refresh(), okEvent))
        assertEquals(1, store.pruneCompletedAutoClean(activeInboxEventIds = emptySet()))
        assertNull(store.get(acceptedOnce.id))
        assertEquals(OrbisSentinelExecutionStatus.ACCEPTED, store.executions(ruleId = acceptedOnce.id).single().status)
    }

    @Test
    fun `tool create and read support auto_delete_after_fire only on once and retain history after auto-delete`() = runBlocking {
        val store = newStore()
        var clock = 10_000L
        val tools = createOrbisSentinelTools(store, assistantId, convId, now = { clock })
        val create = tools.first { it.name == "orbis_sentinel_create" }
        val read = tools.first { it.name == "orbis_sentinel_read" }

        val createdText = (create.execute(buildJsonObject {
            put("type", "once")
            put("name", "一次自动清")
            put("due_at_ms", 20_000L)
            put("prompt", "喝水")
            put("auto_delete_after_fire", true)
        }).single() as UIMessagePart.Text).text
        val createdJson = Json.parseToJsonElement(createdText).jsonObject
        val ruleObj = createdJson["rule"]!!.jsonObject
        val ruleId = ruleObj["rule_id"]!!.jsonPrimitive.content
        assertTrue(ruleObj["auto_delete_after_fire"]!!.jsonPrimitive.boolean)

        // Fire, finalize delivery, and verify auto-delete
        clock = 21_000L
        val res = store.reserveFire(ruleId, "ev-tool-1", clock)!!
        store.stageEventText(ruleId, res.rule.pendingEventId!!, "喝水")
        store.completeFire(ruleId, res.rule.pendingEventId!!, clock + 100L)
        assertTrue(store.finalizeAutoClean(ruleId, "ev-tool-1"))
        assertNull(store.get(ruleId))

        // Execution receipt remains queryable via orbis_sentinel_read
        val readText = (read.execute(buildJsonObject { put("rule_id", ruleId) }).single() as UIMessagePart.Text).text
        val readJson = Json.parseToJsonElement(readText).jsonObject
        assertTrue(readJson["rule_deleted"]!!.jsonPrimitive.boolean)
        assertEquals(1, readJson["total_executions"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `findCleanableSentinelRules and deleteBatch protect active rules pending events and topic reminders`() {
        val store = newStore()
        val activeRitual = store.create(OrbisSentinelRule(
            assistantId = assistantId,
            conversationId = convId,
            type = OrbisSentinelType.RITUAL,
            name = "早安问候",
            prompt = "早安",
            enabled = true,
            dailyAtLocal = "08:00",
            createdAtMs = 10_000L,
            updatedAtMs = 10_000L,
            scheduleSinceMs = 10_000L,
        ))
        val disabledRitual = store.create(OrbisSentinelRule(
            assistantId = assistantId,
            conversationId = convId,
            type = OrbisSentinelType.RITUAL,
            name = "旧晚安",
            prompt = "晚安",
            enabled = false,
            dailyAtLocal = "23:00",
            createdAtMs = 10_000L,
            updatedAtMs = 10_000L,
            scheduleSinceMs = 10_000L,
        ))
        val doneOnce = store.create(onceRule(name = "已完成一次"))
        val res = store.reserveFire(doneOnce.id, "ev-done-1", 20_500L)!!
        store.stageEventText(doneOnce.id, res.rule.pendingEventId!!, "该喝水啦")
        store.completeFire(doneOnce.id, res.rule.pendingEventId!!, 20_600L)

        val pendingOnce = store.create(onceRule(name = "投递中一次"))
        store.reserveFire(pendingOnce.id, "ev-pending-1", 20_700L)!!

        // Rescheduled ONCE rule (previously fired at 20_600, rescheduled to future 90_000 and enabled) MUST NOT be cleanable!
        val rescheduledOnce = store.create(onceRule(name = "改约未来一次"))
        val resRe = store.reserveFire(rescheduledOnce.id, "ev-re-1", 20_500L)!!
        store.stageEventText(rescheduledOnce.id, resRe.rule.pendingEventId!!, "该喝水啦")
        store.completeFire(rescheduledOnce.id, resRe.rule.pendingEventId!!, 20_600L)
        store.update(rescheduledOnce.id, binding, 25_000L) {
            it.copy(enabled = true, dueAtMs = 90_000L)
        }

        val topic = store.configureTopicReminder(binding, enabled = false, "09:00", "21:00", "23:00", "07:00", "human", 0L, 10_000L)

        val state = store.refresh()
        val cleanable = findCleanableSentinelRules(state, nowMs = 30_000L)
        assertEquals(setOf(disabledRitual.id, doneOnce.id), cleanable.map { it.id }.toSet())
        assertEquals("已完成一次性", cleanableSentinelReasonLabel(store.get(doneOnce.id)!!, state.resumedAtMs))
        assertEquals("已停用", cleanableSentinelReasonLabel(store.get(disabledRitual.id)!!, state.resumedAtMs))

        // Attempt batch delete including activeRitual, rescheduledOnce, topic reminder, pendingOnce, and an activeInbox rule
        val removed = store.deleteBatch(
            ruleIds = listOf(activeRitual.id, rescheduledOnce.id, disabledRitual.id, doneOnce.id, topic.id, pendingOnce.id),
            nowMs = 30_000L,
            activeInboxRuleIds = setOf(doneOnce.id),
        )
        assertEquals(setOf(disabledRitual.id), removed.map { it.id }.toSet())
        assertNotNull("Active recurring rule protected under lock", store.get(activeRitual.id))
        assertNotNull("Rescheduled future ONCE rule protected under lock", store.get(rescheduledOnce.id))
        assertNotNull("Rule with queued inbox delivery protected under lock", store.get(doneOnce.id))
        assertNotNull(store.get(topic.id))
        assertNotNull(store.get(pendingOnce.id))
        assertNull(store.get(disabledRitual.id))

        // Once doneOnce's inbox delivery is settled, batch delete cleans it and preserves history
        val removedDone = store.deleteBatch(listOf(doneOnce.id), nowMs = 30_000L)
        assertEquals(setOf(doneOnce.id), removedDone.map { it.id }.toSet())
        assertNull(store.get(doneOnce.id))
        assertEquals(1, store.executions(ruleId = doneOnce.id).size)
    }
}
