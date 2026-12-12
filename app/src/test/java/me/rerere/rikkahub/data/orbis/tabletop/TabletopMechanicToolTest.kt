package me.rerere.rikkahub.data.orbis.tabletop

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class TabletopMechanicToolTest {
    private class Api:TabletopGameApi {
        override val assistantId="synthetic-assistant"
        override val room="synthetic-room"
        override fun pending(asAi:Boolean)=false
        val writes=mutableListOf<JsonObject>()
        val reads=mutableListOf<Map<String,String>>()
        override suspend fun roleImage(name:String):String=error("not used")
        override suspend fun game(path:String,body:JsonObject?,params:Map<String,String>,asAi:Boolean):JsonObject {
            check(asAi)
            if(body!=null)writes+=body else reads+=params
            return buildJsonObject { put("ok",true) }
        }
    }
    private fun obj(text:String)=Json.parseToJsonElement(text).jsonObject
    @Test fun explicitMechanicActionsUseOriginalAiIdentityAndNormalWriteReceipt()=runTest {
        val api=Api();val tool=tabletopTools(api,false){}.single{it.name=="script_pass"}
        val payloads=listOf(
            """{"action":"mechanic","phase_version":4,"mechanic":"check_a","op":"submit","revision":0,"answers":{"slot_a":"synthetic"}}""",
            """{"action":"mechanic","phase_version":4,"mechanic":"cards","op":"propose","revision":3,"case":"card_a"}""",
            """{"action":"mechanic","phase_version":4,"mechanic":"cards","op":"consent","proposal_revision":4,"approve":true}""",
            """{"action":"mechanic","phase_version":4,"mechanic":"shots","op":"submit","revision":2,"targets":["r1","r1"]}""",
            """{"action":"mechanic","phase_version":4,"mechanic":"coins","op":"transfer","revision":1,"to":"r2","amount":2}"""
        )
        for(payload in payloads)tool.execute(obj(payload))
        assertEquals(5,api.writes.size)
        for((index,body) in api.writes.withIndex()) {
            assertEquals(obj(payloads[index]),JsonObject(body-"request_id"))
            assertTrue(body["request_id"]!!.jsonPrimitive.content.isNotBlank())
            assertFalse(body.containsKey("actor"));assertFalse(body.containsKey("room"))
        }
    }
    @Test fun rejectsForgeryUnknownOperationAndStringOrBooleanCounters()=runTest {
        val api=Api();val tool=tabletopTools(api,false){}.single{it.name=="script_pass"}
        val base=obj("""{"action":"mechanic","phase_version":1,"mechanic":"synthetic","op":"consent","proposal_revision":1,"approve":true}""")
        val invalid=listOf(
            JsonObject(base+("target" to JsonPrimitive("human"))),
            JsonObject(base+("op" to JsonPrimitive("force_pass"))),
            JsonObject(base+("proposal_revision" to JsonPrimitive("1"))),
            JsonObject(base+("proposal_revision" to JsonPrimitive(true))),
            JsonObject(base+("approve" to JsonPrimitive("true"))),
            JsonObject(base+("owner" to JsonPrimitive("other")))
        )
        for(args in invalid) {
            val response=obj((tool.execute(args).single() as UIMessagePart.Text).text)
            assertEquals("rejected",response["status"]!!.jsonPrimitive.content)
        }
        assertTrue(api.writes.isEmpty())
        tool.execute(obj("""{"action":"claim","phase_version":1}"""))
        assertTrue(api.writes.isEmpty())
    }
    @Test fun tasksReadAndPromptExposeBoundedHostMechanismsWithoutAnswerKeys()=runTest {
        val api=Api();val tools=tabletopTools(api,false){}
        tools.single{it.name=="script_read"}.execute(obj("""{"kind":"tasks"}"""))
        assertEquals("tasks",api.reads.single()["kind"])
        assertTrue(TABLETOP_PROMPT.contains("consent带proposal_revision和approve"))
        assertTrue(TABLETOP_PROMPT.contains("全桌同意只确认本席已读到的同一完整提案"))
        assertTrue(TABLETOP_PROMPT.contains("跨幕累计"))
        assertTrue(tools.single{it.name=="script_pass"}.description.contains("mechanic"))
    }
}
