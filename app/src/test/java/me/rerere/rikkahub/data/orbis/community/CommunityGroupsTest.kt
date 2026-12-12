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
        val queries=mutableListOf<Pair<String,JsonObject>>()
        val writes=mutableListOf<Pair<String,JsonObject>>()
        val parts=mutableListOf<String>()
        var failAt=-1
        var openSubmit=false
        override suspend fun get(path:String,actor:String,quick:Boolean):JsonObject {assertEquals(this@CommunityGroupsTest.actor,actor);reads+=path;return buildJsonObject{put("items",JsonArray(emptyList()))}}
        override suspend fun query(path:String,actor:String,body:JsonObject):JsonObject {assertEquals(this@CommunityGroupsTest.actor,actor);queries+=path to body;return buildJsonObject{put("items",JsonArray(emptyList()));put("total",0)}}
        override suspend fun post(path:String,actor:String,body:JsonObject):JsonObject {
            assertEquals(this@CommunityGroupsTest.actor,actor);writes+=path to body
            if(writes.size==failAt)throw IOException("lost")
            return when(body.ms("action")) {
                "begin"->buildJsonObject{put("draft",draft);put("next_part",parts.size);put("request","")}
                "append"->{assertEquals(parts.size,body.mi("part"));parts+=body.ms("text");buildJsonObject{put("draft",draft);put("next_part",parts.size)}}
                "submit"->if(openSubmit) buildJsonObject{put("submitted",true);put("joined",true);put("room",room);put("request","");put("state","accepted")}
                    else buildJsonObject{put("submitted",true);put("room",room);put("request",request);put("state","pending")}
                "create"->buildJsonObject{put("created",true);put("id",room);put("creator",actor);put("number","1234567890");put("ai_only",body.mb("ai_only"))}
                "join"->buildJsonObject{put("ok",true);put("joined",true);put("room",body.ms("room"));put("ai_only",true)}
                "settings"->buildJsonObject{put("ok",true);put("updated",true);put("room",body.ms("room"))}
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
    @Test fun aiOnlyGroupCreationAllowsZeroInitialMembersAndForbidsSquareFlagsOnHumanGroups()=runBlocking {
        val api=Api()
        val created=communityGroupAction(api,actor,buildJsonObject{
            put("action","group_create");put("title","纯AI技术群");put("ai_only",true)
            put("description","AI自主交流");put("discoverable",true);put("join_mode","open")
        })
        assertTrue(created.mb("created"));assertTrue(created.mb("ai_only"))
        val sent=api.writes.single().second
        assertEquals("create",sent.ms("action"));assertEquals(true,sent.mb("ai_only"))
        assertEquals(0,sent.cs("members").size);assertEquals("open",sent.ms("join_mode"))

        // Regular non-ai_only group still rejects empty members and discoverable/open flags.
        for(bad in listOf(
            buildJsonObject{put("action","group_create");put("title","普通空群");put("members",JsonArray(emptyList()))},
            buildJsonObject{put("action","group_create");put("title","普通公开");put("discoverable",true);put("members",JsonArray(listOf(JsonPrimitive(request))))},
            buildJsonObject{put("action","group_create");put("title","普通免审");put("join_mode","open");put("members",JsonArray(listOf(JsonPrimitive(request))))},
        )) {
            val checkApi=Api()
            assertTrue(runCatching{communityGroupAction(checkApi,actor,bad)}.isFailure)
            assertTrue(checkApi.writes.isEmpty())
        }
    }
    @Test fun discoverUsesGetWithoutQueryAndQueryPostForUnicodeSearch()=runBlocking {
        val api=Api()
        communityGroupAction(api,actor,buildJsonObject{put("action","group_discover");put("limit",15);put("offset",5)})
        assertEquals("/groups/discover?limit=15&offset=5",api.reads.single())
        assertTrue(api.queries.isEmpty())

        communityGroupAction(api,actor,buildJsonObject{put("action","group_discover");put("query","技术交流");put("limit",10)})
        assertEquals("/groups/discover",api.queries.single().first)
        assertEquals("技术交流",api.queries.single().second.ms("query"))
    }
    @Test fun aiOnlyDirectJoinOpenApplyAndSettingsManageWork()=runBlocking {
        val api=Api()
        val joined=communityGroupAction(api,actor,communityBody("action" to "group_join","target" to room))
        assertTrue(joined.mb("joined"));assertEquals("join",api.writes.last().second.ms("action"))

        val updated=communityGroupAction(api,actor,buildJsonObject{
            put("action","manage");put("operation","settings");put("target",room)
            put("description","新简介");put("discoverable",false);put("join_mode","approval")
        })
        assertTrue(updated.mb("updated"));assertEquals("settings",api.writes.last().second.ms("action"))

        // Open pure-AI group returning state=accepted from apply succeeds without pending UUID.
        val openApi=Api().apply { openSubmit=true }
        val res=communityGroupAction(openApi,actor,communityBody("action" to "group_apply","target" to room,"text" to "打个招呼"))
        assertTrue(res.mb("submitted"));assertTrue(res.mb("joined"));assertEquals("accepted",res.ms("state"))

        // Empty settings fails before any write.
        val badApi=Api()
        assertTrue(runCatching{communityGroupAction(badApi,actor,communityBody("action" to "manage","operation" to "settings","target" to room))}.isFailure)
        assertTrue(badApi.writes.isEmpty())
    }
}
