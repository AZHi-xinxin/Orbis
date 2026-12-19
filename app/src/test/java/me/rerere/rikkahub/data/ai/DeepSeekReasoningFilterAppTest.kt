package me.rerere.rikkahub.data.ai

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
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterConfig
import me.rerere.ai.provider.providers.openai.DeepSeekReasoningFilterMode
import me.rerere.ai.provider.providers.openai.ManualReasoningExclusionCounts
import me.rerere.ai.provider.providers.openai.countManualReasoningExclusionsInNode
import me.rerere.ai.provider.providers.openai.hasManualReasoningScrubExclusion
import me.rerere.ai.provider.providers.openai.withManualReasoningScrubExcluded
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.buildCompactionPairParts
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.ui.pages.assistant.detail.OrbisAssistantProfileSection
import me.rerere.rikkahub.ui.pages.assistant.detail.mergeOrbisAssistantProfileEdit
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** App-layer tests: preview/wire strict parity, Assistant JSON backward-compat, profile merge & eligibility. */
class DeepSeekReasoningFilterAppTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val api = ChatCompletionsAPI(OkHttpClient(), KeyRoulette.default())
    private val dummyTool = Tool("lookup", "synthetic tool", execute = { error("must not execute") })

    private fun buildWireRequest(
        messages: List<UIMessage>,
        config: DeepSeekReasoningFilterConfig,
    ): JsonObject {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val params = TextGenerationParams(
            model = Model(modelId = "deepseek-v4-flash-vision-exp", abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)),
            tools = listOf(dummyTool),
            reasoningLevel = me.rerere.ai.core.ReasoningLevel.AUTO,
            deepSeekReasoningFilter = config,
        )
        return method.invoke(
            api,
            messages,
            params,
            ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1", includeHistoryReasoning = true),
            false,
        ) as JsonObject
    }

    @Test
    fun `preview aligns 100 percent with wire serialization across 36 turns, contextMessageLimit, tool turns and compaction pairs`() {
        val compaction = UIMessage.assistant("").copy(
            parts = buildCompactionPairParts(
                listOf(
                    CompactionPair("压缩段1思考：用户说要记住", "压缩段1摘要"),
                    CompactionPair("压缩段2思考：好，发。", "压缩段2摘要"),
                ),
                buildJsonObject { put("event_id", "comp-1") },
                Instant.fromEpochMilliseconds(1),
            ),
        )
        val branch = mutableListOf<UIMessage>(compaction)
        // Build 36 historical turns (> 30 display limit) with mixed tool turns, drafting, third-person, and manual exclusion.
        for (turn in 1..36) {
            branch.add(UIMessage.user("用户第 $turn 轮"))
            when {
                turn % 7 == 0 -> {
                    // Multi-message historical tool turn (straddles the 30-item display boundary too!)
                    branch.add(
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(
                                UIMessagePart.Reasoning("第 $turn 轮先调工具"),
                                UIMessagePart.Tool("call_$turn", "lookup", "{}", output = listOf(UIMessagePart.Text("res_$turn"))),
                            ),
                        )
                    )
                    branch.add(
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(
                                UIMessagePart.Reasoning("第 $turn 轮工具后自然回复思考"),
                                UIMessagePart.Text("回复_$turn"),
                            ),
                        )
                    )
                }
                turn % 5 == 0 -> {
                    branch.add(
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(
                                UIMessagePart.Reasoning("用户说第 $turn 轮很累\n好，发。"),
                                UIMessagePart.Text("回复_$turn"),
                            ),
                        )
                    )
                }
                turn == 29 -> {
                    branch.add(
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(
                                UIMessagePart.Reasoning("第 $turn 轮自然思考但手动排除"),
                                UIMessagePart.Text("回复_$turn"),
                            ),
                        ).withManualReasoningScrubExcluded(true)
                    )
                }
                else -> {
                    branch.add(
                        UIMessage(
                            role = MessageRole.ASSISTANT,
                            parts = listOf(
                                UIMessagePart.Reasoning("第 $turn 轮自然第一人称思考，不带任何口令"),
                                UIMessagePart.Text("回复_$turn"),
                            ),
                        )
                    )
                }
            }
        }
        val currentUser = UIMessage.user("当前这一轮的新消息")
        val fullBranchWithCurrentUser = branch + currentUser

        val config = DeepSeekReasoningFilterConfig(
            mode = DeepSeekReasoningFilterMode.SELECTIVE,
            clearCompletedToolTurns = true,
            clearThirdPersonUser = true,
            clearDraftingCommands = true,
        )

        // Test both unlimited context (0) and stepped contextMessageLimit (50)
        for (limit in listOf(0, 50)) {
            val preview = previewDeepSeekHistoryReasoning(
                fullBranch = fullBranchWithCurrentUser,
                contextMessageLimit = limit,
                config = config,
                simulateNextUserTurnIfEndedWithAssistant = false,
                displayLimit = 30,
            )
            val actualSelected = GenerationContextSelection(
                source = fullBranchWithCurrentUser,
                limit = limit,
            ).requestMessages()
            val wire = buildWireRequest(actualSelected, config)["messages"]!!.jsonArray.map { it.jsonObject }

            // Compaction pairs must be preserved untouched at the start of wire messages
            assertEquals(2, preview.protectedCompactionCount)
            assertEquals(JsonPrimitive("压缩段1思考：用户说要记住"), wire[0]["reasoning_content"])
            assertEquals(JsonPrimitive("压缩段2思考：好，发。"), wire[1]["reasoning_content"])

            // Extract ordinary historical assistant wire messages (skipping the 2 compaction pair messages)
            val wireAssistants = wire.drop(2).filter { it["role"]?.jsonPrimitive?.content == "assistant" }
            assertEquals(
                "Full report entry count must match ordinary historical wire assistant count (limit=$limit)",
                preview.totalHistoricalAssistantCount,
                wireAssistants.size,
            )
            // Every single entry in fullReport AND the last 30 displayed entries must match actual wire 1-to-1!
            preview.fullReport.entries.zip(wireAssistants).forEachIndexed { idx, (entry, wireMsg) ->
                val actualReasoning = wireMsg["reasoning_content"]?.jsonPrimitive?.content.orEmpty()
                if (entry.scrubbed) {
                    assertEquals("Entry #$idx (limit=$limit) predicted scrubbed but wire kept reasoning", "", actualReasoning)
                } else {
                    assertTrue("Entry #$idx (limit=$limit) predicted kept but wire was blank", actualReasoning.isNotBlank())
                }
            }
            val last30Wire = wireAssistants.takeLast(30)
            assertEquals(last30Wire.size, preview.displayedEntries.size)
            preview.displayedEntries.zip(last30Wire).forEach { (entry, wireMsg) ->
                val actualEmpty = wireMsg["reasoning_content"]?.jsonPrimitive?.content.orEmpty().isEmpty()
                assertEquals(entry.scrubbed, actualEmpty)
            }
        }

        // Also test simulateNextUserTurnIfEndedWithAssistant = true on finished chat vs sending next user message
        val simulatedPreview = previewDeepSeekHistoryReasoning(
            fullBranch = branch,
            contextMessageLimit = 0,
            config = config,
            simulateNextUserTurnIfEndedWithAssistant = true,
            displayLimit = 30,
        )
        assertTrue(simulatedPreview.simulatedNextUserTurn)
        val nextTurnWire = buildWireRequest(branch + UIMessage.user("下一条真人消息"), config)["messages"]!!
            .jsonArray.map { it.jsonObject }.drop(2).filter { it["role"]?.jsonPrimitive?.content == "assistant" }
        assertEquals(nextTurnWire.size, simulatedPreview.totalHistoricalAssistantCount)
        simulatedPreview.displayedEntries.zip(nextTurnWire.takeLast(30)).forEach { (entry, wireMsg) ->
            assertEquals(entry.scrubbed, wireMsg["reasoning_content"]?.jsonPrimitive?.content.orEmpty().isEmpty())
        }
    }

    @Test
    fun `assistant old JSON deserializes cleanly with default OFF config and profile edits preserve filter`() {
        val oldJson = """{"id":"${Uuid.random()}","name":"阿止"}"""
        val decoded = json.decodeFromString(Assistant.serializer(), oldJson)
        assertEquals(DeepSeekReasoningFilterMode.OFF, decoded.deepSeekReasoningFilter.mode)
        assertTrue(decoded.deepSeekReasoningFilter.clearCompletedToolTurns)
        assertFalse(decoded.deepSeekReasoningFilter.clearThirdPersonUser)
        assertEquals(1, decoded.deepSeekReasoningFilter.effectiveCustomKeywordMinHits)

        val configured = decoded.copy(
            deepSeekReasoningFilter = DeepSeekReasoningFilterConfig(
                mode = DeepSeekReasoningFilterMode.SELECTIVE,
                clearCompletedToolTurns = true,
                clearDraftingCommands = true,
                customKeywordsRaw = "=发\n草稿：",
                customKeywordMinHits = 2,
            ),
        )
        val roundTripped = json.decodeFromString(Assistant.serializer(), json.encodeToString(Assistant.serializer(), configured))
        assertEquals(configured.deepSeekReasoningFilter, roundTripped.deepSeekReasoningFilter)

        // Editing IDENTITY or ROLE must preserve deepSeekReasoningFilter
        val afterIdentity = mergeOrbisAssistantProfileEdit(
            current = configured,
            before = configured,
            edited = configured.copy(name = "阿止改名"),
            section = OrbisAssistantProfileSection.IDENTITY,
        )
        assertEquals(configured.deepSeekReasoningFilter, afterIdentity.deepSeekReasoningFilter)

        val afterRole = mergeOrbisAssistantProfileEdit(
            current = configured,
            before = configured,
            edited = configured.copy(systemPrompt = "新设定"),
            section = OrbisAssistantProfileSection.ROLE,
        )
        assertEquals(configured.deepSeekReasoningFilter, afterRole.deepSeekReasoningFilter)
    }

    @Test
    fun `eligibility check accurately distinguishes DeepSeek from other models and incompatible providers`() {
        val abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING)
        val dsModel = Model(id = Uuid.random(), modelId = "deepseek-v4-flash-vision-exp", displayName = "DS Flash", abilities = abilities)
        val geminiModel = Model(id = Uuid.random(), modelId = "gemini-2.5-pro", displayName = "Gemini", abilities = abilities)
        val orModel = Model(id = Uuid.random(), modelId = "deepseek/deepseek-v4-flash", displayName = "OR DS", abilities = abilities)
        val respModel = Model(id = Uuid.random(), modelId = "deepseek-v4-flash", displayName = "Resp DS", abilities = abilities)
        val noHistModel = Model(id = Uuid.random(), modelId = "deepseek-v4-flash", displayName = "NoHist DS", abilities = abilities)
        val noToolModel = Model(id = Uuid.random(), modelId = "deepseek-v4-flash", displayName = "NoTool DS", abilities = listOf(ModelAbility.REASONING))

        val settings = Settings.dummy().copy(
            providers = listOf(
                ProviderSetting.OpenAI(baseUrl = "https://st.example.invalid/v1", includeHistoryReasoning = true, models = listOf(dsModel, geminiModel, noToolModel)),
                ProviderSetting.OpenAI(baseUrl = "https://openrouter.ai/api/v1", includeHistoryReasoning = true, models = listOf(orModel)),
                ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1", useResponseApi = true, includeHistoryReasoning = true, models = listOf(respModel)),
                ProviderSetting.OpenAI(baseUrl = "https://api.deepseek.com/v1", includeHistoryReasoning = false, models = listOf(noHistModel)),
            ),
        )

        assertTrue(checkAssistantDeepSeekFilterEligibility(Assistant(chatModelId = dsModel.id), settings).eligible)
        assertFalse(checkAssistantDeepSeekFilterEligibility(Assistant(chatModelId = geminiModel.id), settings).eligible)
        assertFalse(checkAssistantDeepSeekFilterEligibility(Assistant(chatModelId = orModel.id), settings).eligible)
        assertFalse(checkAssistantDeepSeekFilterEligibility(Assistant(chatModelId = respModel.id), settings).eligible)
        assertFalse(checkAssistantDeepSeekFilterEligibility(Assistant(chatModelId = noHistModel.id), settings).eligible)
        assertFalse(checkAssistantDeepSeekFilterEligibility(Assistant(chatModelId = noToolModel.id), settings).eligible)
    }

    @Test
    fun `preview gate matches real buildChatCompletionRequest under assistant and model customBodies overrides`() {
        val method = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest",
            List::class.java,
            TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java,
            Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }

        val config = DeepSeekReasoningFilterConfig(mode = DeepSeekReasoningFilterMode.CLEAR_ALL)
        val historical = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("original reasoning"), UIMessagePart.Text("answer")),
        )
        val messages = listOf(UIMessage.user("previous"), historical, UIMessage.user("current"))

        data class OverrideCase(
            val name: String,
            val assistantBodies: List<CustomBody>,
            val modelBodies: List<CustomBody>,
            val expectEligible: Boolean,
            val expectNativeCompaction: Boolean,
        )

        val callerMessages = buildJsonArray {
            add(buildJsonObject {
                put("role", "assistant")
                put("reasoning_content", "caller owned")
                put("content", "caller text")
            })
        }

        val cases = listOf(
            OverrideCase(
                name = "assistant_tool_choice_none",
                assistantBodies = listOf(CustomBody("tool_choice", JsonPrimitive("none"))),
                modelBodies = emptyList(),
                expectEligible = false,
                expectNativeCompaction = false,
            ),
            OverrideCase(
                name = "assistant_tools_empty",
                assistantBodies = listOf(CustomBody("tools", JsonArray(emptyList()))),
                modelBodies = emptyList(),
                expectEligible = false,
                expectNativeCompaction = false,
            ),
            OverrideCase(
                name = "model_override_non_deepseek",
                assistantBodies = emptyList(),
                // Use a non-Gemini/Claude non-DeepSeek model here: Gemini intentionally isolates
                // unattributed historical reasoning via ModelReasoningFamily even when the DS filter is off.
                modelBodies = listOf(CustomBody("model", JsonPrimitive("qwen-test"))),
                expectEligible = false,
                expectNativeCompaction = false,
            ),
            OverrideCase(
                name = "assistant_caller_owned_messages",
                assistantBodies = listOf(CustomBody("messages", callerMessages)),
                modelBodies = emptyList(),
                expectEligible = false,
                expectNativeCompaction = false,
            ),
            OverrideCase(
                name = "custom_thinking_disabled_keeps_filter_but_disables_native_compaction",
                assistantBodies = listOf(CustomBody("thinking", buildJsonObject { put("type", "disabled") })),
                modelBodies = emptyList(),
                expectEligible = true,
                expectNativeCompaction = false,
            ),
            OverrideCase(
                name = "model_custom_deepseek_overrides_assistant_non_deepseek",
                assistantBodies = listOf(CustomBody("model", JsonPrimitive("gpt-5"))),
                modelBodies = listOf(CustomBody("model", JsonPrimitive("deepseek-v4-flash"))),
                expectEligible = true,
                expectNativeCompaction = true,
            ),
        )

        for (case in cases) {
            val model = Model(
                id = Uuid.random(),
                modelId = "deepseek-v4-flash",
                abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
                customBodies = case.modelBodies,
            )
            val assistant = Assistant(
                chatModelId = model.id,
                reasoningLevel = ReasoningLevel.AUTO,
                customBodies = case.assistantBodies,
                deepSeekReasoningFilter = config,
            )
            val provider = ProviderSetting.OpenAI(
                baseUrl = "https://st.example.invalid/v1",
                includeHistoryReasoning = true,
                models = listOf(model),
            )
            val settings = Settings.dummy().copy(providers = listOf(provider))
            val eligibility = checkAssistantDeepSeekFilterEligibility(assistant, settings)
            assertEquals("eligible mismatch for ${case.name}", case.expectEligible, eligibility.eligible)
            assertEquals("nativeCompaction mismatch for ${case.name}", case.expectNativeCompaction, eligibility.nativeCompactionEnabled)

            val preview = previewDeepSeekHistoryReasoning(
                fullBranch = messages,
                contextMessageLimit = 0,
                config = config,
                nativeCompaction = eligibility.nativeCompactionEnabled,
                conditionalSimulationOnly = !eligibility.eligible,
            )
            assertEquals(!case.expectEligible, preview.conditionalSimulationOnly)

            val params = TextGenerationParams(
                model = model,
                tools = listOf(dummyTool),
                reasoningLevel = assistant.reasoningLevel,
                customBody = assistant.customBodies + model.customBodies,
                deepSeekReasoningFilter = config,
            )
            val wire = method.invoke(api, messages, params, provider, false) as JsonObject
            val wireAssistant = wire.getValue("messages").jsonArray.map { it.jsonObject }
                .first { it["role"] == JsonPrimitive("assistant") }
            val actualReasoning = wireAssistant["reasoning_content"]?.jsonPrimitive?.content.orEmpty()
            if (case.expectEligible) {
                assertEquals("Expected scrubbed reasoning for ${case.name}", "", actualReasoning)
            } else {
                assertTrue(
                    "Expected un-scrubbed reasoning for ${case.name}, got '$actualReasoning'",
                    actualReasoning == "original reasoning" || actualReasoning == "caller owned",
                )
            }
        }
    }

    @Test
    fun `manual exclusion counts include inactive candidate branches across conversations and stay aligned with clear all`() {
        val replyA = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("思考A原文"), UIMessagePart.Text("回复A")),
        ).withManualReasoningScrubExcluded(true)
        val replyB = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("思考B原文"), UIMessagePart.Text("回复B")),
        )
        val replyC = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("思考C原文"), UIMessagePart.Text("回复C")),
        ).withManualReasoningScrubExcluded(true)
        val replyD = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Reasoning("思考D原文"), UIMessagePart.Text("回复D")),
        ).withManualReasoningScrubExcluded(true)

        // Conversation 1: mark reply A (index 0), then switch branch to unmarked reply B (index 1)
        val conv1Node = listOf(replyA, replyB)
        val conv1SelectedB = countManualReasoningExclusionsInNode(conv1Node, selectIndex = 1)
        assertEquals(ManualReasoningExclusionCounts(totalMarks = 1, activeBranchMarks = 0), conv1SelectedB)
        assertEquals(1, conv1SelectedB.inactiveBranchMarks)
        assertTrue("Clear button must stay visible when inactive branch holds a mark", conv1SelectedB.totalMarks > 0)

        // Conversation 2: two marked variants, index 0 selected
        val conv2Node = listOf(replyC, replyD)
        val conv2Counts = countManualReasoningExclusionsInNode(conv2Node, selectIndex = 0)
        val combined = conv1SelectedB + conv2Counts
        assertEquals(ManualReasoningExclusionCounts(totalMarks = 3, activeBranchMarks = 1), combined)
        assertEquals(2, combined.inactiveBranchMarks)

        // Clear all across both conversations & all variants (same logic as ConversationRepository)
        val clearedConv1 = conv1Node.map { it.withManualReasoningScrubExcluded(false) }
        val clearedConv2 = conv2Node.map { it.withManualReasoningScrubExcluded(false) }

        // Switch back to reply A (index 0) and verify zero marks remain AND reasoning text is preserved
        val afterClearCounts = countManualReasoningExclusionsInNode(clearedConv1, selectIndex = 0) +
            countManualReasoningExclusionsInNode(clearedConv2, selectIndex = 0)
        assertEquals(ManualReasoningExclusionCounts(totalMarks = 0, activeBranchMarks = 0), afterClearCounts)
        assertFalse(clearedConv1[0].hasManualReasoningScrubExclusion())
        assertEquals("思考A原文", (clearedConv1[0].parts[0] as UIMessagePart.Reasoning).reasoning)
        assertEquals("思考C原文", (clearedConv2[0].parts[0] as UIMessagePart.Reasoning).reasoning)
        assertEquals("思考D原文", (clearedConv2[1].parts[0] as UIMessagePart.Reasoning).reasoning)
    }
}
