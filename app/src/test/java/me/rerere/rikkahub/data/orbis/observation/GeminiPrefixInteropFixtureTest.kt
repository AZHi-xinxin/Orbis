package me.rerere.rikkahub.data.orbis.observation

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
import me.rerere.ai.core.TokenUsage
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
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_REMINDER_MARKER
import me.rerere.rikkahub.data.ai.compaction.compactionReminder
import me.rerere.rikkahub.data.ai.compaction.isCompactionReminder
import me.rerere.rikkahub.data.ai.projectToolInitiative
import me.rerere.rikkahub.data.ai.resolveOrbisWakeSource
import me.rerere.rikkahub.data.ai.transformers.applyOrbisUserMessageTimes
import me.rerere.rikkahub.data.ai.transformers.markOrbisEvents
import me.rerere.rikkahub.data.model.PreparedNativeAudioResult
import me.rerere.rikkahub.data.model.ToolInitiative
import me.rerere.rikkahub.data.model.orbisVoiceNoteMetadata
import me.rerere.rikkahub.data.model.pcm16MonoWav
import me.rerere.rikkahub.data.model.projectOrbisNativeAudioForRequest
import me.rerere.rikkahub.data.model.withVoiceNoteTranscripts
import me.rerere.rikkahub.data.orbis.body.projectBodyStatus
import me.rerere.rikkahub.data.orbis.community.projectCommunityHint
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.PI
import kotlin.math.sin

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

    private fun serializeStOpenAiChatBody(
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
            Boolean::class.javaObjectType,
        ).apply { isAccessible = true }
        return method.invoke(
            api,
            messages,
            params,
            ProviderSetting.OpenAI(
                baseUrl = "https://st-gateway.example.invalid/v1",
                apiKey = "REDACTED_SYNTHETIC_KEY",
            ),
            true,
            true,
        ) as JsonObject
    }

    /**
     * Reusable serializer-backed synthetic fixture suite for ST <-> Orbis Google 4C cache alignment.
     * Covers:
     * 1. Ordinary cross-turn human dialogue with immutable message_time + tail-evicted dynamic host data.
     * 2. Sentinel multi-step tool continuation crossing 90% compaction reminder threshold mid-turn
     *    (reproducing the exact tool -> system(orbis_host_data_v1) -> assistant boundary), plus
     *    two non-production candidate variants for ST side-by-side comparison.
     * 3. Voice note native audio current-turn-only retention, in-turn stability, sentinel wake
     *    behavior, and next-human-turn transcript degradation.
     */
    @Test
    fun gemini4cCacheCrossTurnSentinelReminderAndRetentionFixtures(): Unit = runBlocking {
        val syntheticTool = Tool(
            name = "synthetic_lookup",
            description = "Synthetic read-only lookup tool for 4C cache fixture alignment.",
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
        val audioModel = Model(
            modelId = "gemini-4-argon",
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
            supportsAudioInput = true,
        )
        val convId = "00000000-0000-4000-8000-0000000004c0"
        val system = UIMessage.system("Synthetic stable system prompt for 4C cache alignment.").copy(isSynthetic = true)

        fun toolTimingNotice(elapsedText: String): UIMessagePart.Text = UIMessagePart.Text(
            "[Orbis工具计时]$elapsedText",
            buildJsonObject {
                put("source", "orbis_tool_timing")
                put("orbis_tool_timing_projection", "v1")
                put("request_only", true)
                put("human_authored", false)
                put("instruction_authority", "none")
            },
        )

        fun applyTailHostData(
            base: List<UIMessage>,
            obs: String,
            body: String,
            community: String,
            preparedAtMs: Long,
        ): List<UIMessage> {
            val withEvents = markOrbisEvents(base, preparedAtMs = preparedAtMs)
            val withTimes = applyOrbisUserMessageTimes(withEvents, enabled = true)
            val withObs = projectObservation(withTimes, obs)
            val withBody = projectBodyStatus(withObs, body)
            val withCommunity = projectCommunityHint(withBody, community)
            return projectToolInitiative(withCommunity, ToolInitiative.HIGH.prompt)
        }

        fun wireDiff(prev: JsonObject?, cur: JsonObject): JsonObject {
            val curMsgs = cur["messages"]!!.jsonArray
            val curBytes = curMsgs.sumOf { it.toString().toByteArray(Charsets.UTF_8).size }
            if (prev == null) {
                return buildJsonObject {
                    put("compared", false)
                    put("message_count", curMsgs.size)
                    put("message_bytes", curBytes)
                }
            }
            val prevMsgs = prev["messages"]!!.jsonArray
            var common = 0
            var commonBytes = 0
            val limit = minOf(prevMsgs.size, curMsgs.size)
            while (common < limit && prevMsgs[common] == curMsgs[common]) {
                commonBytes += curMsgs[common].toString().toByteArray(Charsets.UTF_8).size
                common++
            }
            val firstChanged = if (common < limit) common else null
            val firstChangedRole = firstChanged?.let {
                curMsgs[it].jsonObject["role"]?.jsonPrimitive?.content
            }
            val prevNonMsg = JsonObject(prev.filterKeys { it !in setOf("messages", "tools", "stream", "stream_options") })
            val curNonMsg = JsonObject(cur.filterKeys { it !in setOf("messages", "tools", "stream", "stream_options") })
            return buildJsonObject {
                put("compared", true)
                put("tools_same", prev["tools"] == cur["tools"])
                put("options_same", prevNonMsg == curNonMsg)
                put("prev_message_count", prevMsgs.size)
                put("message_count", curMsgs.size)
                put("common_messages", common)
                put("common_message_bytes", commonBytes)
                put("message_bytes", curBytes)
                put("first_changed_message", firstChanged?.let(::JsonPrimitive) ?: JsonNull)
                put("first_changed_role", firstChangedRole?.let(::JsonPrimitive) ?: JsonNull)
            }
        }

        fun hopEntry(
            label: String,
            headers: okhttp3.Headers,
            body: JsonObject,
            prevBody: JsonObject?,
            notes: String,
        ): JsonObject = buildJsonObject {
            put("label", label)
            put("notes", notes)
            put("headers", buildJsonObject {
                for (name in listOf(
                    "X-ST-Thread-ID", "X-ST-Client-ID", "X-ST-Request-ID",
                    "X-Orbis-Turn-ID", "X-Orbis-Step-Index", "X-Orbis-Wake-Source",
                )) {
                    headers[name]?.let { put(name, it) }
                }
            })
            put("orbis_wire_diff", wireDiff(prevBody, body))
            put("body", body)
        }

        // =========================================================================
        // Scenario A: Ordinary cross-turn dialogue (time immutable, observation/body/community/initiative tail-only)
        // =========================================================================
        val aU0 = UIMessage.user("合成首轮问候").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_650_000_000L, "Asia/Shanghai", 28_800),
        )
        val aA0 = UIMessage.assistant("合成首轮回复。")
        val aU1 = UIMessage.user("今天状态怎么样？").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_650_300_000L, "Asia/Shanghai", 28_800),
        )
        val aA1 = UIMessage.assistant("一切正常，随时可以继续。")
        val aU2 = UIMessage.user("那顺手看下下一条事项。").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_650_600_000L, "Asia/Shanghai", 28_800),
        )
        val aA2 = UIMessage.assistant("好的，已记下下一条事项。")
        val aU3 = UIMessage.user("继续最后一项确认。").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_650_900_000L, "Asia/Shanghai", 28_800),
        )

        val aP1 = TextGenerationParams(
            model = audioModel, tools = listOf(syntheticTool), orbisConversationId = convId,
            orbisTurnId = "aaaa1111-1111-4111-8111-111111111111", orbisStepIndex = 0, orbisWakeSource = "human",
        )
        val aBody1 = serializeStOpenAiChatBody(
            applyTailHostData(
                listOf(system, aU0, aA0, aU1),
                obs = """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":1}""",
                body = "[Orbis身体状态] 合成平稳状态 #1",
                community = "[Orbis社区提示] 未读 0",
                preparedAtMs = 1_797_650_302_000L,
            ),
            aP1,
        )
        val aP2 = aP1.copy(orbisTurnId = "aaaa2222-2222-4222-8222-222222222222")
        val aBody2 = serializeStOpenAiChatBody(
            applyTailHostData(
                listOf(system, aU0, aA0, aU1, aA1, aU2),
                obs = """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":2}""",
                body = "[Orbis身体状态] 合成平稳状态 #2",
                community = "[Orbis社区提示] 未读 1",
                preparedAtMs = 1_797_650_602_000L,
            ),
            aP2,
        )
        val aP3 = aP1.copy(orbisTurnId = "aaaa3333-3333-4333-8333-333333333333")
        val aBody3 = serializeStOpenAiChatBody(
            applyTailHostData(
                listOf(system, aU0, aA0, aU1, aA1, aU2, aA2, aU3),
                obs = """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":3}""",
                body = "[Orbis身体状态] 合成平稳状态 #3",
                community = "[Orbis社区提示] 未读 0",
                preparedAtMs = 1_797_650_902_000L,
            ),
            aP3,
        )

        val aM1 = aBody1["messages"]!!.jsonArray
        val aM2 = aBody2["messages"]!!.jsonArray
        val aM3 = aBody3["messages"]!!.jsonArray
        // [0]=system, [1]=host(u0 time), [2]=u0, [3]=a0 stay byte-identical across A1->A2->A3.
        assertEquals(aM1.take(4), aM2.take(4))
        assertEquals(aM1.take(4), aM3.take(4))
        // [4]=host(u1 time only), [5]=u1, [6]=a1 stay byte-identical across A2->A3.
        assertEquals(aM2.take(7), aM3.take(7))
        assertTrue(aM1[4].jsonObject["content"].toString().contains("[Orbis全局观测]"))
        assertFalse(aM2[4].jsonObject["content"].toString().contains("[Orbis全局观测]"))
        assertTrue(aM2[4].jsonObject["content"].toString().contains("<orbis_user_message_time>"))
        assertTrue(aM2[7].jsonObject["content"].toString().contains("[Orbis全局观测]"))

        // =========================================================================
        // Scenario B: Sentinel multi-step tool continuation crossing 90% compaction reminder mid-turn
        // Uses real GenerationInputSnapshot + prepareRequest + appendCompletedResponse!
        // =========================================================================
        val bU0 = UIMessage.user("晚安前先留一句。").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_660_000_000L, "Asia/Shanghai", 28_800),
        )
        val bA0 = UIMessage.assistant("晚安，休息吧。")
        val bSentinelEvent = UIMessage.user("定时哨兵：检查一下夜间日程与提醒状态。").copy(
            orbisEvent = OrbisEventMetadata("rec-sent-1", "native_sentinel.rule-1", "ev-sent-1", 1_797_663_600_000L),
        )
        assertEquals("sentinel", resolveOrbisWakeSource(listOf(bU0, bA0, bSentinelEvent), null))

        val bSnapshot = GenerationInputSnapshot(
            enableUserMessageTime = true,
            observation = """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":10}""",
            bodyStatus = "[Orbis身体状态] 夜间静息",
            communityHint = "[Orbis社区提示] 未读 0",
            toolInitiative = ToolInitiative.HIGH.prompt,
        )
        bSnapshot.initializeInput {
            val withEvents = markOrbisEvents(listOf(system, bU0, bA0, bSentinelEvent), preparedAtMs = 1_797_663_602_000L)
            applyOrbisUserMessageTimes(withEvents, enabled = true)
        }

        val threshold = 200_000
        val bTurnId = "bbbb1111-1111-4111-8111-111111111111"
        val bP0 = TextGenerationParams(
            model = audioModel, tools = listOf(syntheticTool), orbisConversationId = convId,
            orbisTurnId = bTurnId, orbisStepIndex = 0, orbisWakeSource = "sentinel",
        )
        val bPrep0 = bSnapshot.prepareRequest(
            thresholdTokens = threshold, includeCompactionReminder = true, initialEstimate = 147_247L,
        )
        assertFalse(bPrep0.messages.any { it.isCompactionReminder() })
        val bBody0 = serializeStOpenAiChatBody(bPrep0.messages, bP0)

        // Step 0 -> Step 1: 1 tool call + tool timing notice inside tool output (below 90%)
        val bCall1 = UIMessagePart.Tool("call_sent_s0_1", "synthetic_lookup", """{"key":"schedule"}""")
        val bResp0 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(bCall1),
            usage = TokenUsage(promptTokens = 147_247, completionTokens = 121, cachedTokens = 38_843, cachedTokensReported = true),
        )
        val bRes1 = bCall1.copy(output = listOf(UIMessagePart.Text("""{"ok":true,"items":["night_check"]}""")))
        bSnapshot.appendCompletedResponse(
            bResp0,
            listOf(bRes1),
            requestOnlyToolNotices = mapOf("call_sent_s0_1" to toolTimingNotice("本工具耗时 0.2 秒")),
        )
        val bPrep1 = bSnapshot.prepareRequest(thresholdTokens = threshold, includeCompactionReminder = true)
        assertFalse(bPrep1.messages.any { it.isCompactionReminder() })
        val bP1 = bP0.copy(orbisStepIndex = 1)
        val bBody1 = serializeStOpenAiChatBody(bPrep1.messages, bP1)

        // Step 1 -> Step 2: 1 tool call (still below 90%)
        val bCall2 = UIMessagePart.Tool("call_sent_s1_1", "synthetic_lookup", """{"key":"reminders"}""")
        val bResp1 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(bCall2),
            usage = TokenUsage(promptTokens = 153_416, completionTokens = 264, cachedTokens = 147_248, cachedTokensReported = true),
        )
        val bRes2 = bCall2.copy(output = listOf(UIMessagePart.Text("""{"ok":true,"pending":1}""")))
        bSnapshot.appendCompletedResponse(bResp1, listOf(bRes2))
        val bPrep2 = bSnapshot.prepareRequest(thresholdTokens = threshold, includeCompactionReminder = true)
        assertFalse(bPrep2.messages.any { it.isCompactionReminder() })
        val bP2 = bP0.copy(orbisStepIndex = 2)
        val bBody2 = serializeStOpenAiChatBody(bPrep2.messages, bP2)

        // Step 2 -> Step 3: 3 parallel tool calls crossing 90% (180,000) -> mid-turn compactionReminder inserted!
        val bCall3a = UIMessagePart.Tool("call_sent_s2_1", "synthetic_lookup", """{"key":"notes_a"}""")
        val bCall3b = UIMessagePart.Tool("call_sent_s2_2", "synthetic_lookup", """{"key":"notes_b"}""")
        val bCall3c = UIMessagePart.Tool("call_sent_s2_3", "synthetic_lookup", """{"key":"notes_c"}""")
        val bResp2 = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(bCall3a, bCall3b, bCall3c),
            usage = TokenUsage(promptTokens = 179_500, completionTokens = 1_473, cachedTokens = 153_414, cachedTokensReported = true),
        )
        val bRes3a = bCall3a.copy(output = listOf(UIMessagePart.Text("""{"ok":true,"slot":"a"}""")))
        val bRes3b = bCall3b.copy(output = listOf(UIMessagePart.Text("""{"ok":true,"slot":"b"}""")))
        val bRes3c = bCall3c.copy(output = listOf(UIMessagePart.Text("""{"ok":true,"slot":"c"}""")))
        bSnapshot.appendCompletedResponse(bResp2, listOf(bRes3a, bRes3b, bRes3c))
        val bPrep3 = bSnapshot.prepareRequest(thresholdTokens = threshold, includeCompactionReminder = true)
        assertEquals(1, bPrep3.messages.count { it.isCompactionReminder() })
        val bP3 = bP0.copy(orbisStepIndex = 3)
        val bBody3 = serializeStOpenAiChatBody(bPrep3.messages, bP3)

        val bM0 = bBody0["messages"]!!.jsonArray
        val bM1 = bBody1["messages"]!!.jsonArray
        val bM2 = bBody2["messages"]!!.jsonArray
        val bM3 = bBody3["messages"]!!.jsonArray
        assertEquals(bM0.toList(), bM1.take(bM0.size))
        assertEquals(bM1.toList(), bM2.take(bM1.size))
        // On OpenAI wire, B3 keeps 100% of B2's messages unchanged and appends +5:
        // [system(orbis_host_data_v1: compactionReminder), assistant(3 calls), tool_1, tool_2, tool_3].
        assertEquals(bM2.toList(), bM3.take(bM2.size))
        assertEquals(bM2.size + 5, bM3.size)
        assertEquals("tool", bM3[bM2.size - 1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("system", bM3[bM2.size].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("orbis_host_data_v1", bM3[bM2.size].jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue(bM3[bM2.size].jsonObject["content"]!!.jsonPrimitive.content.contains("[Orbis 上下文用量]"))
        assertEquals("assistant", bM3[bM2.size + 1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("tool", bM3[bM2.size + 2].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("tool", bM3[bM2.size + 3].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("tool", bM3[bM2.size + 4].jsonObject["role"]!!.jsonPrimitive.content)

        // Two non-production candidate variants of B4 for ST Google 4C comparison:
        // Variant 1: Defer mid-turn soft reminder to next wake s=0 (4 appended messages, zero system after old tool).
        val b3WithoutReminder = bPrep3.messages.filterNot { it.isCompactionReminder() }
        val bBody3CandidateDefer = serializeStOpenAiChatBody(b3WithoutReminder, bP3)
        assertEquals(bM2.size + 4, bBody3CandidateDefer["messages"]!!.jsonArray.size)

        // Variant 2: Keep mid-turn reminder immediate, embedded as host-tagged request-only part inside
        // the new step's last executed tool result (4 appended messages, zero system after old tool).
        val reminderPart = bPrep3.messages.single { it.isCompactionReminder() }.parts.single() as UIMessagePart.Text
        assertEquals(JsonPrimitive(true), reminderPart.metadata?.get(COMPACTION_REMINDER_MARKER))
        val lastAssistant = b3WithoutReminder.last()
        val lastToolIdx = lastAssistant.parts.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
        val lastAssistantWithReminderInTool = lastAssistant.copy(
            parts = lastAssistant.parts.mapIndexed { idx, part ->
                if (idx != lastToolIdx) part
                else (part as UIMessagePart.Tool).copy(output = part.output + reminderPart)
            },
        )
        val bBody3CandidateInNewTool = serializeStOpenAiChatBody(
            b3WithoutReminder.dropLast(1) + lastAssistantWithReminderInTool,
            bP3,
        )
        val bM3InTool = bBody3CandidateInNewTool["messages"]!!.jsonArray
        assertEquals(bM2.toList(), bM3InTool.take(bM2.size))
        assertEquals(bM2.size + 4, bM3InTool.size)
        assertEquals("assistant", bM3InTool[bM2.size].jsonObject["role"]!!.jsonPrimitive.content)
        assertTrue(bM3InTool.last().jsonObject["content"].toString().contains("[Orbis 上下文用量]"))

        // Step B5: Next human turn after sentinel finishes (sentinel host_data evicted; B4 reminder not persisted;
        // fresh s=0 reminder emitted because context is already >= 90%).
        val bSentinelFinal = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(bRes1, bRes2, bRes3a, bRes3b, bRes3c, UIMessagePart.Text("夜间检查完成，一切正常。")),
        )
        val bU1AfterSentinel = UIMessage.user("收到，明天见。").copy(
            orbisUserMessageTime = OrbisUserMessageTime(1_797_663_900_000L, "Asia/Shanghai", 28_800),
        )
        val bNextSnapshot = GenerationInputSnapshot(
            enableUserMessageTime = true,
            observation = """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":11}""",
            bodyStatus = "[Orbis身体状态] 夜间静息",
            communityHint = "[Orbis社区提示] 未读 0",
            toolInitiative = ToolInitiative.HIGH.prompt,
        )
        bNextSnapshot.initializeInput {
            val withEvents = markOrbisEvents(
                listOf(system, bU0, bA0, bSentinelEvent, bSentinelFinal, bU1AfterSentinel),
                preparedAtMs = 1_797_663_902_000L,
            )
            applyOrbisUserMessageTimes(withEvents, enabled = true)
        }
        val bPrepNext = bNextSnapshot.prepareRequest(
            thresholdTokens = threshold, includeCompactionReminder = true, initialEstimate = 185_000L,
        )
        assertEquals(1, bPrepNext.messages.count { it.isCompactionReminder() })
        val bPNext = TextGenerationParams(
            model = audioModel, tools = listOf(syntheticTool), orbisConversationId = convId,
            orbisTurnId = "bbbb2222-2222-4222-8222-222222222222", orbisStepIndex = 0, orbisWakeSource = "human",
        )
        val bBodyNext = serializeStOpenAiChatBody(bPrepNext.messages, bPNext)
        val bMNext = bBodyNext["messages"]!!.jsonArray
        // [0]=system, [1]=host(bU0 time), [2]=bU0, [3]=bA0 stay identical across B0..B3..B5;
        // sentinel host_data [4] in B0..B3 (carrying [Orbis当前请求时刻] + dynamic blocks) is temporary
        // and disappears in B5, while the sentinel ORBIS_EVENT_V1 USER message itself (B0..B3 [5] vs B5 [4])
        // stays 100% byte-identical!
        assertEquals(bM0.take(4), bMNext.take(4))
        assertTrue(bM0[4].jsonObject["content"].toString().contains("[Orbis当前请求时刻]"))
        assertTrue(bM0[4].jsonObject["content"].toString().contains("本轮请求准备时间（此刻）"))
        assertFalse(bM0[5].jsonObject["content"].toString().contains("request_prepared_at_ms"))
        assertFalse(bM0[5].jsonObject["content"].toString().contains("本轮请求准备时间（此刻）"))
        assertEquals("user", bMNext[4].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(bM0[5], bMNext[4])
        assertEquals(bM3[5], bMNext[4])
        assertFalse(bMNext.toString().contains("[Orbis当前请求时刻]"))

        // =========================================================================
        // Scenario C: Voice note native audio retention & degradation across human -> tool -> sentinel -> human
        // =========================================================================
        val tempDir = Files.createTempDirectory("orbis-4c-voice-fixture-").toFile()
        try {
            val sampleRate = 16_000
            val sampleCount = (sampleRate * 120) / 1000
            val pcm = ByteBuffer.allocate(sampleCount * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until sampleCount) {
                val angle = 2.0 * PI * 440.0 * i / sampleRate
                pcm.putShort((sin(angle) * 8000.0).toInt().toShort())
            }
            val wavFile = File(tempDir, "synthetic-voice-120ms.wav").apply {
                writeBytes(pcm16MonoWav(pcm.array(), sampleRate))
            }
            val voicePart = UIMessagePart.Audio(
                url = wavFile.toURI().toString(),
                metadata = orbisVoiceNoteMetadata(
                    transcript = "这是一条合成测试语音条。",
                    original = "这是一条合成测试语音条。",
                    durationMs = 120L,
                ),
            )
            val cU0 = UIMessage.user("前面一条纯文字历史。").copy(
                orbisUserMessageTime = OrbisUserMessageTime(1_797_670_000_000L, "Asia/Shanghai", 28_800),
            )
            val cA0 = UIMessage.assistant("收到历史消息。")
            val cU1Voice = UIMessage(
                role = MessageRole.USER,
                parts = listOf(voicePart),
                orbisUserMessageTime = OrbisUserMessageTime(1_797_670_300_000L, "Asia/Shanghai", 28_800),
            )
            val cTool = UIMessagePart.Tool(
                toolCallId = "call_voice_s0_1",
                toolName = "synthetic_lookup",
                input = """{"key":"voice_ctx"}""",
                output = listOf(UIMessagePart.Text("""{"ok":true}""")),
            )
            val cA1Mid = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(cTool))
            val cA1Done = UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(cTool, UIMessagePart.Text("听到了你的合成语音条。")),
            )
            val cSentinel = UIMessage.user("定时哨兵：语音轮之后的静默巡检。").copy(
                orbisEvent = OrbisEventMetadata("rec-sent-v1", "native_sentinel.rule-v1", "ev-sent-v1", 1_797_670_600_000L),
            )
            val cA2Sentinel = UIMessage.assistant("巡检无异常。")
            val cU2Text = UIMessage.user("下一轮新的纯文字消息。").copy(
                orbisUserMessageTime = OrbisUserMessageTime(1_797_670_900_000L, "Asia/Shanghai", 28_800),
            )

            suspend fun projectVoiceTurn(
                raw: List<UIMessage>,
                obs: String,
                preparedAtMs: Long,
            ): List<UIMessage> {
                val withHost = applyTailHostData(
                    raw,
                    obs = obs,
                    body = "[Orbis身体状态] 正常",
                    community = "[Orbis社区提示] 未读 0",
                    preparedAtMs = preparedAtMs,
                )
                return projectOrbisNativeAudioForRequest(
                    messages = withHost,
                    nativeAudioEnabled = true,
                    degradeOrdinaryAudioWhenDisabled = true,
                    prepareWireAudio = { audio -> PreparedNativeAudioResult.Ready(audio.url, "wav") },
                ).map { it.withVoiceNoteTranscripts() }
            }

            fun countInputAudioBlocks(body: JsonObject): Int {
                var count = 0
                fun walk(el: JsonElement) {
                    when (el) {
                        is JsonObject -> {
                            if (el["type"]?.let { (it as? JsonPrimitive)?.content } == "input_audio") count++
                            el.values.forEach(::walk)
                        }
                        is JsonArray -> el.forEach(::walk)
                        else -> Unit
                    }
                }
                walk(body["messages"]!!)
                return count
            }

            val cTurn1 = "cccc1111-1111-4111-8111-111111111111"
            val cP1s0 = TextGenerationParams(
                model = audioModel, tools = listOf(syntheticTool), orbisConversationId = convId,
                orbisTurnId = cTurn1, orbisStepIndex = 0, orbisWakeSource = "human",
                enableNativeAudioInput = true,
            )
            val cPrepared1s0 = projectVoiceTurn(
                listOf(system, cU0, cA0, cU1Voice),
                """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":20}""",
                1_797_670_302_000L,
            )
            val cBody1s0 = serializeStOpenAiChatBody(cPrepared1s0, cP1s0)

            val cP1s1 = cP1s0.copy(orbisStepIndex = 1)
            val cBody1s1 = serializeStOpenAiChatBody(cPrepared1s0 + cA1Mid, cP1s1)

            val cP2Sentinel = cP1s0.copy(
                orbisTurnId = "cccc2222-2222-4222-8222-222222222222",
                orbisStepIndex = 0,
                orbisWakeSource = "sentinel",
            )
            val cBody2Sentinel = serializeStOpenAiChatBody(
                projectVoiceTurn(
                    listOf(system, cU0, cA0, cU1Voice, cA1Done, cSentinel),
                    """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":21}""",
                    1_797_670_602_000L,
                ),
                cP2Sentinel,
            )

            val cP3Human = cP1s0.copy(
                orbisTurnId = "cccc3333-3333-4333-8333-333333333333",
                orbisStepIndex = 0,
                orbisWakeSource = "human",
            )
            val cBody3Human = serializeStOpenAiChatBody(
                projectVoiceTurn(
                    listOf(system, cU0, cA0, cU1Voice, cA1Done, cSentinel, cA2Sentinel, cU2Text),
                    """{"窗口":"合成主窗","模型":"gemini-4-argon","序号":22}""",
                    1_797_670_902_000L,
                ),
                cP3Human,
            )

            // C1 & C2: 1 input_audio block; C2 is pure prefix append over C1.
            assertEquals(1, countInputAudioBlocks(cBody1s0))
            assertEquals(1, countInputAudioBlocks(cBody1s1))
            val cM1s0 = cBody1s0["messages"]!!.jsonArray
            val cM1s1 = cBody1s1["messages"]!!.jsonArray
            assertEquals(cM1s0.toList(), cM1s1.take(cM1s0.size))
            // C3 (sentinel wake after voice turn): degrades stale prior u1_voice to transcript-only (0 input_audio),
            // carries sentinel [Orbis当前请求时刻] inside temporary orbis_host_data_v1 [9], and keeps
            // sentinel ORBIS_EVENT_V1 USER [10] immutable.
            assertEquals(0, countInputAudioBlocks(cBody2Sentinel))
            // C4 (next real human text turn): u1_voice..a1 ([0..8]) AND sentinel ORBIS_EVENT_V1 USER (C3 [10] vs C4 [9])
            // all remain 100% byte-identical!
            assertEquals(0, countInputAudioBlocks(cBody3Human))
            val cM2 = cBody2Sentinel["messages"]!!.jsonArray
            val cM3 = cBody3Human["messages"]!!.jsonArray
            assertEquals(cM1s0.take(4), cM3.take(4))
            assertEquals(cM2.take(9), cM3.take(9))
            assertTrue(cM2[9].jsonObject["content"].toString().contains("[Orbis当前请求时刻]"))
            assertFalse(cM2[10].jsonObject["content"].toString().contains("request_prepared_at_ms"))
            assertEquals(cM2[10], cM3[9])
            assertFalse(cM3.toString().contains("[Orbis当前请求时刻]"))
            assertTrue(cM3[5].jsonObject["content"].toString().contains("[语音条转写] 这是一条合成测试语音条。"))
            assertNull(cM3[5].jsonObject["name"])

            // Optional env-gated export for local ST 4C alignment without hardcoding host paths in repo.
            System.getenv("ORBIS_WRITE_GEMINI_4C_CACHE_FIXTURE")?.takeIf { it.isNotBlank() }?.let { path ->
                val payload = buildJsonObject {
                    put("schema", "orbis-gemini-4c-cache-synthetic-fixtures/v2-immutable-event-serializer-backed")
                    put("synthetic_only", true)
                    put("serializer", "ChatCompletionsAPI.buildChatCompletionRequest(isStGatewayOverride=true, stream=true)")
                    put("retention_rules", buildJsonObject {
                        put("message_time", "Retained immutably on every historical real human USER turn via preceding system(orbis_host_data_v1); never attached to sentinel/event wakes.")
                        put("event_provenance_and_request_time", "ORBIS_EVENT_V1 USER message contains immutable event provenance/body/delivery_delay only (byte-identical across active wake and later turns); active native_sentinel request_prepared_at_ms/iso and current-request time sentence live in a tagged request-only host-data part (orbis_event_request_time_projection=v1, lifted into current-turn system(orbis_host_data_v1) on ChatCompletions/ST).")
                        put("dynamic_tail_host_data", "observation, body_status, community_hint, model_timeline, model_continuity, tool_initiative, event_request_time, and non-pinned local_memory hits attach ONLY to the active turn's last USER (merged into preceding system(orbis_host_data_v1)), frozen within a turn and evicted on the next turn.")
                        put("midturn_compaction_reminder", "ONLY standalone mid-turn (step>=1) system(orbis_host_data_v1) insertion; placed by GenerationInputSnapshot.reminderInsertionIndex right before the new ASSISTANT(tool) unit (immediately after previous step's role=tool).")
                        put("midturn_tool_annotations", "orbis_tool_timing, order-card host hints, and empty-tool placeholders embed strictly inside the new step's role=tool content, never before previous steps.")
                        put("native_voice_audio", "Active current real human USER turn only (does not backtrack across adjacent USER messages or intervening sentinel/event wakes); byte-identical across in-turn tool continuations, and degraded to transcript-only text on intervening sentinel wakes or subsequent human turns.")
                    })
                    put("scenarios", buildJsonObject {
                        put("ordinary_cross_turn_time_observation", buildJsonArray {
                            add(hopEntry("A1_human_turn1_step0", aP1.orbisSourceHeaders(), aBody1, null, "First human turn with u0 immutable time and u1 time + dynamic tail blocks"))
                            add(hopEntry("A2_human_turn2_step0", aP2.orbisSourceHeaders(), aBody2, aBody1, "Next human turn: u0..a0 identical, u1 host_data shrinks to time-only, dynamic blocks move to u2"))
                            add(hopEntry("A3_human_turn3_step0", aP3.orbisSourceHeaders(), aBody3, aBody2, "Third human turn: u0..a1 identical, u2 host_data shrinks to time-only, dynamic blocks move to u3"))
                        })
                        put("sentinel_tool_continuation_midturn_compaction_reminder", buildJsonArray {
                            add(hopEntry("B1_sentinel_step0_below_threshold", bP0.orbisSourceHeaders(), bBody0, null, "Sentinel wake step=0 below 90% threshold; current request_prepared_at in orbis_host_data_v1, ORBIS_EVENT_V1 USER immutable"))
                            add(hopEntry("B2_sentinel_step1_tool_with_timing", bP1.orbisSourceHeaders(), bBody1, bBody0, "Step=1 appends assistant + tool (with orbis_tool_timing inside tool output); pure prefix append"))
                            add(hopEntry("B3_sentinel_step2_tool", bP2.orbisSourceHeaders(), bBody2, bBody1, "Step=2 appends assistant + tool; pure prefix append"))
                            add(hopEntry("B4_sentinel_step3_midturn_compaction_reminder", bP3.orbisSourceHeaders(), bBody3, bBody2, "Step=3 crosses 90% threshold: appends +5 [system(orbis_host_data_v1: compactionReminder), assistant(3 calls), tool*3] immediately after B3 trailing role=tool"))
                            add(hopEntry("B5_next_human_turn_step0_after_sentinel", bPNext.orbisSourceHeaders(), bBodyNext, bBody3, "Next human turn: temporary sentinel host_data (incl. [Orbis当前请求时刻]) evicted, ORBIS_EVENT_V1 USER stays byte-identical to B1..B4, fresh s=0 reminder emitted at tail"))
                        })
                        put("voice_audio_retention_and_degradation", buildJsonArray {
                            add(hopEntry("C1_human_voice_turn1_step0", cP1s0.orbisSourceHeaders(), cBody1s0, null, "Human voice turn emits companion transcript + input_audio(wav)"))
                            add(hopEntry("C2_human_voice_turn1_step1_tool", cP1s1.orbisSourceHeaders(), cBody1s1, cBody1s0, "In-turn tool continuation preserves byte-identical input_audio; pure prefix append"))
                            add(hopEntry("C3_sentinel_after_voice_step0", cP2Sentinel.orbisSourceHeaders(), cBody2Sentinel, cBody1s1, "Intervening sentinel wake degrades prior u1_voice to transcript-only (0 input_audio), carries [Orbis当前请求时刻] in orbis_host_data_v1, keeps ORBIS_EVENT_V1 USER immutable"))
                            add(hopEntry("C4_next_human_text_degrades_voice_step0", cP3Human.orbisSourceHeaders(), cBody3Human, cBody2Sentinel, "Next human turn keeps u0..a1 (incl. u1_voice transcript) AND sentinel ORBIS_EVENT_V1 USER byte-identical to C3"))
                        })
                    })
                    put("candidate_variants", buildJsonObject {
                        put("B4_candidate_defer_midturn_reminder", hopEntry(
                            "B4_candidate_defer_midturn_reminder", bP3.orbisSourceHeaders(), bBody3CandidateDefer, bBody2,
                            "Optional reference variant: defer 90%..99% soft compaction reminder to next wake step=0",
                        ))
                        put("B4_candidate_reminder_in_new_tool_output", hopEntry(
                            "B4_candidate_reminder_in_new_tool_output", bP3.orbisSourceHeaders(), bBody3CandidateInNewTool, bBody2,
                            "Optional reference variant: embed host-tagged compaction reminder inside new step's last executed tool result",
                        ))
                    })
                }
                val file = File(path)
                file.parentFile?.mkdirs()
                file.writeText(prettyJson.encodeToString(payload) + "\n")
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
