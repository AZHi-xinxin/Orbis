package me.rerere.ai.util

import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.TextGenerationParams
import org.junit.Assert.*
import org.junit.Test

class OrbisSourceHeadersTest {
    @Test fun interactiveWindowHasStableLabels() {
        val p = TextGenerationParams(Model(modelId = "test"), orbisConversationId = "same-window")
        assertEquals("orbis:same-window", p.orbisSourceHeaders()["X-ST-Thread-ID"])
        assertEquals("orbis-dev", p.orbisSourceHeaders()["X-ST-Client-ID"])
        assertNotEquals(p.orbisSourceHeaders()["X-ST-Thread-ID"], p.copy(orbisConversationId = "new").orbisSourceHeaders()["X-ST-Thread-ID"])
    }
    @Test fun conflictingStaticHeadersCannotSpoofWindow() {
        val p = TextGenerationParams(Model(), orbisConversationId = "actual", customHeaders = listOf(
            CustomHeader("x-st-thread-id", "wrong"), CustomHeader("X-Session-ID", "also-wrong"), CustomHeader("custom", "kept")))
        assertEquals(listOf("orbis:actual"), p.orbisSourceHeaders().values("X-ST-Thread-ID"))
        assertNull(p.orbisSourceHeaders()["X-Session-ID"])
        assertEquals("kept", p.orbisSourceHeaders()["custom"])
    }
    @Test fun auxiliaryAndMissingOrInvalidSourceHaveNoWindow() {
        val p = TextGenerationParams(Model(), sessionId = "vendor-session", customHeaders = listOf(CustomHeader("X-ST-Client-ID", "bad")))
        assertNull(p.orbisSourceHeaders()["X-ST-Thread-ID"])
        assertNull(p.orbisSourceHeaders()["X-ST-Client-ID"])
        assertNull(p.copy(orbisConversationId = "a\nb").orbisSourceHeaders()["X-ST-Thread-ID"])
        assertNull(p.copy(model = Model(modelId = "m--auxiliary-no-memory"), orbisConversationId = "valid").orbisSourceHeaders()["X-ST-Thread-ID"])
    }
    @Test fun eachRequestHasANewHostOwnedIdNotAUserOverride() {
        val params = TextGenerationParams(Model(), orbisConversationId = "window", customHeaders = listOf(
            CustomHeader("X-ST-Request-ID", "forged"), CustomHeader("x-st-request-id", "also-forged")))
        val first = params.orbisSourceHeaders()
        val second = params.orbisSourceHeaders()
        assertTrue(first["X-ST-Request-ID"]!!.matches(Regex("[0-9a-f]{32}")))
        assertEquals(1, first.values("X-ST-Request-ID").size)
        assertNotEquals(first["X-ST-Request-ID"], second["X-ST-Request-ID"])
        assertNull(params.copy(orbisConversationId = null).orbisSourceHeaders()["X-ST-Request-ID"])
    }

    @Test fun turnStepAndWakeSourceHeadersAreSentAndValidatedWithoutSpoofing() {
        val params = TextGenerationParams(
            model = Model(modelId = "gemini-4-argon"),
            orbisConversationId = "win-1",
            orbisTurnId = "550e8400-e29b-41d4-a716-446655440000",
            orbisStepIndex = 1,
            orbisWakeSource = "geofence",
            customHeaders = listOf(
                CustomHeader("X-Orbis-Turn-ID", "forged-turn"),
                CustomHeader("X-Orbis-Step-Index", "99"),
                CustomHeader("X-Orbis-Wake-Source", "human"),
            ),
        )
        val headers = params.orbisSourceHeaders()
        assertEquals("550e8400-e29b-41d4-a716-446655440000", headers["X-Orbis-Turn-ID"])
        assertEquals("1", headers["X-Orbis-Step-Index"])
        assertEquals("geofence", headers["X-Orbis-Wake-Source"])
        assertEquals(1, headers.values("X-Orbis-Turn-ID").size)
        assertEquals(1, headers.values("X-Orbis-Step-Index").size)
        assertEquals(1, headers.values("X-Orbis-Wake-Source").size)

        val invalidWake = params.copy(orbisWakeSource = "unknown_source", orbisStepIndex = -1).orbisSourceHeaders()
        assertNull(invalidWake["X-Orbis-Wake-Source"])
        assertNull(invalidWake["X-Orbis-Step-Index"])

        val noThread = params.copy(orbisConversationId = null).orbisSourceHeaders()
        assertNull(noThread["X-Orbis-Turn-ID"])
        assertNull(noThread["X-Orbis-Step-Index"])
        assertNull(noThread["X-Orbis-Wake-Source"])
    }

    @Test fun stAutoMemoryOffHeaderSentOnlyWhenOptedInAndCannotBeSpoofed() {
        val defaultParams = TextGenerationParams(
            model = Model(modelId = "deepseek-chat"),
            orbisConversationId = "win-voice-1",
            orbisWakeSource = "voice",
            customHeaders = listOf(
                CustomHeader("X-ST-Auto-Memory", "off"),
                CustomHeader("x-st-auto-memory", "forged"),
            ),
        )
        val defaultHeaders = defaultParams.orbisSourceHeaders()
        assertNull(defaultHeaders["X-ST-Auto-Memory"])
        assertEquals("orbis:win-voice-1", defaultHeaders["X-ST-Thread-ID"])
        assertEquals("voice", defaultHeaders["X-Orbis-Wake-Source"])

        val fastHeaders = defaultParams.copy(skipStAutoMemory = true).orbisSourceHeaders()
        assertEquals(listOf("off"), fastHeaders.values("X-ST-Auto-Memory"))
        assertEquals("orbis:win-voice-1", fastHeaders["X-ST-Thread-ID"])
        assertEquals("orbis-dev", fastHeaders["X-ST-Client-ID"])
        assertTrue(fastHeaders["X-ST-Request-ID"]!!.matches(Regex("[0-9a-f]{32}")))

        // Auxiliary no-memory models and missing conversation IDs never emit the header.
        val auxHeaders = defaultParams.copy(
            model = Model(modelId = "helper--auxiliary-no-memory"),
            skipStAutoMemory = true,
        ).orbisSourceHeaders()
        assertNull(auxHeaders["X-ST-Auto-Memory"])
        assertNull(defaultParams.copy(orbisConversationId = null, skipStAutoMemory = true).orbisSourceHeaders()["X-ST-Auto-Memory"])
    }

    @Test fun parseStUsageIdHeaderRequiresExact32LowercaseHex() {
        val valid = "0123456789abcdef0123456789abcdef"
        assertEquals(valid, parseStUsageIdHeader(valid))
        assertEquals(valid, parseStUsageIdHeader("  $valid  "))
        assertNull(parseStUsageIdHeader(null))
        assertNull(parseStUsageIdHeader("0123456789ABCDEF0123456789ABCDEF"))
        assertNull(parseStUsageIdHeader("req00000000000000000000000000001"))
        assertNull(parseStUsageIdHeader("short"))
    }
}
