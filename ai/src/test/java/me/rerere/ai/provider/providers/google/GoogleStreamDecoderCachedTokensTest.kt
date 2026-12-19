package me.rerere.ai.provider.providers.google

import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleStreamDecoderCachedTokensTest {
    @Test
    fun googleAndResponsesStreamDecodersDistinguishExplicitZeroFromOmittedCache() {
        val gExplicit = GoogleStreamDecoder("r1", "gemini-4-argon").accept(
            SseEvent(
                data = """{"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":10,"cachedContentTokenCount":0,"totalTokenCount":110}}""",
            ),
        ).chunks.filterIsInstance<StreamChunk.Usage>().single().usage
        assertEquals(0, gExplicit.cachedTokens)
        assertTrue(gExplicit.cachedTokensReported)

        val gOmitted = GoogleStreamDecoder("r2", "gemini-4-argon").accept(
            SseEvent(
                data = """{"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":10,"totalTokenCount":110}}""",
            ),
        ).chunks.filterIsInstance<StreamChunk.Usage>().single().usage
        assertEquals(0, gOmitted.cachedTokens)
        assertFalse(gOmitted.cachedTokensReported)

        val rExplicit = ResponseApiStreamDecoder().accept(
            SseEvent(
                event = "response.completed",
                data = """{"type":"response.completed","response":{"id":"resp_1","model":"gpt-5","status":"completed","usage":{"input_tokens":100,"output_tokens":10,"total_tokens":110,"input_tokens_details":{"cached_tokens":0}}}}""",
            ),
        ).chunks.filterIsInstance<StreamChunk.Usage>().single().usage
        assertEquals(0, rExplicit.cachedTokens)
        assertTrue(rExplicit.cachedTokensReported)

        val rOmitted = ResponseApiStreamDecoder().accept(
            SseEvent(
                event = "response.completed",
                data = """{"type":"response.completed","response":{"id":"resp_2","model":"gpt-5","status":"completed","usage":{"input_tokens":100,"output_tokens":10,"total_tokens":110}}}""",
            ),
        ).chunks.filterIsInstance<StreamChunk.Usage>().single().usage
        assertEquals(0, rOmitted.cachedTokens)
        assertFalse(rOmitted.cachedTokensReported)
    }
}
