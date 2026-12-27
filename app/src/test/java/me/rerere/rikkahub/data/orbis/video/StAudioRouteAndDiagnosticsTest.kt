package me.rerere.rikkahub.data.orbis.video

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.model.ChatAudioRoute
import me.rerere.rikkahub.data.model.ChatVideoAttachmentMeta
import me.rerere.rikkahub.data.model.ChatVideoDeliveryMode
import me.rerere.rikkahub.data.model.OrbisChatVideoTurn
import me.rerere.rikkahub.data.model.PreparedChatVideoTurnResult
import me.rerere.rikkahub.data.model.chatAudioRoute
import me.rerere.rikkahub.data.model.resolveChatVideoDeliveryPlan
import me.rerere.rikkahub.data.orbis.diagnostics.diagnosticCode
import me.rerere.rikkahub.data.orbis.diagnostics.diagnosticCodes
import me.rerere.rikkahub.data.orbis.diagnostics.diagnosticFailure
import me.rerere.rikkahub.data.orbis.selectGomokuModel
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class StAudioRouteAndDiagnosticsTest {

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
    fun `resolveAudioEnabled shares GET v1 models cache with st_video and preserves tri-state`() = runTest {
        val hits = AtomicInteger(0)
        val body = """
            {
              "object": "list",
              "data": [
                {
                  "id": "gemini-3.8-flash",
                  "st_audio": { "enabled": true },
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
                  "id": "relay-gemini",
                  "st_audio": { "enabled": false }
                },
                {
                  "id": "legacy-route"
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v1/models") { exchange ->
            hits.incrementAndGet()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.start()
        server = http

        val provider = ProviderSetting.OpenAI(
            name = "ST",
            enabled = true,
            baseUrl = "http://127.0.0.1:${http.address.port}/v1",
            apiKey = "st-test-key",
        )
        val client = OkHttpClient()
        val allowedModel = Model(modelId = "gemini-3.8-flash", displayName = "Gemini")
        val blockedModel = Model(modelId = "relay-gemini", displayName = "Relay Gemini")
        val legacyModel = Model(modelId = "legacy-route", displayName = "Legacy")

        assertEquals(true, OrbisStVideoCapabilityClient.resolveAudioEnabled(client, provider, allowedModel))
        assertEquals(false, OrbisStVideoCapabilityClient.resolveAudioEnabled(client, provider, blockedModel))
        assertNull(OrbisStVideoCapabilityClient.resolveAudioEnabled(client, provider, legacyModel))
        assertNotNull(OrbisStVideoCapabilityClient.resolveCapability(client, provider, allowedModel))
        // All four queries must reuse the single cached GET /v1/models response.
        assertEquals(1, hits.get())
    }

    @Test
    fun `chatAudioRoute falls back to analysis or text when stAudioEnabled is false and keeps legacy behavior when null`() {
        val openAiProvider = ProviderSetting.OpenAI(
            name = "ST",
            enabled = true,
            baseUrl = "http://127.0.0.1:18905/v1",
            apiKey = "st-key",
        )
        val googleProvider = ProviderSetting.Google(
            name = "Google",
            enabled = true,
            apiKey = "g-key",
        )
        val audioModel = Model(
            modelId = "relay-gemini",
            displayName = "Relay Gemini",
            supportsAudioInput = true,
        )
        val assistantWithAnalysis = Assistant(
            name = "Test",
            orbisNativeAudioInputEnabled = true,
            orbisAudioAnalysisEnabled = true,
        )
        val assistantTextOnlyFallback = Assistant(
            name = "Test",
            orbisNativeAudioInputEnabled = true,
            orbisAudioAnalysisEnabled = false,
        )

        // Legacy ST / missing field (null) and explicit true keep NATIVE.
        assertEquals(ChatAudioRoute.NATIVE, assistantWithAnalysis.chatAudioRoute(audioModel, openAiProvider, stAudioEnabled = null))
        assertEquals(ChatAudioRoute.NATIVE, assistantWithAnalysis.chatAudioRoute(audioModel, openAiProvider, stAudioEnabled = true))

        // Explicit st_audio.enabled == false routes cleanly to ANALYSIS or TEXT.
        assertEquals(ChatAudioRoute.ANALYSIS, assistantWithAnalysis.chatAudioRoute(audioModel, openAiProvider, stAudioEnabled = false))
        assertEquals(ChatAudioRoute.TEXT, assistantTextOnlyFallback.chatAudioRoute(audioModel, openAiProvider, stAudioEnabled = false))

        // Direct Google provider is unaffected by OpenAI/ST st_audio flag.
        assertEquals(ChatAudioRoute.NATIVE, assistantWithAnalysis.chatAudioRoute(audioModel, googleProvider, stAudioEnabled = false))
    }

    @Test
    fun `resolveStAudioEnabledOnce freezes null result across tool continuations without re-querying`() = runTest {
        val turn = OrbisChatVideoTurn { _, _ -> PreparedChatVideoTurnResult.Skipped("unused") }
        val calls = AtomicInteger(0)
        val resolve: suspend () -> Boolean? = {
            if (calls.incrementAndGet() == 1) null else false
        }

        // Emulate GenerationLoop's explicit null check (not `?:`) so a legacy/timeout null
        // stays frozen for the entire turn and never fires a second probe or flips mid-turn.
        val first = if (turn != null) turn.resolveStAudioEnabledOnce(resolve) else resolve()
        val second = if (turn != null) turn.resolveStAudioEnabledOnce(resolve) else resolve()

        assertNull(first)
        assertNull(second)
        assertEquals(1, calls.get())
    }

    @Test
    fun `self-check diagnostics preserve exact ST native audio error codes instead of generic 400`() {
        val stAudioCodes = listOf(
            "input_audio_unsupported_route" to 400,
            "input_audio_text_required" to 400,
            "multiple_input_audio_parts" to 400,
            "invalid_input_audio" to 400,
            "input_audio_too_large" to 413,
            "input_audio_continuation_mismatch" to 409,
        )
        for ((code, status) in stAudioCodes) {
            assertTrue("diagnosticCodes must explain $code", diagnosticCodes[code]?.isNotBlank() == true)
            val event = diagnosticFailure(
                HttpException(
                    message = "HTTP $status: $code",
                    code = code,
                    errorType = "stiller_gateway_error",
                    httpStatus = status,
                )
            )
            assertEquals(code, event.code)
            assertEquals(status, event.httpStatus)
            assertEquals("http_response", event.phase)
            assertEquals(code, diagnosticCode("HTTP $status: $code"))
        }
    }

    @Test
    fun `gemini-4-argon-vertex-eu ST models contract enables native audio, google_inline_video with sound, and auxiliary alias`() = runTest {
        val modelId = "gemini-4-argon-vertex-eu"
        val auxId = "$modelId--auxiliary-no-memory"
        val body = """
            {
              "object": "list",
              "data": [
                {
                  "id": "$modelId",
                  "st_audio": { "enabled": true },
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
                  "id": "$auxId",
                  "st_audio": { "enabled": false }
                }
              ]
            }
        """.trimIndent().toByteArray(Charsets.UTF_8)

        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/v1/models") { exchange ->
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        http.start()
        server = http

        val baseProvider = ProviderSetting.OpenAI(
            name = "ST",
            enabled = true,
            baseUrl = "http://127.0.0.1:${http.address.port}/v1",
            apiKey = "st-test-key",
        )
        val client = OkHttpClient()

        // 1. Model directory discovery auto-populates supportsAudioInput from st_audio.enabled
        val discovered = OpenAIProvider(client).listModels(baseProvider)
        val mainDiscovered = discovered.single { it.modelId == modelId }
        val auxDiscovered = discovered.single { it.modelId == auxId }
        assertTrue(mainDiscovered.supportsAudioInput)
        assertEquals(false, auxDiscovered.supportsAudioInput)

        val argonModel = mainDiscovered.copy(
            inputModalities = listOf(Modality.TEXT, Modality.IMAGE),
            abilities = listOf(ModelAbility.TOOL, ModelAbility.REASONING),
        )
        val provider = baseProvider.copy(models = listOf(argonModel, auxDiscovered))

        // 2. Native voice / audio route via ST st_audio.enabled == true
        val stAudioEnabled = OrbisStVideoCapabilityClient.resolveAudioEnabled(client, provider, argonModel)
        assertEquals(true, stAudioEnabled)
        val assistant = Assistant(
            name = "Test",
            orbisNativeAudioInputEnabled = true,
            orbisAudioAnalysisEnabled = true,
        )
        assertEquals(ChatAudioRoute.NATIVE, assistant.chatAudioRoute(argonModel, provider, stAudioEnabled))

        // 3. Video WITH sound routes to ST_GOOGLE_INLINE_VIDEO (never falls into non-native audio-analysis double-billing)
        val stVideoCap = OrbisStVideoCapabilityClient.resolveCapability(client, provider, argonModel)
        assertNotNull(stVideoCap)
        assertEquals("google_inline_video", stVideoCap!!.mode)
        assertTrue(stVideoCap.audio)

        val meta = ChatVideoAttachmentMeta(
            videoRef = "vid_argon_eu",
            durationMs = 15_000L,
            startMs = 0L,
            endMs = 15_000L,
            hasAudio = true,
            fileSizeBytes = 4L * 1024L * 1024L,
            mimeType = "video/mp4",
            preferNativeWhenSupported = true,
            width = 1280,
            height = 720,
            confirmedStVideoMode = "google_inline_video",
            confirmedStVideoModelId = modelId,
        )
        val plan = resolveChatVideoDeliveryPlan(
            model = argonModel,
            provider = provider,
            settings = Settings(providers = listOf(provider)),
            assistant = assistant,
            meta = meta,
            stVideoCapability = stVideoCap,
            requirePreviewConfirmationForSt = true,
        )
        assertEquals(ChatVideoDeliveryMode.ST_GOOGLE_INLINE_VIDEO, plan.mode)
        assertTrue("Expected audio badge, got: ${plan.badgeText}", plan.badgeText.contains("含音轨"))
        assertNull(plan.oversizeNativeWarning)

        // 4. Auxiliary no-memory alias selection stays matched to the same ST provider
        val selectedAux = selectGomokuModel(argonModel, listOf(provider))
        assertEquals(auxId, selectedAux.modelId)
    }
}
