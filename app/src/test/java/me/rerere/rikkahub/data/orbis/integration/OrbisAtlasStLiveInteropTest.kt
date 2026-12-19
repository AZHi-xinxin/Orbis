package me.rerere.rikkahub.data.orbis.integration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.data.orbis.spectrumPayload
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Env-gated real wire interop test against a live loopback ST 1.0.10+l132 gateway (e.g. st_fixture.py).
 * Skipped in normal offline JVM runs unless ORBIS_ST_ATLAS_FIXTURE_URL & ORBIS_ST_ATLAS_FIXTURE_KEY are set.
 */
class OrbisAtlasStLiveInteropTest {
    private class MemConn : OrbisConnectionPersistence {
        var saved: String? = null
        override suspend fun read(): String? = saved
        override suspend fun write(value: String?) { saved = value }
    }

    private class MemSummary : OrbisAtlasSummaryPersistence {
        var value: String? = null
        var aad: ByteArray? = null
        override suspend fun hasStored(): Boolean = value != null
        override suspend fun read(aad: ByteArray): String? {
            if (value == null) return null
            check(this.aad != null && this.aad!!.contentEquals(aad)) { "AAD mismatch" }
            return value
        }
        override suspend fun write(aad: ByteArray, value: String) {
            this.aad = aad.copyOf()
            this.value = value
        }
        override suspend fun clear() {
            value = null
            aad = null
        }
    }

    @Test fun fullBootstrapSnapshotSummaryAndRevokeAgainstLiveStFixture() = runBlocking {
        val url = System.getenv("ORBIS_ST_ATLAS_FIXTURE_URL")?.trim().orEmpty()
        val key = System.getenv("ORBIS_ST_ATLAS_FIXTURE_KEY")?.trim().orEmpty()
        assumeTrue("Live ST fixture env vars not set", url.isNotEmpty() && key.isNotEmpty())

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val atlasStore = OrbisConnectionStore(MemConn(), scope)
            val bootstrapStore = OrbisAtlasBootstrapStore(MemConn(), atlasStore, OrbisAtlasBootstrapClient(), scope)
            val summaryMem = MemSummary()
            val atlasClient = OrbisAtlasClient()
            val summaryStore = OrbisAtlasSummaryStore(
                summaryMem,
                atlasClient,
                { bootstrapStore.activeSummaryBinding() },
                scope,
            )
            atlasStore.accessAllowed = { bootstrapStore.state.value.readAllowed }
            bootstrapStore.onGrantInvalidated = { summaryStore.clearOnGrantChange() }
            bootstrapStore.onStateChanged = { summaryStore.reload() }

            val provider = ProviderSetting.OpenAI(name = "Live ST Fixture", apiKey = key, baseUrl = url)
            assertTrue("Bootstrap connect failed: ${bootstrapStore.state.value.error}",
                withTimeout(10_000) { bootstrapStore.connect(provider.id.toString()) { listOf(provider) } })
            assertEquals(OrbisAtlasBootstrapPhase.ACTIVE, bootstrapStore.state.value.phase)
            assertFalse("Summary must default OFF", summaryStore.state.value.enabled)

            // Fetch real snapshot & verify spectrumPayload projection
            val cred = checkNotNull(atlasStore.readCredential())
            val snapshot = withTimeout(10_000) { atlasClient.load(cred) }
            assertTrue("Expected non-empty fixture snapshot", snapshot.stars.isNotEmpty())
            val payload = spectrumPayload(snapshot)
            assertTrue(payload.contains("\"nodes\":[") && payload.contains("\"links\":["))

            // Wrong gateway key -> 401 unauthorized, nothing persisted
            val badKey = "wrong-gateway-key-" + "x".repeat(32)
            assertFalse(withTimeout(10_000) { summaryStore.enableWithKey(badKey) })
            assertFalse(summaryStore.state.value.enabled)
            assertNull(summaryMem.value)
            assertTrue(summaryStore.state.value.error!!.contains("摘要授权未通过"))

            // Real gateway key via provider -> probe 00..00 succeeds, encrypted proof saved
            assertTrue("Summary enable failed: ${summaryStore.state.value.error}",
                withTimeout(10_000) { summaryStore.enableWithProvider(provider.id.toString()) { listOf(provider) } })
            assertTrue(summaryStore.state.value.enabled)
            assertNotNull(summaryMem.value)
            val savedProof = summaryMem.value!!

            // Query every star in the snapshot; fixture seeds emotion summary + other stars
            val rev = atlasStore.state.value.revision
            val lines = snapshot.stars.map { star ->
                val res = withTimeout(10_000) { summaryStore.fetchSummary(rev, star.id) }
                assertTrue("Unexpected lookup result for ${star.type}: $res", res is OrbisAtlasSummaryLookupResult.Loaded)
                star.type to (res as OrbisAtlasSummaryLookupResult.Loaded).line
            }
            assertTrue("Expected seeded emotion summary line in $lines",
                lines.any { (type, line) -> type == "情感" && line == "那年初雪，让陌生的小城有了家的温度。" })

            // Non-existent star id -> Loaded(null)
            val missingId = "f".repeat(64)
            assertEquals(
                OrbisAtlasSummaryLookupResult.Loaded(null),
                withTimeout(10_000) { summaryStore.fetchSummary(rev, missingId) },
            )

            // Disable clears stored proof
            assertTrue(summaryStore.disable())
            assertFalse(summaryStore.state.value.enabled)
            assertNull(summaryMem.value)

            // Re-enable then revoke device grant -> summary auto-wiped & remote token rejected
            assertTrue(withTimeout(10_000) { summaryStore.enableWithKey(key) })
            assertNotNull(summaryMem.value)
            assertTrue(withTimeout(10_000) { bootstrapStore.revoke() })
            assertEquals(OrbisAtlasBootstrapPhase.REVOKED, bootstrapStore.state.value.phase)
            assertFalse(summaryStore.state.value.enabled)
            assertNull(summaryMem.value)

            // Post-revoke direct summary request with old device token must fail 401 unauthorized
            val postRevokeErr = runCatching {
                withTimeout(10_000) { atlasClient.loadSummary(cred.baseUrl, cred.token, savedProof, snapshot.stars.first().id) }
            }.exceptionOrNull()
            assertTrue("Expected 401 after revoke, got $postRevokeErr", postRevokeErr is OrbisAtlasSummaryException)
            assertEquals("unauthorized", (postRevokeErr as OrbisAtlasSummaryException).reason)
        } finally {
            scope.cancel()
        }
    }
}
