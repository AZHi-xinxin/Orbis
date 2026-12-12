package me.rerere.rikkahub.data.orbis.memory

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.GenerationInputSnapshot
import me.rerere.rikkahub.data.ai.compaction.ConversationCompactionControl
import me.rerere.rikkahub.service.humanContinuationAllowsLocalMemory
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies cross-window consistency for 4 under-budget pinned notes on the same assistant
 * (including HumanContinuationLane vs normal lane, and windows with vs without a base system prompt)
 * against the real ChatCompletionsAPI wire serializer targeting ST / official DeepSeek.
 */
class PinnedNotesCrossWindowConsistencyTest {
    private val client = OkHttpClient.Builder().addInterceptor { error("No network in unit tests") }.build()
    private val api = ChatCompletionsAPI(client, KeyRoulette.default())

    private val fourPinnedNotes = listOf(
        MemoryInjectionNote("pin-1", "pinned", "Synth Pin Alpha: prefers green tea", null, "Synth Pin Alpha: prefers green tea", emptyList(), emptyList(), true, 0, 1),
        MemoryInjectionNote("pin-2", "pinned", "Synth Pin Beta: lives in UTC+8", null, "Synth Pin Beta: lives in UTC+8", emptyList(), emptyList(), true, 0, 1),
        MemoryInjectionNote("pin-3", "pinned", "Synth Pin Gamma: uses dark mode", null, "Synth Pin Gamma: uses dark mode", emptyList(), emptyList(), true, 0, 1),
        MemoryInjectionNote("pin-4", "pinned", "Synth Pin Delta: concise replies", null, "Synth Pin Delta: concise replies", emptyList(), emptyList(), true, 0, 1),
    )

    private fun buildStWireRequest(messages: List<UIMessage>, modelId: String): JsonObject {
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
            TextGenerationParams(model = Model(modelId = modelId)),
            ProviderSetting.OpenAI(baseUrl = "https://st.example.invalid/v1", apiKey = "sk-synthetic"),
            false,
        ) as JsonObject
    }

    @Test
    fun humanContinuationGateRetainsLocalMemoryForNormalChatsAndExcludesConsultations() {
        assertTrue(humanContinuationAllowsLocalMemory(isConsultation = false))
        assertFalse(humanContinuationAllowsLocalMemory(isConsultation = true))
    }

    @Test
    fun compactionControlPropagatesLocalMemoryCaptureFlagSeparatelyFromReadInjection() {
        val mainControl = ConversationCompactionControl(
            thresholdTokens = 100_000,
            readMessages = { emptyList() },
            readHistory = { "[]" },
            commit = { _, _ -> error("not called") },
            captureLocalMemory = true,
        )
        val continuationControl = ConversationCompactionControl(
            thresholdTokens = 100_000,
            readMessages = { emptyList() },
            readHistory = { "[]" },
            commit = { _, _ -> error("not called") },
            captureLocalMemory = false,
        )
        assertTrue(mainControl.captureLocalMemory)
        assertFalse(continuationControl.captureLocalMemory)
    }

    @Test
    fun fourUnderBudgetPinnedNotesRenderConsistentlyAcrossWindowsWithAndWithoutBaseSystemPrompt() {
        assertTrue(OrbisMemoryBudget.pinsFit(fourPinnedNotes.mapNotNull { it.pinText }))
        val selection = selectOrbisMemory(OrbisMemoryMode.STANDARD, "new turn across windows", fourPinnedNotes)
        assertEquals(4, selection.entries.size)
        assertTrue(selection.entries.all { it.kind == "pinned" })

        val dynamicNote = MemoryInjectionNote(
            id = "cond-1", state = "conditional", summary = "Synth Dynamic Recall",
            body = null, pinText = null, tags = listOf("matchme"), keywords = emptyList(),
            important = false, minIntervalTurns = 0, revision = 1,
        )
        val selectionWithHit = selectOrbisMemory(
            OrbisMemoryMode.STANDARD, "new turn matchme", fourPinnedNotes + dynamicNote,
        )
        assertEquals(4, selectionWithHit.entries.count { it.kind == "pinned" })
        assertEquals(1, selectionWithHit.entries.count { it.kind == "summary" })

        val windowA = listOf(
            UIMessage.system("Synthetic assistant base prompt"),
            UIMessage.user("Window A new message"),
        )
        val windowBNoSystem = listOf(
            UIMessage.user("Window B new message without system prompt"),
        )
        val windowCWithOldHistory = listOf(
            UIMessage.system("Synthetic assistant base prompt"),
            UIMessage.user("Earlier turn"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        "old-tool-1", "synthetic_tool", "{}",
                        output = listOf(UIMessagePart.Text("done")),
                        approvalState = ToolApprovalState.Auto,
                    ),
                    UIMessagePart.Text("Earlier reply"),
                ),
            ),
            UIMessage.user("Window C new message matchme"),
        )

        for (modelId in listOf("deepseek-v4-flash", "deepseek-v4-pro", "deepseek-chat")) {
            val wireA = buildStWireRequest(projectOrbisMemory(windowA, selection), modelId)
            val wireB = buildStWireRequest(projectOrbisMemory(windowBNoSystem, selection), modelId)
            val wireC = buildStWireRequest(projectOrbisMemory(windowCWithOldHistory, selectionWithHit), modelId)

            for ((label, wire) in listOf("windowA" to wireA, "windowB" to wireB, "windowC" to wireC)) {
                val messages = wire.getValue("messages").jsonArray.map { it.jsonObject }
                val firstSystem = messages.first()
                assertEquals("$label/$modelId first message must be system", "system", firstSystem["role"]?.jsonPrimitive?.contentOrNull)
                // Pinned prefix must NEVER be tagged as ephemeral `orbis_host_data_v1` (even when base system prompt is empty),
                // so ST's v3 Pro layout never relocates pinned notes into a user turn.
                assertFalse(
                    "$label/$modelId pinned system prefix must not carry orbis_host_data_v1 name",
                    firstSystem["name"] == JsonPrimitive("orbis_host_data_v1"),
                )
                val systemSerialized = firstSystem.toString()
                for (pin in fourPinnedNotes) {
                    assertTrue(
                        "$label/$modelId missing pinned note ${pin.id} in system prefix: $systemSerialized",
                        systemSerialized.contains(pin.summary),
                    )
                }
            }

            // Dynamic recall in Window C still uses separate `orbis_host_data_v1` system frame right before current user.
            val msgsC = wireC.getValue("messages").jsonArray.map { it.jsonObject }
            val dynamicFrame = msgsC[msgsC.lastIndex - 1]
            assertEquals("system", dynamicFrame["role"]?.jsonPrimitive?.contentOrNull)
            assertEquals("orbis_host_data_v1", dynamicFrame["name"]?.jsonPrimitive?.contentOrNull)
            assertTrue(dynamicFrame.toString().contains("Synth Dynamic Recall"))
        }
    }

    @Test
    fun doubleProjectionWithCompactionReminderKeepsPinsInPrefixAndReminderNamedAcrossToolContinuation() = runTest {
        val selection = selectOrbisMemory(OrbisMemoryMode.STANDARD, "turn needing reminder", fourPinnedNotes)
        assertEquals(4, selection.entries.size)

        for (withBaseSystem in listOf(false, true)) {
            val initial = buildList {
                if (withBaseSystem) add(UIMessage.system("Synthetic base system prompt"))
                add(UIMessage.user("Synthetic human turn triggering compaction reminder"))
            }
            val snapshot = GenerationInputSnapshot()
            // 1st projection (inside GenerationLoop's initializeInput)
            snapshot.initializeInput { projectOrbisMemory(initial, selection) }
            // prepareRequest triggers a tail compaction reminder SYSTEM message
            val preparedTurn1 = snapshot.prepareRequest(
                schemaText = "",
                thresholdTokens = 100,
                includeCompactionReminder = true,
                initialEstimate = 95L,
            )
            // 2nd projection (inside GenerationLoop's providerMessages)
            val turn1Messages = projectOrbisMemory(preparedTurn1.messages, selection)
            val wireTurn1 = buildStWireRequest(turn1Messages, "deepseek-v4-pro")
                .getValue("messages").jsonArray.map { it.jsonObject }

            // Layout must be: [system(pins or base+pins), user, system(name=orbis_host_data_v1, compaction reminder)]
            assertEquals(
                "withBaseSystem=$withBaseSystem roles mismatch: $wireTurn1",
                listOf("system", "user", "system"),
                wireTurn1.map { it["role"]?.jsonPrimitive?.contentOrNull },
            )
            val prefixSystem = wireTurn1[0]
            assertFalse(
                "withBaseSystem=$withBaseSystem prefix system must not carry orbis_host_data_v1",
                prefixSystem["name"] == JsonPrimitive("orbis_host_data_v1"),
            )
            val prefixSerialized = prefixSystem.toString()
            for (pin in fourPinnedNotes) {
                assertTrue("withBaseSystem=$withBaseSystem prefix missing ${pin.id}", prefixSerialized.contains(pin.summary))
            }
            if (withBaseSystem) {
                assertTrue(prefixSerialized.contains("Synthetic base system prompt"))
            }

            val tailReminder = wireTurn1[2]
            assertEquals(
                "withBaseSystem=$withBaseSystem tail compaction reminder must keep orbis_host_data_v1 name",
                "orbis_host_data_v1",
                tailReminder["name"]?.jsonPrimitive?.contentOrNull,
            )
            val reminderSerialized = tailReminder.toString()
            assertTrue(
                "withBaseSystem=$withBaseSystem tail reminder text missing: $reminderSerialized",
                reminderSerialized.contains("[Orbis 上下文用量]") && reminderSerialized.contains("提醒阈值 100 token"),
            )
            for (pin in fourPinnedNotes) {
                assertFalse(
                    "withBaseSystem=$withBaseSystem pinned note ${pin.id} must not attach onto tail reminder",
                    reminderSerialized.contains(pin.summary),
                )
            }

            // Tool continuation step: append completed tool response, prepareRequest again, 2nd projection again.
            val call = UIMessagePart.Tool("synth-call-1", "synthetic_tool", "{}")
            val response = UIMessage.assistant("").copy(parts = listOf(call))
            val result = call.copy(
                output = listOf(UIMessagePart.Text("synthetic tool result")),
                approvalState = ToolApprovalState.Auto,
            )
            snapshot.appendCompletedResponse(response, listOf(result))
            val preparedTurn2 = snapshot.prepareRequest(
                schemaText = "",
                thresholdTokens = 100,
                includeCompactionReminder = true,
            )
            val turn2Messages = projectOrbisMemory(preparedTurn2.messages, selection)
            val wireTurn2 = buildStWireRequest(turn2Messages, "deepseek-v4-pro")
                .getValue("messages").jsonArray.map { it.jsonObject }

            assertEquals(
                listOf("system", "user", "system", "assistant", "tool"),
                wireTurn2.map { it["role"]?.jsonPrimitive?.contentOrNull },
            )
            assertEquals(
                "withBaseSystem=$withBaseSystem tool continuation must preserve prefix byte-for-byte",
                wireTurn1,
                wireTurn2.take(3),
            )
            assertEquals("synthetic tool result", wireTurn2.last()["content"]?.jsonPrimitive?.contentOrNull)
        }
    }
}
