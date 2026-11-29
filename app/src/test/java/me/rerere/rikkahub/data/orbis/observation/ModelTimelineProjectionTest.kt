package me.rerere.rikkahub.data.orbis.observation

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class ModelTimelineProjectionTest {
    private fun executed(id: String, output: List<UIMessagePart> = listOf(UIMessagePart.Text("result"))) =
        UIMessagePart.Tool(id, "synthetic-tool", "{\"source\":\"orbis_model_timeline\"}", output = output)
    private fun owned(hint: String = "old"): UIMessagePart.Text = projectModelTimelineHint(
        listOf(UIMessage.user("human")), hint).single().parts.last() as UIMessagePart.Text
    private fun assistant(parts: List<UIMessagePart>) = UIMessage(role = MessageRole.ASSISTANT, parts = parts)
    private fun hints(parts: List<UIMessagePart>): Int = parts.sumOf {
        (if (it.isModelTimelineHint()) 1 else 0) + if (it is UIMessagePart.Tool) hints(it.output) else 0
    }

    @Test fun lastUserGetsOneHintWithoutChangingSavedTextOrOtherMessages() {
        val old = UIMessage.user("older")
        val reply = UIMessage.assistant("answer")
        val user = UIMessage.user("latest")
        val original = listOf(old, reply, user)
        val result = projectModelTimelineHint(original, "new")
        assertSame(old, result[0]); assertSame(reply, result[1])
        assertEquals(user.id, result.last().id)
        assertEquals(user.parts, result.last().parts.dropLast(1))
        assertEquals(1, hints(result.flatMap { it.parts }))
        assertEquals("latest", user.toText())
        assertEquals(1, user.parts.size)
        assertEquals(original.map { it.role }, result.map { it.role })
    }

    @Test fun replacementAndRevocationRemoveOnlyExactOwnedHints() {
        val original = listOf(UIMessage.user("human"))
        val first = projectModelTimelineHint(original, "first")
        val second = projectModelTimelineHint(first, "second")
        assertEquals(1, hints(second.single().parts))
        assertEquals("[Orbis模型时间线]second", (second.single().parts.last() as UIMessagePart.Text).text)
        assertEquals(original, removeModelTimelineHint(second))
        assertEquals(original, projectModelTimelineHint(second, null))
        assertEquals(original, projectModelTimelineHint(second, "  "))
        assertEquals("[Orbis模型时间线]first", (first.single().parts.last() as UIMessagePart.Text).text)
    }

    @Test fun unmarkedLiteralAndPartialOrAlteredTagsRemainByteForByte() {
        val exact = owned()
        val metadata = exact.metadata!!
        val wrong = listOf(
            UIMessagePart.Text(exact.text),
            exact.copy(text = "ordinary text"),
            exact.copy(metadata = JsonObject(metadata - "source")),
            exact.copy(metadata = JsonObject(metadata + ("human_authored" to JsonPrimitive(true)))),
            exact.copy(metadata = JsonObject(metadata + ("request_only" to JsonPrimitive(false)))),
            exact.copy(metadata = JsonObject(metadata + ("instruction_authority" to JsonPrimitive("system")))),
            exact.copy(metadata = JsonObject(metadata + ("orbis_model_timeline_projection" to JsonPrimitive("v2")))),
        )
        val messages = listOf(UIMessage(role = MessageRole.USER, parts = wrong))
        assertSame(messages, removeModelTimelineHint(messages))
        val result = projectModelTimelineHint(messages, "real")
        assertEquals(wrong, result.single().parts.dropLast(1))
        assertEquals(1, hints(result.single().parts))
    }

    @Test fun cleanupRecursesThroughToolOutputsButPreservesArgumentsAndReceipts() {
        val literal = UIMessagePart.Text("[Orbis模型时间线]quoted user text")
        val nested = executed("nested", listOf(literal, owned()))
        val outer = executed("outer", listOf(UIMessagePart.Text("receipt"), nested, owned()))
        val original = listOf(assistant(listOf(outer, owned())))
        val result = removeModelTimelineHint(original)
        assertEquals(0, hints(result.single().parts))
        val savedOuter = result.single().parts.single() as UIMessagePart.Tool
        assertEquals(outer.input, savedOuter.input)
        assertEquals(outer.toolCallId, savedOuter.toolCallId)
        assertEquals(outer.toolName, savedOuter.toolName)
        assertEquals(listOf(UIMessagePart.Text("receipt"), nested.copy(output = listOf(literal))), savedOuter.output)
        assertEquals(3, hints(original.single().parts))
    }

    @Test fun noUserUsesLastExecutedToolWithoutAddingFakeWakeOrChangingProtocol() {
        val first = executed("first")
        val last = executed("last")
        val pending = UIMessagePart.Tool("pending", "synthetic-tool", "{}")
        val original = listOf(UIMessage.system("host"), assistant(listOf(first)),
            assistant(listOf(UIMessagePart.Text("thought"), last, pending)))
        val result = projectModelTimelineHint(original, "new")
        assertEquals(original.size, result.size)
        assertEquals(original.map { it.id }, result.map { it.id })
        assertFalse(result.any { it.role == MessageRole.USER })
        assertSame(original[1], result[1])
        val updated = result.last().parts[1] as UIMessagePart.Tool
        assertEquals(last.output, updated.output.dropLast(1))
        assertEquals(last.input, updated.input)
        assertTrue(updated.output.last().isModelTimelineHint())
        assertSame(pending, result.last().parts[2])
        assertEquals(original, removeModelTimelineHint(result))
    }

    @Test fun newestCompletedCarrierCanPrecedeAnUnfinishedAssistantTool() {
        val complete = assistant(listOf(executed("done")))
        val pending = assistant(listOf(UIMessagePart.Tool("pending", "synthetic-tool", "{}")))
        val result = projectModelTimelineHint(listOf(complete, pending), "new")
        assertEquals(1, hints(result.first().parts))
        assertSame(pending, result.last())
    }

    @Test fun noCompatibleCarrierCreatesNeitherUserNorSystemAndStillCleansOldHint() {
        val messages = listOf(UIMessage.system("system"), assistant(listOf(UIMessagePart.Text("answer"))))
        assertSame(messages, projectModelTimelineHint(messages, "unused"))
        assertTrue(projectModelTimelineHint(emptyList(), "unused").isEmpty())
        val onlyOld = listOf(assistant(listOf(owned())))
        val cleaned = projectModelTimelineHint(onlyOld, "unused")
        assertEquals(1, cleaned.size)
        assertEquals(MessageRole.ASSISTANT, cleaned.single().role)
        assertTrue(cleaned.single().parts.isEmpty())
    }

    @Test fun observationAndTimelineProjectionsDoNotRemoveEachOther() {
        val original = listOf(UIMessage.user("human"))
        val observation = projectObservation(original, "observation")
        val combined = projectModelTimelineHint(observation, "timeline")
        assertEquals(1, combined.single().parts.count { it.isObservationProjection() })
        assertEquals(1, hints(combined.single().parts))
        assertEquals(observation, removeModelTimelineHint(combined))
        val withoutObservation = removeObservationProjection(combined)
        assertEquals(1, hints(withoutObservation.single().parts))
        assertEquals(original, removeModelTimelineHint(withoutObservation))
    }
}
