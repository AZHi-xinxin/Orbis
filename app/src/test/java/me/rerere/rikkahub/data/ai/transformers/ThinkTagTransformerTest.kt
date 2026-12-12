package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.time.Instant

class ThinkTagTransformerTest {
    private val now = Instant.parse("2026-08-20T00:00:00Z")

    @Test fun `Google summary becomes collapsible reasoning while answer and literal tags stay intact`() {
        val result = transform("  <thought>检查约束。</thought>答案保留 <thought>字面标记")
        assertEquals("检查约束。", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("答案保留 <thought>字面标记", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(now, result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test fun `Google streaming summary closes only on matching tag`() {
        val partial = UIMessage.assistant("<thought>summary </think> still summary")
        val result = listOf(partial).transformThinkTags(now, generationFinished = false).single()
        assertEquals("summary </think> still summary", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNull(result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
        val completed = transform("<thought>summary </think> still summary</thought>answer")
        assertEquals("answer", completed.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test fun `Google literal examples and human content are not hidden`() {
        for (text in listOf("The tag <thought> is literal", "```xml\n<thought>literal</thought>\n```")) {
            assertEquals(listOf(UIMessagePart.Text(text)), transform(text).parts)
        }
        val human = UIMessage.user("<thought>human text</thought>")
        assertEquals(human, listOf(human).transformThinkTags(now, true).single())
    }

    @Test
    fun `think tag at start should be converted to reasoning`() {
        val result = transform("<think>reason</think>answer")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        assertEquals(now, result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `think tag in visible answer should be preserved`() {
        val text = "The literal `<think>` tag should stay visible."

        assertEquals(listOf(UIMessagePart.Text(text)), transform(text).parts)
    }

    @Test
    fun `native reasoning should prevent fallback tag parsing`() {
        val nativeReasoning = UIMessagePart.Reasoning("native reasoning")
        val text = UIMessagePart.Text("answer mentions <think> without a closing tag")
        val message = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(nativeReasoning, text),
        )

        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()

        assertEquals(listOf(nativeReasoning, text), result.parts)
    }

    @Test
    fun `later think tags should remain visible`() {
        val result = transform("<think>reason</think>answer <think>literal")

        assertEquals("reason", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertEquals("answer <think>literal", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `think tag in a later text part should be preserved`() {
        val parts = listOf(
            UIMessagePart.Text("visible answer"),
            UIMessagePart.Text("<think>literal"),
        )
        val message = UIMessage(role = MessageRole.ASSISTANT, parts = parts)

        val result = listOf(message).transformThinkTags(now, generationFinished = true).single()

        assertEquals(parts, result.parts)
    }

    @Test
    fun `unclosed prefix tag should remain unfinished while streaming`() {
        val message = UIMessage.assistant("<think>reason in progress")

        val result = listOf(message).transformThinkTags(now, generationFinished = false).single()

        assertEquals("reason in progress", result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning)
        assertNull(result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `generation finish should close reasoning created by visual transform`() {
        val message = UIMessage.assistant("<think>reason in progress")
        val visualResult = listOf(message).transformThinkTags(now, generationFinished = false)

        val finishedResult = visualResult.transformThinkTags(now, generationFinished = true).single()

        assertEquals(now, finishedResult.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `multiple consecutive leading thought blocks all project into reasoning without leaking to body`() {
        val result = transform(
            "<thought>First step reasoning.</thought><thought>Second step reasoning.</thought>\n<thought>Third step.</thought>最终回复正文 <thought>字面保留"
        )
        assertEquals(
            "First step reasoning.\n\nSecond step reasoning.\n\nThird step.",
            result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning,
        )
        assertEquals(
            "最终回复正文 <thought>字面保留",
            result.parts.filterIsInstance<UIMessagePart.Text>().single().text,
        )
        assertEquals(now, result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().finishedAt)
    }

    @Test
    fun `nested thought tags inside leading thought block balance properly and leave empty body on tool-only step`() {
        val result = transform(
            "<thought>Outer start.<thought>Inner nested thought.</thought>Outer tail.</thought><thought>Follow-up thought.</thought>"
        )
        assertEquals(
            "Outer start.\nInner nested thought.\nOuter tail.\n\nFollow-up thought.",
            result.parts.filterIsInstance<UIMessagePart.Reasoning>().single().reasoning,
        )
        assertEquals("", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test
    fun `unclosed second consecutive thought block stays streaming until closed`() {
        val partial = UIMessage.assistant("<thought>Block 1</thought><thought>Block 2 still streaming")
        val result = listOf(partial).transformThinkTags(now, generationFinished = false).single()
        val reasoning = result.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("Block 1\n\nBlock 2 still streaming", reasoning.reasoning)
        assertNull(reasoning.finishedAt)
        assertEquals("", result.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    private fun transform(text: String): UIMessage {
        val message = UIMessage.assistant(text)
        return listOf(message).transformThinkTags(now, generationFinished = true).single()
    }
}
