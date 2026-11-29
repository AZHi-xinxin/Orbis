package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.model.ToolInitiative
import me.rerere.rikkahub.data.orbis.observation.ModelTimelineTurn
import me.rerere.rikkahub.data.orbis.observation.isModelTimelineHint
import org.junit.Assert.*
import org.junit.Test

class GenerationToolInitiativeSnapshotTest {
    private fun call(id: String) = UIMessagePart.Tool(id, "synthetic-tool", "{\"n\":1}")
    private fun done(call: UIMessagePart.Tool) = call.copy(output = listOf(UIMessagePart.Text("business receipt")))
    private fun response(vararg parts: UIMessagePart) = UIMessage.assistant("").copy(parts = parts.toList())
    private fun summary() = UIMessage.assistant("summary").copy(parts = listOf(UIMessagePart.Text("summary",
        buildJsonObject { put(COMPACTION_SUMMARY_MARKER, true) })))
    private fun timing(text: String) = UIMessagePart.Text("[Orbis工具计时]$text", buildJsonObject {
        put("source", "orbis_tool_timing"); put("orbis_tool_timing_projection", "v1")
        put("request_only", true); put("human_authored", false); put("instruction_authority", "none")
    })
    private fun parts(messages: List<UIMessage>): List<UIMessagePart> {
        fun flatten(parts: List<UIMessagePart>): List<UIMessagePart> = parts.flatMap {
            listOf(it) + if (it is UIMessagePart.Tool) flatten(it.output) else emptyList()
        }
        return messages.flatMap { flatten(it.parts) }
    }
    private fun hints(messages: List<UIMessage>) = parts(messages).filter { it.isToolInitiativeHint() }

    @Test fun defaultAndNormalPreserveExistingInputExactly() = runTest {
        val original = listOf(UIMessage.system("fixed"), UIMessage.user("human"), UIMessage.assistant("reply"))
        assertEquals(original, GenerationInputSnapshot().input { original })
        assertEquals(original, GenerationInputSnapshot(toolInitiative = ToolInitiative.NORMAL.prompt).input { original })
        val projected = GenerationInputSnapshot(toolInitiative = ToolInitiative.HIGH.prompt).input { original }
        assertEquals(original, GenerationInputSnapshot().input { projected })
        assertEquals(1, hints(projected).size)
    }

    @Test fun preferenceIsFrozenPerWakeAndToolContinuationKeepsPreparedPrefixByteForByte() = runTest {
        var preference = ToolInitiative.HIGH
        val source = listOf(UIMessage.system("fixed"), UIMessage.user("human"))
        val snapshot = GenerationInputSnapshot(toolInitiative = preference.prompt)
        val initial = snapshot.input { source }
        val firstWire = snapshot.prepareRequest(thresholdTokens = 100_000, includeCompactionReminder = false).messages
        preference = ToolInitiative.LOW
        val tool = call("one")
        val raw = response(tool)
        val result = done(tool)
        snapshot.appendCompletedResponse(raw, listOf(result))
        val continued = snapshot.input { error("must not rerender preference or original prefix") }
        assertEquals(firstWire, continued.take(firstWire.size))
        assertEquals(initial, continued.dropLast(1))
        assertEquals(1, hints(continued).size)
        assertTrue((hints(continued).single() as UIMessagePart.Text).text.endsWith(ToolInitiative.HIGH.prompt!!))
        val next = GenerationInputSnapshot(toolInitiative = preference.prompt).input { continued + UIMessage.user("next") }
        assertEquals(1, hints(next).size)
        assertTrue((hints(next).single() as UIMessagePart.Text).text.endsWith(ToolInitiative.LOW.prompt!!))
        assertEquals(result.output, continued.last().getTools().single().output)
        assertTrue(raw.getTools().single().output.isEmpty())
        assertTrue(hints(source).isEmpty())
    }

    @Test fun compactionWithoutHumanRehomesPreferenceToToolOnlyAfterAcceptedCommit() = runTest {
        val snapshot = GenerationInputSnapshot(toolInitiative = ToolInitiative.HIGH.prompt)
        val initial = snapshot.input { listOf(UIMessage.system("fixed"), UIMessage.user("old human")) }
        val tool = call("compact")
        val raw = response(tool)
        val result = done(tool)
        val bubble = response(result)
        val replacement = listOf(summary(), bubble)
        val tentative = snapshot.prepareCompactionInput(replacement, raw, listOf(result), bubble.id)
        assertFalse(tentative.any { it.role == MessageRole.USER })
        assertEquals(1, hints(tentative).size)
        assertEquals(result.output, tentative.last().getTools().single().output.dropLast(1))
        assertEquals(initial, snapshot.input { error("failed commit must leave old snapshot intact") })
        assertTrue(hints(replacement).isEmpty())
        snapshot.acceptCompactionInput(tentative, raw, listOf(result), bubble.id)
        assertEquals(tentative, snapshot.input { error("no rebuild after successful acceptance") })
        assertEquals(listOf(UIMessagePart.Text("business receipt")), result.output)
    }

    @Test fun rebaseWithRetainedHumanDeduplicatesItsOldRequestOnlyPreference() = runTest {
        val human = UIMessage.user("retained human")
        val snapshot = GenerationInputSnapshot(toolInitiative = ToolInitiative.LOW.prompt)
        val before = snapshot.input { listOf(UIMessage.assistant("old answer"), human) }
        val tool = call("compact")
        val raw = response(tool)
        val result = done(tool)
        val bubble = response(result)
        val replacement = listOf(summary(), human, bubble)
        val tentative = snapshot.prepareCompactionInput(replacement, raw, listOf(result), bubble.id)
        assertEquals(1, hints(tentative).size)
        assertEquals(before.last().parts, tentative.single { it.id == human.id }.parts)
        assertEquals(result.output, tentative.last().getTools().single().output)
        assertTrue(hints(replacement).isEmpty())
        assertEquals(before, snapshot.input { error("prepare must stay pure") })
    }

    @Test fun noHumanApprovalResumeUsesReceiptAndProjectsOnlyOnceWithTiming() = runTest {
        val tool = call("resumed")
        val saved = response(done(tool))
        var projections = 0
        val snapshot = GenerationInputSnapshot(toolInitiative = ToolInitiative.HIGH.prompt,
            initialToolNoticeProjection = { initial ->
                projections++
                initial.map { projectToolTimingNotices(it, mapOf("resumed" to timing("resume elapsed"))) }
            })
        val initial = snapshot.input { listOf(UIMessage.system("fixed"), saved) }
        assertEquals(1, projections)
        assertEquals(1, hints(initial).size)
        assertEquals(1, parts(initial).count { it.isToolTimingNotice() })
        val next = call("next")
        snapshot.appendCompletedResponse(response(next), listOf(done(next)))
        val continued = snapshot.input { error("no replay") }
        assertEquals(1, projections)
        assertEquals(initial, continued.take(initial.size))
        assertEquals(1, hints(continued).size)
        assertEquals(listOf(UIMessagePart.Text("business receipt")), saved.getTools().single().output)
    }

    @Test fun initiativeTimingAndTimelineCoexistBeforeAndAfterNoHumanRebase() = runTest {
        val receipt = ConfiguredModelReceipt("owner", "window", "provider", "model", "OpenAI")
        val timeline = ModelTimelineTurn("owner", "window", receipt, true, { true }, { true })
        val snapshot = GenerationInputSnapshot(modelTimeline = timeline, toolInitiative = ToolInitiative.HIGH.prompt)
        val initial = snapshot.input { listOf(UIMessage.assistant("history").copy(configuredModelReceipt = receipt),
            UIMessage.user("human")) }
        assertEquals(1, hints(initial).size)
        assertEquals(1, parts(initial).count { it.isModelTimelineHint() })
        val tool = call("compact")
        val raw = response(tool)
        val result = done(tool)
        val bubble = response(result)
        val replacement = listOf(summary(), bubble)
        val rebased = snapshot.prepareCompactionInput(replacement, raw, listOf(result), bubble.id,
            requestOnlyToolNotices = mapOf("compact" to timing("committed elapsed")))
        assertEquals(1, hints(rebased).size)
        assertEquals(1, parts(rebased).count { it.isModelTimelineHint() })
        assertEquals(1, parts(rebased).count { it.isToolTimingNotice() })
        assertFalse(rebased.any { it.role == MessageRole.USER })
        assertEquals(result.output.first(), rebased.last().getTools().single().output.first())
        assertEquals(initial, snapshot.input { error("no publish before acknowledgement") })
        assertTrue(hints(replacement).isEmpty())
    }

    @Test fun callerMutationCannotChangeFrozenPreferenceAndEstimateIncludesItsRequestCost() = runTest {
        val mutableParts = mutableListOf<UIMessagePart>(UIMessagePart.Text("human"))
        val source = listOf(UIMessage(role = MessageRole.USER, parts = mutableParts))
        val enabled = GenerationInputSnapshot(toolInitiative = ToolInitiative.HIGH.prompt)
        val frozen = enabled.input { source }
        mutableParts += UIMessagePart.Text("later mutation")
        assertEquals(frozen, enabled.input { error("no rebuild") })
        val normal = GenerationInputSnapshot()
        normal.input { listOf(source.single().copy(parts = listOf(UIMessagePart.Text("human")))) }
        val normalEstimate = normal.prepareRequest(thresholdTokens = 100_000, includeCompactionReminder = false).estimatedTokens
        val highEstimate = enabled.prepareRequest(thresholdTokens = 100_000, includeCompactionReminder = false).estimatedTokens
        assertTrue(highEstimate > normalEstimate)
    }
}
