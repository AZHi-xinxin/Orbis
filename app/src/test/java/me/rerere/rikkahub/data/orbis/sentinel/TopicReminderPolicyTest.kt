package me.rerere.rikkahub.data.orbis.sentinel
import java.time.Instant
import java.util.TimeZone
import org.junit.Test
import org.junit.Assert.*

class TopicReminderPolicyTest {
    private val binding=OrbisSentinelBinding("11111111-1111-4111-8111-111111111111","22222222-2222-4222-8222-222222222222")
    private fun time(s:String)=Instant.parse(s).toEpochMilli()
    private fun utc(block:()->Unit) {val old=TimeZone.getDefault();try{TimeZone.setDefault(TimeZone.getTimeZone("UTC"));block()}finally{TimeZone.setDefault(old)}}
    @Test fun `future random time survives restart and both parties toggling`()=utc {
        var disk:String?=null
        fun store()=OrbisSentinelRuleStore({disk},{disk=it})
        val now=time("2026-11-19T18:21:30Z")
        val first=store().configureTopicReminder(binding,true,"10:00","21:00","23:30","07:30","human",0,now){0}
        assertTrue(first.policy.dailyScheduledAtMs!!>now)
        val off=store().configureTopicReminder(binding,false,"10:00","21:00","23:30","07:30","ai",1,now+1000){error("no redraw")}
        val on=store().configureTopicReminder(binding,true,"10:00","21:00","23:30","07:30","human",2,now+2000){error("no redraw")}
        assertEquals(first.policy.dailyScheduledAtMs,on.policy.dailyScheduledAtMs);assertFalse(off.enabled)
        assertThrows(IllegalArgumentException::class.java){store().configureTopicReminder(binding,false,"10:00","21:00","23:30","07:30","ai",1,now+3000)}
        assertFalse(topicReminderEventValid(on,topicReminderMarker(first),now,now+3000))
    }
    @Test fun `late enable schedules tomorrow and quiet minutes are excluded`()=utc {
        var disk:String?=null;val store=OrbisSentinelRuleStore({disk},{disk=it})
        val now=time("2026-11-19T22:00:00Z")
        val r=store.configureTopicReminder(binding,true,"10:00","21:00","10:00","12:00","ai",0,now){0}
        assertEquals(time("2026-11-20T12:00:00Z"),r.policy.dailyScheduledAtMs)
        assertFalse(topicReminderEventValid(r,topicReminderMarker(r),now,time("2026-11-20T12:00:00Z")))
    }
    @Test fun `accepted day cannot fire twice and next zone keeps twenty hour guard`()=utc {
        var disk:String?=null;val store=OrbisSentinelRuleStore({disk},{disk=it})
        val now=time("2026-11-19T10:00:00Z")
        val r=store.configureTopicReminder(binding,true,"10:00","21:00","23:30","07:30","human",0,now){0}
        val due=r.policy.dailyScheduledAtMs!!
        assertNotNull(store.evaluateAndReserve(r.id,"one",OrbisSentinelObservation(due),randomBounded={0}))
        store.stageEventText(r.id,"one",topicReminderMarker(r));store.completeFire(r.id,"one",due)
        store.configureTopicReminder(binding,false,"10:00","21:00","23:30","07:30","ai",1,due+1)
        store.configureTopicReminder(binding,true,"10:00","21:00","23:30","07:30","human",2,due+2)
        assertNull(store.evaluateAndReserve(r.id,"two",OrbisSentinelObservation(due+60000),randomBounded={error("no redraw")}))
        TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Kiritimati"))
        val planned=planTopicReminder(store.get(r.id)!!,due+3){0}
        assertTrue(planned.policy.dailyScheduledAtMs!!-due>=20*60*60*1000L || planned.policy.dailyDate==r.policy.dailyDate)
    }
}
