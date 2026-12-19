package me.rerere.rikkahub.data.orbis.observation

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.OrbisUserMessageTime
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.orbisSourceHeaders
import me.rerere.rikkahub.data.ai.projectToolInitiative
import me.rerere.rikkahub.data.ai.resolveOrbisWakeSource
import me.rerere.rikkahub.data.ai.transformers.applyOrbisUserMessageTimes
import me.rerere.rikkahub.data.ai.transformers.markOrbisEvents
import me.rerere.rikkahub.data.model.ToolInitiative
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Serializer-backed synthetic fixture test for ST l134 <-> Orbis Gemini prefix & usage interop.
 * Uses 100% synthetic strings and Orbis's real ChatCompletionsAPI / OrbisSourceHeaders serializers.
 */
class GeminiPrefixInteropFixtureTest {
    private val prettyJson = Json { prettyPrint = true }

    private fun serializeOpenAiChatBody(
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): JsonObject {
        val client = OkHttpClient.Builder().addInterceptor {
            error("Network access is forbidden in synthetic interop tests")
        }.build()
        val api = ChatCompletionsAPI(client, KeyRoulette.default())
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return method.invoke(
            api,
            messages,
            params,
            ProviderSetting.OpenAI(baseUrl = "https://example.invalid/v1"),
            true,
        ) as JsonObject
    }

    @Test
    fun humanToSentinelToHumanPreservesHistoricalPrefixAndExactWireHostDataRole() {
        val syntheticTool = Tool(
            name = "synthetic_lookup",
            description = "Synthetic read-only lookup tool.",
            parameters = {
                InputSchema.Obj(
                    buildJsonObject {
                        put("key", buildJsonObject { put("type", "string") })
                    },
                    required = listOf("key"),
                )
            },
            execute = { listOf(UIMessagePart.Text("{\"ok\":true}")) },
        )
        val model = Model(
            modelId = "gemini-4-argon",
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        val convId = "00000000-0000-4000-8000-000000000101"

        val system = UIMessage.system("Synthetic stable system prompt.").copy(isSynthetic = true)
        val u0 = UIMessage.user("合成历史消息 1").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_386_400_000L, "Asia/Shanghai", 28_800),
        )
        val a0 = UIMessage.assistant("合成历史回复 1")
        val u1 = UIMessage.user("请查一下 synthetic_alpha。").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_393_600_000L, "Asia/Shanghai", 28_800),
        )
        val executedTool = UIMessagePart.Tool(
            toolCallId = "call_syn_001",
            toolName = "synthetic_lookup",
            input = "{\"key\":\"synthetic_alpha\"}",
            output = listOf(UIMessagePart.Text("{\"ok\":true,\"value\":\"synthetic_result_42\"}")),
        )
        val a1Mid = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(executedTool))
        val a1Done = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(executedTool, UIMessagePart.Text("查到了，synthetic_alpha 对应 synthetic_result_42。")),
        )
        val sentinelEvent = UIMessage.user("位置播报：合成位置围栏触发事件").copy(
            orbisEvent = OrbisEventMetadata("rec-geo-1", "native_sentinel.geo-1", "ev-geo-1", 1_797_394_080_000L),
        )
        val a2 = UIMessage.assistant("已收到合成位置播报。")
        val u2 = UIMessage.user("收到，继续下一项。").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_394_200_000L, "Asia/Shanghai", 28_800),
        )

        fun prepareTurn(base: List<UIMessage>, obs: String, preparedAtMs: Long): List<UIMessage> {
            val withEvents = markOrbisEvents(base, preparedAtMs = preparedAtMs)
            val withTimes = applyOrbisUserMessageTimes(withEvents, enabled = true)
            val withObs = projectObservation(withTimes, obs)
            return projectToolInitiative(withObs, ToolInitiative.HIGH.prompt)
        }

        val turn1Id = "11111111-1111-4111-8111-111111111111"
        val turn2Id = "22222222-2222-4222-8222-222222222222"
        val turn3Id = "33333333-3333-4333-8333-333333333333"

        val turn1Base = prepareTurn(listOf(system, u0, a0, u1), "{\"模型\":\"gemini-4-argon\",\"序号\":1}", 1_797_393_605_000L)
        val p1Step0 = TextGenerationParams(
            model = model, tools = listOf(syntheticTool), orbisConversationId = convId,
            orbisTurnId = turn1Id, orbisStepIndex = 0,
            orbisWakeSource = resolveOrbisWakeSource(listOf(u0, a0, u1), null),
        )
        val body1Step0 = serializeOpenAiChatBody(turn1Base, p1Step0)
        val h1Step0 = p1Step0.orbisSourceHeaders()

        val p1Step1 = p1Step0.copy(orbisStepIndex = 1)
        val body1Step1 = serializeOpenAiChatBody(turn1Base + a1Mid, p1Step1)
        val h1Step1 = p1Step1.orbisSourceHeaders()

        val turn2Prepared = prepareTurn(
            listOf(system, u0, a0, u1, a1Done, sentinelEvent),
            "{\"模型\":\"gemini-4-argon\",\"序号\":2}",
            1_797_394_085_000L,
        )
        val p2Step0 = TextGenerationParams(
            model = model, tools = listOf(syntheticTool), orbisConversationId = convId,
            orbisTurnId = turn2Id, orbisStepIndex = 0,
            orbisWakeSource = resolveOrbisWakeSource(listOf(u0, a0, u1, a1Done, sentinelEvent), null),
        )
        val body2Step0 = serializeOpenAiChatBody(turn2Prepared, p2Step0)
        val h2Step0 = p2Step0.orbisSourceHeaders()

        val turn3Prepared = prepareTurn(
            listOf(system, u0, a0, u1, a1Done, sentinelEvent, a2, u2),
            "{\"模型\":\"gemini-4-argon\",\"序号\":3}",
            1_797_394_205_000L,
        )
        val p3Step0 = TextGenerationParams(
            model = model, tools = listOf(syntheticTool), orbisConversationId = convId,
            orbisTurnId = turn3Id, orbisStepIndex = 0,
            orbisWakeSource = resolveOrbisWakeSource(listOf(u0, a0, u1, a1Done, sentinelEvent, a2, u2), null),
        )
        val body3Step0 = serializeOpenAiChatBody(turn3Prepared, p3Step0)
        val h3Step0 = p3Step0.orbisSourceHeaders()

        // 1. Verify exact real wire role of every orbis_host_data_v1 frame is "system", NOT "user",
        // and that dynamic tail notices ([Orbis全局观测] / [Orbis工具主动性]) appear ONLY in the final
        // orbis_host_data_v1 frame immediately preceding the active turn's USER carrier.
        fun hostFrames(body: JsonObject) = body["messages"]!!.jsonArray.mapIndexedNotNull { idx, elem ->
            val obj = elem.jsonObject
            if (obj["name"]?.jsonPrimitive?.content == "orbis_host_data_v1") idx to obj else null
        }
        for (body in listOf(body1Step0, body1Step1, body2Step0, body3Step0)) {
            val serializedTools = body["tools"]?.jsonArray.orEmpty()
            assertEquals("Expected synthetic_lookup in tools on every hop", 1, serializedTools.size)
            assertEquals("synthetic_lookup", serializedTools.single().jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            val frames = hostFrames(body)
            assertTrue("Expected at least one orbis_host_data_v1 frame", frames.isNotEmpty())
            frames.forEach { (_, frame) ->
                assertEquals("system", frame["role"]!!.jsonPrimitive.content)
            }
            val dynamicFrames = frames.filter { (_, frame) ->
                val text = frame["content"].toString()
                text.contains("[Orbis全局观测]") || text.contains("[Orbis工具主动性]")
            }
            assertEquals("Expected dynamic observation/initiative in exactly one tail host_data frame", 1, dynamicFrames.size)
            assertEquals("Dynamic host_data frame must be the final host_data frame", frames.last().first, dynamicFrames.single().first)
            val tailContent = dynamicFrames.single().second["content"].toString()
            assertTrue(tailContent.contains("[Orbis全局观测]"))
            assertTrue(tailContent.contains("[Orbis工具主动性]"))
        }

        // 2. Verify Turn 1 step 1 is pure prefix append over Turn 1 step 0.
        val m1s0 = body1Step0["messages"]!!.jsonArray
        val m1s1 = body1Step1["messages"]!!.jsonArray
        assertEquals(m1s0.toList(), m1s1.take(m1s0.size))

        // 3. Verify Sentinel wake (Turn 2) NEVER reaches back to mutate u1's host_data frame;
        // [0]=system, [1]=host_data(u0 time), [2]=u0, [3]=a0, [4]=host_data(u1 time), [5]=u1,
        // [6]=a1(tool_calls), [7]=tool, [8]=a1(text), [9]=host_data(sentinel obs+initiative), [10]=sentinelEvent.
        val m2 = body2Step0["messages"]!!.jsonArray
        val m3 = body3Step0["messages"]!!.jsonArray
        assertEquals("orbis_host_data_v1", m2[9].jsonObject["name"]?.jsonPrimitive?.content)
        assertEquals("user", m2[10].jsonObject["role"]?.jsonPrimitive?.content)
        assertFalse(
            "u1 host_data frame on sentinel wake must contain only immutable timestamp, never tool initiative",
            m2[4].jsonObject["content"].toString().contains("[Orbis工具主动性]"),
        )
        assertEquals(m2.take(9), m3.take(9))
        // And Turn 1's [0..3] (system, u0 timestamp host_data, u0, a0) stay byte-identical across all 4 requests.
        assertEquals(m1s0.take(4), m2.take(4))
        assertEquals(m1s0.take(4), m3.take(4))

        // 4. Verify headers: fresh 32-char lowercase hex X-ST-Request-ID, turn/step/wakeSource exact.
        val reqIds = listOf(h1Step0, h1Step1, h2Step0, h3Step0).map { it["X-ST-Request-ID"]!! }
        assertEquals(4, reqIds.toSet().size)
        reqIds.forEach { assertTrue(it.matches(Regex("[0-9a-f]{32}"))) }
        assertEquals(turn1Id, h1Step0["X-Orbis-Turn-ID"])
        assertEquals(turn1Id, h1Step1["X-Orbis-Turn-ID"])
        assertEquals("0", h1Step0["X-Orbis-Step-Index"])
        assertEquals("1", h1Step1["X-Orbis-Step-Index"])
        assertEquals("human", h1Step0["X-Orbis-Wake-Source"])
        assertEquals("geofence", h2Step0["X-Orbis-Wake-Source"])
        assertEquals("human", h3Step0["X-Orbis-Wake-Source"])
        assertNotEquals(turn1Id, h2Step0["X-Orbis-Turn-ID"])

        // Optional env-gated dump for local ST l134 interop without hardcoding local paths in repo.
        System.getenv("ORBIS_WRITE_GEMINI_FIXTURE")?.takeIf { it.isNotBlank() }?.let { path ->
            fun entry(label: String, headers: okhttp3.Headers, body: JsonObject): JsonObject = buildJsonObject {
                put("label", label)
                put("headers", buildJsonObject {
                    for (name in listOf(
                        "X-ST-Thread-ID", "X-ST-Client-ID", "X-ST-Request-ID",
                        "X-Orbis-Turn-ID", "X-Orbis-Step-Index", "X-Orbis-Wake-Source",
                    )) {
                        headers[name]?.let { put(name, it) }
                    }
                })
                put("body", body)
            }
            val payload = buildJsonObject {
                put("schema", "orbis-gemini-prefix-synthetic-fixture/v2-serializer-backed")
                put("synthetic_only", true)
                put("requests", buildJsonArray {
                    add(entry("turn1_step0_human_first_hop", h1Step0, body1Step0))
                    add(entry("turn1_step1_tool_continuation", h1Step1, body1Step1))
                    add(entry("turn2_step0_geofence_sentinel_wake", h2Step0, body2Step0))
                    add(entry("turn3_step0_human_after_sentinel", h3Step0, body3Step0))
                })
            }
            val file = File(path)
            file.parentFile?.mkdirs()
            file.writeText(prettyJson.encodeToString(payload) + "\n")
        }
    }
}
