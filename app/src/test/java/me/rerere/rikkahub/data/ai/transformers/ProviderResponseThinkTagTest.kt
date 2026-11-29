package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.toLocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds

class ProviderResponseThinkTagTest {
    private val json = Json { encodeDefaults = true }
    private val start = Instant.parse("2026-11-28T00:00:00Z")
    private fun display(messages: List<UIMessage>, now: Instant = start, finish: Boolean = true) =
        messages.transformThinkTags(now, finish)
    private fun tool(id: String) = UIMessagePart.Tool(id, "synthetic_tool", "{}", listOf(UIMessagePart.Text("synthetic result")))
    private fun history(tag: String = "thought"): List<UIMessage> {
        val first = UIMessage.assistant("<$tag>first summary</$tag>first answer")
        val shown = display(listOf(UIMessage.user("synthetic request"), first))
        return shown.dropLast(1) + shown.last().copy(parts = shown.last().parts + tool("one"))
    }
    private fun result(text: String) = TextGenerationResult("synthetic-result", "synthetic-model", UIMessage.assistant(text))
    private fun reasoning(m: UIMessage) = m.parts.filterIsInstance<UIMessagePart.Reasoning>()
    private fun text(m: UIMessage) = m.parts.filterIsInstance<UIMessagePart.Text>().map { it.text }

    @Test fun `tool continuation projects both supported tags only within new response`() {
        for (tag in listOf("think", "thought")) {
            val base = history(tag)
            val h = StreamChunkHandler()
            var raw = h.handle(base, StreamChunk.TextDelta("body", "<$tag>second summary</$tag>second answer"))
            raw = h.handle(raw, StreamChunk.Finish("stop"))
            val shown = display(raw).last()
            assertEquals(listOf("first summary", "second summary"), reasoning(shown).map { it.reasoning })
            assertEquals(listOf("first answer", "second answer"), text(shown))
            assertEquals(base.last().parts, shown.parts.take(base.last().parts.size))
            assertEquals(base.last().id, shown.id)
            assertTrue(raw.last().parts.filterIsInstance<UIMessagePart.Text>().last().text.startsWith("<$tag>"))
        }
    }

    @Test fun `three provider responses and parallel tools retain prior order and receipts`() {
        var m = history()
        m = m.dropLast(1) + m.last().copy(parts = m.last().parts + tool("two"))
        repeat(2) { index ->
            val previous = m.last().parts
            val h = StreamChunkHandler()
            m = h.handle(m, StreamChunk.TextDelta("same-provider-id", "<thought>summary ${index+2}</thought>answer ${index+2}"))
            m = h.handle(m, StreamChunk.Finish("stop"))
            m = display(m)
            assertEquals(previous, m.last().parts.take(previous.size))
        }
        assertEquals(3, reasoning(m.last()).size)
        assertEquals(listOf("one", "two"), m.last().getTools().map { it.toolCallId })
        assertTrue(m.last().getTools().all { it.isExecuted })
    }

    @Test fun `current native reasoning suppresses fallback but previous native reasoning does not`() {
        val native = UIMessage(role=MessageRole.ASSISTANT, parts=listOf(UIMessagePart.Reasoning("native earlier", finishedAt=start), tool("native")))
        val base = listOf(UIMessage.user("synthetic"), native)
        val h = StreamChunkHandler()
        val parsed = display(h.handle(base, StreamChunk.TextDelta("body", "<thought>new summary</thought>answer"))).last()
        assertEquals(listOf("native earlier", "new summary"), reasoning(parsed).map { it.reasoning })
        val h2 = StreamChunkHandler()
        var m = h2.handle(base, StreamChunk.ReasoningStart("native-current"))
        m = h2.handle(m, StreamChunk.ReasoningDelta("native-current", "native current"))
        m = h2.handle(m, StreamChunk.TextDelta("body", "<thought>literal beside native</thought>answer"))
        val shown = display(m).last()
        assertEquals(listOf("native earlier", "native current"), reasoning(shown).map { it.reasoning })
        assertEquals("<thought>literal beside native</thought>answer", text(shown).last())
    }

    @Test fun `new ordinary English and later literal tags remain body text`() {
        for (body in listOf("I will inspect the result before answering.", "Answer <thought>literal</thought>", "```xml\n<thought>example</thought>\n```")) {
            val h = StreamChunkHandler()
            val shown = display(h.handle(history(), StreamChunk.TextDelta("body", body))).last()
            assertEquals(1, reasoning(shown).size)
            assertEquals(body, text(shown).last())
        }
    }

    @Test fun `later text part in same response stays literal`() {
        val h = StreamChunkHandler()
        var m = h.handle(history(), StreamChunk.TextDelta("a", "ordinary body"))
        m = h.handle(m, StreamChunk.TextDelta("b", "<thought>literal later part</thought>"))
        val shown = display(m).last()
        assertEquals(1, reasoning(shown).size)
        assertEquals("<thought>literal later part</thought>", text(shown).last())
    }

    @Test fun `empty and fragmented opening closing tags have response local timing`() {
        for (tag in listOf("think", "thought")) {
            var now = start + 60.seconds
            val h = StreamChunkHandler(clock=object:Clock { override fun now() = now })
            val base = history(tag)
            var m = h.handle(base, StreamChunk.TextStart("body"))
            m = h.handle(m, StreamChunk.TextDelta("body", "  <${tag.take(2)}"))
            assertEquals(base.last().parts.filterIsInstance<UIMessagePart.Reasoning>(), reasoning(display(m,now,false).last()))
            now += 1.seconds
            m = h.handle(m, StreamChunk.TextDelta("body", "${tag.drop(2)}>new summary"))
            val began = now
            assertNull(reasoning(display(m,now,false).last()).last().finishedAt)
            now += 2.seconds
            m = h.handle(m, StreamChunk.TextDelta("body", "</${tag.take(2)}"))
            assertNull(reasoning(display(m,now,false).last()).last().finishedAt)
            now += 1.seconds
            m = h.handle(m, StreamChunk.TextDelta("body", "${tag.drop(2)}>answer"))
            val ended = now
            now += 20.seconds
            m = h.handle(m, StreamChunk.TextDelta("body", " continued body"))
            m = h.handle(m, StreamChunk.Finish("stop"))
            val shown = display(m,now).last()
            assertEquals(began, reasoning(shown).last().createdAt)
            assertEquals(ended, reasoning(shown).last().finishedAt)
            assertEquals(base.last().parts, shown.parts.take(base.last().parts.size))
        }
    }

    @Test fun `unclosed second response ends only at its own finish`() {
        var now = start + 50.seconds
        val h = StreamChunkHandler(clock=object:Clock { override fun now()=now })
        var m = h.handle(history(), StreamChunk.TextDelta("body", "<thought>unfinished"))
        val began = now
        assertNull(reasoning(display(m,now,false).last()).last().finishedAt)
        now += 3.seconds
        m = h.handle(m, StreamChunk.Finish("stop"))
        val shown = display(m,now).last()
        assertEquals(began, reasoning(shown).last().createdAt)
        assertEquals(now, reasoning(shown).last().finishedAt)
    }

    @Test fun `retry handler starts from untouched response base without leaking partial text`() {
        val base = history()
        val first = StreamChunkHandler().handle(base, StreamChunk.TextDelta("body", "<thought>failed partial"))
        assertTrue(first.last().toText().contains("failed partial"))
        val retry = StreamChunkHandler().handle(base, StreamChunk.TextDelta("body", "<thought>retry summary</thought>retry answer"))
        val shown = display(retry).last()
        assertEquals(listOf("first summary", "retry summary"), reasoning(shown).map { it.reasoning })
        assertFalse(shown.toString().contains("failed partial"))
        assertEquals(base.last().parts, shown.parts.take(base.last().parts.size))
    }

    @Test fun `nonstream result separates leading text even when old bubble ends in text`() {
        for (tag in listOf("think", "thought")) {
            val base = display(listOf(UIMessage.user("synthetic"), UIMessage.assistant("<$tag>first summary</$tag>first answer")))
            val shown = display(base.handleTextGenerationResult(result("<$tag>second summary</$tag>second answer"))).last()
            assertEquals(listOf("first summary", "second summary"), reasoning(shown).map { it.reasoning })
            assertEquals(listOf("first answer", "second answer"), text(shown))
            assertEquals(base.last().parts, shown.parts.take(base.last().parts.size))
        }
    }

    @Test fun `nonstream ordinary and native results retain existing merge semantics`() {
        val base = listOf(UIMessage.user("synthetic"), UIMessage.assistant("hello"))
        val plain = display(base.handleTextGenerationResult(result("world"))).last()
        assertEquals(listOf("helloworld"), text(plain))
        assertEquals("helloworld", plain.toText())
        val native = UIMessagePart.Reasoning("native one", finishedAt=start)
        val nativeBase = base.dropLast(1) + base.last().copy(parts=listOf(native))
        val incoming = UIMessage(role=MessageRole.ASSISTANT,parts=listOf(UIMessagePart.Reasoning("native two"), UIMessagePart.Text("<thought>literal</thought>")))
        val shown = display(nativeBase.handleTextGenerationResult(TextGenerationResult("two","synthetic",incoming))).last()
        assertEquals(listOf("native onenative two"), reasoning(shown).map { it.reasoning })
        assertEquals(native.createdAt, reasoning(shown).single().createdAt)
        assertEquals("<thought>literal</thought>", text(shown).last())
    }

    @Test fun `nonstream ordinary first text prevents later part tag reinterpretation`() {
        val base = listOf(UIMessage.user("synthetic"), UIMessage.assistant("old"))
        val incoming=UIMessage(role=MessageRole.ASSISTANT,parts=listOf(UIMessagePart.Text("body"),tool("after-body"),UIMessagePart.Text("<thought>literal</thought>")))
        val shown=display(base.handleTextGenerationResult(TextGenerationResult("two","synthetic",incoming))).last()
        assertTrue(reasoning(shown).isEmpty())
        assertEquals(listOf("oldbody","<thought>literal</thought>"), text(shown))
    }

    @Test fun `nonstream tagged summary uses incoming timestamps rather than old bubble creation`() {
        val base=history()
        val incoming=UIMessage.assistant("<thought>new summary</thought>answer").copy(
            createdAt=kotlinx.datetime.LocalDateTime(2026,11,28,0,1,0))
        val shown=display(base.handleTextGenerationResult(TextGenerationResult("two","synthetic",incoming))).last()
        assertEquals(incoming.createdAt, reasoning(shown).last().createdAt.toLocalDateTime(kotlinx.datetime.TimeZone.currentSystemDefault()))
    }

    @Test fun `ordinary text native metadata and signed tool parts match original merge bytes`() {
        val metadata = kotlinx.serialization.json.JsonObject(mapOf(
            "google_chat_completions_thought_signature" to kotlinx.serialization.json.JsonPrimitive("synthetic-signature")))
        val signedTool = tool("signed").copy(metadata=metadata)
        val oldReasoning = UIMessagePart.Reasoning("old native", createdAt=start, finishedAt=start)
        val base = listOf(UIMessage.user("synthetic"), UIMessage(role=MessageRole.ASSISTANT, parts=listOf(oldReasoning)))
        val native = UIMessagePart.Reasoning("new native", metadata=metadata)
        val incoming = UIMessage(role=MessageRole.ASSISTANT, parts=listOf(native, UIMessagePart.Text("hello"), UIMessagePart.Text("world"), signedTool))
        val actual = display(base.handleTextGenerationResult(TextGenerationResult("signed-result","synthetic",incoming))).last()
        val expected = listOf<UIMessagePart>(
            UIMessagePart.Reasoning("old nativenew native", createdAt=start,
                finishedAt=reasoning(actual).single().finishedAt, metadata=metadata),
            UIMessagePart.Text("helloworld"), signedTool)
        assertEquals(expected, actual.parts)
        assertEquals(json.encodeToString(expected), json.encodeToString(actual.parts))
        assertEquals("\nhelloworld\n", actual.toText()) // Reasoning/Tool contribute existing empty slots.
        assertEquals(signedTool, actual.getTools().single())
    }

    @Test fun `response boundary is transient while projected reasoning survives reload`() {
        val h = StreamChunkHandler()
        val m = display(h.handle(history(), StreamChunk.TextDelta("body", "<thought>new summary</thought>answer"))).last()
        val encoded = json.encodeToString(m)
        assertFalse(encoded.contains("providerResponseStartIndex"))
        assertFalse(encoded.contains("taggedReasoningTiming"))
        val restored = json.decodeFromString<UIMessage>(encoded)
        assertEquals(m.parts, restored.parts)
        assertEquals(m.parts, display(listOf(restored)).single().parts)
        val next = display(StreamChunkHandler().handle(listOf(restored), StreamChunk.TextDelta("body", "<thought>after reopen</thought>new answer"))).single()
        assertEquals(3, reasoning(next).size)
    }

    @Test fun `empty new response never reinterprets historical literal text`() {
        val base = listOf(UIMessage.user("synthetic"),UIMessage.assistant("<thought>historical literal</thought>"))
        val h = StreamChunkHandler()
        val shown = display(h.handle(base, StreamChunk.Finish("stop"))).last()
        assertEquals(base.last().parts, shown.parts)
        assertTrue(reasoning(shown).isEmpty())
    }
}
