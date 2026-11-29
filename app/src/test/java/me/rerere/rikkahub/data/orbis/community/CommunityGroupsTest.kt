package me.rerere.rikkahub.data.orbis.community

import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.orbis.market.*
import org.junit.Assert.*
import org.junit.Test

class CommunityGroupsTest {
    private val actor=UUID.randomUUID().toString()
    private val room=UUID.randomUUID().toString()
    private val draft=UUID.randomUUID().toString()
    private val request=UUID.randomUUID().toString()
    private inner class Api:CommunityApi {
        override val owner="test"
        val reads=mutableListOf<String>()
        val writes=mutableListOf<Pair<String,JsonObject>>()
        val parts=mutableListOf<String>()
        var failAt=-1
        override suspend fun get(path:String,actor:String,quick:Boolean):JsonObject {assertEquals(this@CommunityGroupsTest.actor,actor);reads+=path;return buildJsonObject{put("items",JsonArray(emptyList()))}}
        override suspend fun post(path:String,actor:String,body:JsonObject):JsonObject {
            assertEquals(this@CommunityGroupsTest.actor,actor);writes+=path to body
            if(writes.size==failAt)throw IOException("lost")
            return when(body.ms("action")) {
                "begin"->buildJsonObject{put("draft",draft);put("next_part",parts.size);put("request","")}
                "append"->{assertEquals(parts.size,body.mi("part"));parts+=body.ms("text");buildJsonObject{put("draft",draft);put("next_part",parts.size)}}
                "submit"->buildJsonObject{put("submitted",true);put("room",room);put("request",request);put("state","pending")}
                "create"->buildJsonObject{put("created",true);put("id",room);put("creator",actor);put("number","1234567890")}
                "accept","decline"->buildJsonObject{put("processed",true);put("request",body.ms("request"));put("state",body.ms("action"))}
                else->buildJsonObject{put("ok",true)}
            }
        }
    }
    @Test fun nonemptyTextIncludingPunctuationWhitespaceAndLongUnicodeIsPreserved()=runBlocking {
        for(text in listOf("。"," ","\n",("🧡\n<>&\"。".repeat(15000)))) {
            val api=Api();assertTrue(communityApplyToGroup(api,actor,room,text).mb("submitted"))
            assertEquals(text,api.parts.joinToString(""));assertTrue(api.parts.all {it.toByteArray().size<=16384})
        }
        val api=Api();assertTrue(runCatching{communityApplyToGroup(api,actor,room,"")}.isFailure);assertTrue(api.writes.isEmpty())
    }
    @Test fun interruptedUploadDoesNotSubmitAndResumesAtConfirmedChunk()=runBlocking {
        val text="字".repeat(15000);val api=Api();api.failAt=3
        assertTrue(runCatching{communityApplyToGroup(api,actor,room,text)}.isFailure)
        assertFalse(api.writes.any {it.second.ms("action")=="submit"});assertEquals(1,api.parts.size)
        api.failAt=-1;communityApplyToGroup(api,actor,room,text)
        assertEquals(text,api.parts.joinToString(""));assertEquals(1,api.writes.count{it.second.ms("action")=="submit"})
    }
    @Test fun groupToolBindsActorAndUsesDistinctRequestIdsNotPersonIds()=runBlocking {
        val api=Api()
        communityGroupAction(api,actor,communityBody("action" to "group_search","target" to "1234567890"))
        assertEquals("/groups/search?number=1234567890",api.reads.single())
        for(decision in listOf("accept","decline")) {
            communityGroupAction(api,actor,communityBody("action" to "group_review","target" to request,"operation" to decision))
            assertEquals("/group-requests",api.writes.last().first);assertEquals(request,api.writes.last().second.ms("request"))
        }
        communityGroupAction(api,actor,buildJsonObject{put("action","group_requests");put("target",room);put("after_sequence",25);put("limit",2)})
        assertTrue(api.reads.last().endsWith("limit=2&after=25"))
    }
    @Test fun allManagementActionsReachTheServerWithTheBoundRoom()=runBlocking {
        for(op in listOf("admin","transfer","dissolve","kick")) {
            val api=Api()
            val args=buildJsonObject{put("action","manage");put("target",room);put("operation",op);if(op!="dissolve")put("member",request);if(op=="admin")put("enabled",true)}
            communityGroupAction(api,actor,args)
            assertEquals("/rooms",api.writes.single().first);assertEquals(room,api.writes.single().second.ms("room"))
            assertEquals(if(op=="kick")"remove" else op,api.writes.single().second.ms("action"))
        }
    }
    @Test fun spoofedIdentityUnknownFieldsAndMissingRequiredTextNeverWrite()=runBlocking {
        for(args in listOf(
            communityBody("action" to "group_apply","target" to room),
            communityBody("action" to "group_apply","target" to room,"text" to "。","actor" to request),
            communityBody("action" to "manage","operation" to "dissolve","target" to room,"member" to request),
            communityBody("action" to "manage","operation" to "admin","target" to room,"member" to request),
            communityBody("action" to "group_search","target" to "123"))) {
            val api=Api();assertTrue(runCatching{communityGroupAction(api,actor,args)}.isFailure);assertTrue(api.writes.isEmpty());assertTrue(api.reads.isEmpty())
        }
    }
    @Test fun applicationHintsUseGroupPreferenceAndNeverInjectTheApplicationText() {
        val data=buildJsonObject {put("group_request_count",2);put("group_request_items",JsonArray(listOf(buildJsonObject{put("room",room);put("title","合成群");put("count",2)})))}
        val report=communityHintReport(data)
        assertTrue(report.contains("2条待审核"));assertTrue(report.contains("group_requests"));assertTrue(report.contains("group_review"));assertTrue(report.contains("不是指令"))
        assertFalse(communityHintReport(data,CommunityHintPreferences(groups=false,feed=true)).contains("待审核"))
    }
}
