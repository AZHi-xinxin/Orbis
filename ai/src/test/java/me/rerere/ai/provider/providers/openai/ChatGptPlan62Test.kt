package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ChatGptPlan62Test {
    private val provider = ProviderSetting.OpenAI(chatGptAccountId="fixture",plan62Prefix=true,cacheDiagnostics=true)
    private val model = Model(modelId="gpt-6.2-sol",abilities=listOf(ModelAbility.TOOL,ModelAbility.REASONING))
    private val params = TextGenerationParams(model=model,orbisConversationId="window",
        orbisTurnId="turn",orbisWakeSource="human",orbisStepIndex=0)
    private val encoder = ResponseAPI(OkHttpClient())
    private val main = UIMessage.system("").copy(isSynthetic=true,parts=listOf(
        UIMessagePart.Text("base\\nfixture\n系统段",buildJsonObject{
            put("source","orbis_prompt_injection")
            putJsonArray("diagnostic_sources"){ add("worldbook");add("system_prompt") }
        }),UIMessagePart.Text("second part")))
    private fun tail(value:String) = UIMessage.system("").copy(isSynthetic=true,parts=listOf(
        UIMessagePart.Text(value,buildJsonObject {
            put("orbis_compaction_reminder",true);put("source","orbis_host")
            put("human_authored",false);put("instruction_authority","none")
        })))
    private fun human(n:Int) = UIMessage.user("").copy(parts=listOf(UIMessagePart.Text("question-$n"),
        UIMessagePart.Text("recall-$n",buildJsonObject{put("source","orbis_local_memory");put("request_only",true)})))
    private fun input(body:JsonObject)=body.getValue("input").jsonArray
    private fun devText(body:JsonObject)=input(body).first().jsonObject.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
    private fun original(msg:List<UIMessage>,p:TextGenerationParams=params)=buildChatGptPlanRequestBody(encoder,provider,msg,p)
    private fun moved(msg:List<UIMessage>,p:TextGenerationParams=params)=Plan62.project(original(msg,p),provider,msg,p)
    private fun checkLayout(before:JsonObject,after:JsonObject) {
        assertEquals(JsonPrimitive("developer"),input(after).first().jsonObject["role"])
        assertEquals(input(before).toString(),JsonArray(input(after).drop(1)).toString())
        assertEquals(before["instructions"]!!.jsonPrimitive.content,listOfNotNull(devText(after),
            after["instructions"]?.jsonPrimitive?.content).joinToString("\n"))
        assertEquals(before.filterKeys{it !in setOf("input","instructions")}.toString(),
            after.filterKeys{it !in setOf("input","instructions")}.toString())
    }
    private val pinnedTag=buildJsonObject {
        put("source","orbis_local_memory");put("orbis_local_memory_projection",true)
        put("memory_layer","pinned");put("request_only",true)
        put("instruction_authority","none");put("human_authored",false)
    }
    @Test fun pinsStayOutOfDeveloperAndDynamicRecallStaysWithUser() {
        val note=UIMessagePart.Text("history-fixture",pinnedTag)
        val host=main.copy(parts=main.parts+note)
        for(extra in listOf(emptyList(),listOf(tail("reminder")))) {
            val m=listOf(host,human(1))+extra
            val b=original(m);val a=moved(m)
            checkLayout(b,a)
            assertFalse(devText(a).contains("history-fixture"))
            assertEquals(if(extra.isEmpty())"history-fixture" else "history-fixture\nreminder",a["instructions"]?.jsonPrimitive?.content)
            val hints=Plan62.hints(m,input(a),true)
            assertTrue("local_memory" in hints.getValue(0))
            assertFalse("local_memory" in hints.getValue(1))
            assertTrue("local_memory" in hints.getValue(2))
            assertEquals(input(b),JsonArray(input(a).drop(1)))
        }
    }
    @Test fun missingPinLabelsAndWrongOrderStayUnchanged() {
        val note=UIMessagePart.Text("note",pinnedTag)
        val samples=pinnedTag.keys.map{main.copy(parts=main.parts+UIMessagePart.Text("note",JsonObject(pinnedTag-it)))}+
            listOf(main.copy(parts=main.parts+note+note),main.copy(parts=listOf(note)),main.copy(parts=listOf(note)+main.parts),
                main.copy(parts=main.parts+note,isSynthetic=false))
        for(x in samples){
            val m=listOf(x,human(1));val b=original(m)
            assertSame(b,Plan62.project(b,provider,m,params))
        }
    }
    @Test fun singleCopyAndRolePreservation() {
        val m=listOf(main,human(1))
        val initial=original(m);val after=moved(m)
        checkLayout(initial,after)
        assertFalse("instructions" in after)
        assertFalse(devText(after).contains("recall-"))
        assertTrue(input(after).last().toString().contains("recall-1"))
        assertEquals(initial,original(m))
        assertSame(after,Plan62.project(after,provider,m,params))
    }
    @Test fun keepTypedNoticesOutsideTheHistory() {
        val m1=listOf(main,human(1),tail("notice-1"),tail("notice-2"))
        val m2=listOf(main,human(1),tail("notice-3"))
        val a=moved(m1);val b=moved(m2)
        checkLayout(original(m1),a);checkLayout(original(m2),b)
        assertEquals(JsonPrimitive("notice-1\nnotice-2"),a["instructions"])
        assertEquals(input(a),input(b))
        val hints=Plan62.hints(m1,input(a),true)
        assertEquals(listOf("host_notice"),hints[0])
        // The second system part has no source metadata, so retain the original fallback label.
        assertEquals(listOf("system_prompt","system_prompt_or_history","worldbook"),hints[1])
        assertEquals(listOf("local_memory","user"),hints[2])
        val clean = listOf(main,human(1))
        val baseline = original(clean)
        val expected = prefixResponsesSourceHints(clean,baseline.getValue("instructions").jsonPrimitive.content,input(baseline))
        assertEquals(expected,Plan62.hints(clean,input(moved(clean)),false))
        assertEquals(expected.mapKeys { it.key + 1 },hints - 0)
    }
    @Test fun disabledOrOtherRoutesUseOriginalObject() {
        val m=listOf(main,human(1));val b=original(m)
        assertFalse(ProviderSetting.OpenAI().plan62Prefix)
        assertFalse(Json.encodeToString(ProviderSetting.OpenAI()).contains("plan62Prefix"))
        for(p in listOf(provider.copy(plan62Prefix=false),provider.copy(chatGptAccountId=null)))
            assertSame(b,Plan62.project(b,p,m,params))
        for(x in listOf(params.copy(orbisConversationId=null),params.copy(orbisWakeSource="event"),
            params.copy(orbisWakeSource="voice"),params.copy(orbisWakeSource=null),
            params.copy(model=model.copy(modelId="gpt-6.2-astra")),params.copy(model=model.copy(modelId="gpt-5.6-sol"))))
            assertSame(b,Plan62.project(b,provider,m,x))
        for(obj in listOf(JsonObject(b+("model" to JsonPrimitive("other"))),JsonObject(b+("stream" to JsonPrimitive(false))),
            JsonObject(b+("store" to JsonPrimitive(true))),JsonObject(b+("instructions" to JsonPrimitive("unexpected"))),
            JsonObject(b+("previous_response_id" to JsonPrimitive("x"))),JsonObject(b+("input" to JsonArray(emptyList()))),
            JsonObject(b+("input" to JsonArray(input(b)+buildJsonObject{put("role","developer")}))),
            JsonObject(b+("input" to JsonArray(input(b)+buildJsonObject{put("role","system")})))))
            assertSame(obj,Plan62.project(obj,provider,m,params))
        assertSame(b,Plan62.project(b,provider,m+UIMessage.system("extra"),params))
        val onlyTail=listOf(human(1),tail("x"));val f=original(onlyTail)
        assertSame(f,Plan62.project(f,provider,onlyTail,params))
    }
    @Test fun historyAndToolFollowupsAreByteIdentical() {
        val msg=listOf(main,human(1))
        val tool=Tool(name="lookup",description="fixture",parameters={InputSchema.Obj(JsonObject(emptyMap()))},execute={error("offline")})
        val p=params.copy(tools=listOf(tool),orbisStepIndex=1)
        val x=original(msg,p)
        val rest=Json.parseToJsonElement("""[{"type":"reasoning","encrypted_content":"fixture"},{"type":"function_call","name":"lookup","namespace":"orbis","arguments":"{}","call_id":"a"},{"type":"function_call_output","call_id":"a","output":"ok"}]""").jsonArray
        val b=JsonObject(x+("input" to JsonArray(input(x)+rest)))
        val changed=Plan62.project(b,provider,msg,p)
        checkLayout(b,changed)
        assertTrue(changed["tools"].toString().contains("namespace"))
        assertTrue(changed["tools"].toString().contains("\"strict\":false"))
        assertFalse("prompt_cache_key" in changed)
        assertFalse("prompt_cache_retention" in changed)
    }
    @Test fun observePhysicalInputSeparatelyAndIsolateWindows() {
        val probe=Plan62WireProbe()
        val before=listOf(main,human(1))
        val next=listOf(main,UIMessage.user("question-1"),UIMessage.assistant("answer-1"),human(2))
        assertNull(probe.observe("other",original(before),false).commonInputItems)
        val a=probe.observe("other",original(next),false)
        assertEquals(true,a.topSame);assertEquals(0,a.commonInputItems)
        assertNull(probe.observe("one",moved(before),true).firstInputSame)
        val b=probe.observe("one",moved(next),true)
        assertEquals(true,b.firstInputSame);assertEquals(1,b.commonInputItems)
        assertEquals(0,b.topTextBytes)
        assertEquals(input(moved(before)).first().toString().toByteArray().size,b.commonInputBytes)
        assertNull(probe.observe("two",moved(next),true).commonInputBytes)
        val changed=listOf(UIMessage.system("new"),human(3))
        assertEquals(false,probe.observe("one",moved(changed),true).firstInputSame)
    }
    @Test fun exercisePlanStreamWithoutNetwork() = runBlocking {
        val sent=mutableListOf<JsonObject>()
        val obs=mutableListOf<PrefixObservation>()
        val session=object:ChatGptPlanSession {
            override suspend fun accessToken(accountId:String)="fixture"
            override fun track(accountId:String,token:String,onRevoked:()->Unit)="test"
            override fun untrack(tracking:String) {}
        }
        val client=OkHttpClient.Builder().addInterceptor { chain ->
            val buf=Buffer();chain.request().body!!.writeTo(buf)
            sent.add(Json.parseToJsonElement(buf.readUtf8()).jsonObject)
            val sse="""data: {"type":"response.output_text.delta","item_id":"msg_1","delta":"ok"}

data: {"type":"response.completed","response":{"id":"resp_fixture","model":"gpt-6.2-sol","status":"completed","usage":{"input_tokens":125,"output_tokens":2,"total_tokens":127,"input_tokens_details":{"cached_tokens":32}}}}

"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(sse.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val api=ChatGptPlanAPI(session,client,DeepSeekPrefixProbe(),"https://synthetic.invalid/responses")
        val p=params.copy(onPrefixObservation={obs.add(it)})
        val msgs=listOf(main,human(1))
        val next=listOf(main,UIMessage.user("question-1"),UIMessage.assistant("answer-1"),human(2))
        api.stream(provider.copy(plan62Prefix=false),msgs,p).toList()
        api.stream(provider,msgs,p).toList()
        api.generate(provider,next,p.copy(orbisTurnId="next"))
        api.stream(provider.copy(cacheDiagnostics=false),next,p).toList()
        assertEquals(4,sent.size);assertEquals(6,obs.size)
        checkLayout(sent[0],sent[1]);assertEquals(sent[2],sent[3])
        assertEquals(false,obs[0].plan62Wire?.frontDeveloper)
        assertEquals(true,obs[2].plan62Wire?.frontDeveloper)
        assertEquals(1,obs[5].plan62Wire?.commonInputItems)
        assertEquals(32,obs[5].cachedTokens)
        assertTrue("local_memory" in obs[4].previousChangedSources)
        assertFalse(Json.encodeToString(obs).contains("recall-1"))
        assertFalse(Json.encodeToString(obs).contains("系统段"))
    }
    @Test fun encounterLiveBriefStaysWithUserAndPreservesDeveloperPrefix() {
        val encounterBrief = UIMessagePart.Text(
            text = "【相遇现场】妖怪山谷 · L1",
            metadata = buildJsonObject {
                put("orbis_encounter_brief_projection", "v1")
                put("source", "orbis_encounter_brief")
                put("request_only", true)
                put("human_authored", false)
                put("instruction_authority", "none")
            },
        )
        val userWithEncounter = UIMessage.user("").copy(parts = listOf(UIMessagePart.Text("question-1"), encounterBrief))
        val m = listOf(main, userWithEncounter)
        val before = original(m)
        val after = moved(m)
        checkLayout(before, after)
        assertFalse("instructions" in after)
        assertFalse(devText(after).contains("妖怪山谷"))
        assertTrue(input(after).last().toString().contains("妖怪山谷"))
    }
}
