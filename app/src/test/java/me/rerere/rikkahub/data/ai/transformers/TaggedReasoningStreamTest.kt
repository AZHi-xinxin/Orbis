package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.seconds

class TaggedReasoningStreamTest {
    private val start = Instant.parse("2026-11-25T00:00:00Z")

    @Test fun `body deltas and final projection never move thought end time`() {
        for (tag in listOf("think", "thought")) {
            var now = start
            val handler = StreamChunkHandler(clock = object : Clock { override fun now() = now })
            var raw = listOf(UIMessage.user("synthetic puzzle"))
            fun delta(text: String) { raw = handler.handle(raw, StreamChunk.TextDelta("body", text)) }
            delta("<$tag>first")
            now += 3.seconds
            delta(" summary</${tag.take(3)}") // split closing tag must not stop the clock early
            assertNull(raw.last().taggedReasoningTiming?.finishedAt)
            now += 2.seconds
            delta("${tag.drop(3)}>Answer begins")
            val expected = start + 5.seconds
            repeat(4) {
                now += 20.seconds
                delta(" more answer")
                val visible = raw.transformThinkTags(now, false).last()
                val thought = visible.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
                assertEquals(start, thought.createdAt)
                assertEquals(expected, thought.finishedAt)
                assertTrue(visible.parts.filterIsInstance<UIMessagePart.Text>().single().text.startsWith("Answer begins"))
                assertTrue(raw.last().toText().startsWith("<$tag>")) // raw protocol untouched
            }
            raw = handler.handle(raw, StreamChunk.Finish("stop"))
            val persisted = raw.transformThinkTags(now, true).last()
            assertEquals(expected, persisted.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
            // The persisted projection is self-contained after the stream's transient metadata is gone.
            val reloaded = persisted.copy(taggedReasoningTiming = null)
            assertEquals(persisted.parts, listOf(reloaded).transformThinkTags(now + 90.seconds, true).single().parts)
        }
    }

    @Test fun `unclosed thought ends at stream completion and streams are independent`() {
        var now = start
        val clock = object : Clock { override fun now() = now }
        val one = StreamChunkHandler(clock = clock)
        val two = StreamChunkHandler(clock = clock)
        var a = one.handle(listOf(UIMessage.user("a")), StreamChunk.TextDelta("1", "<thought>a"))
        now += 2.seconds
        val b = two.handle(listOf(UIMessage.user("b")), StreamChunk.TextDelta("1", "<thought>b</thought>done"))
        now += 3.seconds
        a = one.handle(a, StreamChunk.Finish())
        assertEquals(start, a.last().taggedReasoningTiming?.createdAt)
        assertEquals(now, a.last().taggedReasoningTiming?.finishedAt)
        assertEquals(start + 2.seconds, b.last().taggedReasoningTiming?.createdAt)
        assertEquals(start + 2.seconds, b.last().taggedReasoningTiming?.finishedAt)
    }

    @Test fun `native reasoning and literal tags do not start text thought clocks`() {
        val h = StreamChunkHandler()
        val literal = h.handle(listOf(UIMessage.user("u")), StreamChunk.TextDelta("1", "Example <thought>x</thought>"))
        assertNull(literal.last().taggedReasoningTiming)
        val native = UIMessage.assistant("<thought>literal</thought>").copy(parts = listOf(
            UIMessagePart.Reasoning("native"), UIMessagePart.Text("<thought>literal</thought>")))
        assertNull(StreamChunkHandler().handle(listOf(native), StreamChunk.Finish()).last().taggedReasoningTiming)
    }

    @Test fun `second consecutive thought block reopens timing and settles when final thought closes`() {
        var now = start
        val handler = StreamChunkHandler(clock = object : Clock { override fun now() = now })
        var raw = listOf(UIMessage.user("multi-block gemini"))
        fun delta(text: String) { raw = handler.handle(raw, StreamChunk.TextDelta("body", text)) }

        delta("<thought>First thought</thought>")
        assertEquals(start, raw.last().taggedReasoningTiming?.createdAt)
        assertEquals(start, raw.last().taggedReasoningTiming?.finishedAt)

        now += 3.seconds
        delta("<thought>Second thought streaming")
        assertNull(raw.last().taggedReasoningTiming?.finishedAt)
        val streamingVisible = raw.transformThinkTags(now, false).last()
        assertNull(streamingVisible.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)

        now += 2.seconds
        delta("</thought>Visible reply")
        val expectedEnd = start + 5.seconds
        assertEquals(expectedEnd, raw.last().taggedReasoningTiming?.finishedAt)

        now += 15.seconds
        delta(" more reply")
        raw = handler.handle(raw, StreamChunk.Finish("stop"))
        val persisted = raw.transformThinkTags(now, true).last()
        val thought = persisted.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("First thought\n\nSecond thought streaming", thought.reasoning)
        assertEquals(start, thought.createdAt)
        assertEquals(expectedEnd, thought.finishedAt)
        assertEquals("Visible reply more reply", persisted.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }
}
