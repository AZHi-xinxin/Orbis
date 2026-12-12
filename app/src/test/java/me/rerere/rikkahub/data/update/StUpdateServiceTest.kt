package me.rerere.rikkahub.data.update

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference

class StUpdateServiceTest {

    private class MemoryStore : StUpdateStore {
        override var lastAttemptAt: Long = 0L
        override var dismissedTag: String? = null
    }

    @Test
    fun healthUrlDerivationNormalizesPathsAndSkipsCommercialHosts() {
        assertEquals(
            "http://127.0.0.1:18905/health",
            stHealthUrlFromProviderBaseUrl("http://127.0.0.1:18905/v1"),
        )
        assertEquals(
            "https://my-vps.ts.net:18905/health",
            stHealthUrlFromProviderBaseUrl("https://my-vps.ts.net:18905/v1/"),
        )
        assertEquals(
            "https://example.com/st/health",
            stHealthUrlFromProviderBaseUrl("https://example.com/st/v1/chat/completions"),
        )
        assertEquals(
            "http://127.0.0.1:18796/health",
            stHealthUrlFromProviderBaseUrl("http://127.0.0.1:18796"),
        )
        assertNull(stHealthUrlFromProviderBaseUrl("https://api.openai.com/v1"))
        assertNull(stHealthUrlFromProviderBaseUrl("https://api.deepseek.com/v1"))
        assertNull(stHealthUrlFromProviderBaseUrl("https://generativelanguage.googleapis.com/v1beta"))
        assertNull(stHealthUrlFromProviderBaseUrl("ftp://127.0.0.1:18905/v1"))
        assertNull(stHealthUrlFromProviderBaseUrl("https://user:pass@example.com/v1"))
    }

    @Test
    fun versionComparisonHandlesNormalAndLegacyGateways() {
        assertTrue(stVersionIsNewer("v1.0.3", "1.0.2"))
        assertTrue(stVersionIsNewer("1.1.0", "1.0.9"))
        assertFalse(stVersionIsNewer("v1.0.3", "1.0.3"))
        assertFalse(stVersionIsNewer("v1.0.2", "1.0.3"))
        // Legacy ST gateway (<=1.0.2, no version field) only triggers once >=1.0.3 is published
        assertFalse(stVersionIsNewer("v1.0.2", null))
        assertTrue(stVersionIsNewer("v1.0.3", null))
    }

    @Test
    fun parseHealthRejectsNonStAndDetectsLegacyPre103() {
        val modern = parseStHealthResponse("""{"ok":true,"service":"stillerbrain-gateway","version":"1.0.3"}""")
        assertNotNull(modern)
        assertEquals("1.0.3", modern!!.version)
        assertFalse(modern.legacyPre103)

        val legacy = parseStHealthResponse("""{"ok":true,"service":"stillerbrain-gateway","display_name":"StillerBrain 网关"}""")
        assertNotNull(legacy)
        assertNull(legacy!!.version)
        assertTrue(legacy.legacyPre103)

        assertNull(parseStHealthResponse("""{"ok":true,"service":"some-other-proxy","version":"1.0.0"}"""))
        assertNull(parseStHealthResponse("""{"ok":false,"service":"stillerbrain-gateway","version":"1.0.3"}"""))
        assertNull(parseStHealthResponse("not-json"))
    }

    @Test
    fun parseReleaseValidatesOfficialStRepositoryAndRejectsDrafts() {
        val valid = parseStLatestRelease(
            """{"id":1,"tag_name":"v1.0.3","name":"ST 1.0.3","body":"新增一键更新","html_url":"https://github.com/AZHi-xinxin/StillerBrain/releases/tag/v1.0.3","draft":false,"prerelease":false}"""
        )
        assertNotNull(valid)
        assertEquals("v1.0.3", valid!!.tag)

        assertNull(parseStLatestRelease(
            """{"id":2,"tag_name":"v1.0.4","html_url":"https://github.com/AZHi-xinxin/StillerBrain/releases/tag/v1.0.4","draft":true,"prerelease":false}"""
        ))
        assertNull(parseStLatestRelease(
            """{"id":3,"tag_name":"v1.0.4","html_url":"https://evil.example/releases/tag/v1.0.4","draft":false,"prerelease":false}"""
        ))
    }

    @Test
    fun endToEndLoopbackCheckProbesWithoutAuthThrottlesAndTracksDismissal() = runBlocking {
        val capturedAuth = AtomicReference<String?>("UNTOUCHED")
        val releaseHits = AtomicReference(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/st-modern/health") { ex ->
            capturedAuth.set(ex.requestHeaders.getFirst("Authorization"))
            val body = """{"ok":true,"service":"stillerbrain-gateway","version":"1.0.3"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/st-legacy/health") { ex ->
            val body = """{"ok":true,"service":"stillerbrain-gateway","display_name":"StillerBrain 网关"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/not-st/health") { ex ->
            val body = """{"status":"ok"}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/releases/latest") { ex ->
            releaseHits.set(releaseHits.get() + 1)
            val body = """{"id":42,"tag_name":"v1.0.4","name":"StillerBrain 1.0.4","body":"更新说明正文","html_url":"https://github.com/AZHi-xinxin/StillerBrain/releases/tag/v1.0.4","draft":false,"prerelease":false}""".toByteArray()
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val providers = listOf(
                ProviderSetting.OpenAI(name = "阿止 ST", baseUrl = "$base/st-modern/v1", apiKey = "super-secret-never-sent"),
                ProviderSetting.OpenAI(name = "旧版 ST", baseUrl = "$base/st-legacy/v1", apiKey = "another-secret"),
                ProviderSetting.OpenAI(name = "普通中转", baseUrl = "$base/not-st/v1", apiKey = "proxy-secret"),
                ProviderSetting.OpenAI(name = "禁用 ST", baseUrl = "$base/st-modern/v1", enabled = false),
            )
            var now = 1_700_000_000_000L
            val store = MemoryStore()
            val service = StUpdateService(
                store = store,
                releaseApiUrl = "$base/releases/latest",
                clock = { now },
                userAgent = "Orbis-ST-Test/1.0",
            )

            // First check detects both modern (1.0.3) and legacy (pre-1.0.3) ST gateways, ignores non-ST & disabled
            val first = service.check(providers = providers, force = false)
            assertTrue(first.checked)
            assertTrue(first.updateAvailable)
            assertEquals(2, first.instances.size)
            assertEquals(2, first.outdatedInstances.size)
            assertTrue(first.hasLegacyOutdated)
            assertEquals("v1.0.4", first.latest?.tag)
            // Verify ZERO Authorization header leaked on /health probe
            assertNull(capturedAuth.get())
            assertEquals(1, releaseHits.get())

            // Second automatic check within 24h is throttled without hitting network
            now += 60_000L
            val throttled = service.check(providers = providers, force = false)
            assertFalse(throttled.checked)
            assertEquals(1, releaseHits.get())

            // Manual force=true bypasses 24h throttle
            val forced = service.check(providers = providers, force = true)
            assertTrue(forced.checked)
            assertTrue(forced.updateAvailable)
            assertEquals(2, releaseHits.get())

            // Dismissal tracks per-tag cleanly
            assertFalse(service.isDismissed("v1.0.4"))
            service.dismissReminder("v1.0.4")
            assertTrue(service.isDismissed("v1.0.4"))
            assertFalse(service.isDismissed("v1.0.5"))

            // Non-ST relay only: still records lastAttemptAt so automatic checks throttle to 24h
            val relayHits = AtomicReference(0)
            server.createContext("/relay-only/health") { ex ->
                relayHits.set(relayHits.get() + 1)
                val body = """{"status":"ok"}""".toByteArray()
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
            val relayStore = MemoryStore()
            val relayService = StUpdateService(
                store = relayStore,
                releaseApiUrl = "$base/releases/latest",
                clock = { now },
                userAgent = "Orbis-ST-Test/1.0",
            )
            val relayProviders = listOf(ProviderSetting.OpenAI(name = "普通中转", baseUrl = "$base/relay-only/v1"))
            assertFalse(relayService.check(providers = relayProviders, force = false).checked)
            assertEquals(1, relayHits.get())
            assertEquals(now, relayStore.lastAttemptAt)
            now += 60_000L
            assertFalse(relayService.check(providers = relayProviders, force = false).checked)
            assertEquals(1, relayHits.get())
            assertTrue(relayService.check(providers = relayProviders, force = true).checked)
            assertEquals(2, relayHits.get())
        } finally {
            server.stop(0)
        }
    }
}
