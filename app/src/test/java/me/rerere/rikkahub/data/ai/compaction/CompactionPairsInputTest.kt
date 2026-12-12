package me.rerere.rikkahub.data.ai.compaction

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.compactionPairs
import me.rerere.ai.ui.compactionPairMaterialHash
import me.rerere.rikkahub.data.model.OrbisConversationPrompt
import me.rerere.rikkahub.data.model.orbisCompactionSummaryHash
import org.junit.Assert.*
import org.junit.Test

class CompactionPairsInputTest {
    private val source = listOf(UIMessage.user("old source"), UIMessage.assistant("old reply"), UIMessage.user("current input"))
    private val pairs = listOf(CompactionPair("没什么想到的", "完整摘要一\n全量内容"), CompactionPair("", " 完整摘要二 "))
    private fun args(values: List<CompactionPair> = pairs, keep: Int? = null) = buildJsonObject {
        put("segments", JsonArray(values.map { pair -> buildJsonObject { put("thought", pair.thought); put("summary", pair.summary) } }))
        if (keep != null) put("keep_recent", keep)
    }
    private fun prepared(arguments: JsonElement = args()): PreparedCompaction = prepareCompaction(
        arguments, source, UIMessage.assistant("visible ordinary response").copy(parts = listOf(
            UIMessagePart.Reasoning("native provider thought"), UIMessagePart.Text("visible ordinary response"))),
        pairedSummaryEnabled = true,
    )
    private fun replacement(keep: Int = 0): CompactionReplacement {
        val response = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Reasoning("native provider thought"),
            UIMessagePart.Tool("compact-call", "compact", args(keep = keep).toString(), listOf(UIMessagePart.Text("prepared"))),
        ))
        return buildCompactionReplacement(prepared(args(keep = keep)), source + response, "compact-call")
    }

    @Test fun defaultOffAndEnabledSchemaAreConversationLocalWithoutResidentPrompt() {
        assertFalse(Json.decodeFromString<OrbisConversationPrompt>("{}").pairedCompactionEnabled)
        val prompt = OrbisConversationPrompt(pairedCompactionEnabled = true)
        assertNull(prompt.effectiveText()); assertNull(prompt.effectiveWorldBook()); assertFalse(prompt.isActive())
        assertEquals(prompt, Json.decodeFromString<OrbisConversationPrompt>(Json.encodeToString(prompt)))
        fun control(enabled: Boolean) = ConversationCompactionControl(0, { source }, { "{}" },
            { _, _ -> error("not called") }, pairedSummaryEnabled = enabled)
        val off = control(false).tools().first()
        val on = control(true).tools().first()
        assertFalse((off.parameters() as InputSchema.Obj).properties.containsKey("segments"))
        assertTrue((on.parameters() as InputSchema.Obj).properties.containsKey("segments"))
        assertTrue(on.description.contains(REASONING_EXPERIMENT_COMPACT_HINT))
        assertTrue(on.description.contains("先用单独一行“我想：”"))
        assertTrue(on.description.contains("吐槽、伤感、回忆过去、打算未来……等等自然想法都可以，但不在这里预演下一段。"))
        assertTrue(on.description.contains("没什么可写时，可以留空，也可以写一句“没什么想到的”。"))
        assertTrue(on.description.contains("各组正文合起来组成完整摘要"))
        assertFalse(on.description.contains("每组 summary 保存完整摘要"))
        assertFalse(REASONING_EXPERIMENT_COMPACT_HINT.contains("本次近期记录按0处理"))
        assertTrue(runCatching { prepareCompaction(args(), source, null) }.isFailure)
    }

    @Test fun completePairsPreserveAllTextAndNeverBorrowNativeReasoning() {
        val prepared = prepared()
        assertEquals(pairs, prepared.summary.compactionPairs())
        assertTrue(prepared.summary.isCompactionSummary())
        assertEquals(source.size, prepared.keepRecent)
        assertNull(prepared.sourceMessageId)
        assertNull(prepared.reasoningExperimentAudit)
        assertFalse(prepared.summary.toString().contains("native provider thought"))
        assertTrue(prepared.summary.parts.all { it.metadata!!["summary_sha256"] == JsonPrimitive(orbisCompactionSummaryHash(prepared.summary.toText())) })
    }

    @Test fun explicitSegmentsWinOverRedundantOrdinaryArguments() {
        val arguments = JsonObject(args() + mapOf("summary" to JsonPrimitive("redundant"), "use_last_message" to JsonPrimitive(true)))
        assertEquals(pairs, prepared(arguments).summary.compactionPairs())
        val malformed = JsonObject(arguments + ("segments" to JsonPrimitive("invalid")))
        assertTrue(runCatching { prepared(malformed) }.isFailure)
    }

    @Test fun malformedIncompleteOrEmptyGroupsRejectWholeInputWithoutChangingSource() {
        val before = Json.encodeToString(source)
        val values = listOf("null", "{}", "[]", "[null]", "[{}]", "[{\"thought\":\"x\"}]",
            "[{\"thought\":0,\"summary\":\"x\"}]", "[{\"thought\":\"\",\"summary\":\" \"}]",
            "[{\"thought\":\"\",\"summary\":\"x\",\"extra\":\"y\"}]",
            "[{\"thought\":\"\",\"summary\":\"valid\"},{\"thought\":\"x\"}]")
        values.forEach { value ->
            assertTrue(value, runCatching { prepared(Json.parseToJsonElement("{\"segments\":$value,\"summary\":\"fallback\"}")) }.isFailure)
        }
        assertEquals(before, Json.encodeToString(source))
        val free = listOf(CompactionPair("", "完整".repeat(30_000)))
        assertEquals(free, prepared(args(free)).summary.compactionPairs())
    }

    @Test fun keepRecentRetainsDefaultAndExplicitValues() {
        assertEquals(source.size, prepared().keepRecent)
        assertEquals(0, prepared(args(keep = 0)).keepRecent)
        assertEquals(2, prepared(args(keep = 2)).keepRecent)
        assertTrue(runCatching { prepared(args(keep = source.size + 1)) }.isFailure)
        assertTrue(runCatching { prepared(args(keep = -1)) }.isFailure)
        assertTrue(runCatching { prepared(JsonObject(args() + ("keep_recent" to JsonPrimitive("1")))) }.isFailure)
    }

    @Test fun pairedModeExtractsExplicitOrdinaryTextWithoutOneShotAudit() {
        val summary = "我想：这是随手记下的思考\n正文：全文保持"
        val prepared = prepared(buildJsonObject { put("summary", summary); put("keep_recent", 2) })
        assertEquals(listOf(CompactionPair("这是随手记下的思考", "全文保持")), prepared.summary.compactionPairs())
        assertEquals("全文保持", prepared.summary.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertTrue(prepared.summary.parts.all { it.metadata!!["summary_input_source"] == JsonPrimitive("explicit_argument") })
        assertTrue(prepared.summary.parts.all { it.metadata!!["summary_input_sha256"] == JsonPrimitive(orbisCompactionSummaryHash(summary)) })
        assertEquals(2, prepared.keepRecent)
        assertNull(prepared.reasoningExperimentAudit)
    }

    @Test fun currentResponseFallbackKeepsSourceIdentityAndNeverCopiesNativeThought() {
        val whole = " 完整第一段\n\n我想：这也是正文\n正文：完整第二段 "
        val response = UIMessage.assistant(whole).copy(parts = listOf(
            UIMessagePart.Reasoning("native thought remains native"), UIMessagePart.Text(whole),
            UIMessagePart.Tool("compact-current", "compact", "{\"use_last_message\":true}", listOf(UIMessagePart.Text("prepared"))),
        ))
        val prepared = prepareCompaction(buildJsonObject { put("use_last_message", true); put("keep_recent", 1) },
            source, response, pairedSummaryEnabled = true)
        assertEquals(listOf(CompactionPair("", whole)), prepared.summary.compactionPairs())
        assertEquals(response.id, prepared.sourceMessageId)
        prepared.summary.parts.forEach {
            assertEquals(JsonPrimitive("current_response"), it.metadata!!["summary_input_source"])
            assertEquals(JsonPrimitive(response.id.toString()), it.metadata!!["source_message_id"])
        }
        val replacement = buildCompactionReplacement(prepared, source + response, "compact-current")
        val receipt = Json.parseToJsonElement(replacement.messages.last().getTools().single().output
            .filterIsInstance<UIMessagePart.Text>().single().text).jsonObject
        assertEquals(JsonPrimitive("current_response"), receipt["summary_source"])
        assertEquals(JsonPrimitive(response.id.toString()), receipt["source_message_id"])
        assertEquals(JsonPrimitive(1), receipt["paired_compaction"]!!.jsonObject["pair_count"])
        assertTrue(replacement.messages.last().parts.filterIsInstance<UIMessagePart.Reasoning>().any { it.reasoning == "native thought remains native" })
        assertFalse(prepared.summary.toString().contains("native thought remains native"))
    }

    @Test fun replacementPreservesProtocolTailAndKeepRecentAcrossNextHumanTurn() {
        listOf(0, 2).forEach { keep ->
            val replacement = replacement(keep)
            assertEquals(keep, replacement.keepRecent)
            assertEquals(pairs, replacement.summary.compactionPairs())
            assertTrue(replacement.messages.last().getTools().all { it.isExecuted })
            assertTrue(replacement.summary.parts.none { it.metadata?.containsKey(REASONING_EXPERIMENT_MARKER) == true ||
                it.metadata?.containsKey(REASONING_EXPERIMENT_TAIL_IDS) == true })
            val next = replacement.messages + UIMessage.user("new human input")
            assertSame(next, projectReasoningExperimentSummaryOnly(next))
            if (keep > 0) assertEquals(source.last(), replacement.messages[1])
            val receipt = Json.parseToJsonElement(replacement.messages.last().getTools().single().output
                .filterIsInstance<UIMessagePart.Text>().single().text).jsonObject
            assertEquals(JsonPrimitive("explicit_segments"), receipt["summary_source"])
            assertEquals(JsonPrimitive(pairs.size), receipt["paired_compaction"]!!.jsonObject["pair_count"])
            assertEquals(JsonPrimitive(compactionPairMaterialHash(pairs)), receipt["paired_compaction"]!!.jsonObject["material_sha256"])
            assertFalse(receipt.toString().contains(pairs[0].thought))
            assertNull(replacement.reasoningExperimentAudit)
            assertFalse(receipt.containsKey("reasoning_experiment"))
            assertEquals(orbisCompactionSummaryHash(replacement.summary.toText()), replacement.summaryHash)
        }
    }

    @Test fun unfinishedOtherToolsDoNotCommit() {
        val response = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("compact-call", "compact", args().toString(), listOf(UIMessagePart.Text("prepared"))),
            UIMessagePart.Tool("unfinished", "other", "{}"),
        ))
        val prepared = prepared()
        assertTrue(runCatching { buildCompactionReplacement(prepared, source + response, "compact-call") }.isFailure)
        assertNull(prepared.reasoningExperimentAudit)
        assertEquals(pairs, prepared.summary.compactionPairs())
    }
}
