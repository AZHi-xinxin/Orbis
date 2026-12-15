package me.rerere.ai.ui

import kotlinx.serialization.encodeToString
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.providers.claude.ClaudeStreamDecoder
import me.rerere.ai.provider.providers.google.GoogleStreamDecoder
import me.rerere.ai.provider.providers.openai.ChatCompletionsStreamDecoder
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.util.json
import org.junit.Assert.*
import org.junit.Test

class ContentFilterFinishReasonTest {
    private fun userTurn() = listOf(UIMessage.user("你好"))

    private fun runSyntheticStream(
        decoder: StreamChunkDecoder,
        events: List<SseEvent>,
        initialMessages: List<UIMessage> = userTurn(),
        closeWithoutDone: Boolean = false,
    ): UIMessage {
        val handler = StreamChunkHandler()
        var messages = initialMessages
        for (event in events) {
            val result = decoder.accept(event)
            for (chunk in result.chunks) {
                messages = handler.handle(messages, chunk)
            }
            if (result.completed) break
        }
        if (closeWithoutDone) {
            for (chunk in decoder.onClosed()) {
                messages = handler.handle(messages, chunk)
            }
        }
        return messages.last()
    }

    @Test
    fun `empty body content_filter sets explicit notice without text or tool execution`() {
        val msg = runSyntheticStream(
            decoder = ChatCompletionsStreamDecoder(),
            events = listOf(
                SseEvent(data = """{"id":"chatcmpl-1","model":"claude","choices":[{"index":0,"delta":{"role":"assistant"},"finish_reason":null}]}"""),
                SseEvent(data = """{"id":"chatcmpl-1","model":"claude","choices":[{"index":0,"delta":{},"finish_reason":"content_filter"}]}"""),
                SseEvent(data = "[DONE]"),
            ),
        )
        assertEquals(MessageRole.ASSISTANT, msg.role)
        assertTrue(msg.parts.isEmpty())
        assertEquals("content_filter", msg.orbisContentFilterReason)
        assertTrue(msg.hasContentFilterNotice())
        assertFalse(msg.hasExecutedToolsForContentFilterNotice())
    }

    @Test
    fun `partial body and reasoning are preserved when content_filter arrives`() {
        val msg = runSyntheticStream(
            decoder = ChatCompletionsStreamDecoder(),
            events = listOf(
                SseEvent(data = """{"id":"chatcmpl-2","model":"claude","choices":[{"index":0,"delta":{"role":"assistant","reasoning_content":"先想一下"},"finish_reason":null}]}"""),
                SseEvent(data = """{"id":"chatcmpl-2","model":"claude","choices":[{"index":0,"delta":{"content":"前半段回答"},"finish_reason":null}]}"""),
                SseEvent(data = """{"id":"chatcmpl-2","model":"claude","choices":[{"index":0,"delta":{},"finish_reason":"content_filter"}]}"""),
                SseEvent(data = "[DONE]"),
            ),
        )
        assertTrue(msg.hasContentFilterNotice())
        assertEquals("前半段回答", msg.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        val reasoning = msg.parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("先想一下", reasoning.reasoning)
        assertNotNull(reasoning.finishedAt)
        assertFalse(msg.hasExecutedToolsForContentFilterNotice())
    }

    @Test
    fun `tool continuation ending with content_filter preserves tool output and flags executed tools`() {
        // Step 1: model emits tool_calls
        val afterToolCall = runSyntheticStream(
            decoder = ChatCompletionsStreamDecoder(),
            events = listOf(
                SseEvent(data = """{"id":"chatcmpl-3a","model":"claude","choices":[{"index":0,"delta":{"role":"assistant","tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"orbis_test","arguments":"{}"}}]},"finish_reason":null}]}"""),
                SseEvent(data = """{"id":"chatcmpl-3a","model":"claude","choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"""),
                SseEvent(data = "[DONE]"),
            ),
        )
        assertFalse(afterToolCall.hasContentFilterNotice())

        // Host executes the tool and writes output into the same assistant bubble
        val withToolOutput = afterToolCall.copy(
            parts = afterToolCall.parts.map { part ->
                if (part is UIMessagePart.Tool) part.copy(output = listOf(UIMessagePart.Text("""{"ok":true}"""))) else part
            }
        )

        // Step 2: continuation returns finish_reason=content_filter with empty body
        val continued = runSyntheticStream(
            decoder = ChatCompletionsStreamDecoder(),
            events = listOf(
                SseEvent(data = """{"id":"chatcmpl-3b","model":"claude","choices":[{"index":0,"delta":{},"finish_reason":"content_filter"}]}"""),
                SseEvent(data = "[DONE]"),
            ),
            initialMessages = userTurn() + withToolOutput,
        )
        assertTrue(continued.hasContentFilterNotice())
        assertTrue(continued.hasExecutedToolsForContentFilterNotice())
        val tool = continued.getTools().single()
        assertEquals("orbis_test", tool.toolName)
        assertTrue(tool.isExecuted)
        assertEquals("""{"ok":true}""", (tool.output.single() as UIMessagePart.Text).text)
    }

    @Test
    fun `stop tool_calls length and abrupt disconnect never trigger content_filter false positives`() {
        for (reason in listOf("stop", "tool_calls", "length", "max_tokens", "end_turn", "stop_sequence", "pause_turn")) {
            val msg = runSyntheticStream(
                decoder = ChatCompletionsStreamDecoder(),
                events = listOf(
                    SseEvent(data = """{"id":"ok-$reason","model":"m","choices":[{"index":0,"delta":{"content":"正常内容"},"finish_reason":null}]}"""),
                    SseEvent(data = """{"id":"ok-$reason","model":"m","choices":[{"index":0,"delta":{},"finish_reason":"$reason"}]}"""),
                    SseEvent(data = "[DONE]"),
                ),
            )
            assertFalse("reason=$reason must not trigger notice", msg.hasContentFilterNotice())
            assertNull("reason=$reason must keep null filter reason", msg.orbisContentFilterReason)
        }

        // Abrupt stream close without [DONE] or finish_reason
        val disconnected = runSyntheticStream(
            decoder = ChatCompletionsStreamDecoder(),
            events = listOf(
                SseEvent(data = """{"id":"drop-1","model":"m","choices":[{"index":0,"delta":{"content":"断流前半段"},"finish_reason":null}]}"""),
            ),
            closeWithoutDone = true,
        )
        assertFalse(disconnected.hasContentFilterNotice())
        assertNull(disconnected.orbisContentFilterReason)
        assertEquals("断流前半段", disconnected.toText())
    }

    @Test
    fun `responses claude and google explicit content filter reasons are recognized without misclassifying max_tokens`() {
        val responsesFiltered = runSyntheticStream(
            decoder = ResponseApiStreamDecoder(),
            events = listOf(
                SseEvent(
                    event = "response.incomplete",
                    data = """{"type":"response.incomplete","response":{"id":"resp_1","model":"gpt","status":"incomplete","incomplete_details":{"reason":"content_filter"},"output":[]}}""",
                ),
            ),
        )
        assertTrue(responsesFiltered.hasContentFilterNotice())
        assertEquals("incomplete:content_filter", responsesFiltered.orbisContentFilterReason)

        val responsesLength = runSyntheticStream(
            decoder = ResponseApiStreamDecoder(),
            events = listOf(
                SseEvent(
                    event = "response.incomplete",
                    data = """{"type":"response.incomplete","response":{"id":"resp_2","model":"gpt","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}}""",
                ),
            ),
        )
        assertFalse(responsesLength.hasContentFilterNotice())

        val claudeRefusal = runSyntheticStream(
            decoder = ClaudeStreamDecoder(),
            events = listOf(
                SseEvent(event = "message_start", data = """{"type":"message_start","message":{"id":"msg_1","model":"claude"}}"""),
                SseEvent(event = "message_delta", data = """{"type":"message_delta","delta":{"stop_reason":"refusal"}}"""),
                SseEvent(event = "message_stop", data = """{"type":"message_stop"}"""),
            ),
        )
        assertTrue(claudeRefusal.hasContentFilterNotice())
        assertEquals("refusal", claudeRefusal.orbisContentFilterReason)

        val googleSafety = runSyntheticStream(
            decoder = GoogleStreamDecoder(responseId = "g1", model = "gemini"),
            events = listOf(
                SseEvent(data = """{"candidates":[{"finishReason":"SAFETY","content":{"parts":[{"text":"半句"}]}}]}"""),
            ),
            closeWithoutDone = true,
        )
        assertTrue(googleSafety.hasContentFilterNotice())
        assertEquals("safety", googleSafety.orbisContentFilterReason)
        assertEquals("半句", googleSafety.toText())

        val googleMaxTokens = runSyntheticStream(
            decoder = GoogleStreamDecoder(responseId = "g2", model = "gemini"),
            events = listOf(
                SseEvent(data = """{"candidates":[{"finishReason":"MAX_TOKENS","content":{"parts":[{"text":"太长截断"}]}}]}"""),
            ),
            closeWithoutDone = true,
        )
        assertFalse(googleMaxTokens.hasContentFilterNotice())
    }

    @Test
    fun `non-streaming handleTextGenerationResult records and clears filter reason and serialization omits null`() {
        val filtered = userTurn().handleTextGenerationResult(
            TextGenerationResult(
                id = "r1",
                model = "m",
                message = UIMessage.assistant(""),
                finishReason = "content_filter",
            )
        ).last()
        assertTrue(filtered.hasContentFilterNotice())
        val recalled = filtered.copy(orbisRecalled = true).recallPresentation()
        assertFalse(recalled.hasContentFilterNotice())
        assertNull(recalled.orbisContentFilterReason)

        val normal = userTurn().handleTextGenerationResult(
            TextGenerationResult(
                id = "r2",
                model = "m",
                message = UIMessage.assistant("正常"),
                finishReason = "stop",
            )
        ).last()
        assertFalse(normal.hasContentFilterNotice())
        val encoded = json.encodeToString(normal)
        assertFalse("normal UIMessage JSON must not emit orbisContentFilterReason", encoded.contains("orbisContentFilterReason"))
    }
}
