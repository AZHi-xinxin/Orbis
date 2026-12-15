package me.rerere.ai.provider.providers.google

import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleStreamFailureTest {
    private fun decoder() = GoogleStreamDecoder("trace", "gemini-4")
    private val valid = """{"candidates":[{"content":{"parts":[{"text":"ok"}]}}]}"""

    @Test fun errorInDataIsNotAnEmptySuccessfulFinish() {
        val ex = assertThrows(IllegalStateException::class.java) {
            decoder().accept(SseEvent(data = """{"error":{"code":502,"message":"private-data"}}"""))
        }
        assertTrue(ex.message!!.contains("502"))
        assertFalse(ex.message!!.contains("private-data"))
    }

    @Test fun errorEventWithPlainTextNeverEchoesTheBody() {
        val ex = assertThrows(IllegalStateException::class.java) {
            decoder().accept(SseEvent(event = "error", data = "private-data"))
        }
        assertFalse(ex.message!!.contains("private-data"))
    }

    @Test fun choicesInsteadOfCandidatesReportsProtocolMismatch() {
        val ex = assertThrows(IllegalStateException::class.java) {
            decoder().accept(SseEvent(data = """{"choices":[{"delta":{"content":"private-data"}}]}"""))
        }
        assertTrue(ex.message!!.contains("choices"))
        assertFalse(ex.message!!.contains("private-data"))
    }

    @Test fun errorAfterPartialOutputAndStringErrorAreReported() {
        val decoder = decoder()
        assertTrue(decoder.accept(SseEvent(data = valid)).chunks.any { it is StreamChunk.TextDelta })
        val ex = assertThrows(IllegalStateException::class.java) {
            decoder.accept(SseEvent(data = """{"error":"private-data"}"""))
        }
        assertFalse(ex.message!!.contains("private-data"))
    }

    @Test fun emptyErrorSentinelsAndMixedMetadataKeepGoogleParts() {
        for (sentinel in listOf("null", "false", "0", "\"\"")) {
            val event = """{"error":$sentinel,"choices":[{}],""" + valid.drop(1)
            assertTrue(decoder().accept(SseEvent(data = event)).chunks.any { it is StreamChunk.TextDelta })
        }
    }

    @Test fun usageAndSafetyKeepTheirSemantics() {
        val decoder = decoder()
        val usage = decoder.accept(SseEvent(data = """{"usageMetadata":{"totalTokenCount":12}}"""))
        assertTrue(usage.chunks.single() is StreamChunk.Usage)
        decoder.accept(SseEvent(data = """{"candidates":[{"finishReason":"SAFETY"}]}"""))
        val end = decoder.accept(SseEvent(data = "[DONE]"))
        assertTrue(end.completed)
        assertEquals("SAFETY", (end.chunks.single() as StreamChunk.Finish).finishReason)
        assertTrue(decoder.onClosed().isEmpty())
    }
}
