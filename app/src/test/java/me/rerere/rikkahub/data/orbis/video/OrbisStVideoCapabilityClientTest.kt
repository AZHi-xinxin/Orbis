package me.rerere.rikkahub.data.orbis.video

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class OrbisStVideoCapabilityClientTest {

    private var server: HttpServer? = null

    @Before
    fun setUp() {
        OrbisStVideoCapabilityClient.clearCacheForTesting()
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
        OrbisStVideoCapabilityClient.clearCacheForTesting()
    }

    @Test
    fun `authenticated models endpoint discovers openai and zenmux st-video aliases independently and caches`() = runTest {
        val requests = AtomicInteger(0)
        val seenAuth = AtomicReference<String?>()
        val responseBody = AtomicReference(
            """
            {
              "object": "list",
              "data": [
                {
                  "id": "gpt-6.3-astra",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "responses_video_read",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "zenmux-gpt-6.3-astra",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "responses_video_read",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "gemini-3.8-flash-st",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "google_inline_video",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "gemini-4-argon-st",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "google_inline_video",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "unknown-mode-video",
                  "st_video": {
                    "contract": "st-video/1",
                    "mode": "google_file_api",
                    "mime_types": ["video/mp4"],
                    "max_bytes": 14680064,
                    "max_duration_ms": 60000,
                    "max_pixels": 2073600,
                    "max_per_turn": 1,
                    "audio": true
                  }
                },
                {
                  "id": "deepseek-v4",
                  "object": "model"
                }
              ]
            }
            """.trimIndent()
        )
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/v1/models") { exchange ->
            requests.incrementAndGet()
            seenAuth.set(exchange.requestHeaders.getFirst("Authorization"))
            val bytes = responseBody.get().toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        srv.start()
        server = srv

        val baseUrl = "http://127.0.0.1:${srv.address.port}/v1"
        val openAiAstra = Model(modelId = "gpt-6.3-astra")
        val zenmuxAstra = Model(modelId = "zenmux-gpt-6.3-astra")
        val geminiFlashSt = Model(modelId = "gemini-3.8-flash-st")
        val geminiArgonSt = Model(modelId = "gemini-4-argon-st")
        val unknownModeModel = Model(modelId = "unknown-mode-video")
        val deepseek = Model(modelId = "deepseek-v4")
        val stProvider = ProviderSetting.OpenAI(
            apiKey = "st-secret-token-123",
            baseUrl = baseUrl,
            useResponseApi = false,
            models = listOf(openAiAstra, zenmuxAstra, geminiFlashSt, geminiArgonSt, unknownModeModel, deepseek),
        )

        val client = OkHttpClient()
        val cap1 = OrbisStVideoCapabilityClient.resolveCapability(client, stProvider, openAiAstra)
        assertNotNull(cap1)
        assertEquals("st-video/1", cap1!!.contract)
        assertEquals("responses_video_read", cap1.mode)
        assertTrue(cap1.isResponsesVideoRead)
        assertFalse(cap1.isGoogleInlineVideo)
        assertEquals("Bearer st-secret-token-123", seenAuth.get())
        assertEquals(1, requests.get())

        // Second responses_video_read alias hits same 30s directory cache
        val cap2 = OrbisStVideoCapabilityClient.resolveCapability(client, stProvider, zenmuxAstra)
        assertNotNull(cap2)
        assertTrue(cap2!!.isResponsesVideoRead)
        assertEquals(1, requests.get())

        // ST -> Google inline video aliases resolve with google_inline_video mode
        val capGeminiFlash = OrbisStVideoCapabilityClient.resolveCapability(client, stProvider, geminiFlashSt)
        assertNotNull(capGeminiFlash)
        assertEquals("google_inline_video", capGeminiFlash!!.mode)
        assertTrue(capGeminiFlash.isGoogleInlineVideo)
        assertFalse(capGeminiFlash.isResponsesVideoRead)
        val capGeminiArgon = OrbisStVideoCapabilityClient.resolveCapability(client, stProvider, geminiArgonSt)
        assertNotNull(capGeminiArgon)
        assertTrue(capGeminiArgon!!.isGoogleInlineVideo)
        assertEquals(1, requests.get())

        // Unknown mode and undeclared sibling alias fail closed to null (never guess)
        assertNull(OrbisStVideoCapabilityClient.resolveCapability(client, stProvider, unknownModeModel))
        assertNull(OrbisStVideoCapabilityClient.resolveCapability(client, stProvider, deepseek))
        assertEquals(1, requests.get())

        // forceRefresh re-queries live /v1/models
        responseBody.set("""{"object":"list","data":[{"id":"gpt-6.3-astra"}]}""")
        assertNull(OrbisStVideoCapabilityClient.resolveCapability(client, stProvider, openAiAstra, forceRefresh = true))
        assertEquals(2, requests.get())
    }

    @Test
    fun `direct openai responses api and non-200 or redirect fail closed`() = runTest {
        val requests = AtomicInteger(0)
        val srv = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        srv.createContext("/v1/models") { exchange ->
            requests.incrementAndGet()
            exchange.responseHeaders.add("Location", "http://127.0.0.1:${srv.address.port}/other")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        srv.start()
        server = srv

        val model = Model(modelId = "gpt-6.3-astra")
        val directOpenAi = ProviderSetting.OpenAI(
            apiKey = "sk-direct",
            baseUrl = "https://api.openai.com/v1",
            useResponseApi = false,
        )
        val responsesProvider = ProviderSetting.OpenAI(
            apiKey = "st-key",
            baseUrl = "http://127.0.0.1:${srv.address.port}/v1",
            useResponseApi = true,
        )
        val googleProvider = ProviderSetting.Google(apiKey = "g-key")
        assertFalse(OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(directOpenAi, model))
        assertFalse(OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(responsesProvider, model))
        assertFalse(OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(googleProvider, model))

        val client = OkHttpClient()
        assertNull(OrbisStVideoCapabilityClient.resolveCapability(client, directOpenAi, model))
        assertNull(OrbisStVideoCapabilityClient.resolveCapability(client, responsesProvider, model))
        assertEquals(0, requests.get())

        // Redirect on ST Chat Completions route fails closed without following
        val stRedirect = responsesProvider.copy(useResponseApi = false)
        assertTrue(OrbisStVideoCapabilityClient.isEligibleStOpenAiRoute(stRedirect, model))
        assertNull(OrbisStVideoCapabilityClient.resolveCapability(client, stRedirect, model))
        assertEquals(1, requests.get())
    }
}
