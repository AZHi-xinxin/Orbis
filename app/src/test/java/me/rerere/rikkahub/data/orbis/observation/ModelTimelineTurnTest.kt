package me.rerere.rikkahub.data.orbis.observation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class ModelTimelineTurnTest {
    private val receipt = ConfiguredModelReceipt("owner", "window", "provider-a", "model-a", "OpenAI compatible")
    private var allowed = true
    private var aware = true
    private fun turn(initiallyAware: Boolean = true, supported: Boolean = true) = ModelTimelineTurn(
        "owner", "window", receipt, initiallyAware, { allowed }, { aware }, supported)
    private fun reply(model: String = "model-a", text: String = "private-synthetic-reply") = UIMessage(
        role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)),
        configuredModelReceipt = receipt.copy(modelId = model))
    private fun messages() = listOf(reply(), UIMessage.user("private-synthetic-input"))
    private fun hintParts(messages: List<UIMessage>) = messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>()
        .filter { it.metadata?.get("source")?.jsonPrimitive?.contentOrNull == "orbis_model_timeline" }
    private suspend fun query(turn: ModelTimelineTurn, args: JsonElement = buildJsonObject {}) =
        Json.parseToJsonElement((turn.tool().execute(args).single() as UIMessagePart.Text).text).jsonObject
    private fun JsonObject.status() = getValue("status").jsonPrimitive.content

    @Test fun prepareIsPureAndDoesNotExposeTentativeContextToTool() = runTest {
        val turn = turn()
        val input = messages()
        val prepared = turn.prepare(input)
        assertEquals(1, hintParts(prepared).size)
        assertEquals(input, removeModelTimelineHint(prepared))
        assertEquals("not_ready", query(turn).status())
        assertEquals(prepared, turn.project(prepared))
        assertEquals("not_ready", query(turn).status())
        turn.observe(prepared)
        val result = query(turn)
        assertEquals("ok", result.status())
        assertEquals(1, result["scope"]!!.jsonObject["assistant_message_count"]!!.jsonPrimitive.int)
        assertFalse(result.toString().contains("private-synthetic"))
    }

    @Test fun childInitiallyOffDoesNotPreventToolsOrAddHintWhenTurnedOn() = runTest {
        val turn = turn(initiallyAware = false)
        aware = false
        val input = messages()
        val oldHint = projectModelTimelineHint(input, "old-host-hint")
        val prepared = turn.prepare(oldHint)
        assertEquals(input, prepared)
        turn.observe(prepared)
        assertEquals("ok", query(turn).status())
        aware = true
        assertEquals(input, turn.project(prepared))
        assertTrue(hintParts(turn.prepare(input)).isEmpty())
    }

    @Test fun parentRevocationLatchesAcrossReenableRetryAndNewObservation() = runTest {
        val turn = turn()
        val prepared = turn.prepare(messages())
        turn.observe(prepared)
        allowed = false
        assertTrue(hintParts(turn.project(prepared)).isEmpty())
        assertEquals("observation_disabled", query(turn).status())
        allowed = true
        turn.observe(messages())
        assertTrue(hintParts(turn.project(prepared)).isEmpty())
        assertEquals("observation_disabled", query(turn).status())
    }

    @Test fun childRevocationRemovesOnlyHintAndDoesNotReappearOnRebaseOrRetry() = runTest {
        val turn = turn()
        val input = projectObservation(messages(), "{\"窗口\":\"synthetic\"}")
        val prepared = turn.prepare(input)
        turn.observe(prepared)
        aware = false
        assertEquals(input, turn.project(prepared))
        assertEquals("ok", query(turn).status())
        aware = true
        assertEquals(input, turn.project(prepared))
        assertEquals(input, turn.project(turn.prepare(input)))
        assertEquals("ok", query(turn).status())
    }

    @Test fun projectNeverAddsAnAbsentHintEvenWhenBothGatesAreOn() = runTest {
        val input = messages()
        assertSame(input, turn().project(input))
    }

    @Test fun rebaseDoesNotReplaceObservedSnapshotUntilFinalRequestIsObserved() = runTest {
        val turn = turn()
        turn.observe(messages())
        val rebased = turn.prepare(listOf(reply("model-b"), reply("model-a"), UIMessage.user("next")))
        assertEquals(1, query(turn)["total_segments"]!!.jsonPrimitive.int)
        turn.observe(rebased)
        val latest = query(turn)
        assertEquals(2, latest["total_segments"]!!.jsonPrimitive.int)
        assertEquals("model-b", latest["segments"]!!.jsonArray.first().jsonObject["model"]!!.jsonObject["model_id"]!!.jsonPrimitive.content)
    }

    @Test fun toolPagesOnlyObservedRangesAndRejectsScopeOrInvalidPaginationArguments() = runTest {
        val turn = turn()
        turn.observe(listOf(reply(), reply("model-b"), reply(), UIMessage.user("next")))
        val second = query(turn, buildJsonObject { put("offset", 1); put("limit", 1) })
        assertEquals("ok", second.status())
        assertEquals(3, second["total_segments"]!!.jsonPrimitive.int)
        assertEquals(1, second["segments"]!!.jsonArray.size)
        assertEquals(2, second["next_offset"]!!.jsonPrimitive.int)
        assertTrue(second["has_more"]!!.jsonPrimitive.boolean)
        val invalid = listOf("[]", "{\"offset\":-1}", "{\"limit\":0}", "{\"limit\":101}",
            "{\"offset\":1.5}", "{\"limit\":\"2\"}", "{\"offset\":null}", "{\"window\":\"other\"}")
        invalid.forEach { assertEquals(it, "invalid_arguments", query(turn, Json.parseToJsonElement(it)).status()) }
    }

    @Test fun customRequestOverrideReportsUnknownScopeWithoutInventingIntervals() = runTest {
        val turn = turn(supported = false)
        val input = messages()
        val prepared = turn.prepare(input)
        assertEquals(1, hintParts(prepared).size)
        assertTrue(hintParts(prepared).single().text.contains("自定义请求体覆盖了模型或消息，当前范围无法确认"))
        assertFalse(hintParts(prepared).single().text.contains("model-a"))
        turn.observe(prepared)
        assertEquals("custom_request_override", query(turn).status())
        aware = false
        assertEquals(input, turn.project(prepared))
        assertEquals("custom_request_override", query(turn).status())
        val noHint = turn(initiallyAware = false, supported = false)
        assertEquals(input, noHint.prepare(input))
        assertEquals("custom_request_override", query(noHint).status())
    }

    @Test fun gateFailuresFailClosedButOnlyParentFailureRevokesToolAccess() = runTest {
        val failedParent = ModelTimelineTurn("owner", "window", receipt, true,
            { error("settings unavailable") }, { true })
        val input = messages()
        failedParent.observe(input)
        assertEquals(input, failedParent.project(failedParent.prepare(input)))
        assertEquals("observation_disabled", query(failedParent).status())
        val failedChild = ModelTimelineTurn("owner", "window", receipt, true,
            { true }, { error("settings unavailable") })
        failedChild.observe(input)
        assertEquals(input, failedChild.project(failedChild.prepare(input)))
        assertEquals("ok", query(failedChild).status())
    }

    @Test fun cancelledGatePropagatesWithoutInventingPermanentRevocation() = runTest {
        var cancel = true
        val turn = ModelTimelineTurn("owner", "window", receipt, true,
            { if (cancel) throw CancellationException("cancelled gate") else true }, { true })
        val prepared = turn.prepare(messages())
        try { turn.project(prepared); fail("must preserve cancellation") } catch (_: CancellationException) { }
        try { query(turn); fail("must preserve cancellation") } catch (_: CancellationException) { }
        cancel = false
        assertEquals(prepared, turn.project(prepared))
        turn.observe(prepared)
        assertEquals("ok", query(turn).status())
    }

    @Test fun consentLostDuringToolReturnDiscardsAlreadyPreparedMetadata() = runTest {
        var checks = 0
        val turn = ModelTimelineTurn("owner", "window", receipt, false,
            { ++checks == 1 }, { false })
        turn.observe(messages())
        val result = query(turn)
        assertEquals("observation_disabled", result.status())
        assertFalse(result.containsKey("segments"))
    }
}
