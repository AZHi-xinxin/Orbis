package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class UndercoverLobbyToolTest {
    @Test fun schemaAdvertisesCreationAndTheHostReceivesOnlySupportedCapacity()=runBlocking {
        val capacities=mutableListOf<Int>()
        val tool=undercoverLobbyTool({true},{error("not list")},{error("not join")},{n -> capacities.add(n);buildJsonObject{put("created",true);put("joined",true)}})
        val schema=tool.parameters() as InputSchema.Obj
        assertTrue(schema.properties.getValue("action").jsonObject.getValue("enum").jsonArray.contains(JsonPrimitive("create")))
        for(args in listOf("{\"action\":\"create\"}","{\"action\":\"create\",\"capacity\":8}","{\"action\":\"create\",\"capacity\":10}"))tool.execute(Json.parseToJsonElement(args))
        assertEquals(listOf(6,8,10),capacities)
    }
    @Test fun forgedModeActorRequestIdAndMalformedCapacityNeverCreateAnything()=runBlocking {
        var writes=0
        val tool=undercoverLobbyTool({true},{buildJsonObject{}},{writes++;buildJsonObject{}},{writes++;buildJsonObject{}})
        for(extra in listOf("\"capacity\":\"6\"","\"capacity\":6.5","\"capacity\":true","\"capacity\":null","\"capacity\":7","\"mode\":\"mixed\"","\"ai\":\"foreign\"","\"request_id\":\"fake\"","\"room\":\"fake\"")) {
            val reply=(tool.execute(Json.parseToJsonElement("{\"action\":\"create\",$extra}")).single() as UIMessagePart.Text).text
            assertFalse(Json.parseToJsonElement(reply).jsonObject.getValue("ok").jsonPrimitive.boolean)
        }
        assertEquals(0,writes)
    }
    @Test fun disabledOrOnlyRegisteredToolMakesNoNetworkRequestAndListIsAiOnly()=runBlocking {
        var enabled=false;var calls=0
        val tool=undercoverLobbyTool({enabled},{calls++;Json.parseToJsonElement("""{"rooms":[{"mode":"mixed"},{"mode":"ai_only"}]}""").jsonObject},{calls++;buildJsonObject{}},{calls++;buildJsonObject{}})
        tool.parameters();assertEquals(0,calls)
        tool.execute(Json.parseToJsonElement("""{"action":"create"}"""));assertEquals(0,calls)
        enabled=true
        val reply=Json.parseToJsonElement((tool.execute(Json.parseToJsonElement("""{"action":"list"}""")).single() as UIMessagePart.Text).text).jsonObject
        assertEquals(1,reply.getValue("rooms").jsonArray.size);assertEquals(1,calls)
    }
    @Test fun existingOwnLeaveToolCallsAiRouteAndClearsBindingOnlyOnConfirmedLeft()=runBlocking {
        var reply=buildJsonObject{put("left",false)};var cleared=0;var calls=0
        val api=object:TabletopGameApi {
            override val assistantId="original";override val room="a".repeat(32);override val gameKind="undercover"
            override fun pending(asAi:Boolean)=false
            override suspend fun roleImage(name:String)=""
            override suspend fun game(path:String,body:JsonObject?,params:Map<String,String>,asAi:Boolean):JsonObject {
                calls++;assertEquals("script_pass",path);assertTrue(asAi);assertEquals("leave",body!!.getValue("action").jsonPrimitive.content);assertFalse(body.containsKey("ai"));return reply
            }
        }
        val leave=undercoverTools(api,onLeave={cleared++},active={}).single{it.name=="undercover_leave"}
        leave.execute(buildJsonObject{});assertEquals(0,cleared)
        reply=buildJsonObject{put("left",true)};leave.execute(buildJsonObject{});assertEquals(1,cleared);assertEquals(2,calls)
    }
}
