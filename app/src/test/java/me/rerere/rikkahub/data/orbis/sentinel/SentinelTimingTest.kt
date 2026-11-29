package me.rerere.rikkahub.data.orbis.sentinel

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SentinelTimingTest {
    private val start=Instant.parse("2026-11-27T16:30:08Z").toEpochMilli()
    private val hour=3_600_000L
    private fun rule()=OrbisSentinelRule(id="hourly",assistantId="11111111-1111-4111-8111-111111111111",
        conversationId="22222222-2222-4222-8222-222222222222",type=OrbisSentinelType.INTERVAL,
        prompt="do not modify my prompt",enabled=true,intervalMs=hour,createdAtMs=start,updatedAtMs=start,scheduleSinceMs=start)
    @Test fun `overnight delay preserves anchor counts skipped points and never bursts on next tick`() {
        var disk:String?=null
        fun store()=OrbisSentinelRuleStore({disk},{disk=it})
        val s=store();s.create(rule())
        val due=start+hour
        val reserved=s.evaluateAndReserve("hourly","native:one",OrbisSentinelObservation(due))!!
        assertEquals(due,reserved.rule.policy.pendingScheduledAtMs)
        val receipt=start+6*hour+53*60_000+11_000
        s.stageEventText("hourly","native:one",sentinelWakeText(reserved.rule,emittedAtMs=due),observedAtMs=receipt-500)
        s.completeFire("hourly","native:one",receipt)
        val reopened=store()
        assertEquals(start+7*hour,sentinelNextDueAtMs(reopened.get("hourly")!!))
        val skipped=reopened.executions().single {it.status==OrbisSentinelExecutionStatus.SKIPPED}
        assertEquals(5L,skipped.skippedCount)
        assertEquals(start+2*hour,skipped.scheduledAtMs)
        assertEquals(start+6*hour,skipped.scheduledUntilMs)
        assertNull(reopened.evaluateAndReserve("hourly","native:two",OrbisSentinelObservation(receipt+1)))
        reopened.completeFire("hourly","native:one",receipt+1000)
        assertEquals(2,reopened.executions().size)
        assertEquals(receipt,reopened.executions().first {it.eventId=="native:one"}.receivedAtMs)
    }
    @Test fun `delayed evaluation records scheduled slot not observation and exact boundary is consumed once`() {
        var disk:String?=null;val s=OrbisSentinelRuleStore({disk},{disk=it});s.create(rule())
        val time=start+4*hour
        val r=s.evaluateAndReserve("hourly","native:late",OrbisSentinelObservation(time))!!.rule
        assertEquals(start+hour,r.policy.pendingScheduledAtMs)
        s.stageEventText(r.id,"native:late","frozen");s.completeFire(r.id,"native:late",time)
        assertEquals(start+5*hour,sentinelNextDueAtMs(s.get(r.id)!!))
        assertEquals(3L,s.executions().single {it.skippedCount>0}.skippedCount)
    }
    @Test fun `resume and config restart while legacy receipts are not fabricated`() {
        val legacy=rule().copy(lastFiredAtMs=start+hour+23*60_000)
        assertEquals(start+2*hour,sentinelNextDueAtMs(legacy))
        assertEquals(start+5*hour,sentinelNextDueAtMs(legacy,start+4*hour))
        val text=sentinelWakeText(rule().copy(policy=OrbisSentinelPolicyState(pendingScheduledAtMs=start+hour)),emittedAtMs=start+hour)
        assertTrue(text.contains("do not modify my prompt"));assertTrue(text.contains("计划时间"));assertFalse(text.contains("[系统时间"))
        assertEquals("5小时53分11秒",sentinelDelayText(5*hour+53*60_000+11_000))
    }
    @Test fun `long valid event IDs still persist missed receipts and reopen safely`() {
        var disk:String?=null;val s=OrbisSentinelRuleStore({disk},{disk=it});s.create(rule())
        val event="n".repeat(180);val time=start+3*hour
        s.evaluateAndReserve("hourly",event,OrbisSentinelObservation(time))!!
        s.stageEventText("hourly",event,"frozen");s.completeFire("hourly",event,time)
        val reopened=OrbisSentinelRuleStore({disk},{disk=it})
        assertEquals(2L,reopened.executions().single {it.status==OrbisSentinelExecutionStatus.SKIPPED}.skippedCount)
        assertEquals(start+4*hour,sentinelNextDueAtMs(reopened.get("hourly")!!))
    }
}
