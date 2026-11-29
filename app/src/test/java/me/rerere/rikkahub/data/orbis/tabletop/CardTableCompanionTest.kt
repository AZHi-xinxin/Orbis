package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CardTableCompanionTest {
    private class Api(override val gameKind:String="uno"):TabletopGameApi {
        override val assistantId="original"
        override val room="cards-room"
        var turn=1;var wake=true;var stage="playing";var restored=0;var reconciled=0
        val calls=mutableListOf<Pair<Boolean,JsonObject?>>()
        override var latestStatus=buildJsonObject{}
        override fun pending(asAi:Boolean)=false
        override suspend fun restoreConnection(){restored++}
        override suspend fun reconcilePending(){reconciled++}
        override suspend fun roleImage(name:String):String=error("not used")
        override suspend fun game(path:String,body:JsonObject?,params:Map<String,String>,asAi:Boolean):JsonObject {
            calls.add(asAi to body)
            fun status()=buildJsonObject {
                put("game_kind",gameKind);put("id",room);put("room",room);put("stage",stage)
                put("phase_version",turn);put("wake",wake);put("wake_key","$turn:0");put("observer",false)
                put("allowed_actions",buildJsonArray{if(wake)add(if(stage=="lobby")"ready" else "play")})
                put("continuation",if(wake)"act" else "yield_to_sentinel")
            }
            if(body?.get("action")==JsonPrimitive("play"))turn++
            latestStatus=status()
            return if(body==null)latestStatus else buildJsonObject{put("ok",true);put("status",latestStatus)}
        }
    }
    @Test fun threeGamesUseOriginalAssistantToolsAndSeparateNames()=runTest {
        for(kind in CARD_TABLE_GAMES){
            val api=Api(kind);val tools=tabletopTools(api,false){}
            assertEquals(setOf("${kind}_status","${kind}_read","${kind}_act","${kind}_reconnect"),tools.map{it.name}.toSet())
            val act=tools.single{it.name=="${kind}_act"}
            repeat(2){act.execute(buildJsonObject{put("action","play");put("task_id","r:$it");put("cards",buildJsonArray{add("red:1:0")})})}
            assertEquals(3,api.turn);assertTrue(api.calls.all{it.first});assertEquals(2,api.calls.map{it.second!!["request_id"]}.toSet().size)
            tools.single{it.name=="${kind}_reconnect"}.execute(buildJsonObject{});assertEquals(1,api.restored);assertEquals(1,api.reconciled)
        }
    }
    @Test fun pendingGenerationSuppressesWakeUntilItYields()=runTest {
        val api=Api();val ids=mutableListOf<String>();var busy=false;var eventState="generating"
        backgroundScope.launch {TabletopCompanionLoop(api,{true},{false},{busy},{eventState},{id,_,_->ids.add(id);"event"},{},now={testScheduler.currentTime},pollMs=100).run()}
        advanceTimeBy(200);runCurrent();assertEquals(1,ids.size)
        // Two actions in one generation must not cause another generation while pending.
        api.turn=3;advanceTimeBy(300);runCurrent();assertEquals(1,ids.size)
        api.wake=false;eventState="replied";advanceTimeBy(300);runCurrent();assertEquals(1,ids.size)
        api.turn=4;api.wake=true;advanceTimeBy(200);runCurrent();assertEquals(2,ids.size)
        assertTrue(cardTableEventMatchesTurn(ids.last(),api.room,api.latestStatus))
        assertFalse(cardTableEventMatchesTurn(ids.first(),api.room,api.latestStatus))
    }
    @Test fun lobbyReadyWakesButObserverAndPausedNeverDo()=runTest {
        val api=Api("mahjong");api.stage="lobby";val s=api.game("script_status",asAi=true)
        assertTrue(cardTableCanWake(s))
        assertFalse(cardTableCanWake(JsonObject(s+("observer" to JsonPrimitive(true)))))
        assertFalse(cardTableCanWake(JsonObject(s+("paused" to JsonPrimitive("等待恢复")))))
        assertTrue(cardTablePrompt("uno").contains("yield_to_sentinel"))
    }
    @Test fun durableEndingContainsNoPrivateHandsAndKeepsGameKind()=runTest {
        for(kind in CARD_TABLE_GAMES){
            val s=buildJsonObject{put("game_kind",kind);put("stage","ended");put("hand","secret");put("board",buildJsonObject{put("stock","secret")});put("actors",buildJsonArray{});put("result",buildJsonObject{put("reason","finished")})}
            val api=savedTabletopEndingApi("a","r",s)
            assertEquals(kind,api.gameKind);assertFalse(api.latestStatus.toString().contains("secret"))
            assertEquals(JsonPrimitive(true),api.game("script_pass",buildJsonObject{put("action","leave")},asAi=true)["left"])
        }
    }
    @Test fun newOptionDoesNotReinterpretSavedGameOptions(){
        assertEquals(LocalToolOption.HeartPrison,Json.decodeFromString<LocalToolOption>("""{"type":"orbis_heartprison"}"""))
        assertEquals(LocalToolOption.CardTable,Json.decodeFromString<LocalToolOption>("""{"type":"orbis_cardtable"}"""))
    }
}
