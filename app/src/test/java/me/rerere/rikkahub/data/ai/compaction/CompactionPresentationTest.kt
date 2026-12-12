package me.rerere.rikkahub.data.ai.compaction

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.CompactionPair
import me.rerere.ai.ui.DeletedToolRecord
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.buildCompactionPairParts
import me.rerere.ai.ui.compactionPairs
import me.rerere.rikkahub.data.db.fts.extractFtsText
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.OrbisReasoningExperimentRequest
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomPublicReplyText
import me.rerere.rikkahub.data.orbis.privateroom.privateRoomSafePresentation
import me.rerere.rikkahub.ui.pages.chat.forChatExport
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Instant

@Suppress("DEPRECATION")
class CompactionPresentationTest {
    private val thought = "authored thought sentinel"
    private val summary = "假设正文输出内容占位"
    private val input = """{"segments":[{"thought":"$thought","summary":"$summary"}],"keep_recent":0}"""
    private fun paired() = UIMessage.assistant("").copy(parts = buildCompactionPairParts(
        listOf(CompactionPair(thought, summary), CompactionPair("", "$summary 2"),
            CompactionPair("third authored thought", "$summary 3")),
        JsonObject(emptyMap()), Instant.fromEpochMilliseconds(0),
    ))
    private fun call(arguments: String = input) = UIMessagePart.Tool(
        "compact-id", "compact", arguments, listOf(UIMessagePart.Text("{\"status\":\"compacted\"}")),
    )

    @Test fun threeDisplayRowsKeepEachThoughtWithItsSummaryIncludingEmptyThoughtAndOriginalParts() {
        val source = paired()
        val original = source.parts
        val visible = source.privateRoomSafePresentation()
        val rows = visible.compactionDisplayRows()!!
        assertEquals(3, rows.size)
        assertEquals(listOf(thought, "", "third authored thought"), rows.map { (it[0] as UIMessagePart.Reasoning).reasoning })
        assertEquals(listOf(summary, "$summary 2", "$summary 3"), rows.map { (it[1] as UIMessagePart.Text).text })
        assertEquals(source.parts, rows.flatten())
        rows.flatten().zip(original).forEach { (shown, raw) -> assertSame(raw, shown) }
        assertSame(original, source.parts)
        assertEquals(paired().compactionPairs(), source.compactionPairs())
        assertEquals(source.id, visible.id)
    }

    @Test fun normalCopySearchSpeechAndExportReasoningOptionRemainConsistent() {
        val source = paired()
        val summaries = "$summary\n$summary 2\n$summary 3"
        assertEquals(source.toText(), source.privateRoomSafePresentation().toText())
        assertEquals(summaries, source.extractFtsText())
        assertEquals(summaries, source.privateRoomPublicReplyText())
        assertEquals(source.parts, source.forChatExport(includeReasoning = true).parts)
        assertEquals(3, source.forChatExport(includeReasoning = false).parts.size)
        assertTrue(source.forChatExport().parts.all { it is UIMessagePart.Text })
    }

    @Test fun editedSummaryKeepsDisplayOrderEvenWhenNativeMaterialHashNoLongerMatches() {
        val source = paired()
        val edited = source.copy(parts = source.parts.mapIndexed { index, part ->
            if (index == 3) UIMessagePart.Text("edited summary") else part
        })
        assertNull(edited.compactionPairs())
        val rows = edited.privateRoomSafePresentation().compactionDisplayRows()!!
        assertEquals(3, rows.size)
        assertEquals("", (rows[1][0] as UIMessagePart.Reasoning).reasoning)
        assertEquals("edited summary", (rows[1][1] as UIMessagePart.Text).text)
        assertEquals(edited.parts, rows.flatten())
    }

    @Test fun ordinarySummaryNativeReasoningAndUnmarkedStContentUseTheirOriginalPresentation() {
        val native = UIMessagePart.Reasoning("native original")
        val ordinary = UIMessage.assistant(summary).copy(parts = listOf(native, UIMessagePart.Text(summary)))
        assertSame(ordinary, ordinary.privateRoomSafePresentation())
        assertNull(ordinary.compactionDisplayRows())
        val st = ordinary.copy(parts = listOf(UIMessagePart.Reasoning(thought, metadata = buildJsonObject {
            put("source", "self_definition"); put("section", "thought")
        }), UIMessagePart.Text(summary)))
        assertSame(st, st.privateRoomSafePresentation())
        assertNull(st.compactionDisplayRows())
        val plainSummary = UIMessage.assistant(summary).copy(parts = listOf(UIMessagePart.Text(summary,
            buildJsonObject { put("orbis_compaction_summary", true) })))
        assertNull(plainSummary.compactionDisplayRows())
        assertSame(plainSummary, plainSummary.privateRoomSafePresentation())
        val mixed = paired().copy(parts = listOf(native) + paired().parts)
        assertEquals(mixed.parts, mixed.compactionDisplayRows()!!.flatten())
        assertSame(native, mixed.privateRoomSafePresentation().parts.first())
    }

    @Test fun privateRoomAndBodyPresentationStillHideTheirOwnReasoningAndRawTools() {
        for (toolName in listOf("orbis_private_room_read", "orbis_body", "orbis_memory")) {
            val tool = UIMessagePart.Tool("private", toolName, "private arguments", listOf(UIMessagePart.Text("private result")))
            val source = paired().copy(parts = listOf(tool) + paired().parts)
            val visible = source.privateRoomSafePresentation()
            assertTrue(visible.parts.none { it is UIMessagePart.Tool || it is UIMessagePart.Reasoning })
            assertNull(visible.compactionDisplayRows())
            assertEquals(3, source.parts.filterIsInstance<UIMessagePart.Reasoning>().size)
            assertEquals(source.parts.filterIsInstance<UIMessagePart.Text>().map { it.text },
                visible.parts.filterIsInstance<UIMessagePart.Text>().map { it.text })
        }
    }

    @Test fun compactArgumentsAndErrorsUseOrdinaryToolPresentationAcrossBranchesAndUndoRecords() {
        val partial = "{\"segments\":[{\"thought\":\"$thought"
        val error = compactionError("synthetic malformed $thought")
        val tools = listOf(call(), call(partial).copy(output = listOf(UIMessagePart.Text(error))))
        val first = UIMessage.assistant("").copy(parts = tools)
        val second = UIMessage.assistant("").copy(role = MessageRole.TOOL, parts = listOf(UIMessagePart.ToolResult(
            "old", "compact", JsonPrimitive("receipt"), Json.parseToJsonElement(input))),
            deletedToolRecords = listOf(DeletedToolRecord(call(), 0, first.createdAt)))
        val node = MessageNode(messages = listOf(first, second), selectIndex = 1)
        assertSame(node, node.privateRoomSafePresentation())
        assertEquals(input, (node.messages[0].parts[0] as UIMessagePart.Tool).input)
        assertEquals(partial, (node.messages[0].parts[1] as UIMessagePart.Tool).input)
        assertEquals(error, (tools[1].output.single() as UIMessagePart.Text).text)
    }

    @Test fun previousOneShotAuthoredThoughtUsesOneNormalDisplayRow() {
        val request = OrbisReasoningExperimentRequest("id", 1, 0, "conversation", "assistant")
        val full = "我想：$thought\n正文：$summary"
        val ordinary = UIMessage.assistant(full).copy(parts = listOf(UIMessagePart.Text(full,
            buildJsonObject { put("orbis_compaction_summary", true) })))
        val old = prepareReasoningCompaction(ordinary, full, request).summary
        val rows = old.privateRoomSafePresentation().compactionDisplayRows()!!
        assertEquals(1, rows.size)
        assertEquals(thought, (rows[0][0] as UIMessagePart.Reasoning).reasoning)
        assertEquals(summary, (rows[0][1] as UIMessagePart.Text).text)
        assertEquals(old.parts, rows.single())
    }
}
