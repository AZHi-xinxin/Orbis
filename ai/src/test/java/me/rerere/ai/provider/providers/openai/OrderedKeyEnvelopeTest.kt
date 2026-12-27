package me.rerere.ai.provider.providers.openai

import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.ApiKeyPoolMode
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.KeyRoulette
import me.rerere.ai.util.embeddedHttp200ErrorOrNull
import me.rerere.ai.util.isKeyFailoverQuotaFailure
import me.rerere.ai.util.resolveKeyFailoverCooldownMs
import me.rerere.ai.util.streamWithOrderedKeyFailover
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrderedKeyEnvelopeTest {
    private fun response(status: Int, body: String) = Response.Builder()
        .request(Request.Builder().url("https://unused.invalid/").build())
        .protocol(Protocol.HTTP_1_1).code(status).message("synthetic")
        .body(body.toResponseBody()).build()

    private fun streamFailures(envelope: String): List<HttpException> {
        fun failure(decoder: StreamChunkDecoder, data: String): HttpException {
            val error = runCatching { decoder.accept(SseEvent(data = data)) }.exceptionOrNull()
            assertTrue(error is HttpException)
            return error as HttpException
        }
        return listOf(
            failure(ChatCompletionsStreamDecoder(), envelope),
            failure(ResponseApiStreamDecoder(), """{"type":"response.failed","response":$envelope}"""),
        )
    }

    @Test fun mixedFirstFrameKeepsDeltaWithoutReplay() = runBlocking {
        val frame = """{"choices":[{"delta":{"content":"keep"}}],"error":{"code":"insufficient_quota","message":"quota"}}"""
        val attempts = mutableListOf<String>()
        val provider = java.util.UUID.randomUUID().toString()
        val picker = KeyRoulette.default()
        try {
            val chunks = streamWithOrderedKeyFailover(
                ApiKeyPoolMode.ORDERED_FAILOVER, "A,B", provider, picker,
            ) { key ->
                flow {
                    attempts.add(key)
                    val decoder = ChatCompletionsStreamDecoder()
                    for (data in listOf(frame, "[DONE]")) {
                        decoder.accept(SseEvent(data = data)).chunks.forEach { emit(it) }
                    }
                }
            }.toList()
            assertEquals(listOf("A"), attempts)
            assertEquals("keep", chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        } finally {
            picker.clearCooldowns(provider)
        }
    }

    @Test fun codeOnlyStreamQuotaAllowsBackupAndCoolsForFiveMinutes() {
        streamFailures("""{"error":{"code":"insufficient_quota"}}""").forEach {
            assertTrue(it.isKeyFailoverQuotaFailure())
            assertEquals(300_000L, it.resolveKeyFailoverCooldownMs())
        }
    }

    @Test fun embeddedAuthStatusOverridesQuotaCode() {
        for (field in listOf(""""status":401""", """"status_code":403""")) {
            val body = """{"error":{"code":"insufficient_quota",$field}}"""
            response(200, body).use {
                val error = Json.parseToJsonElement(body).jsonObject.embeddedHttp200ErrorOrNull(it)
                assertFalse(requireNotNull(error).isKeyFailoverQuotaFailure())
            }
        }
    }

    @Test fun streamAuthStatusOverridesQuotaCode() {
        streamFailures("""{"error":{"code":"insufficient_quota","status":401,"message":"no"}}""").forEach {
            assertFalse(it.isKeyFailoverQuotaFailure())
        }
    }

    @Test fun gateway429WithoutMessageKeepsCredential() {
        response(429, """{"error":{"type":"stiller_gateway_error","code":"insufficient_quota"}}""").use {
            val error = openAIStreamFailure(null, it)
            assertTrue(error is HttpException)
            assertFalse(error.isKeyFailoverQuotaFailure())
        }
    }
}
