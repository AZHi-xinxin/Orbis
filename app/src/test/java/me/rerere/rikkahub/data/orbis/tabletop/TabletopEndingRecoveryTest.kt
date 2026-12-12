package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TabletopEndingRecoveryTest {
    private class Api:TabletopGameApi {
        override val assistantId="ai";override val room="room";override val gameKind="uno"
        var ended=false;var networkFails=false;var reads=0
        override fun pending(asAi:Boolean)=false
        override suspend fun roleImage(name:String)=""
        fun status()=buildJsonObject {put("game_kind","uno");put("stage",if(ended)"ended" else "playing");put("phase_version",if(ended)2 else 1)
            put("wake",true);put("wake_key","1:0");put("allowed_actions",buildJsonArray{add("play")})}
        override suspend fun game(path:String,body:JsonObject?,params:Map<String,String>,asAi:Boolean):JsonObject {
            if(networkFails)error("offline")
            if(path=="script_read"){reads++;return buildJsonObject {put("items",buildJsonArray{});put("has_more",false)}}
            return status()
        }
    }
    @Test fun terminalIsDeliveredWhileOldTurnAndOtherChatAreBusyWithoutReplayingActions()=runTest {
        val api=Api();val ids=mutableListOf<String>();var busy=false
        backgroundScope.launch {TabletopCompanionLoop(api,{true},{false},{busy},{"generating"},
            {id,_,_->ids.add(id);id},{},pollMs=100,retryMs=200).run()}
        runCurrent();assertEquals(1,ids.size)
        api.ended=true;busy=true;advanceTimeBy(101);runCurrent()
        assertEquals(2,ids.size);assertEquals("room:ended:2:0",ids.last())
        advanceTimeBy(1000);runCurrent();assertEquals(2,ids.size)
    }
    @Test fun failedArchiveRetriesSameCompletedSummaryAndOnlyFinishesAfterSaved()=runTest {
        val api=Api();api.ended=true;var archived=false;var writes=0;var deliveries=0;var finished=0
        val job=backgroundScope.launch {TabletopCompanionLoop(api,{true},{false},{false},{"replied"},
            {_,_,_->deliveries++;"receipt"},{},finished={finished++},pollMs=100,retryMs=200,
            archiveFinished={writes++;archived}).run()}
        runCurrent();advanceTimeBy(301);runCurrent()
        assertEquals(1,deliveries);assertEquals(0,finished);assertTrue(writes>=2);assertFalse(job.isCompleted)
        archived=true;advanceTimeBy(201);runCurrent();assertEquals(1,finished);assertEquals(1,deliveries)
    }
    @Test fun firstTerminalDeliveryUsesThePersistedRecapSnapshot()=runTest {
        val api=Api();api.ended=true;var saved:JsonObject?=null;var delivered:JsonObject?=null
        backgroundScope.launch { TabletopCompanionLoop(api,{true},{false},{false},{"generating"},
            {_,status,_->delivered=status;"receipt"},{},saveEnding={saved=it}).run() }
        runCurrent()
        assertNotNull(saved);assertEquals(saved,delivered)
        assertTrue(delivered!!.containsKey("public_recap"))
    }
    @Test fun restartUsesSavedEndingAndCompletedReceiptWhileOffline()=runTest {
        val api=Api();api.ended=true;val saved=api.status();api.networkFails=true
        var archived=0;var delivered=0
        TabletopCompanionLoop(api,{true},{false},{true},{"replied"},{_,_,_->delivered++;"new"},{},
            loadEnding={saved},restoreEnding={"old-receipt" to 3},archiveFinished={assertEquals("old-receipt",it);archived++;true}).run()
        assertEquals(1,archived);assertEquals(0,delivered)
    }
    @Test fun archiveExceptionDoesNotDiscardPendingSummary()=runTest {
        val api=Api();api.ended=true;var calls=0;var done=0
        backgroundScope.launch {TabletopCompanionLoop(api,{true},{false},{false},{"replied"},{_,_,_->"receipt"},{},
            finished={done++},pollMs=100,retryMs=200,archiveFinished={calls++;if(calls==1)error("disk");true}).run()}
        runCurrent();advanceTimeBy(101);runCurrent();assertEquals(0,done)
        advanceTimeBy(201);runCurrent();assertEquals(1,done);assertEquals(2,calls)
    }
    @Test fun terminalReceiptLookupUsesAssistantRoomPhaseAndHistory() {
        fun event(ai:String="ai",id:String="room:ended:2:3",time:Long=3)=OrbisInboxEvent(id="receipt-$time",eventId=id,source="tabletop.ai.chat",text="",wake=true,assistantId=ai,conversationId="chat",receivedAt=time,state="replied")
        val state=OrbisInboxState(events=listOf(event("other",time=9),event(id="room:ended:1:0",time=8)),
            historyReceipts=listOf(OrbisEventHistoryReceipt(event(),"hash")))
        assertEquals("receipt-3" to 3,tabletopEndingReceipt(state,"ai","room",2))
    }
    @Test fun publicRecapIsBoundedAndCannotContainHiddenPayloads() {
        val status=Json.parseToJsonElement("""{"actors":[{"id":"a","name":"甲"}]}""").jsonObject
        val events=(1..60).map {n->Json.parseToJsonElement("""{"seq":$n,"kind":"play","action":"draw","actor":"a","count":1,"hand":"HIDDEN","stock":"SECRET","text":"PRIVATE"}""").jsonObject}
        val text=cardTablePublicRecap(status,events,true)
        assertTrue(text.contains("部分记录"));assertTrue(text.contains("#60 甲：摸牌 1张"));assertFalse(text.contains("#1 "))
        for(secret in listOf("HIDDEN","SECRET","PRIVATE"))assertFalse(text.contains(secret))
    }
    @Test fun failedRecapDoesNotLoseEndingAndDeadlineIsExplicit()=runTest {
        val api=Api();api.ended=true;val status=api.status();api.networkFails=true
        val ending=cardTableEndingWithRecap(api,status)
        assertEquals(JsonPrimitive("ended"),ending["stage"]);assertTrue(ending["public_recap"].toString().contains("暂不可用"))
        val s=buildJsonObject {put("server_time",1000.0);put("deadline",1039.3)}
        assertTrue(tabletopDeadlineNotice(s).contains("40秒"));assertTrue(tabletopDeadlineNotice(s).contains("1039"))
    }
    @Test fun manualRecoveryDuringEndingBackoffStopsLoopWithoutDuplicateDelivery()=runTest {
        val api=Api();api.ended=true;val saved=api.status()
        var archiveComplete=false;var deliveries=0;var finished=0
        val reports=mutableListOf<String>()
        val job=backgroundScope.launch {
            TabletopCompanionLoop(
                api=api, enabled={true}, visible={true}, busy={false},
                eventState={"unknown"},
                deliver={_,_,_->deliveries++;"e1"},
                report={
                    reports.add(it)
                    if(it.contains("未完成")) archiveComplete=true
                },
                finished={finished++},
                now={testScheduler.currentTime}, pollMs=100, retryMs=500,
                loadEnding={saved}, restoreEnding={"e0" to 0},
                isArchiveComplete={archiveComplete},
            ).run()
        }
        runCurrent();advanceTimeBy(150);runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(0,deliveries)
        assertEquals(1,finished)
        assertTrue(reports.last().contains("已归档"))
    }
}
