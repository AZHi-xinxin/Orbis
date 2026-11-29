package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.ui.ConfiguredModelReceipt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.compaction.COMPACTION_SUMMARY_MARKER
import me.rerere.rikkahub.data.orbis.observation.*
import org.junit.Assert.*
import org.junit.Test

class GenerationModelTimelineSnapshotTest {
    private val receipt = ConfiguredModelReceipt("owner", "window", "provider", "model-b", "OpenAI")
    private fun turn() = ModelTimelineTurn("owner", "window", receipt, true, { true }, { true })
    private fun call(id: String) = UIMessagePart.Tool(id, "compact", "{}")
    private fun result(c: UIMessagePart.Tool) = c.copy(output = listOf(UIMessagePart.Text("actual receipt")))
    private fun response(c: UIMessagePart.Tool) = UIMessage(role = MessageRole.ASSISTANT,
        parts = listOf(c), configuredModelReceipt = receipt)
    private fun summary() = UIMessage.assistant("summary").copy(parts = listOf(UIMessagePart.Text("summary",
        buildJsonObject { put(COMPACTION_SUMMARY_MARKER, true) })))
    private fun hints(messages: List<UIMessage>): List<String> {
        fun read(parts: List<UIMessagePart>): List<String> = parts.flatMap {
            when (it) {
                is UIMessagePart.Text -> listOfNotNull(it.text.takeIf { text -> text.startsWith("[Orbis模型时间线]") })
                is UIMessagePart.Tool -> read(it.output)
                else -> emptyList()
            }
        }
        return messages.flatMap { read(it.parts) }
    }
    private fun history() = UIMessage.assistant("old").copy(configuredModelReceipt = receipt.copy(modelId = "model-a"))

    @Test fun `each wake includes timeline while tool continuation keeps prepared prefix unchanged`() = runBlocking {
        val timeline = turn()
        val snapshot = GenerationInputSnapshot(modelTimeline = timeline)
        val initial = snapshot.input { listOf(history(), UIMessage.user("human")) }
        assertEquals(1, hints(initial).size)
        assertTrue(hints(initial).single().contains("model-a"))
        val tool = call("first")
        snapshot.appendCompletedResponse(response(tool), listOf(result(tool)))
        val continued = snapshot.input { error("cannot reload current settings/history") }
        assertEquals(initial, continued.take(initial.size))
        timeline.observe(continued)
        val details = timeline.tool().execute(buildJsonObject {}).single() as UIMessagePart.Text
        val report = Json.parseToJsonElement(details.text).jsonObject
        assertTrue(report.toString().contains("model-b"))
        assertEquals(1, hints(continued).size)
        val next = GenerationInputSnapshot(modelTimeline = turn()).input { continued + UIMessage.user("again") }
        assertEquals(1, hints(next).size)
        assertTrue(hints(next).single().contains("1=M1；2=M2"))
    }

    @Test fun `failed compaction preparation cannot mutate accepted scope or tool snapshot`() = runBlocking {
        val timeline = turn()
        val snapshot = GenerationInputSnapshot(modelTimeline = timeline)
        val accepted = snapshot.input { listOf(history(), UIMessage.user("old human")) }
        timeline.observe(accepted)
        val beforeTool = timeline.tool().execute(buildJsonObject {})
        val c = call("compact")
        val raw = response(c)
        val results = listOf(result(c))
        val bubble = response(results.single())
        val replacement = listOf(summary(), bubble)
        val rebased = snapshot.prepareCompactionInput(replacement, raw, results, bubble.id)
        assertFalse(hints(rebased).single().contains("model-a"))
        assertEquals(accepted, snapshot.input { error("no rebuild") })
        assertEquals(beforeTool, timeline.tool().execute(buildJsonObject {}))
        assertEquals(emptyList<String>(), hints(replacement))
        snapshot.acceptCompactionInput(rebased, raw, results, bubble.id)
        timeline.observe(snapshot.input { error("no rebuild") })
        val afterTool = timeline.tool().execute(buildJsonObject {}).single() as UIMessagePart.Text
        assertFalse(afterTool.text.contains("model-a"))
        assertFalse(rebased.any { it.role == MessageRole.USER })
        assertEquals("actual receipt", (rebased.last().getTools().single().output.first() as UIMessagePart.Text).text)
    }

    @Test fun `message limit and branch selected before timeline prevent hidden history reintroduction`() = runBlocking {
        val timeline = turn()
        val source = listOf(history(), UIMessage.user("old"), UIMessage.assistant("legacy unknown"), UIMessage.user("now"))
        val selection = GenerationContextSelection(source, 2)
        val input = GenerationInputSnapshot(modelTimeline = timeline).input { selection.requestMessages() }
        assertFalse(hints(input).single().contains("model-a"))
        // Existing hysteresis trims limit=2 to the latest USER only in this four-message fixture.
        assertTrue(hints(input).single().contains("暂无"))
        assertEquals(source.last().id, input.last().id)
        val retained = GenerationInputSnapshot(modelTimeline = turn()).input {
            GenerationContextSelection(source, 3).requestMessages()
        }
        assertFalse(hints(retained).single().contains("model-a"))
        assertTrue(hints(retained).single().contains("未知"))
    }

    @Test fun `scope override rejects only actual request identity or history overrides`() {
        assertTrue(modelTimelineScopeSupported(emptyList()))
        assertTrue(modelTimelineScopeSupported(listOf(CustomBody("temperature", JsonPrimitive(0.5)))))
        listOf("model", "messages", "input", "contents", "history", "chat_history").forEach {
            assertFalse(modelTimelineScopeSupported(listOf(CustomBody(it, JsonNull))))
        }
    }
}
