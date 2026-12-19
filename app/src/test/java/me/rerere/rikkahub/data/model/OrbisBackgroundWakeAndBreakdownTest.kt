package me.rerere.rikkahub.data.model

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.ai.compaction.ConversationCompactionControl
import me.rerere.rikkahub.data.ai.compaction.SOFT_SUMMARY_SLIMMING_THRESHOLD_TOKENS
import me.rerere.rikkahub.data.ai.compaction.estimateActiveContextBreakdown
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class OrbisBackgroundWakeAndBreakdownTest {
    private val primaryModel = Model(
        id = Uuid.parse("00000000-0000-0000-0000-000000000101"),
        modelId = "gemini-3.1-pro",
        displayName = "Gemini Pro",
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
    )
    private val cheapTextOnlyModel = Model(
        id = Uuid.parse("00000000-0000-0000-0000-000000000102"),
        modelId = "gemini-2.5-flash-lite",
        displayName = "Flash Lite",
        inputModalities = listOf(Modality.TEXT),
        abilities = emptyList(),
    )
    private val cheapFullModel = Model(
        id = Uuid.parse("00000000-0000-0000-0000-000000000103"),
        modelId = "gemini-2.5-flash",
        displayName = "Flash",
        inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
        abilities = listOf(ModelAbility.TOOL),
    )

    private fun settingsWith(enabled: Boolean = true): Settings = Settings(
        chatModelId = primaryModel.id,
        providers = listOf(
            ProviderSetting.Google(
                id = Uuid.parse("00000000-0000-0000-0000-000000000201"),
                name = "Google",
                enabled = enabled,
                models = listOf(primaryModel, cheapTextOnlyModel, cheapFullModel),
            )
        ),
    )

    @Test
    fun `background wake model respects scope disabled provider image and tool requirements`() {
        val settings = settingsWith(enabled = true)
        val hiddenOnlyAssistant = Assistant(
            chatModelId = primaryModel.id,
            orbisBackgroundWakeModelId = cheapFullModel.id,
            orbisBackgroundWakeScope = OrbisBackgroundWakeScope.HIDDEN_ONLY,
        )
        // Hidden judgment uses cheap model; visible background wake stays on primary under HIDDEN_ONLY
        assertEquals(
            cheapFullModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = hiddenOnlyAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = true,
                isBackgroundWakeEvent = false,
            ),
        )
        assertEquals(
            primaryModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = hiddenOnlyAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = false,
                isBackgroundWakeEvent = true,
            ),
        )
        // Normal human chat ALWAYS stays on primary even under HIDDEN_AND_WAKE
        val hiddenAndWakeAssistant = hiddenOnlyAssistant.copy(
            orbisBackgroundWakeScope = OrbisBackgroundWakeScope.HIDDEN_AND_WAKE,
        )
        assertEquals(
            primaryModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = hiddenAndWakeAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = false,
                isBackgroundWakeEvent = false,
            ),
        )
        assertEquals(
            cheapFullModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = hiddenAndWakeAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = false,
                isBackgroundWakeEvent = true,
            ),
        )
        // Disabled provider falls back safely to primary
        assertEquals(
            primaryModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settingsWith(enabled = false),
                assistant = hiddenAndWakeAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = true,
                isBackgroundWakeEvent = false,
            ),
        )
        // Text-only/tool-less cheap model falls back to primary when image or tool ability is required
        val textOnlyAssistant = hiddenAndWakeAssistant.copy(orbisBackgroundWakeModelId = cheapTextOnlyModel.id)
        assertEquals(
            cheapTextOnlyModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = textOnlyAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = true,
                isBackgroundWakeEvent = false,
            ),
        )
        assertEquals(
            primaryModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = textOnlyAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = false,
                isBackgroundWakeEvent = true,
                requireImageInput = true,
            ),
        )
        assertEquals(
            primaryModel.id,
            resolveAssistantBackgroundWakeModelId(
                settings = settings,
                assistant = textOnlyAssistant,
                primaryModelId = primaryModel.id,
                isHiddenDecision = true,
                isBackgroundWakeEvent = false,
                requireToolAbility = true,
            ),
        )
    }

    @Test
    fun `background wake event source classifier matches sentinel and body drive only`() {
        assertTrue(isBackgroundWakeEventSource("native_sentinel.rule-1"))
        assertTrue(isBackgroundWakeEventSource("body_drive.rule-2"))
        assertFalse(isBackgroundWakeEventSource(null))
        assertFalse(isBackgroundWakeEventSource(""))
        assertFalse(isBackgroundWakeEventSource("orbis_pat.human_pat"))
        assertFalse(isBackgroundWakeEventSource("orbis_tabletop.turn"))
        assertFalse(isBackgroundWakeEventSource("orbis_voice.wake"))
    }

    @Test
    fun `context breakdown separates summary dialogue tools and triggers soft slimming hint at 30k`() = runBlocking {
        val compactSummary = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Text(
                    text = "前情摘要".repeat(12_000),
                    metadata = buildJsonObject { put(COMPACTION_SUMMARY_MARKER, true) },
                )
            ),
        )
        val userTurn = UIMessage.user("今天晚饭吃点什么好呢？")
        val assistantTurn = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "t1",
                    toolName = "workspace_shell",
                    input = """{"cmd":"ls -la"}""",
                    output = listOf(UIMessagePart.Text("file_output ".repeat(200))),
                ),
                UIMessagePart.Text("晚上吃番茄牛腩锅吧！"),
            ),
        )
        val messages = listOf(compactSummary, userTurn, assistantTurn)

        val breakdown = estimateActiveContextBreakdown(messages)
        assertTrue(breakdown.summaryTokens >= SOFT_SUMMARY_SLIMMING_THRESHOLD_TOKENS)
        assertTrue(breakdown.dialogueTokens > 0L)
        assertTrue(breakdown.toolTokens > 0L)
        assertEquals(0L, breakdown.archiveCardsTokens)

        val control = ConversationCompactionControl(
            thresholdTokens = 200_000,
            readMessages = { messages },
            readHistory = { "[]" },
            commit = { _, _ -> error("not called") },
        )
        val statusTool = control.tools().single { it.name == "context_compaction_status" }
        val statusJson = Json.parseToJsonElement(
            (statusTool.execute(JsonObject(emptyMap())).single() as UIMessagePart.Text).text
        ).jsonObject
        val breakdownObj = statusJson["context_breakdown"]!!.jsonObject
        assertEquals(breakdown.summaryTokens, breakdownObj["compaction_summary_tokens"]!!.jsonPrimitive.long)
        assertEquals(breakdown.dialogueTokens, breakdownObj["dialogue_tokens"]!!.jsonPrimitive.long)
        assertEquals(breakdown.toolTokens, breakdownObj["tool_records_tokens"]!!.jsonPrimitive.long)
        assertTrue(statusJson["summary_slimming_hint"]!!.jsonPrimitive.content.contains("温和精简"))

        // Below threshold: no slimming hint emitted
        val smallControl = ConversationCompactionControl(
            thresholdTokens = 200_000,
            readMessages = { listOf(userTurn, assistantTurn) },
            readHistory = { "[]" },
            commit = { _, _ -> error("not called") },
        )
        val smallStatusJson = Json.parseToJsonElement(
            (smallControl.tools().single { it.name == "context_compaction_status" }
                .execute(JsonObject(emptyMap())).single() as UIMessagePart.Text).text
        ).jsonObject
        assertNull(smallStatusJson["summary_slimming_hint"])
    }
}
