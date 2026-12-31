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

/** Mock the HTTP boundary, never send an actual request. Synthetic conversations only. */
class ChatGptPlan62MatrixTest {
    private val fixture = ProviderSetting.OpenAI(chatGptAccountId="private-fixture", cacheDiagnostics=true)
    private val base = UIMessage.system("fixture-instructions")
    private val tool = Tool(name="read_fixture",description="static schema",
        parameters={InputSchema.Obj(JsonObject(emptyMap()))},execute={ error("not executed") })
    private val msgs = listOf(base,UIMessage.user("hello"))
    private val encoder = ResponseAPI(OkHttpClient())
    private fun params(id:String) = TextGenerationParams(
        model=Model(modelId=id,abilities=listOf(ModelAbility.TOOL,ModelAbility.REASONING)),
        tools=listOf(tool), orbisConversationId="private-window", orbisTurnId="first",
        orbisWakeSource="human", orbisStepIndex=0)
    private val fake = object:ChatGptPlanSession {
        override suspend fun accessToken(accountId:String)="fake"
        override fun track(accountId:String,token:String,onRevoked:()->Unit)="offline"
        override fun untrack(tracking:String) {}
    }

    @Test fun sol() = checkMatrix("gpt-6.2-sol")
    @Test fun astra() = checkMatrix("gpt-6.2-astra")

    @Test fun astra63() = checkMatrix("gpt-6.3-astra")
    @Test fun sol61() = checkMatrix("gpt-6.1-sol", false)
    @Test fun terra61() = checkMatrix("gpt-6.1-terra", false)
    @Test fun sol60() = checkMatrix("gpt-6-sol", false)
    @Test fun luna60() = checkMatrix("gpt-6-luna", false)
    @Test fun astra60() = checkMatrix("gpt-6-astra", false)
    private fun checkMatrix(id:String, moveSupported:Boolean = true) = runBlocking {
        val p=params(id).let { it.copy(model=it.model.copy(abilities=listOf(ModelAbility.TOOL)),
            reasoningLevel=me.rerere.ai.core.ReasoningLevel.LOW) }
        val requests=mutableListOf<Pair<String?,JsonObject>>()
        val reports=mutableListOf<PrefixObservation>()
        val client=OkHttpClient.Builder().addInterceptor { chain ->
            val req=chain.request()
            assertEquals("https://api.openai.com/v1/responses",req.url.toString())
            assertNull(req.header("session_id"))
            val hdr=req.header("session-id")
            val buf=Buffer();req.body!!.writeTo(buf)
            val body=Json.parseToJsonElement(buf.readUtf8()).jsonObject
            requests.add(hdr to body)
            val echo=hdr ?: "server-generated"
            val sse="""data: {"type":"response.output_text.delta","item_id":"msg_1","delta":"ok"}

data: {"type":"response.completed","response":{"id":"resp_fixture","model":"$id","prompt_cache_key":"$echo","status":"completed","usage":{"input_tokens":100,"output_tokens":2,"total_tokens":102,"input_tokens_details":{"cached_tokens":0}}}}

"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(sse.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val keys=mutableSetOf<String>()
        for (toggle in listOf(false,true)) for (session in listOf(false,true)) {
            // Reset the diagnostic history per run, including when the prefix switch is a no-op.
            val api=ChatGptPlanAPI(fake,client,DeepSeekPrefixProbe())
            val move = toggle && moveSupported
            val provider=fixture.copy(plan62Session=session,plan62Prefix=toggle)
            val history=mutableListOf(base)
            val prior=reports.size
            for (i in 1..6) {
                val question=UIMessage.user("test-$i")
                val live=history+question.copy(parts=question.parts + UIMessagePart.Text("recall-$i",
                    buildJsonObject { put("source","orbis_local_memory");put("request_only",true) }))
                val args=p.copy(orbisTurnId="round$i",onPrefixObservation={ reports.add(it) })
                val old=buildChatGptPlanRequestBody(encoder,fixture,live,args)
                api.stream(provider,live,args).toList()
                val (header,body)=requests.last()
                assertEquals(session,header!=null)
                if (header!=null) {
                    assertFalse(header.contains("private"))
                    assertEquals(36,header.length)
                    keys.add(header)
                }
                if (!move) assertEquals(old.toString(),body.toString()) else {
                    assertFalse("instructions" in body)
                    val input=body.getValue("input").jsonArray
                    assertEquals("developer",input.first().jsonObject["role"]!!.jsonPrimitive.content)
                    assertEquals(old["instructions"],input.first().jsonObject["content"]!!.jsonArray.single().jsonObject["text"])
                    assertEquals(old["input"].toString(),JsonArray(input.drop(1)).toString())
                    assertEquals(old.filterKeys{it!="input" && it!="instructions"},body.filterKeys{it!="input"})
                }
                assertFalse("prompt_cache_key" in body)
                assertFalse("prompt_cache_options" in body)
                val report=reports.last()
                assertEquals(0,report.cachedTokens)
                assertEquals("usage",report.phase)
                val wire=requireNotNull(report.plan62Wire)
                assertEquals(true,wire.returnedKeyPresent)
                assertEquals(if(session) true else null,wire.returnedKeyMatchesSession)
                assertEquals(true,wire.lowEffort)
                assertEquals(JsonPrimitive("low"),body["reasoning"]!!.jsonObject["effort"])
                assertEquals(when(id) { "gpt-6.2-astra" -> 62; "gpt-6.3-astra" -> 63; else -> null }, wire.astraVersion)
                assertEquals(move,wire.frontDeveloper)
                assertEquals(session,wire.sessionHeader)
                assertEquals(move,wire.prefixRequested)
                if (i==1) assertNull(wire.commonInputItems)
                if (i>1) {
                    assertTrue(report.toolsSame)
                    assertTrue(report.optionsSame)
                    assertEquals(2*(i-2)+(if(move) 1 else 0),wire.commonInputItems)
                }
                history.add(question);history.add(UIMessage.assistant("reply-$i"))
            }
            assertEquals(12,reports.size-prior)
        }
        assertEquals(1,keys.size)
        assertEquals(24,requests.size)
        val log=Json.encodeToString(reports)
        for (secret in listOf(keys.first(),"private-fixture","private-window","fixture-instructions",
            "server-generated","recall-","static schema")) assertFalse(log.contains(secret))
    }

    @Test fun isolateIdentitiesButKeepTurnsAndToolSteps() {
        val provider=fixture.copy(plan62Session=true)
        val a=params("gpt-6.2-astra")
        fun key(p: TextGenerationParams=a,s:ProviderSetting.OpenAI=provider)=
            Plan62.sessionId(buildChatGptPlanRequestBody(encoder,s,msgs,p),s,p)
        val k=requireNotNull(key())
        assertEquals(8,java.util.UUID.fromString(k).version())
        assertEquals(2,java.util.UUID.fromString(k).variant())
        assertEquals(k,key(a.copy(orbisTurnId="next",orbisStepIndex=2)))
        assertEquals(k,key(s=provider.copy(cacheDiagnostics=false,plan62Prefix=true)))
        assertNotEquals(k,key(a.copy(orbisConversationId="other")))
        assertNotEquals(k,key(params("gpt-6.2-sol")))
        assertNotEquals(k,key(params("gpt-6.3-astra")))
        assertNotEquals(k,key(s=provider.copy(chatGptAccountId="other")))
        assertNotEquals(k,key(s=ProviderSetting.OpenAI(chatGptAccountId="private-fixture",plan62Session=true)))
        assertNull(key(s=fixture));assertNull(key(s=provider.copy(chatGptAccountId=null)))
        assertNull(key(a.copy(orbisWakeSource="event")))
        assertNull(key(a.copy(orbisConversationId="")))
        assertFalse(Json.encodeToString(ProviderSetting.OpenAI()).contains("plan62"))
    }

    @Test fun nonTargetsAreUntouched() {
        val s=fixture.copy(plan62Session=true,plan62Prefix=true)
        for (id in listOf("gpt-6.1-sol-preview","gpt-6.3-astra-preview","gpt-5.6-sol","gpt-6.2-sol-preview")) {
            val p=params(id)
            val old=buildChatGptPlanRequestBody(encoder,s,msgs,p)
            assertNull(Plan62.sessionId(old,s,p))
            assertSame(old,Plan62.project(old,s,msgs,p))
        }
    }

    @Test fun noRelocationOfAmbiguousSystemMessages() {
        val s=fixture.copy(plan62Session=true,plan62Prefix=true)
        val p=params("gpt-6.2-sol")
        val note=UIMessage.system("").copy(isSynthetic=true,parts=listOf(
            UIMessagePart.Text("conditional-near-user",buildJsonObject {
                put("source","orbis_prompt_injection")
                putJsonArray("diagnostic_sources"){add("worldbook")}
            })))
        val combined=listOf(base,note,UIMessage.user("hi"))
        val old=buildChatGptPlanRequestBody(encoder,s,combined,p)
        val projected=Plan62.project(old,s,combined,p)
        assertSame(old,projected)
        // Report any upstream omission separately. Never synthesize a missing rule in a cache experiment.
        println("baselineSecondSystemInRequest="+old.toString().contains("conditional-near-user"))
        val ob=observeResponsesPrefix(s,p.copy(onPrefixObservation={}),projected,combined,
            protocol="chatgpt_plan_responses",probe=DeepSeekPrefixProbe(),plan62Session=true)
        assertEquals(2,ob!!.plan62Wire!!.nonNoticeSystems)
        assertFalse(ob.plan62Wire.frontDeveloper)
    }

    @Test fun changedRulesAreNeverFrozenAcrossTurns() {
        val provider=fixture.copy(plan62Prefix=true,plan62Session=true)
        val p=params("gpt-6.2-sol")
        val probe=Plan62WireProbe()
        fun build(rule: String): JsonObject {
            val active=listOf(UIMessage.system("standing instructions\n$rule"),UIMessage.user("question"))
            val before=buildChatGptPlanRequestBody(encoder,provider,active,p)
            return Plan62.project(before,provider,active,p)
        }
        val a=build("worldbook-A")
        val b=build("worldbook-B")
        assertEquals(Plan62.sessionId(a,provider,p),Plan62.sessionId(b,provider,p))
        assertFalse(b.toString().contains("worldbook-A"))
        assertTrue(b.toString().contains("worldbook-B"))
        probe.observe("slot",a,true)
        assertEquals(false,probe.observe("slot",b,true).firstInputSame)
    }
}
