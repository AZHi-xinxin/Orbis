package me.rerere.rikkahub.data.ai.compaction

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.compactionPairs
import org.junit.Assert.*
import org.junit.Test

class CompactionInstructionsTest {
    private val history = listOf(UIMessage.user("synthetic original input"), UIMessage.assistant("synthetic original reply"))
    private val ordinary = UIMessage.assistant("synthetic ordinary reply, not a submitted summary")
    private val authored = "我想：\n\n正文：第一段完整摘要\n我想：第二段想法\n正文：第二段完整摘要"

    private fun args(text: String) = Json.parseToJsonElement(text)
    private fun failureReceipt(input: String, response: UIMessage? = ordinary): JsonObject {
        val error = runCatching { prepareCompaction(args(input), history, response, pairedSummaryEnabled = true) }.exceptionOrNull()
        assertNotNull("Expected no prepared compaction for $input", error)
        return Json.parseToJsonElement(compactionError(error!!.message.orEmpty(), pairedSummaryEnabled = true)).jsonObject
    }

    private fun assertInstructions(receipt: JsonObject) {
        assertEquals(JsonPrimitive("not_compacted"), receipt["status"])
        assertEquals(JsonPrimitive(true), receipt["original_context_preserved"])
        assertEquals(JsonPrimitive(false), receipt["context_changed"])
        val instructions = receipt.getValue("instructions").jsonPrimitive.content
        assertEquals(PAIRED_COMPACTION_INSTRUCTIONS, instructions)
        assertTrue(instructions.startsWith(REASONING_EXPERIMENT_COMPACT_HINT + "\n"))
        assertEquals(1, Regex(Regex.escape(REASONING_EXPERIMENT_COMPACT_HINT)).findAll(instructions).count())
        listOf("summary", "segments", "use_last_message=true").forEach { assertTrue(instructions.contains(it)) }
        assertFalse(receipt.containsKey("event_id"))
        assertFalse(receipt.containsKey("new_start_message_id"))
        assertFalse(receipt.containsKey("reasoning_experiment"))
    }

    @Test fun emptyAndSourceLessCallsOnlyReturnInstructionsEvenWithOrdinaryOrAuthoredText() {
        val before = history.toList()
        val inputs = listOf("{}", "{\"keep_recent\":0}", "{\"use_last_message\":false}",
            "{\"use_last_message\":\"true\"}", "{\"use_last_message\":null}")
        for (response in listOf(null, ordinary, UIMessage.assistant(authored))) {
            inputs.forEach { input ->
                repeat(2) {
                    val receipt = failureReceipt(input, response)
                    assertInstructions(receipt)
                    assertEquals(JsonPrimitive("请用 summary、segments 或 use_last_message=true 提交摘要。"), receipt["error"])
                }
            }
        }
        assertEquals(before, history)
        assertEquals("synthetic ordinary reply, not a submitted summary", ordinary.toText())
    }

    @Test fun explicitSourcesSubmitDirectlyWithoutAPrecedingInspection() {
        val response = UIMessage.assistant(authored).copy(parts = listOf(
            UIMessagePart.Reasoning("synthetic native reasoning remains separate"), UIMessagePart.Text(authored)))
        val expected = listOf(CompactionPair("", "第一段完整摘要"), CompactionPair("第二段想法", "第二段完整摘要"))
        val direct = prepareCompaction(buildJsonObject { put("summary", authored) }, history, ordinary, true)
        val current = prepareCompaction(args("{\"use_last_message\":true,\"keep_recent\":0}"), history, response, true)
        val structured = prepareCompaction(buildJsonObject { put("segments", buildJsonArray {
            expected.forEach { pair -> add(buildJsonObject { put("thought", pair.thought); put("summary", pair.summary) }) }
        }) }, history, null, true)
        for (prepared in listOf(direct, current, structured)) {
            assertEquals(expected, prepared.summary.compactionPairs())
            assertNull(prepared.reasoningExperimentAudit)
        }
        assertEquals(response.id, current.sourceMessageId)
        assertEquals(0, current.keepRecent)
        assertNull(direct.sourceMessageId)
        assertNull(structured.sourceMessageId)
    }

    @Test fun emptyExplicitSummaryDoesNotImplicitlyBorrowCurrentOrdinaryText() {
        listOf("{\"summary\":\"\"}", "{\"summary\":\" \",\"use_last_message\":false}",
            "{\"summary\":\"\",\"use_last_message\":\"true\"}").forEach { assertInstructions(failureReceipt(it)) }
        val explicitlyCurrent = prepareCompaction(args("{\"summary\":\"\",\"use_last_message\":true}"), history,
            UIMessage.assistant(authored), true)
        assertEquals(listOf(CompactionPair("", "第一段完整摘要"), CompactionPair("第二段想法", "第二段完整摘要")),
            explicitlyCurrent.summary.compactionPairs())
    }

    @Test fun sourceParameterFailuresKeepSpecificErrorsAndIncludeTheCompleteInstructions() {
        val cases = listOf(
            "[]" to "compact参数必须是对象。",
            "{\"summary\":42}" to "summary必须是文本。",
            "{\"summary\":\"complete synthetic summary\",\"use_last_message\":7}" to "use_last_message必须是布尔值。",
            "{\"summary\":\"complete synthetic summary\",\"keep_recent\":\"0\"}" to "keep_recent必须是非负整数。",
        )
        cases.forEach { (input, error) ->
            val receipt = failureReceipt(input)
            assertInstructions(receipt)
            assertEquals(JsonPrimitive(error), receipt["error"])
        }
        assertInstructions(failureReceipt("{\"segments\":[]}"))
        assertInstructions(failureReceipt("{\"use_last_message\":true}", null))
    }

    @Test fun disabledModeKeepsImplicitCurrentSummaryAndOriginalErrorFields() {
        val prepared = prepareCompaction(args("{}"), history, ordinary, pairedSummaryEnabled = false)
        assertEquals(ordinary.toText(), prepared.summary.toText())
        assertEquals(ordinary.id, prepared.sourceMessageId)
        assertNull(prepared.summary.compactionPairs())
        val receipt = Json.parseToJsonElement(compactionError("synthetic error")).jsonObject
        assertEquals(setOf("status", "error", "original_context_preserved"), receipt.keys)
        assertEquals(JsonPrimitive("synthetic error"), receipt["error"])
    }

    @Test fun advertisedInstructionsAndFallbackReceiptShareTheSameUnchangedHint() = runBlocking {
        for (threshold in listOf(0, 1_000_000)) {
            val control = ConversationCompactionControl(threshold, { history }, { "[]" },
                { _, _ -> error("No commit during instructions inspection") }, pairedSummaryEnabled = true)
            control.observeRequestEstimate(20)
            val tool = control.tools().first { it.name == COMPACT_TOOL_NAME }
            assertTrue(tool.description.contains("空参数可查看整理提示。"))
            assertEquals(1, Regex(Regex.escape(REASONING_EXPERIMENT_COMPACT_HINT)).findAll(tool.description).count())
            val fallback = tool.execute(args("{}")).filterIsInstance<UIMessagePart.Text>().single().text
            assertInstructions(Json.parseToJsonElement(fallback).jsonObject)
            assertEquals(tool.description, control.tools().first().description)
        }
    }
}
