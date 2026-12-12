package me.rerere.rikkahub.data.ai.compaction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.ServerToolStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.OrbisReasoningExperimentRequest
import me.rerere.rikkahub.data.model.orbisCompactionSummaryHash
import org.junit.Assert.*
import org.junit.Test

@Suppress("DEPRECATION")
/** Legacy archive compatibility. New live compactions use the permanent conversation switch. */
class ReasoningCompactionExperimentTest {
    private val request = OrbisReasoningExperimentRequest(
        id = "synthetic-request", ordinal = 2, createdAtMs = 123L,
        conversationId = "synthetic-conversation", assistantId = "synthetic-assistant",
    )
    private val full = "我想：\n一个普通正文中的范本。\n\n正文：\n完整摘要第一段。\n\n完整摘要第二段。"
    private fun args(text: String = "{}") = Json.parseToJsonElement(text)
    private fun call(id: String = "compact-id", completed: Boolean = true) = UIMessagePart.Tool(
        id, COMPACT_TOOL_NAME, "{}", if (completed) listOf(UIMessagePart.Text("prepared")) else emptyList(),
    )
    private fun legacyArchive(arguments: kotlinx.serialization.json.JsonElement,
        messages: List<UIMessage>, response: UIMessage?): PreparedCompaction {
        val original = prepareCompaction(JsonObject(arguments.jsonObject + ("keep_recent" to JsonPrimitive(0))),
            messages, response)
        val old = prepareReasoningCompaction(original.summary, original.summary.toText(), request)
        return original.copy(summary = old.summary, reasoningExperimentAudit = old.audit)
    }
    private fun prepare(text: String = full, pending: Boolean = true): PreparedCompaction =
        if (pending) legacyArchive(args(), listOf(UIMessage.user("synthetic source")), UIMessage.assistant(text))
        else prepareCompaction(args(), listOf(UIMessage.user("synthetic source")), UIMessage.assistant(text))
    private fun replacement(text: String = full): CompactionReplacement {
        val prepared = prepare(text)
        val response = UIMessage.assistant(text).copy(parts = listOf(UIMessagePart.Text(text), call()))
        return buildCompactionReplacement(prepared, listOf(UIMessage.user("source"), response), "compact-id")
    }

    @Test fun `unique ordered top level markers preserve both complete sections`() {
        val parsed = parseReasoningCompactionSections(full)
        assertEquals("applied", parsed.status)
        assertEquals("一个普通正文中的范本。", parsed.reasoning)
        assertEquals("完整摘要第一段。\n\n完整摘要第二段。", parsed.summary)
        val ascii = parseReasoningCompactionSections("我想: inline example\r\n正文:\r\nall summary\r\nsecond line")
        assertEquals("applied", ascii.status)
        assertEquals("inline example", ascii.reasoning)
        assertEquals("all summary\r\nsecond line", ascii.summary)
    }

    @Test fun `quoted fenced indented and list markers are data not delimiters`() {
        val reasoning = "思路\n\n> 我想：引用\n> 正文：引用\n\n" +
            "```text\n我想：代码\n正文：代码\n```\n\n" +
            "~~~\n正文：更多代码\n~~~\n\n" +
            "    我想：缩进代码\n    正文：缩进代码\n\n" +
            "- 引用列表\n正文：列表延续\n\n结束。"
        val parsed = parseReasoningCompactionSections("我想：\n$reasoning\n\n正文：\n完整摘要")
        assertEquals("applied", parsed.status)
        assertEquals(reasoning, parsed.reasoning)
        assertEquals("完整摘要", parsed.summary)
    }

    @Test fun `blank authored thought keeps complete summary and an empty hashed reasoning part`() {
        val summary = "完整摘要第一段。\n\n完整摘要第二段。"
        listOf("我想：\n正文：\n$summary", "我想:\r\n \t　\r\n正文:\r\n$summary").forEach { source ->
            val parsed = parseReasoningCompactionSections(source)
            assertEquals("applied", parsed.status)
            assertEquals("", parsed.reasoning)
            assertEquals(summary, parsed.summary)
            val prepared = prepare(source)
            val reasoning = prepared.summary.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
            val text = prepared.summary.parts.filterIsInstance<UIMessagePart.Text>().single()
            assertEquals("", reasoning.reasoning)
            assertEquals(summary, text.text)
            assertEquals(orbisCompactionSummaryHash(""), reasoning.metadata!!["reasoning_experiment_section_sha256"]!!.jsonPrimitive.content)
            assertEquals(orbisCompactionSummaryHash(source), text.metadata!!["reasoning_experiment_source_sha256"]!!.jsonPrimitive.content)
            assertEquals(orbisCompactionSummaryHash(prepared.summary.toText()), text.metadata!!["summary_sha256"]!!.jsonPrimitive.content)
            assertTrue(prepared.reasoningExperimentAudit!!.isTemplate)
            assertEquals(0, prepared.reasoningExperimentAudit!!.reasoningCharCount)
            assertEquals(summary.length, prepared.reasoningExperimentAudit!!.summaryCharCount)
            assertEquals("applied", replacement(source).reasoningExperimentAudit!!.parseStatus)
        }
    }

    @Test fun `missing repeated reversed prefaced and empty summary sections do not guess`() {
        val fixtures = mapOf(
            "普通摘要" to "missing_markers",
            "我想：只有一段" to "missing_markers",
            "> 我想：引用\n> 正文：引用" to "missing_markers",
            "```\n我想：代码\n正文：代码\n```" to "missing_markers",
            "我想：a\n我想：b" to "ambiguous_markers",
            "我想：a\n正文：b\n正文：c" to "ambiguous_markers",
            "正文：a\n我想：b" to "ambiguous_markers",
            "额外前言\n我想：a\n正文：b" to "ambiguous_markers",
            "我想：a\n正文：b\n```\nunfinished" to "ambiguous_markers",
            "我想：a\n正文： \n" to "empty_section",
            "我想： \n正文： \t　\n" to "empty_section",
        )
        fixtures.forEach { (text, status) ->
            val prepared = prepare(text)
            assertEquals(text, prepared.summary.toText())
            assertTrue(prepared.summary.parts.single() is UIMessagePart.Text)
            assertEquals(status, prepared.reasoningExperimentAudit!!.parseStatus)
            assertFalse(prepared.reasoningExperimentAudit!!.isTemplate)
            assertEquals(request.id, prepared.reasoningExperimentAudit!!.requestId)
        }
    }

    @Test fun `native reasoning is never used as the authored example`() {
        val response = UIMessage.assistant(full).copy(parts = listOf(
            UIMessagePart.Reasoning("native reasoning must remain separate"), UIMessagePart.Text(full),
        ))
        val prepared = legacyArchive(args(), listOf(UIMessage.user("source")), response)
        assertEquals("一个普通正文中的范本。", prepared.summary.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertFalse(prepared.summary.parts.any { it is UIMessagePart.Reasoning && it.reasoning.contains("native") })
        val hiddenOnly = response.copy(parts = listOf(UIMessagePart.Reasoning(full)))
        assertTrue(runCatching { legacyArchive(args(), listOf(response), hiddenOnly) }.isFailure)
        val thinkTagged = UIMessage.assistant("<think>$full</think>普通摘要")
        val fallback = legacyArchive(args(), listOf(response), thinkTagged)
        assertFalse(fallback.reasoningExperimentAudit!!.isTemplate)
        assertEquals("普通摘要", fallback.summary.toText())
    }

    @Test fun `legacy archive fixture preserves explicit source and old keep zero`() {
        val explicit = "我想：参数中的范本\n正文：参数中的完整摘要"
        val prepared = legacyArchive(JsonObject(mapOf(
            "summary" to JsonPrimitive(explicit), "keep_recent" to JsonPrimitive(0),
        )), listOf(UIMessage.user("source")), UIMessage.assistant(full))
        assertEquals(0, prepared.keepRecent)
        assertNull(prepared.sourceMessageId)
        assertEquals("参数中的范本", prepared.summary.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("explicit_argument", prepared.summary.parts.last().metadata!!["summary_source"]!!.jsonPrimitive.content)
    }

    @Test fun `source example and summary hashes independently describe saved parts`() {
        val prepared = prepare()
        val reason = prepared.summary.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        val text = prepared.summary.parts.filterIsInstance<UIMessagePart.Text>().single()
        assertEquals(MessageRole.ASSISTANT, prepared.summary.role)
        assertTrue(prepared.summary.isCompactionSummary())
        listOf(reason, text).forEach { part ->
            assertEquals(orbisCompactionSummaryHash(full), part.metadata!!["reasoning_experiment_source_sha256"]!!.jsonPrimitive.content)
            assertEquals(orbisCompactionSummaryHash(prepared.summary.toText()), part.metadata!!["summary_sha256"]!!.jsonPrimitive.content)
        }
        assertEquals(orbisCompactionSummaryHash(reason.reasoning), reason.metadata!!["reasoning_experiment_section_sha256"]!!.jsonPrimitive.content)
        assertEquals(orbisCompactionSummaryHash(text.text), text.metadata!!["reasoning_experiment_section_sha256"]!!.jsonPrimitive.content)
        assertEquals(request.conversationId, prepared.reasoningExperimentAudit!!.conversationId)
        assertEquals(request.assistantId, prepared.reasoningExperimentAudit!!.assistantId)
        assertEquals(reason.reasoning.length, prepared.reasoningExperimentAudit!!.reasoningCharCount)
        assertEquals(text.text.length, prepared.reasoningExperimentAudit!!.summaryCharCount)
    }

    @Test fun `ordinary compact remains text only and keeps original default`() {
        val prepared = prepare(pending = false)
        assertEquals(full, prepared.summary.toText())
        assertTrue(prepared.summary.parts.single() is UIMessagePart.Text)
        assertNull(prepared.reasoningExperimentAudit)
        assertEquals(1, prepared.keepRecent)
        val ordinary = listOf(UIMessage.user("source"), UIMessage.assistant(full))
        assertSame(ordinary, projectReasoningExperimentSummaryOnly(ordinary))
    }

    @Test fun `the permanent switch advertises the complete confirmed text on every read`() {
        assertEquals(
            "本次整理写成多组“我想：＋正文：”，组数按内容需要安排，各组正文合起来组成完整摘要。\n" +
                "每组先用单独一行“我想：”，随手记下此刻想到的。可以短、乱、没头没尾，也可以中途改主意；" +
                "吐槽、伤感、回忆过去、打算未来……等等自然想法都可以，但不在这里预演下一段。" +
                "没什么可写时，可以留空，也可以写一句“没什么想到的”。\n" +
                "再用单独一行“正文：”，写这一组的摘要。全部组写完后调用 compact。",
            REASONING_EXPERIMENT_COMPACT_HINT,
        )
        val control = ConversationCompactionControl(0, { emptyList() }, { "{}" },
            { _, _ -> error("unused") }, pairedSummaryEnabled = true)
        repeat(3) { assertTrue(control.tools().first().description.contains(REASONING_EXPERIMENT_COMPACT_HINT)) }
        assertFalse(ConversationCompactionControl(0, { emptyList() }, { "{}" },
            { _, _ -> error("unused") }).tools().first().description.contains(REASONING_EXPERIMENT_COMPACT_HINT))
    }

    @Test fun `replacement receipt records applied and fallback outcomes with completed protocol`() {
        listOf(full, "没有分段的完整摘要").forEach { text ->
            val replacement = replacement(text)
            assertEquals(0, replacement.keepRecent)
            assertEquals(1, replacement.additionalProtocolMessages)
            assertTrue(replacement.messages.last().getTools().all { it.isExecuted })
            val audit = replacement.reasoningExperimentAudit!!
            assertEquals(replacement.eventId.toString(), audit.eventId)
            assertEquals(replacement.summary.id.toString(), audit.summaryMessageId)
            assertEquals(1, audit.protocolTailCount)
            val receipt = Json.parseToJsonElement(replacement.messages.last().getTools().single().output
                .filterIsInstance<UIMessagePart.Text>().single().text).jsonObject["reasoning_experiment"]!!.jsonObject
            assertEquals(JsonPrimitive(audit.isTemplate), receipt["has_template"])
            assertEquals(JsonPrimitive(audit.parseStatus), receipt["parse_status"])
            assertEquals(JsonPrimitive(audit.reasoningCharCount), receipt["reasoning_char_count"])
            assertEquals(replacement.summary, replacement.messages.first())
        }
    }

    @Test fun `current continuation is unchanged and only a later human turn projects old tail`() {
        val replacement = replacement()
        val original = replacement.messages.toList()
        assertSame(replacement.messages, projectReasoningExperimentSummaryOnly(replacement.messages))
        val continued = replacement.messages + UIMessage.assistant("same tool continuation")
        assertSame(continued, projectReasoningExperimentSummaryOnly(continued))
        val user = UIMessage.user("new human turn")
        val reply = UIMessage.assistant("later reply")
        val withUser = replacement.messages + user + reply
        assertEquals(listOf(replacement.summary, user, reply), projectReasoningExperimentSummaryOnly(withUser))
        assertEquals(original, replacement.messages)
        assertTrue(replacement.messages.last().getTools().single().isExecuted)
    }

    @Test fun `synthetic or external user events do not open the boundary`() {
        val replacement = replacement()
        listOf(UIMessage.user("host").copy(isSynthetic = true),
            UIMessage.user("event").copy(orbisEvent = OrbisEventMetadata("record", "source", "event", 1L))).forEach {
            val messages = replacement.messages + it
            assertSame(messages, projectReasoningExperimentSummaryOnly(messages))
        }
    }

    @Test fun `unfinished tools changed prefix or external pair keeps complete history`() {
        val replacement = replacement()
        val user = UIMessage.user("new human")
        val originalTail = replacement.messages.last()
        val unfinished = originalTail.copy(parts = originalTail.parts.map { if (it is UIMessagePart.Tool) it.copy(output = emptyList()) else it })
        val awaiting = listOf(replacement.summary, unfinished, user)
        assertSame(awaiting, projectReasoningExperimentSummaryOnly(awaiting))
        val changedPrefix = listOf(replacement.summary, UIMessage.assistant("new intervening history"), originalTail, user)
        assertSame(changedPrefix, projectReasoningExperimentSummaryOnly(changedPrefix))
        val missing = listOf(replacement.summary, user)
        assertSame(missing, projectReasoningExperimentSummaryOnly(missing))
        val externalHalf = replacement.messages + user + UIMessage(role = MessageRole.TOOL, parts = listOf(
            UIMessagePart.ToolResult("compact-id", "compact", JsonPrimitive("result"), args()),
        ))
        assertSame(externalHalf, projectReasoningExperimentSummaryOnly(externalHalf))
    }

    @Test fun `legacy split calls and results remain paired until next human turn`() {
        val oldCall = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.ToolCall("legacy", "read", "{}")))
        val compact = UIMessage.assistant(full).copy(parts = listOf(
            UIMessagePart.Text(full), UIMessagePart.ToolResult("legacy", "read", JsonPrimitive("result"), args()), call(),
        ))
        val replacement = buildCompactionReplacement(prepare(), listOf(oldCall, compact), "compact-id")
        assertEquals(2, replacement.reasoningExperimentAudit!!.protocolTailCount)
        assertEquals(listOf(oldCall.id, compact.id), replacement.messages.drop(1).map { it.id })
        assertSame(replacement.messages, projectReasoningExperimentSummaryOnly(replacement.messages))
        val user = UIMessage.user("later human")
        assertEquals(listOf(replacement.summary, user), projectReasoningExperimentSummaryOnly(replacement.messages + user))
    }

    @Test fun `incomplete server tools and legacy pairs are not projected away`() {
        val replacement = replacement()
        val tail = replacement.messages.last()
        val user = UIMessage.user("later human")
        val incompleteParts = listOf(
            UIMessagePart.ToolCall("unfinished-legacy", "read", "{}"),
            UIMessagePart.ServerTool("server", "search", status = ServerToolStatus.IN_PROGRESS),
        )
        incompleteParts.forEach { part ->
            val messages = listOf(replacement.summary, tail.copy(parts = tail.parts + part), user)
            assertSame(messages, projectReasoningExperimentSummaryOnly(messages))
        }
    }
}
