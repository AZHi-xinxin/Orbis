package me.rerere.rikkahub.data.ai.compaction

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.compactionPairs
import me.rerere.rikkahub.data.model.orbisCompactionSummaryHash
import org.junit.Assert.*
import org.junit.Test

class CompactionTextPairsTest {
    private val history = listOf(UIMessage.user("synthetic old question"), UIMessage.assistant("synthetic old reply"))
    private fun explicit(text: String, enabled: Boolean = true): PreparedCompaction = prepareCompaction(
        buildJsonObject { put("summary", text); put("keep_recent", 0) }, history, null, pairedSummaryEnabled = enabled)

    @Test fun orderedMultiplePairsKeepSummaryParagraphsWhitespaceAndEmptyThought() {
        val text = "我想：\n随手一记\n正文：\n 第一段 \n我想:\r\n \t\r\n正文:\r\n第二段\r\n\r\n完整末段\r\n"
        val expected = listOf(CompactionPair("随手一记", " 第一段 "), CompactionPair("", "第二段\r\n\r\n完整末段\r\n"))
        assertEquals(expected, parseCompactionTextPairs(text))
        val prepared = explicit(text)
        assertEquals(expected, prepared.summary.compactionPairs())
        assertNull(prepared.reasoningExperimentAudit)
        prepared.summary.parts.forEach {
            assertEquals(JsonPrimitive(orbisCompactionSummaryHash(text)), it.metadata!!["summary_input_sha256"])
            assertEquals(JsonPrimitive("paired_text"), it.metadata!!["summary_pair_parse_status"])
        }
    }

    @Test fun quotedFencedIndentedAndLazyListMarkersRemainInsideAuthoredSections() {
        val thought = "思路\n\n> 我想：引用\n> 正文：引用\n\n" +
            "```text\n我想：代码\n正文：代码\n```\n\n" +
            "~~~\n正文：代码二\n~~~\n\n" +
            "    我想：缩进代码\n\t正文：制表代码\n\n" +
            "- 列表引用\n正文：列表延续\n\n结束。"
        val summary = "完整摘要\n\n> 我想：引用\n> 正文：引用\n\n保留末句。"
        val text = "我想：$thought\n正文：$summary\n我想：\n正文：第二份完整摘要"
        assertEquals(listOf(CompactionPair(thought, summary), CompactionPair("", "第二份完整摘要")), parseCompactionTextPairs(text))
    }

    @Test fun malformedOrPartialOrdinaryFormatsPreserveTheEntireOriginalInput() {
        val fixtures = listOf(
            "普通摘要", "我想：只有思考", "正文：只有摘要", "正文：逆序\n我想：思考",
            "额外前言\n我想：思考\n正文：摘要", "我想：a\n我想：b\n正文：完整",
            "我想：a\n正文：b\n正文：重复", "我想：a\n正文：b\n我想：悬空",
            "我想：a\n正文： \t\n", "我想：a\n正文：b\n我想：c\n正文：\n",
            "我想：a\n正文：b\n```\n正文：未闭合代码",
            "> 我想：引用\n> 正文：引用", "```\n我想：代码\n正文：代码\n```",
        )
        fixtures.forEach { text ->
            assertNull(text, parseCompactionTextPairs(text))
            val prepared = explicit(text)
            assertEquals(text, listOf(CompactionPair("", text)), prepared.summary.compactionPairs())
            assertEquals(JsonPrimitive("plain_text"), prepared.summary.parts.last().metadata!!["summary_pair_parse_status"])
            assertNull(prepared.reasoningExperimentAudit)
        }
    }

    @Test fun currentResponseExtractsAllPairsAndRetainsItsSourceWithoutNativeReasoning() {
        val text = "我想：作者一\n正文：摘要一\n我想：作者二\n正文：摘要二"
        val response = UIMessage.assistant(text).copy(parts = listOf(
            UIMessagePart.Reasoning("provider reasoning remains independent"), UIMessagePart.Text(text)))
        val prepared = prepareCompaction(buildJsonObject { put("use_last_message", true) }, history, response,
            pairedSummaryEnabled = true)
        assertEquals(listOf(CompactionPair("作者一", "摘要一"), CompactionPair("作者二", "摘要二")), prepared.summary.compactionPairs())
        assertEquals(response.id, prepared.sourceMessageId)
        assertEquals(history.size, prepared.keepRecent)
        assertNull(prepared.reasoningExperimentAudit)
        prepared.summary.parts.forEach {
            assertEquals(JsonPrimitive(response.id.toString()), it.metadata!!["source_message_id"])
            assertEquals(JsonPrimitive("current_response"), it.metadata!!["summary_input_source"])
        }
        assertFalse(prepared.summary.toString().contains("provider reasoning"))
        assertTrue(runCatching {
            prepareCompaction(JsonObject(emptyMap()), history,
                response.copy(parts = listOf(UIMessagePart.Reasoning(text))), pairedSummaryEnabled = true)
        }.isFailure)
    }

    @Test fun explicitSummaryStillWinsAndCanContainSeveralCompletePairs() {
        val text = "我想：\n正文：第一摘要\n我想：没什么想到的\n正文：第二摘要"
        val prepared = prepareCompaction(buildJsonObject { put("summary", text); put("use_last_message", true); put("keep_recent", 1) },
            history, UIMessage.assistant("different current content"), pairedSummaryEnabled = true)
        assertEquals(listOf(CompactionPair("", "第一摘要"), CompactionPair("没什么想到的", "第二摘要")), prepared.summary.compactionPairs())
        assertNull(prepared.sourceMessageId)
        assertEquals(1, prepared.keepRecent)
    }

    @Test fun toolHintIsCompleteAtZeroBelowAndAtTheReminderThreshold() {
        listOf(0 to 20L, 1000 to 20L, 1000 to 900L, 1000 to 1000L).forEach { (threshold, estimate) ->
            val control = ConversationCompactionControl(threshold, { history }, { "[]" },
                { _, _ -> error("unused") }, pairedSummaryEnabled = true)
            control.observeRequestEstimate(estimate)
            val tool = control.tools().first()
            assertTrue(tool.description.contains(REASONING_EXPERIMENT_COMPACT_HINT))
            assertEquals(1, Regex(Regex.escape(REASONING_EXPERIMENT_COMPACT_HINT)).findAll(tool.description).count())
            assertTrue((tool.parameters() as InputSchema.Obj).properties.containsKey("segments"))
            assertEquals(threshold > 0 && estimate >= 900, compactionReminder(estimate, threshold) != null)
        }
    }

    @Test fun repeatedCompactionsUseTheSameHintAndProduceFreshPairsWithoutOneShotReceipts() {
        var current = history
        val control = ConversationCompactionControl(1_000_000, { current }, { "[]" },
            { _, _ -> error("unused") }, pairedSummaryEnabled = true)
        val description = control.tools().first().description
        var previousSummary: UIMessage? = null
        repeat(2) { index ->
            val text = "我想：新思考$index\n正文：完整新摘要$index"
            val callId = "compact-$index"
            val response = UIMessage.assistant(text).copy(parts = listOf(UIMessagePart.Text(text),
                UIMessagePart.Tool(callId, COMPACT_TOOL_NAME, "{\"use_last_message\":true,\"keep_recent\":0}", listOf(UIMessagePart.Text("prepared")))))
            val prepared = prepareCompaction(Json.parseToJsonElement("{\"use_last_message\":true,\"keep_recent\":0}"),
                current, response, pairedSummaryEnabled = true)
            val replacement = buildCompactionReplacement(prepared, current + response, callId)
            assertEquals(listOf(CompactionPair("新思考$index", "完整新摘要$index")), replacement.summary.compactionPairs())
            assertNull(replacement.reasoningExperimentAudit)
            assertNotEquals(previousSummary?.id, replacement.summary.id)
            val receipt = Json.parseToJsonElement(replacement.messages.last().getTools().single().output
                .filterIsInstance<UIMessagePart.Text>().single().text).jsonObject
            assertFalse(receipt.containsKey("reasoning_experiment"))
            assertTrue(replacement.messages.last().getTools().all { it.isExecuted })
            previousSummary = replacement.summary
            current = replacement.messages + UIMessage.user("synthetic next input")
            assertEquals(description, control.tools().first().description)
        }
    }

    @Test fun disabledSwitchPreservesOrdinaryTextAndAllOriginalKeepRules() {
        val text = "我想：完整普通正文的一部分\n正文：全文保持"
        val prepared = explicit(text, enabled = false)
        assertNull(prepared.summary.compactionPairs())
        assertEquals(text, prepared.summary.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertNull(prepared.reasoningExperimentAudit)
        val control = ConversationCompactionControl(0, { history }, { "[]" }, { _, _ -> error("unused") })
        assertFalse(control.tools().first().description.contains(REASONING_EXPERIMENT_COMPACT_HINT))
        assertFalse((control.tools().first().parameters() as InputSchema.Obj).properties.containsKey("segments"))
        assertTrue(runCatching { prepareCompaction(Json.parseToJsonElement("{\"summary\":\"x\",\"keep_recent\":999}"), history, null) }.isFailure)
    }
}
