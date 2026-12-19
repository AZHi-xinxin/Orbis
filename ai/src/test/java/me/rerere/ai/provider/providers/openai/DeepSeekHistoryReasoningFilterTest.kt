package me.rerere.ai.provider.providers.openai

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
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.buildCompactionPairParts
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant

/** Comprehensive wire and rule unit tests for DeepSeek controllable history reasoning filter. */
class DeepSeekHistoryReasoningFilterTest {
    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    private val dummyTool = Tool("lookup", "synthetic tool", execute = { error("must not execute") })

    private fun buildRequest(
        messages: List<UIMessage>,
        filter: DeepSeekReasoningFilterConfig? = null,
        host: String = "api.deepseek.com",
        modelId: String = "deepseek-v4-flash-vision-exp",
        includeHistoryReasoning: Boolean = true,
        tools: Boolean = true,
        stream: Boolean = false,
        customBody: List<CustomBody> = emptyList(),
        reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    ): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val params = TextGenerationParams(
            model = Model(modelId = modelId, abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
            tools = if (tools) listOf(dummyTool) else emptyList(),
            reasoningLevel = reasoningLevel,
            customBody = customBody,
            deepSeekReasoningFilter = filter,
        )
        val provider = ProviderSetting.OpenAI(
            baseUrl = "https://$host/v1",
            includeHistoryReasoning = includeHistoryReasoning,
        )
        return method.invoke(api, messages, params, provider, stream) as JsonObject
    }

    private fun JsonObject.wireMessages(): List<JsonObject> =
        getValue("messages").jsonArray.map { it.jsonObject }

    private fun assistantMsg(reasoning: String, text: String = "正文回复"): UIMessage =
        UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning(reasoning), UIMessagePart.Text(text)),
        )

    private fun toolAssistantMsg(reasoningBefore: String, reasoningAfter: String? = null, textAfter: String? = "工具后回复"): UIMessage {
        val parts = mutableListOf<UIMessagePart>(
            UIMessagePart.Reasoning(reasoningBefore),
            UIMessagePart.Tool("call_1", "lookup", "{}", output = listOf(UIMessagePart.Text("tool result"))),
        )
        if (reasoningAfter != null) parts.add(UIMessagePart.Reasoning(reasoningAfter))
        if (textAfter != null) parts.add(UIMessagePart.Text(textAfter))
        return UIMessage(role = MessageRole.ASSISTANT, parts = parts)
    }

    @Test
    fun `gate isolation keeps non-DeepSeek, OpenRouter, no-tools, opt-out and caller messages byte-identical`() {
        val messages = listOf(
            UIMessage.user("第一轮"),
            toolAssistantMsg("用户说要查天气\n好，发。", "整理完结果"),
            UIMessage.user("第二轮"),
        )
        val aggressive = DeepSeekReasoningFilterConfig(mode = DeepSeekReasoningFilterMode.CLEAR_ALL)

        for (stream in listOf(false, true)) {
            // Non-DeepSeek models on ST gateway or direct endpoints
            for ((host, model) in listOf(
                "st.example.invalid" to "gemini-2.5-pro",
                "st.example.invalid" to "gpt-5",
                "st.example.invalid" to "claude-opus-4-6",
                "openrouter.ai" to "deepseek/deepseek-v4-flash",
            )) {
                val baseline = buildRequest(messages, filter = null, host = host, modelId = model, stream = stream)
                val filtered = buildRequest(messages, filter = aggressive, host = host, modelId = model, stream = stream)
                assertEquals("Must be byte-identical for $host/$model", baseline.toString(), filtered.toString())
            }

            // No tools, tool_choice=none, includeHistoryReasoning=false
            assertEquals(
                buildRequest(messages, filter = null, tools = false, stream = stream).toString(),
                buildRequest(messages, filter = aggressive, tools = false, stream = stream).toString(),
            )
            assertEquals(
                buildRequest(messages, filter = null, customBody = listOf(CustomBody("tool_choice", JsonPrimitive("none"))), stream = stream).toString(),
                buildRequest(messages, filter = aggressive, customBody = listOf(CustomBody("tool_choice", JsonPrimitive("none"))), stream = stream).toString(),
            )
            assertEquals(
                buildRequest(messages, filter = null, includeHistoryReasoning = false, stream = stream).toString(),
                buildRequest(messages, filter = aggressive, includeHistoryReasoning = false, stream = stream).toString(),
            )

            // Caller-owned messages override
            val explicitMessages = buildJsonArray {
                add(buildJsonObject {
                    put("role", "assistant")
                    put("reasoning_content", "caller reasoning")
                    put("content", "caller text")
                })
            }
            assertEquals(
                buildRequest(messages, filter = null, customBody = listOf(CustomBody("messages", explicitMessages)), stream = stream).toString(),
                buildRequest(messages, filter = aggressive, customBody = listOf(CustomBody("messages", explicitMessages)), stream = stream).toString(),
            )
        }
    }

    @Test
    fun `four redlines protect current turn, compaction pairs, original objects, and never leak internal markers`() {
        val pairs = listOf(
            CompactionPair("用户说这是压缩对思考\n好，发。", "第一段压缩摘要"),
            CompactionPair("作为AI的压缩思考", "第二段压缩摘要"),
        )
        val compaction = UIMessage.assistant("").copy(
            parts = buildCompactionPairParts(pairs, buildJsonObject { put("event_id", "evt1") }, Instant.fromEpochMilliseconds(1)),
        )
        val oldAssistant = assistantMsg("历史旧思考", "历史回答")
        val currentTurnTool = toolAssistantMsg("本轮正在进行的工具规划思考", textAfter = null)
        val input = listOf(
            UIMessage.system("sys"),
            compaction,
            UIMessage.user("历史问题"),
            oldAssistant,
            UIMessage.user("当前问题"),
            currentTurnTool,
        )
        val beforeSnapshot = input.map { Json.encodeToString(UIMessage.serializer(), it) }

        val config = DeepSeekReasoningFilterConfig(
            mode = DeepSeekReasoningFilterMode.CLEAR_ALL,
            customKeywordsRaw = "压缩对思考",
        )
        val body = buildRequest(input, filter = config, host = "st.example.invalid", modelId = "deepseek-v4-flash-vision-exp")
        val wire = body.wireMessages()

        // Never leak internal transient marker into wire JSON
        assertFalse(body.toString().contains(SCRUBBED_EMPTY_REASONING_PLACEHOLDER_KEY))

        // Compaction pairs remain completely intact (messages[1] & messages[2])
        assertEquals(JsonPrimitive("用户说这是压缩对思考\n好，发。"), wire[1]["reasoning_content"])
        assertEquals(JsonPrimitive("第一段压缩摘要"), wire[1]["content"])
        assertEquals(JsonPrimitive("作为AI的压缩思考"), wire[2]["reasoning_content"])
        assertEquals(JsonPrimitive("第二段压缩摘要"), wire[2]["content"])

        // Historical ordinary assistant is scrubbed
        assertEquals(JsonPrimitive(""), wire[4]["reasoning_content"])
        assertEquals(JsonPrimitive("历史回答"), wire[4]["content"])

        // Current turn tool continuation (>= lastUserIndex) is NEVER scrubbed
        val currentAssistant = wire[6]
        assertEquals(JsonPrimitive("assistant"), currentAssistant["role"])
        assertEquals(JsonPrimitive("本轮正在进行的工具规划思考"), currentAssistant["reasoning_content"])

        // Original UIMessage objects are 100% immutable
        val afterSnapshot = input.map { Json.encodeToString(UIMessage.serializer(), it) }
        assertEquals(beforeSnapshot, afterSnapshot)
    }

    @Test
    fun `axu counterexample preserves trailing reasoning-only assistant after tool and standalone reasoning-only message`() {
        // Case 1: [Reasoning(R1), Tool(T1), Reasoning(R2_only_no_text)]
        val afterToolReasoningOnly = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Reasoning("先调工具查一下"),
                UIMessagePart.Tool("call_trailing", "lookup", "{}", output = listOf(UIMessagePart.Text("42"))),
                UIMessagePart.Reasoning("查完工具后只思考没发正文"),
            ),
        )
        val config = DeepSeekReasoningFilterConfig(
            mode = DeepSeekReasoningFilterMode.SELECTIVE,
            clearCompletedToolTurns = true,
        )
        val wire1 = buildRequest(
            messages = listOf(UIMessage.user("第一轮"), afterToolReasoningOnly, UIMessage.user("第二轮")),
            filter = config,
        ).wireMessages()

        // Must preserve: user -> assistant(tool_calls, reasoning_content="") -> tool -> assistant(reasoning_content="", content="") -> user
        assertEquals(listOf("user", "assistant", "tool", "assistant", "user"), wire1.map { it["role"]?.jsonPrimitive?.content })
        assertEquals(JsonPrimitive(""), wire1[1]["reasoning_content"])
        assertTrue(wire1[1]["tool_calls"]?.jsonArray?.isNotEmpty() == true)
        assertEquals(JsonPrimitive(""), wire1[3]["reasoning_content"])
        assertEquals(JsonPrimitive(""), wire1[3]["content"])
        assertFalse(wire1.toString().contains(SCRUBBED_EMPTY_REASONING_PLACEHOLDER_KEY))

        // Case 2: Standalone historical assistant message containing ONLY a Reasoning part (no Text, no Tool)
        val standaloneReasoningOnly = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("只有思考没有正文的旧轮")),
        )
        val wire2 = buildRequest(
            messages = listOf(UIMessage.user("第一轮"), standaloneReasoningOnly, UIMessage.user("第二轮")),
            filter = DeepSeekReasoningFilterConfig(mode = DeepSeekReasoningFilterMode.CLEAR_ALL),
        ).wireMessages()

        assertEquals(listOf("user", "assistant", "user"), wire2.map { it["role"]?.jsonPrimitive?.content })
        assertEquals(JsonPrimitive(""), wire2[1]["reasoning_content"])
        assertEquals(JsonPrimitive(""), wire2[1]["content"])

        // Case 3: Un-scrubbed blank message still dropped identically to existing behavior
        val untouchedBlank = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("   ")))
        val wire3 = buildRequest(
            messages = listOf(UIMessage.user("第一轮"), untouchedBlank, UIMessage.user("第二轮")),
            filter = DeepSeekReasoningFilterConfig(mode = DeepSeekReasoningFilterMode.CLEAR_ALL),
        ).wireMessages()
        assertEquals(listOf("user", "user"), wire3.map { it["role"]?.jsonPrimitive?.content })
    }

    @Test
    fun `selective built-in checkboxes match intended patterns without false positives`() {
        // 1. clearCompletedToolTurns across multi-assistant turn
        val turnWithTwoAssistants = listOf(
            UIMessage.user("帮我查一下"),
            toolAssistantMsg("规划工具调用", textAfter = null),
            assistantMsg("同一工具轮的第二条助手回复思考", "查到了"),
            UIMessage.user("纯聊天"),
            assistantMsg("很自然的纯聊天思考", "嗯我在"),
            UIMessage.user("下一轮"),
        )
        val toolReport = evaluateAndProjectDeepSeekHistoryReasoning(
            turnWithTwoAssistants,
            DeepSeekReasoningFilterConfig(mode = DeepSeekReasoningFilterMode.SELECTIVE, clearCompletedToolTurns = true),
        )
        assertEquals(listOf(true, true, false), toolReport.entries.map { it.scrubbed })
        assertEquals(listOf("已完成工具轮"), toolReport.entries[0].reasons)
        assertEquals(listOf("已完成工具轮"), toolReport.entries[1].reasons)

        // 2. clearThirdPersonUser: positive vs bare "用户" negative
        val thirdPersonMsgs = listOf(
            UIMessage.user("a"),
            assistantMsg("用户只发了一个词宝宝，我需要回应"),
            UIMessage.user("b"),
            assistantMsg("The user asked about the schedule."),
            UIMessage.user("c"),
            assistantMsg("这个界面是给普通用户看的设计，挺直观的"),
            UIMessage.user("d"),
        )
        val tpReport = evaluateAndProjectDeepSeekHistoryReasoning(
            thirdPersonMsgs,
            DeepSeekReasoningFilterConfig(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = false,
                clearThirdPersonUser = true,
            ),
        )
        assertEquals(listOf(true, true, false), tpReport.entries.map { it.scrubbed })

        // 3. clearDraftingCommands: positive vs negative ("出发" / "开始吃饭" / "发工资")
        val draftingMsgs = listOf(
            UIMessage.user("1"), assistantMsg("先拟一下\n好，发。"),
            UIMessage.user("2"), assistantMsg("想好了\n做，发！"),
            UIMessage.user("3"), assistantMsg("候选1：你好\n候选2：在呢"),
            UIMessage.user("4"), assistantMsg("我给：今天早点睡"),
            UIMessage.user("5"), assistantMsg("可以，开始"),
            UIMessage.user("6"), assistantMsg("明天早上八点出发，顺路开始吃饭，今天发工资了"),
            UIMessage.user("7"),
        )
        val draftReport = evaluateAndProjectDeepSeekHistoryReasoning(
            draftingMsgs,
            DeepSeekReasoningFilterConfig(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = false,
                clearDraftingCommands = true,
            ),
        )
        assertEquals(listOf(true, true, true, true, true, false), draftReport.entries.map { it.scrubbed })

        // 4. clearMetaRoleChecks: positive vs "按我的风格" explicitly excluded
        val metaMsgs = listOf(
            UIMessage.user("1"), assistantMsg("作为 AI 助手，我需要设定适当边界"),
            UIMessage.user("2"), assistantMsg("注意不写括号动作，且要符合人设"),
            UIMessage.user("3"), assistantMsg("按我的风格，这段话直接跟她说就行"),
            UIMessage.user("4"),
        )
        val metaReport = evaluateAndProjectDeepSeekHistoryReasoning(
            metaMsgs,
            DeepSeekReasoningFilterConfig(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = false,
                clearMetaRoleChecks = true,
            ),
        )
        assertEquals(listOf(true, true, false), metaReport.entries.map { it.scrubbed })

        // 5. clearFragmentedLines: >=6 lines & >=50% <=8 chars
        val fragMsgs = listOf(
            UIMessage.user("1"), assistantMsg("收到\n短一点\n不追问\n温柔些\n两句够\n好发"),
            UIMessage.user("2"), assistantMsg("她刚才晃我袖子说不想干活了。\n忙了一整天眼睛都盯花了，确实该早点歇着。\n我把椅子往旁边让一点让她靠着吧。"),
            UIMessage.user("3"),
        )
        val fragReport = evaluateAndProjectDeepSeekHistoryReasoning(
            fragMsgs,
            DeepSeekReasoningFilterConfig(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = false,
                clearFragmentedLines = true,
            ),
        )
        assertEquals(listOf(true, false), fragReport.entries.map { it.scrubbed })
    }

    @Test
    fun `custom keywords support exact-line prefix, single-char ignore hint, punctuation normalization, minHits and 50 cap`() {
        val parsed = parseCustomKeywords(
            """
            发
            好
            =发
            ＝好，发
            我给：
            我给:
            Draft:
            """.trimIndent()
        )
        assertEquals(listOf("发", "好"), parsed.ignoredTooShort)
        assertEquals(4, parsed.rules.size) // =发, =好，发, 我给： (deduped with 我给:), Draft:
        assertTrue(parsed.rules[0].exactLine && parsed.rules[0].normalized == "发")
        assertTrue(parsed.rules[1].exactLine && parsed.rules[1].normalized == "好发")

        // 50-rule cap + 64-char clamp
        val manyLines = (1..55).joinToString("\n") { "关键词_${it}_${"a".repeat(70)}" }
        val capped = parseCustomKeywords(manyLines)
        assertEquals(MAX_CUSTOM_KEYWORD_RULES, capped.rules.size)
        assertEquals(5, capped.truncatedCount)
        assertTrue(capped.rules.all { it.raw.length <= MAX_CUSTOM_KEYWORD_LENGTH })

        // Matching with minHits=1 vs minHits=2, exact-line vs substring, fullwidth punctuation normalization
        val msgs = listOf(
            UIMessage.user("1"), assistantMsg("今天出发去公园"), // must NOT match =发
            UIMessage.user("2"), assistantMsg("想好了\n发！"), // matches =发 (1 hit)
            UIMessage.user("3"), assistantMsg("草稿: 第一版\n发。"), // matches 草稿： AND =发 (2 hits)
            UIMessage.user("4"),
        )
        val kwRaw = "=发\n草稿：\n草稿:" // duplicate 草稿: must not double-count!
        val min1 = evaluateAndProjectDeepSeekHistoryReasoning(
            msgs,
            DeepSeekReasoningFilterConfig(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = false,
                customKeywordsRaw = kwRaw,
                customKeywordMinHits = 1,
            ),
        )
        assertEquals(listOf(false, true, true), min1.entries.map { it.scrubbed })

        val min2 = evaluateAndProjectDeepSeekHistoryReasoning(
            msgs,
            DeepSeekReasoningFilterConfig(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = false,
                customKeywordsRaw = kwRaw,
                customKeywordMinHits = 2,
            ),
        )
        assertEquals(listOf(false, false, true), min2.entries.map { it.scrubbed })
    }

    @Test
    fun `OFF mode still honors manual per-message exclusion and clearing restores exact original payload`() {
        val m1 = assistantMsg("手动排除的思考", "回复1")
        val m2 = assistantMsg("正常保留的思考", "回复2")
        val m1Excluded = m1.withManualReasoningScrubExcluded(true)
        assertTrue(m1Excluded.hasManualReasoningScrubExclusion())
        // Stored reasoning text is NEVER modified
        assertEquals("手动排除的思考", (m1Excluded.parts[0] as UIMessagePart.Reasoning).reasoning)

        val offConfig = DeepSeekReasoningFilterConfig(mode = DeepSeekReasoningFilterMode.OFF)
        val wireExcluded = buildRequest(
            messages = listOf(UIMessage.user("u1"), m1Excluded, UIMessage.user("u2"), m2, UIMessage.user("u3")),
            filter = offConfig,
        ).wireMessages()
        assertEquals(JsonPrimitive(""), wireExcluded[1]["reasoning_content"])
        assertEquals(JsonPrimitive("正常保留的思考"), wireExcluded[3]["reasoning_content"])

        // Clearing manual exclusion restores exact baseline wire output
        val m1Restored = m1Excluded.withManualReasoningScrubExcluded(false)
        assertFalse(m1Restored.hasManualReasoningScrubExclusion())
        assertEquals(
            buildRequest(listOf(UIMessage.user("u1"), m1, UIMessage.user("u2"), m2, UIMessage.user("u3")), filter = null).toString(),
            buildRequest(listOf(UIMessage.user("u1"), m1Restored, UIMessage.user("u2"), m2, UIMessage.user("u3")), filter = offConfig).toString(),
        )

        // Compaction summary cannot be toggled manually
        val compaction = UIMessage.assistant("").copy(
            parts = buildCompactionPairParts(
                listOf(CompactionPair("t", "s")),
                buildJsonObject { put("event_id", "e") },
                Instant.fromEpochMilliseconds(1),
            ),
        )
        assertFalse(compaction.canToggleManualReasoningScrub())
        assertFalse(compaction.withManualReasoningScrubExcluded(true).hasManualReasoningScrubExclusion())
    }

    @Test
    fun `customBody model and tools overrides authoritatively govern filter activation`() {
        val msgs = listOf(UIMessage.user("u1"), assistantMsg("旧思考", "旧回复"), UIMessage.user("u2"))
        val clearAll = DeepSeekReasoningFilterConfig(mode = DeepSeekReasoningFilterMode.CLEAR_ALL)

        // Generic model overridden to deepseek via customBody -> activates filter
        val promoted = buildRequest(
            messages = msgs,
            filter = clearAll,
            host = "st.example.invalid",
            modelId = "custom-alias",
            customBody = listOf(CustomBody("model", JsonPrimitive("deepseek/deepseek-v4-flash"))),
        ).wireMessages()
        assertEquals(JsonPrimitive(""), promoted[1]["reasoning_content"])

        // DeepSeek model overridden to non-DeepSeek via customBody -> skips filter
        val demoted = buildRequest(
            messages = msgs,
            filter = clearAll,
            host = "st.example.invalid",
            modelId = "deepseek-v4-flash",
            customBody = listOf(CustomBody("model", JsonPrimitive("gpt-5"))),
        ).wireMessages()
        assertEquals(JsonPrimitive("旧思考"), demoted[1]["reasoning_content"])

        // Tools overridden to empty array -> skips filter
        val noToolsOverride = buildRequest(
            messages = msgs,
            filter = clearAll,
            customBody = listOf(CustomBody("tools", JsonArray(emptyList()))),
        ).wireMessages()
        assertEquals(JsonPrimitive("旧思考"), noToolsOverride[1]["reasoning_content"])
    }

    @Test
    fun `sustained optimization scrubs sentinel, geofence, voice-call-summary, and body-drive turns while keeping natural chat`() {
        val sustained = DeepSeekReasoningFilterConfig().withSustainedOptimization(true)
        assertTrue(sustained.isSustainedOptimizationEnabled)
        assertTrue(sustained.isRecommendedPresetApplied)
        assertTrue(sustained.clearCompletedToolTurns)
        assertTrue(sustained.clearSentinelAndWakeTurns)
        assertTrue(sustained.clearThirdPersonUser)
        assertTrue(sustained.clearDraftingCommands)
        assertTrue(sustained.clearMetaRoleChecks)
        assertTrue(sustained.clearFragmentedLines)
        // Unchecking one optional rule still keeps sustained optimization active, while marking preset customized
        val customized = sustained.copy(clearFragmentedLines = false)
        assertTrue(customized.isSustainedOptimizationEnabled)
        assertFalse(customized.isRecommendedPresetApplied)
        assertTrue(customized.withRecommendedPreset().isRecommendedPresetApplied)
        assertFalse(sustained.withSustainedOptimization(false).isSustainedOptimizationEnabled)

        val sentinelUser = UIMessage.user("检查一下状态").copy(
            orbisEvent = me.rerere.ai.ui.OrbisEventMetadata(
                recordId = "rec-1",
                source = "sentinel",
                eventId = "evt-1",
                receivedAt = 1_000L,
            )
        )
        val sentinelReply = assistantMsg("夜班查一眼摄像头和日程", "一切安好")
        val legacyWakeUser = UIMessage.user("【位置播报唤醒】已到达家。")
        val legacyWakeReply = assistantMsg("定位说她到家了，准备开灯", "灯点上了")
        val callEndUser = UIMessage.user("ORBIS_VOICE_CALL_V1 {\"kind\":\"END\",\"callId\":\"c1\"}")
        val callEndReply = assistantMsg("通话3分钟结束，需要写通话总结", "刚才通了三分钟电话")
        val normalHuman = UIMessage.user("刚洗完澡，好暖和")
        val normalReply = assistantMsg("洗完澡暖过来就好，让她早点歇着", "把头发吹干再躺下")

        val report = evaluateAndProjectDeepSeekHistoryReasoning(
            messages = listOf(
                sentinelUser, sentinelReply,
                legacyWakeUser, legacyWakeReply,
                callEndUser, callEndReply,
                normalHuman, normalReply,
                UIMessage.user("晚安"),
            ),
            config = sustained,
        )
        assertEquals(listOf(true, true, true, false), report.entries.map { it.scrubbed })
        assertEquals(listOf(true, true, true, false), report.entries.map { it.isSentinelOrWakeTurn })
        assertTrue(report.entries[0].reasons.contains("哨兵/唤醒轮"))
        assertTrue(report.entries[3].reasons.isEmpty())
    }
}
