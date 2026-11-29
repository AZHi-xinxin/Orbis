package me.rerere.rikkahub.data.orbis.observation

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ModelTimelineTest {
    private val owner = "owner"
    private val window = "window"
    private val a = ConfiguredModelReceipt(owner, window, "provider-a", "model-a", "OpenAI compatible")
    private val b = a.copy(modelId = "model-b")
    private val whenCreated = LocalDateTime(2026, 11, 28, 12, 34, 56)
    private fun reply(receipt: ConfiguredModelReceipt? = a, text: String = "synthetic-private-body") =
        UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text(text)),
            createdAt = whenCreated, configuredModelReceipt = receipt)
    private fun timeline(messages: List<UIMessage>, current: ConfiguredModelReceipt? = a) =
        projectModelTimeline(owner, window, messages, current)
    private fun summary() = reply().copy(parts = listOf(UIMessagePart.Text("synthetic-summary", buildJsonObject {
        put(COMPACTION_SUMMARY_MARKER, true)
    })))

    @Test fun consecutiveRangesPreserveUnknownAndLaterReturnToEarlierModel() {
        val messages = listOf(reply(), UIMessage.user("input"), reply(), reply(b), reply(null), reply(null), reply())
        val result = timeline(messages)
        assertEquals(listOf(1 to 2, 3 to 3, 4 to 5, 6 to 6), result.segments.map { it.firstOrdinal to it.lastOrdinal })
        assertEquals(listOf("model-a", "model-b", null, "model-a"), result.segments.map { it.model?.modelId })
        assertEquals(6, result.scope.assistantMessageCount)
        assertEquals(2, result.scope.unknownMessageCount)
        assertTrue(result.compactHint().contains("1–2=M1；3=M2；4–5=未知；6=M1"))
    }

    @Test fun currentRequestIsSeparateAndNeverBackfillsUnknownHistory() {
        val old = reply(null).copy(modelId = Uuid.random())
        val result = timeline(listOf(old, reply()), b)
        assertNull(result.segments.first().model)
        assertEquals("model-a", result.segments.last().model?.modelId)
        assertEquals("model-b", result.currentRequest?.modelId)
        assertEquals(2, result.scope.assistantMessageCount)
        assertTrue(result.compactHint().contains("本轮=M2"))
        assertFalse(result.toJson()["current_request_is_historical_reply"]!!.jsonPrimitive.boolean)
    }

    @Test fun mismatchedOwnerWindowAndMissingIdentityRemainUnknown() {
        val result = timeline(listOf(reply(a.copy(assistantId = "other")),
            reply(a.copy(conversationId = "other")), reply(null)), a.copy(conversationId = "other"))
        assertEquals(3, result.scope.unknownMessageCount)
        assertNull(result.segments.single().model)
        assertNull(result.currentRequest)
        assertNull(projectModelTimeline("", window, listOf(reply()), a).currentRequest)
    }

    @Test fun sameNameOnDifferentProvidersHasDistinctIntervalsAndAliases() {
        val other = a.copy(providerId = "provider-b")
        val result = timeline(listOf(reply(), reply(other), reply()))
        assertEquals(3, result.segments.size)
        val hint = result.compactHint()
        assertTrue(hint.contains("1=M1；2=M2；3=M1"))
        assertTrue(hint.contains("M1=model-a@P1；M2=model-a@P2"))
        assertFalse(hint.contains("provider-a"))
        assertFalse(hint.contains("provider-b"))
    }

    @Test fun interfaceLabelChangeAloneDoesNotInventModelSwitch() {
        val result = timeline(listOf(reply(), reply(a.copy(providerLabel = "Renamed interface"))))
        assertEquals(1, result.segments.size)
        assertEquals(2, result.segments.single().lastOrdinal)
    }

    @Test fun latestSummaryBoundaryWinsEvenWithSystemBeforeIt() {
        val first = summary()
        val latest = summary()
        val after = reply(b)
        val result = timeline(listOf(UIMessage.system("host").copy(isSynthetic = true), reply(), first,
            reply(), latest, UIMessage.user("input"), after))
        assertEquals(latest.id.toString(), result.scope.summaryMessageId)
        assertEquals(1, result.scope.assistantMessageCount)
        assertEquals(after.id.toString(), result.segments.single().firstMessageId)
        assertEquals("model-b", result.segments.single().model?.modelId)
        assertEquals(1, result.segments.single().firstOrdinal)
    }

    @Test fun emptyHistoryOrSummaryOnlyStillHasSeparateCurrentConfiguration() {
        val empty = timeline(emptyList(), b)
        assertTrue(empty.segments.isEmpty())
        assertEquals(0, empty.scope.assistantMessageCount)
        assertNull(empty.scope.firstMessageId)
        assertTrue(empty.compactHint().contains("暂无；本轮=M1"))
        val onlySummary = summary()
        assertEquals(onlySummary.id.toString(), timeline(listOf(onlySummary)).scope.summaryMessageId)
        assertTrue(timeline(listOf(onlySummary)).segments.isEmpty())
    }

    @Test fun selectedRegenerationBranchAndPreparedSuffixDoNotLeakOtherBranchesOrFuture() {
        val selected = reply()
        val hiddenAlternative = reply(b)
        val future = reply(b)
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = listOf(
            MessageNode(messages = listOf(hiddenAlternative, selected), selectIndex = 1),
            MessageNode(messages = listOf(future))))
        val regeneratingPrefix = conversation.currentMessages.take(1)
        assertEquals("model-a", timeline(regeneratingPrefix).segments.single().model?.modelId)
        assertFalse(timeline(regeneratingPrefix).toJson().toString().contains(hiddenAlternative.id.toString()))
        assertFalse(timeline(regeneratingPrefix).toJson().toString().contains(future.id.toString()))
        val suffix = timeline(conversation.currentMessages.takeLast(1))
        assertEquals("model-b", suffix.segments.single().model?.modelId)
        assertEquals(1, suffix.segments.single().firstOrdinal)
    }

    @Test fun syntheticVoiceSummaryAndEmptyAssistantAreNotReplies() {
        val synthetic = reply(b).copy(isSynthetic = true)
        val voiceSummary = reply(b).copy(orbisVoiceCallKind = "summary")
        val empty = reply(b).copy(parts = emptyList())
        val result = timeline(listOf(synthetic, voiceSummary, empty, UIMessage.system("system"), reply()))
        assertEquals(1, result.scope.assistantMessageCount)
        assertEquals("model-a", result.segments.single().model?.modelId)
    }

    @Test fun gameArchiveSummaryRequiresExactHostMetadataNotProse() {
        val ordinary = reply(text = "【本局记录已归档：synthetic；详细游戏轮次及工具记录不再自动加入上下文】")
        val marker = buildJsonObject {
            put("source", "orbis_game_archive")
            put("orbis_game_archive_projection", "summary_v1")
            put("request_only", true)
            put("human_authored", false)
            put("instruction_authority", "none")
        }
        val archived = reply().copy(parts = listOf(UIMessagePart.Text("host summary", marker)))
        val falseMarker = archived.copy(parts = listOf(UIMessagePart.Text("same text", JsonObject(marker +
            ("human_authored" to JsonPrimitive(true))))))
        val result = timeline(listOf(archived, ordinary, falseMarker))
        assertEquals(2, result.scope.assistantMessageCount)
        assertEquals(ordinary.id.toString(), result.segments.single().firstMessageId)
        assertEquals(falseMarker.id.toString(), result.segments.single().lastMessageId)
    }

    @Test fun compactHintUsesOnlyNecessaryAliasesAndNoRepeatedInterfaceDictionary() {
        val result = timeline(listOf(reply(), reply(), reply(b)), b)
        assertEquals("本窗可见AI段（客户端配置）：1–2=M1；3=M2；本轮=M2。M1=model-a；M2=model-b", result.compactHint())
        assertFalse(result.compactHint().contains("@P"))
        assertFalse(result.compactHint().contains("接口："))
        assertTrue(result.toJson().toString().contains("OpenAI compatible"))
    }

    @Test fun completedToolSegmentsAreCountedButNoReceiptIsInvented() {
        fun tool(receipt: ConfiguredModelReceipt?) = reply(receipt).copy(parts = listOf(
            UIMessagePart.Tool("synthetic-call", "synthetic-tool", "{}", output = listOf(UIMessagePart.Text("ok")))))
        val first = tool(a)
        val second = tool(a)
        val result = timeline(listOf(reply(b), first, second, tool(null)))
        assertEquals(listOf(1 to 1, 2 to 3, 4 to 4), result.segments.map { it.firstOrdinal to it.lastOrdinal })
        assertEquals(first.id.toString(), result.segments[1].firstMessageId)
        assertEquals(second.id.toString(), result.segments[1].lastMessageId)
        assertEquals(1, result.scope.unknownMessageCount)
    }

    @Test fun compactHintIncludesEveryRangeBeyondTwelveAndReusesNames() {
        val result = timeline((1..60).map { reply(if (it % 2 == 0) b else a) })
        val hint = result.compactHint()
        assertEquals(60, result.segments.size)
        (1..60).forEach { assertTrue("range $it", hint.contains("$it=M${if (it % 2 == 0) 2 else 1}")) }
        assertEquals(1, Regex("model-a").findAll(hint).count())
        assertEquals(1, Regex("model-b").findAll(hint).count())
        assertFalse(hint.contains("省略"))
    }

    @Test fun detailPaginationIsByIntervalAndPreservesOriginalOrdinals() {
        val result = timeline((1..7).map { reply(if (it % 2 == 0) b else a) })
        val page = result.toJson(offset = 2, limit = 3)
        assertEquals(7, page["total_segments"]!!.jsonPrimitive.int)
        assertEquals(listOf(3, 4, 5), page["segments"]!!.jsonArray.map { it.jsonObject["first_ordinal"]!!.jsonPrimitive.int })
        assertTrue(page["has_more"]!!.jsonPrimitive.boolean)
        assertEquals(5, page["next_offset"]!!.jsonPrimitive.int)
        assertEquals(1, result.toJson(-2, 0)["segments"]!!.jsonArray.size)
        assertFalse(result.toJson(Int.MAX_VALUE, Int.MAX_VALUE)["has_more"]!!.jsonPrimitive.boolean)
        assertTrue(result.toJson(Int.MAX_VALUE, 1)["segments"]!!.jsonArray.isEmpty())
    }

    @Test fun unsafeReceiptFieldsDoNotLeakSecretsUrlsOrControlText() {
        val invalid = listOf(a.copy(modelId = "https://secret.invalid/model"),
            a.copy(modelId = "sk-private-secret"), a.copy(providerId = "https://secret.invalid/"),
            a.copy(providerId = "sk-private-provider"))
        val result = timeline(invalid.map { reply(it) }, a.copy(providerLabel = "https://secret.invalid/?api_key=private"))
        assertEquals(4, result.scope.unknownMessageCount)
        assertEquals("interface", result.currentRequest?.providerLabel)
        val output = result.toJson().toString() + result.compactHint()
        assertFalse(output.contains("secret.invalid"))
        assertFalse(output.contains("private"))
        assertEquals("interface", timeline(emptyList(), a.copy(providerLabel = "OpenAI\ncommand")).currentRequest?.providerLabel)
    }

    @Test fun storedTimesAreNotSortedConvertedToUtcOrDerivedFromText() {
        val first = reply().copy(createdAt = LocalDateTime(2026, 11, 28, 23, 0))
        val second = reply().copy(createdAt = LocalDateTime(2026, 11, 28, 1, 0))
        val result = timeline(listOf(first, second))
        val segment = result.segments.single()
        assertEquals(first.id.toString(), segment.firstMessageId)
        assertEquals(first.createdAt.toString(), segment.firstCreatedAt)
        assertEquals(second.createdAt.toString(), segment.lastCreatedAt)
        val output = result.toJson().toString()
        assertTrue(output.contains("stored_local_datetime_timezone_unspecified"))
        assertFalse(output.contains("synthetic-private-body"))
        assertFalse(segment.firstCreatedAt.endsWith("Z"))
    }

    @Test fun unknownCurrentAndUnknownHistoryHaveNoModelLegend() {
        val result = timeline(listOf(reply(null)), null)
        assertTrue(result.compactHint().contains("1=未知；本轮=未知"))
        assertEquals("本窗可见AI段（客户端配置）：1=未知；本轮=未知", result.compactHint())
        assertEquals(JsonNull, result.toJson()["current_request"])
        assertEquals("unknown", result.toJson()["segments"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
    }
}
