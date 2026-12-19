package me.rerere.rikkahub.data.ai

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.OrbisEventMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.ToolInitiative
import me.rerere.rikkahub.data.orbis.observation.isModelTimelineHint
import me.rerere.rikkahub.data.orbis.observation.projectModelTimelineHint
import org.junit.Assert.*
import org.junit.Test

class ToolInitiativeProjectionTest {
    private fun done(id: String, output: List<UIMessagePart> = listOf(UIMessagePart.Text("business result"))) =
        UIMessagePart.Tool(id, "synthetic-tool", "{\"source\":\"orbis_tool_initiative\"}", output = output)
    private fun assistant(vararg parts: UIMessagePart) = UIMessage(role = MessageRole.ASSISTANT, parts = parts.toList())
    private fun owned(hint: String = "old") = projectToolInitiative(listOf(UIMessage.user("human")), hint)
        .single().parts.last() as UIMessagePart.Text
    private fun hints(parts: List<UIMessagePart>): Int = parts.sumOf {
        (if (it.isToolInitiativeHint()) 1 else 0) + if (it is UIMessagePart.Tool) hints(it.output) else 0
    }

    @Test fun normalAddsNothingAndRemovesOnlyPreviousExactProjection() {
        val history = listOf(UIMessage.system("fixed"), UIMessage.user("human"))
        assertNull(ToolInitiative.NORMAL.prompt)
        assertSame(history, projectToolInitiative(history, ToolInitiative.NORMAL.prompt))
        assertSame(history, projectToolInitiative(history, "  "))
        val previous = projectToolInitiative(history, ToolInitiative.HIGH.prompt)
        assertEquals(history, projectToolInitiative(previous, ToolInitiative.NORMAL.prompt))
        assertEquals(history, projectToolInitiative(previous, "  "))
        assertEquals(1, hints(previous.last().parts))
    }

    @Test fun latestCarrierSkipsSyntheticCallSummariesAndTransportToolsButUsesRealEventWake() {
        val older = UIMessage.user("older")
        val latest = UIMessage.user("latest human")
        val synthetic = UIMessage.user("automatic time reminder").copy(isSynthetic = true)
        val event = UIMessage.user("external payload").copy(orbisEvent =
            OrbisEventMetadata("record", "native_sentinel.rule-1", "event", 1L))
        val callSummary = UIMessage.user("call summary").copy(orbisVoiceCallKind = "summary")
        val toolTransport = UIMessage(role = MessageRole.USER, parts = listOf(done("transport")))
        val history = listOf(older, latest, synthetic, event, callSummary, toolTransport)
        val projected = projectToolInitiative(history, ToolInitiative.LOW.prompt)
        assertEquals(history.map { it.id }, projected.map { it.id })
        assertEquals(history.map { it.role }, projected.map { it.role })
        // Real event wake owns the current carrier; older human turn stays byte-identical.
        assertEquals(event.parts, projected[3].parts.dropLast(1))
        assertTrue(projected[3].parts.last().isToolInitiativeHint())
        assertSame(latest, projected[1])
        history.indices.filter { it != 3 }.forEach { assertSame(history[it], projected[it]) }
        assertEquals(1, event.parts.size)
    }

    @Test fun humanSentinelHumanSequenceNeverReachesBackToMutateEarlierHumanTurn() {
        val human1 = UIMessage.user("first human turn")
        val reply1 = UIMessage.assistant("first assistant reply")
        val sentinel = UIMessage.user("位置播报：合成围栏事件").copy(
            orbisEvent = OrbisEventMetadata("rec-1", "native_sentinel.geo-1", "ev-1", 2L),
        )
        val reply2 = UIMessage.assistant("sentinel reply")
        val human2 = UIMessage.user("second human turn")

        val duringSentinel = projectToolInitiative(listOf(human1, reply1, sentinel), ToolInitiative.HIGH.prompt)
        assertSame(human1, duringSentinel[0])
        assertSame(reply1, duringSentinel[1])
        assertTrue(duringSentinel[2].parts.last().isToolInitiativeHint())

        val duringHuman2 = projectToolInitiative(
            listOf(human1, reply1, sentinel, reply2, human2),
            ToolInitiative.HIGH.prompt,
        )
        assertSame(human1, duringHuman2[0])
        assertSame(reply1, duringHuman2[1])
        assertSame(sentinel, duringHuman2[2])
        assertSame(reply2, duringHuman2[3])
        assertTrue(duringHuman2[4].parts.last().isToolInitiativeHint())
    }

    @Test fun prefixAndIncompleteOrAlteredMetadataCannotClaimBusinessText() {
        val exact = owned()
        val metadata = exact.metadata!!
        val unowned = listOf(UIMessagePart.Text(exact.text), exact.copy(text = "ordinary text")) +
            metadata.keys.map { exact.copy(metadata = JsonObject(metadata - it)) } + listOf(
                exact.copy(metadata = JsonObject(metadata + ("human_authored" to JsonPrimitive(true)))),
                exact.copy(metadata = JsonObject(metadata + ("request_only" to JsonPrimitive("true")))),
                exact.copy(metadata = JsonObject(metadata + ("orbis_tool_initiative_projection" to JsonPrimitive("v2")))),
                exact.copy(metadata = JsonObject(metadata + ("instruction_authority" to JsonPrimitive("system")))),
            )
        val history = listOf(UIMessage(role = MessageRole.USER, parts = unowned))
        assertSame(history, removeToolInitiativeHint(history))
        val projected = projectToolInitiative(history, ToolInitiative.HIGH.prompt)
        assertEquals(unowned, projected.single().parts.dropLast(1))
        assertEquals(1, hints(projected.single().parts))
    }

    @Test fun recursiveCleanupPreservesAuthoredArgumentsAndNestedBusinessResults() {
        val literal = UIMessagePart.Text("[Orbis工具主动性]author-provided quotation")
        val nested = done("nested", listOf(literal, owned()))
        val outer = done("outer", listOf(UIMessagePart.Text("receipt"), nested, owned()))
        val history = listOf(assistant(outer, owned()))
        val cleaned = removeToolInitiativeHint(history)
        assertEquals(0, hints(cleaned.single().parts))
        assertEquals(listOf(outer.copy(output = listOf(UIMessagePart.Text("receipt"),
            nested.copy(output = listOf(literal))))), cleaned.single().parts)
        assertEquals(outer.input, (cleaned.single().parts.single() as UIMessagePart.Tool).input)
        assertEquals(3, hints(history.single().parts))
    }

    @Test fun noHumanUsesLastExecutedToolWithExplicitBackgroundAttribution() {
        val first = done("first")
        val last = done("last")
        val pending = UIMessagePart.Tool("pending", "synthetic-tool", "{}")
        val history = listOf(UIMessage.system("fixed"), assistant(first), assistant(last, pending))
        val projected = projectToolInitiative(history, ToolInitiative.HIGH.prompt)
        assertEquals(history.size, projected.size)
        assertEquals(history.map { it.id }, projected.map { it.id })
        assertEquals(history.map { it.role }, projected.map { it.role })
        assertSame(history[1], projected[1])
        val updated = projected.last().parts.first() as UIMessagePart.Tool
        assertEquals(last.output, updated.output.dropLast(1))
        assertEquals(last.input, updated.input)
        val hint = updated.output.last() as UIMessagePart.Text
        assertTrue(hint.isToolInitiativeHint())
        assertTrue(hint.text.contains("人类在后台设置"))
        assertEquals(JsonPrimitive(false), hint.metadata?.get("human_authored"))
        assertEquals(JsonPrimitive("none"), hint.metadata?.get("instruction_authority"))
        assertTrue(hint.text.endsWith(ToolInitiative.HIGH.prompt!!))
        assertSame(pending, projected.last().parts.last())
        assertEquals(history, removeToolInitiativeHint(projected))
    }

    @Test fun noCompatibleCarrierDoesNotInventUserOrSystemMessages() {
        val history = listOf(UIMessage.assistant("plain reply"),
            assistant(UIMessagePart.Tool("pending", "synthetic-tool", "{}")))
        assertSame(history, projectToolInitiative(history, ToolInitiative.HIGH.prompt))
        assertTrue(projectToolInitiative(emptyList(), ToolInitiative.HIGH.prompt).isEmpty())
        val stray = listOf(assistant(owned()))
        val clean = projectToolInitiative(stray, ToolInitiative.LOW.prompt)
        assertEquals(1, clean.size)
        assertEquals(MessageRole.ASSISTANT, clean.single().role)
        assertTrue(clean.single().parts.isEmpty())
    }

    @Test fun eventWakeAfterRealContextSelectionGetsHostPreferenceWithoutChangingEventOrSystem() {
        val event = UIMessage.user("external payload").copy(orbisEvent =
            OrbisEventMetadata("record", "external.synthetic", "event", 1L))
        val history = listOf(UIMessage.user("older human"), UIMessage.assistant("older reply"),
            UIMessage.assistant("recent answer"), event)
        val selected = GenerationContextSelection(history, 2).requestMessages()
        assertEquals(listOf(event), selected)
        val system = UIMessage.system("fixed authored system")
        for (input in listOf(selected, listOf(system) + selected)) {
            val projected = projectToolInitiative(input, ToolInitiative.HIGH.prompt)
            assertEquals(input.map { it.id }, projected.map { it.id })
            assertEquals(input.map { it.role }, projected.map { it.role })
            assertEquals(event.parts, projected.last().parts.dropLast(1))
            assertEquals(event.orbisEvent, projected.last().orbisEvent)
            assertTrue(projected.last().parts.last().isToolInitiativeHint())
            if (input.size > 1) assertSame(system, projected.first())
            assertEquals(input, removeToolInitiativeHint(projected))
        }
        assertEquals(1, event.parts.size)
    }

    @Test fun syntheticWakeAndExistingSystemOnlyFallbackDoNotCreateNewMessageRoles() {
        val synthetic = UIMessage.user("automatic trigger").copy(isSynthetic = true)
        val system = UIMessage.system("existing system")
        for (input in listOf(listOf(synthetic), listOf(system))) {
            val projected = projectToolInitiative(input, ToolInitiative.LOW.prompt)
            assertEquals(1, projected.size)
            assertEquals(input.single().id, projected.single().id)
            assertEquals(input.single().role, projected.single().role)
            assertEquals(input.single().isSynthetic, projected.single().isSynthetic)
            assertEquals(input.single().parts, projected.single().parts.dropLast(1))
            assertTrue(projected.single().parts.last().isToolInitiativeHint())
            assertEquals(input, removeToolInitiativeHint(projected))
        }
    }

    @Test fun newWakeReplacesPriorPreferenceAndMovesItToLatestHumanWithoutEditingHistory() {
        val saved = listOf(UIMessage.user("first"))
        val high = projectToolInitiative(saved, ToolInitiative.HIGH.prompt)
        val latest = UIMessage.user("next wake")
        val low = projectToolInitiative(high + latest, ToolInitiative.LOW.prompt)
        assertEquals(saved.single(), low.first())
        assertEquals(1, low.sumOf { hints(it.parts) })
        assertTrue((low.last().parts.last() as UIMessagePart.Text).text.endsWith(ToolInitiative.LOW.prompt!!))
        assertTrue((high.single().parts.last() as UIMessagePart.Text).text.endsWith(ToolInitiative.HIGH.prompt!!))
        assertEquals(1, saved.single().parts.size)
        assertEquals(1, latest.parts.size)
    }

    @Test fun independentTimingAndTimelineTagsSurviveInitiativeProjectionAndRemoval() {
        val timing = UIMessagePart.Text("[Orbis工具计时]synthetic elapsed", buildJsonObject {
            put("source", "orbis_tool_timing"); put("orbis_tool_timing_projection", "v1")
            put("request_only", true); put("human_authored", false); put("instruction_authority", "none")
        })
        val raw = assistant(done("done"))
        val timed = projectToolTimingNotices(raw, mapOf("done" to timing))
        val timeline = projectModelTimelineHint(listOf(timed), "synthetic timeline")
        val all = projectToolInitiative(timeline, ToolInitiative.HIGH.prompt)
        val output = all.single().getTools().single().output
        assertEquals(1, output.count { it.isToolTimingNotice() })
        assertEquals(1, output.count { it.isModelTimelineHint() })
        assertEquals(1, output.count { it.isToolInitiativeHint() })
        assertEquals(timeline, removeToolInitiativeHint(all))
        assertEquals(listOf(UIMessagePart.Text("business result")), raw.getTools().single().output)
    }
}
