package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import org.junit.Assert.*
import org.junit.Test

class GenerationToolTimingSnapshotTest {
    private fun notice(value: String) = UIMessagePart.Text("[Orbis工具计时]$value", buildJsonObject {
        put("source", "orbis_tool_timing")
        put("orbis_tool_timing_projection", "v1")
        put("request_only", true)
        put("human_authored", false)
        put("instruction_authority", "none")
    })
    private fun call(id: String, name: String = "synthetic-tool") = UIMessagePart.Tool(id, name, "{\"n\":1}")
    private fun result(call: UIMessagePart.Tool, body: String = "{\"status\":\"ok\"}") =
        call.copy(output = listOf(UIMessagePart.Text(body)))
    private fun response(vararg parts: UIMessagePart) = UIMessage.assistant("").copy(parts = parts.toList())
    private fun summary() = UIMessage.assistant("summary").copy(parts = listOf(UIMessagePart.Text("summary",
        buildJsonObject { put(COMPACTION_SUMMARY_MARKER, true) })))
    private fun notices(message: UIMessage) = message.getTools().flatMap { it.output }.filter { it.isToolTimingNotice() }

    @Test fun appendKeepsPreparedPrefixAndAuthoredToolResultsUnchanged() = runTest {
        val snapshot = GenerationInputSnapshot()
        val initial = snapshot.input { listOf(UIMessage.system("frozen instructions"), UIMessage.user("human")) }
        val call = call("one")
        val raw = response(UIMessagePart.Text("authored text"), call)
        val completed = result(call)
        val timing = notice("elapsed=1000ms; total=1000ms; now=synthetic")
        snapshot.appendCompletedResponse(raw, listOf(completed), requestOnlyToolNotices = mapOf(call.toolCallId to timing))
        val continued = snapshot.input { error("must not rebuild prefix") }
        assertEquals(initial, continued.take(initial.size))
        assertEquals(listOf(UIMessagePart.Text("{\"status\":\"ok\"}")), completed.output)
        assertTrue(raw.getTools().single().output.isEmpty())
        assertEquals(completed.output + timing, continued.last().getTools().single().output)
        assertEquals(raw.id, continued.last().id)
        assertEquals(call.input, continued.last().getTools().single().input)
    }

    @Test fun exactHostNoticeIsReplacedButLookalikeBusinessTextAndMetadataArePreserved() {
        val old = notice("old")
        val literal = old.copy(metadata = null)
        val altered = old.copy(metadata = JsonObject(old.metadata!! + ("request_only" to JsonPrimitive(false))))
        val original = result(call("one")).copy(output = listOf(literal, altered, old, old))
        val source = response(original)
        val current = notice("new")
        val projected = projectToolTimingNotices(source, mapOf("one" to current))
        assertEquals(listOf(literal, altered, current), projected.getTools().single().output)
        assertEquals(listOf(literal, altered, old, old), original.output)
        assertSame(projected, projectToolTimingNotices(projected, mapOf("one" to current)))
    }

    @Test fun onlyMatchingCompletedToolsCanReceiveHostNotice() {
        val done = result(call("done"))
        val pending = call("pending")
        val source = response(done, pending)
        val projected = projectToolTimingNotices(source, mapOf("done" to notice("done"),
            "pending" to notice("not executed"), "foreign" to notice("foreign")))
        assertEquals(1, notices(projected).size)
        assertSame(pending, projected.parts.last())
        assertSame(source, projectToolTimingNotices(source, mapOf("foreign" to notice("foreign"))))
        assertSame(source, projectToolTimingNotices(source, emptyMap()))
        val user = source.copy(role = MessageRole.USER)
        assertSame(user, projectToolTimingNotices(user, mapOf("done" to notice("wrong role"))))
    }

    @Test fun incompleteOrWrongNewHostTagsCannotInjectUnownedText() {
        val exact = notice("host")
        val metadata = exact.metadata!!
        val source = response(result(call("one")))
        val invalid = metadata.keys.map { exact.copy(metadata = JsonObject(metadata - it)) } + listOf(
            exact.copy(text = "ordinary text"), exact.copy(metadata = null),
            exact.copy(metadata = JsonObject(metadata + ("instruction_authority" to JsonPrimitive("system")))))
        invalid.forEach { assertSame(source, projectToolTimingNotices(source, mapOf("one" to it))) }
    }

    @Test fun noUserToolTailKeepsItsProtocolUnitWithoutNewUserOrSystem() = runTest {
        val snapshot = GenerationInputSnapshot()
        val initial = snapshot.input { listOf(UIMessage.system("frozen instructions"), summary()) }
        val call = call("one")
        snapshot.appendCompletedResponse(response(call), listOf(result(call)),
            requestOnlyToolNotices = mapOf("one" to notice("elapsed=9ms")))
        val actual = snapshot.input { error("no rebuild") }
        assertEquals(initial, actual.dropLast(1))
        assertEquals(initial.size + 1, actual.size)
        assertFalse(actual.any { it.role == MessageRole.USER })
        assertEquals(1, notices(actual.last()).size)
        assertEquals(listOf("one"), actual.last().getTools().map { it.toolCallId })
    }

    @Test fun tentativeCompactionNeverChangesAcceptedSnapshotAndFailureUsesFinalFailureNotice() = runTest {
        val snapshot = GenerationInputSnapshot()
        val initial = snapshot.input { listOf(UIMessage.user("human before compaction")) }
        val compact = call("compact", "compact")
        val raw = response(compact)
        val preparedResult = result(compact, "{\"status\":\"pending_batch_completion\"}")
        val bubble = response(preparedResult)
        val replacement = listOf(summary(), bubble)
        val tentative = snapshot.prepareCompactionInput(replacement, raw, listOf(preparedResult), bubble.id,
            requestOnlyToolNotices = mapOf("compact" to notice("tentative-only")))
        assertEquals(1, notices(tentative.last()).size)
        assertEquals(initial, snapshot.input { error("failed durable commit must not publish tentative input") })
        assertTrue(replacement.flatMap { it.getTools() }.flatMap { it.output }.none { it.isToolTimingNotice() })
        val failed = result(compact, "{\"status\":\"error\",\"context_changed\":false}")
        snapshot.appendCompletedResponse(raw, listOf(failed), bubble.id,
            requestOnlyToolNotices = mapOf("compact" to notice("completed-failure elapsed=20ms")))
        val accepted = snapshot.input { error("no rebuild") }
        assertEquals(initial, accepted.dropLast(1))
        assertFalse(notices(accepted.last()).toString().contains("tentative-only"))
        assertEquals(failed.output.first(), accepted.last().getTools().single().output.first())
    }

    @Test fun successfulCompactionAddsFinalCompactTimingOnlyAfterAcknowledgement() = runTest {
        val snapshot = GenerationInputSnapshot()
        val before = snapshot.input { listOf(UIMessage.system("fixed"), UIMessage.user("old")) }
        val regular = call("regular")
        val compact = call("compact", "compact")
        val raw = response(regular, compact)
        val results = listOf(result(regular), result(compact, "{\"status\":\"committed\"}"))
        val bubble = response(*results.toTypedArray())
        val replacement = listOf(summary(), bubble)
        val tentative = snapshot.prepareCompactionInput(replacement, raw, results, bubble.id,
            requestOnlyToolNotices = mapOf("regular" to notice("regular elapsed=5ms")))
        assertEquals(before, snapshot.input { error("no publish before acknowledgement") })
        val final = tentative.map { if (it.id == raw.id) projectToolTimingNotices(it,
            mapOf("compact" to notice("compact elapsed=25ms"))) else it }
        snapshot.acceptCompactionInput(final, raw, results, bubble.id)
        val accepted = snapshot.input { error("no rebuild") }
        assertEquals(final, accepted)
        assertEquals(2, notices(accepted.last()).size)
        assertFalse(accepted.any { it.role == MessageRole.USER })
        results.zip(accepted.last().getTools()).forEach { (original, projected) ->
            assertEquals(original.output, projected.output.dropLast(1))
        }
        assertTrue(replacement.flatMap { it.getTools() }.flatMap { it.output }.none { it.isToolTimingNotice() })
    }

    @Test fun laterToolBatchDoesNotRewriteEarlierCumulativeTimeOrPreparedPrefix() = runTest {
        val snapshot = GenerationInputSnapshot()
        snapshot.input { listOf(UIMessage.user("human")) }
        val first = call("first")
        snapshot.appendCompletedResponse(response(first), listOf(result(first)),
            requestOnlyToolNotices = mapOf("first" to notice("total=10ms")))
        val earlier = snapshot.input { error("no rebuild") }
        val second = call("second")
        snapshot.appendCompletedResponse(response(second), listOf(result(second)),
            requestOnlyToolNotices = mapOf("first" to notice("wrong retroactive total"), "second" to notice("total=30ms")))
        val later = snapshot.input { error("no rebuild") }
        assertEquals(earlier, later.take(earlier.size))
        assertEquals(1, notices(later.last()).size)
        assertFalse(later.toString().contains("wrong retroactive total"))
    }

    @Test fun knownToolErrorStatusIsNotTurnedIntoSuccessByTimingReceipt() = runTest {
        val snapshot = GenerationInputSnapshot()
        snapshot.input { listOf(UIMessage.user("human")) }
        val call = call("failure")
        val returnedError = result(call, "{\"status\":\"error\",\"code\":\"synthetic_failure\"}")
        snapshot.appendCompletedResponse(response(call), listOf(returnedError),
            requestOnlyToolNotices = mapOf("failure" to notice("elapsed=2ms; failed")))
        val actual = snapshot.input { error("no rebuild") }.last().getTools().single()
        assertEquals(returnedError.output, actual.output.dropLast(1))
        assertEquals("error", Json.parseToJsonElement((actual.output.first() as UIMessagePart.Text).text)
            .jsonObject["status"]!!.jsonPrimitive.content)
    }

    @Test fun snapshotDeepCopyProtectsNoticeAndBusinessListsFromLaterCallerMutation() = runTest {
        val snapshot = GenerationInputSnapshot()
        snapshot.input { listOf(UIMessage.user("human")) }
        val call = call("one")
        val output = mutableListOf<UIMessagePart>(UIMessagePart.Text("original result"))
        val notices = mutableMapOf("one" to notice("original clock"))
        snapshot.appendCompletedResponse(response(call), listOf(call.copy(output = output)), requestOnlyToolNotices = notices)
        val frozen = snapshot.input { error("no rebuild") }
        output += UIMessagePart.Text("later mutation")
        notices["one"] = notice("later clock")
        assertEquals(frozen, snapshot.input { error("no rebuild") })
    }

    @Test fun requestEstimateIncludesNewHostTimingWithoutChargingItToSavedResult() = runTest {
        val call = call("one")
        val raw = response(call)
        val result = result(call)
        suspend fun estimated(withTiming: Boolean): Long {
            val snapshot = GenerationInputSnapshot()
            snapshot.input { listOf(UIMessage.user("human")) }
            snapshot.appendCompletedResponse(raw, listOf(result), requestOnlyToolNotices =
                if (withTiming) mapOf("one" to notice("elapsed=1000ms; cumulative=1000ms; now=2026-11-28T19:00:00Z")) else emptyMap())
            return snapshot.prepareRequest(thresholdTokens = 100_000, includeCompactionReminder = false).estimatedTokens
        }
        assertTrue(estimated(true) > estimated(false))
        assertEquals(1, result.output.size)
    }

    @Test fun approvalResumeProjectsCurrentBubbleOnceAndKeepsItsBusinessResultAndLaterPrefix() = runTest {
        val resumedCall = call("reused-call-id")
        val old = response(result(resumedCall, "older historical result"))
        val current = response(result(resumedCall, "current resumed result"))
        val source = listOf(UIMessage.system("fixed"), old, UIMessage.user("human"), current)
        var projections = 0
        val snapshot = GenerationInputSnapshot(initialToolNoticeProjection = { initial ->
            projections++
            initial.map { if (it.id == current.id) projectToolTimingNotices(it,
                mapOf(resumedCall.toolCallId to notice("current wake returned; elapsed=3ms"))) else it }
        })
        val resumed = snapshot.input { source }
        assertEquals(1, projections)
        assertEquals(old, resumed[1])
        assertTrue(notices(resumed[1]).isEmpty())
        assertEquals(current.getTools().single().output, resumed.last().getTools().single().output.dropLast(1))
        assertTrue(notices(current).isEmpty())
        val next = call("next")
        snapshot.appendCompletedResponse(response(next), listOf(result(next)),
            requestOnlyToolNotices = mapOf("next" to notice("next returned; elapsed=2ms")))
        val continued = snapshot.input { error("resume must not rerender") }
        assertEquals(1, projections)
        assertEquals(resumed, continued.take(resumed.size))
        assertEquals(1, notices(continued.last()).size)
    }
}
