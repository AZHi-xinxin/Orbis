package me.rerere.rikkahub.data.orbis.integration

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.*
import org.junit.Test

/** Verifies default-off, encrypted AAD grant binding, old ST compatibility, disable, and revoke cleanup. */
class OrbisAtlasSummaryStoreTest {
    private val gatewayKey = "synthetic-gateway-secret-" + "g".repeat(40)
    private val starId = "a".repeat(64)

    /** Simulates AndroidKeyStore AES-GCM AAD verification strictly in memory. */
    private class AciMemoryPersistence : OrbisAtlasSummaryPersistence {
        var storedValue: String? = null
        var storedAad: ByteArray? = null
        var clearCalls = 0
        var corrupt = false
        var failWrite = false

        override suspend fun hasStored(): Boolean = storedValue != null
        override suspend fun read(aad: ByteArray): String? {
            if (storedValue == null) return null
            if (corrupt || storedAad == null || !storedAad!!.contentEquals(aad)) {
                error("AEADBadTagException")
            }
            return storedValue
        }
        override suspend fun write(aad: ByteArray, value: String) {
            if (failWrite) error("KeyStore write failure")
            storedAad = aad.copyOf()
            storedValue = value
        }
        override suspend fun clear() {
            clearCalls++
            storedValue = null
            storedAad = null
            corrupt = false
        }
    }

    private class MemoryConnPersistence : OrbisConnectionPersistence {
        var saved: String? = null
        override suspend fun read(): String? = saved
        override suspend fun write(value: String?) { saved = value }
    }

    private class FakeBootstrapTransport : AtlasBootstrapTransport {
        override suspend fun capability(root: String) {}
        override suspend fun register(
            source: AtlasBootstrapSource,
            requestId: String,
            deviceId: String,
            verifier: String,
        ): AtlasBootstrapRegistration = AtlasBootstrapRegistration("f".repeat(32), true)
        override suspend fun revoke(root: String, token: String, requestId: String) {}
    }

    private class FakeSummaryTransport : AtlasSummaryTransport {
        var authorizeCalls = 0
        var loadCalls = 0
        var authorizeError: OrbisAtlasSummaryException? = null
        var loadError: OrbisAtlasSummaryException? = null
        var nextLine: String? = "那年初雪，让陌生的小城有了家的温度。"
        var beforeAuthorizeReturn: suspend () -> Unit = {}
        var beforeLoadReturn: suspend () -> Unit = {}

        override suspend fun authorizeSummary(baseUrl: String, token: String, gatewayKey: String): String {
            authorizeCalls++
            val proof = computeAtlasSummaryProof(baseUrl, token, gatewayKey)
            beforeAuthorizeReturn()
            authorizeError?.let { throw it }
            return proof
        }

        override suspend fun loadSummary(baseUrl: String, token: String, proof: String, starId: String): String? {
            loadCalls++
            beforeLoadReturn()
            loadError?.let { throw it }
            return nextLine
        }
    }

    private class Harness : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val bootstrapMem = MemoryConnPersistence()
        val atlasMem = MemoryConnPersistence()
        val summaryMem = AciMemoryPersistence()
        val atlas = OrbisConnectionStore(atlasMem, scope)
        val bootstrapTransport = FakeBootstrapTransport()
        val summaryTransport = FakeSummaryTransport()
        var bootstrap = OrbisAtlasBootstrapStore(bootstrapMem, atlas, bootstrapTransport, scope)
        var summary = OrbisAtlasSummaryStore(summaryMem, summaryTransport, { bootstrap.activeSummaryBinding() }, scope)
        init { wire() }

        fun wire() {
            atlas.accessAllowed = { bootstrap.state.value.readAllowed }
            bootstrap.onGrantInvalidated = { summary.clearOnGrantChange() }
            bootstrap.onStateChanged = { summary.reload() }
        }

        fun restart() {
            bootstrap = OrbisAtlasBootstrapStore(bootstrapMem, atlas, bootstrapTransport, scope)
            summary = OrbisAtlasSummaryStore(summaryMem, summaryTransport, { bootstrap.activeSummaryBinding() }, scope)
            wire()
        }

        override fun close() { scope.cancel() }
    }

    private fun provider() = ProviderSetting.OpenAI(
        name = "Synthetic ST",
        apiKey = gatewayKey,
        baseUrl = "https://st.example.test/v1",
    )

    @Test fun summaryIsOffByDefaultWithZeroNetworkCallsAndSurvivesRestartAfterOptIn() = runBlocking {
        Harness().use { h ->
            val p = provider()
            assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
            assertTrue(h.summary.state.value.loaded)
            assertFalse(h.summary.state.value.enabled)
            assertFalse(h.summary.state.value.stored)
            assertEquals(0, h.summaryTransport.authorizeCalls)
            assertEquals(0, h.summaryTransport.loadCalls)

            // Explicit human opt-in using matching ST provider
            assertTrue(h.summary.enableWithProvider(p.id.toString()) { listOf(p) })
            assertEquals(1, h.summaryTransport.authorizeCalls)
            assertTrue(h.summary.state.value.enabled)
            assertTrue(h.summary.state.value.stored)
            assertNull(h.summary.state.value.error)
            // Never exposes proof or gateway key in public state
            assertFalse(h.summary.state.value.toString().contains(gatewayKey))
            assertFalse(h.summary.state.value.toString().contains(h.summaryMem.storedValue!!))

            // Restart reloads encrypted proof seamlessly with matching AAD
            h.restart()
            assertTrue(h.summary.state.value.enabled)
            assertTrue(h.summary.state.value.stored)
            assertEquals(1, h.summaryTransport.authorizeCalls)

            val rev = h.atlas.state.value.revision
            val res = h.summary.fetchSummary(rev, starId)
            assertEquals(OrbisAtlasSummaryLookupResult.Loaded("那年初雪，让陌生的小城有了家的温度。"), res)
        }
    }

    @Test fun oldSt404And405FailProbeCleanlyWithoutSavingOrBreakingAtlasGrant() = runBlocking {
        listOf(404, 405).forEach { _ ->
            Harness().use { h ->
                val p = provider()
                assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
                h.summaryTransport.authorizeError = OrbisAtlasSummaryException("unsupported")
                assertFalse(h.summary.enableWithKey(gatewayKey))
                assertFalse(h.summary.state.value.enabled)
                assertFalse(h.summary.state.value.stored)
                assertNull(h.summaryMem.storedValue)
                assertTrue(h.summary.state.value.error!!.contains("更新 ST"))
                // Original ST atlas grant remains completely active!
                assertEquals(OrbisAtlasBootstrapPhase.ACTIVE, h.bootstrap.state.value.phase)
                assertTrue(h.atlas.state.value.available)
            }
        }
    }

    @Test fun disableWipesEncryptedProofAndRevokeOrForgetClearsSummaryAutomatically() = runBlocking {
        // Explicit disable
        Harness().use { h ->
            val p = provider()
            assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
            assertTrue(h.summary.enableWithKey(gatewayKey))
            assertTrue(h.summary.disable())
            assertFalse(h.summary.state.value.enabled)
            assertFalse(h.summary.state.value.stored)
            assertNull(h.summaryMem.storedValue)
        }
        // Revoke clears summary proof automatically
        Harness().use { h ->
            val p = provider()
            assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
            assertTrue(h.summary.enableWithKey(gatewayKey))
            assertNotNull(h.summaryMem.storedValue)
            assertTrue(h.bootstrap.revoke())
            assertEquals(OrbisAtlasBootstrapPhase.REVOKED, h.bootstrap.state.value.phase)
            assertFalse(h.summary.state.value.enabled)
            assertFalse(h.summary.state.value.stored)
            assertNull(h.summaryMem.storedValue)
        }
        // Forget local clears summary proof automatically
        Harness().use { h ->
            val p = provider()
            assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
            assertTrue(h.summary.enableWithKey(gatewayKey))
            h.bootstrap.forgetLocal()
            assertEquals(OrbisAtlasBootstrapPhase.NONE, h.bootstrap.state.value.phase)
            assertFalse(h.summary.state.value.enabled)
            assertFalse(h.summary.state.value.stored)
            assertNull(h.summaryMem.storedValue)
        }
    }

    @Test fun pausingAtlasReadGatesSummaryOffWithoutErasingAndReenablingRestores() = runBlocking {
        Harness().use { h ->
            val p = provider()
            assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
            assertTrue(h.summary.enableWithKey(gatewayKey))
            assertTrue(h.bootstrap.setEnabled(false))
            assertFalse(h.summary.state.value.enabled)
            assertTrue(h.summary.state.value.stored)
            assertTrue(h.bootstrap.setEnabled(true))
            assertTrue(h.summary.state.value.enabled)
            assertTrue(h.summary.state.value.stored)
        }
    }

    @Test fun aadMismatchOrCorruptFileFailsClosedAndMidProbeProviderChangeAborts() = runBlocking {
        Harness().use { h ->
            val p = provider()
            assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
            assertTrue(h.summary.enableWithKey(gatewayKey))
            // Simulate tampered/mismatched encrypted file on reload
            h.summaryMem.corrupt = true
            h.summary.reload()
            assertFalse(h.summary.state.value.enabled)
            assertTrue(h.summary.state.value.stored)
            assertTrue(h.summary.state.value.unreadable)
            assertNotNull(h.summary.state.value.error)
            // Disable cleanly wipes corrupt entry
            assertTrue(h.summary.disable())
            assertFalse(h.summary.state.value.unreadable)
            assertFalse(h.summary.state.value.stored)

            // Provider modified mid-probe aborts without persisting
            var providers = listOf(p)
            h.summaryTransport.beforeAuthorizeReturn = {
                providers = listOf(p.copy(apiKey = "other-gateway-key-" + "x".repeat(40)))
            }
            assertFalse(h.summary.enableWithProvider(p.id.toString()) { providers })
            assertFalse(h.summary.state.value.enabled)
            assertNull(h.summaryMem.storedValue)
        }
    }

    @Test fun liveLookupDistinguishesNullAuthInvalidAndTransientUnavailable() = runBlocking {
        Harness().use { h ->
            val p = provider()
            assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
            assertTrue(h.summary.enableWithKey(gatewayKey))
            val rev = h.atlas.state.value.revision

            // Missing summary -> Loaded(null)
            h.summaryTransport.nextLine = null
            assertEquals(OrbisAtlasSummaryLookupResult.Loaded(null), h.summary.fetchSummary(rev, starId))

            // 401/403 -> AuthInvalid without wiping ST atlas grant
            h.summaryTransport.loadError = OrbisAtlasSummaryException("unauthorized")
            val unauth = h.summary.fetchSummary(rev, starId)
            assertTrue(unauth is OrbisAtlasSummaryLookupResult.AuthInvalid)
            assertEquals("unauthorized", (unauth as OrbisAtlasSummaryLookupResult.AuthInvalid).reason)
            assertTrue(h.atlas.state.value.available)

            // 404/405 -> AuthInvalid("unsupported")
            h.summaryTransport.loadError = OrbisAtlasSummaryException("unsupported")
            val unsup = h.summary.fetchSummary(rev, starId)
            assertEquals("unsupported", (unsup as OrbisAtlasSummaryLookupResult.AuthInvalid).reason)

            // Transient network -> Unavailable
            h.summaryTransport.loadError = OrbisAtlasSummaryException("unavailable")
            assertEquals(OrbisAtlasSummaryLookupResult.Unavailable, h.summary.fetchSummary(rev, starId))

            // Revision mismatch -> AuthInvalid("grant_changed")
            h.summaryTransport.loadError = null
            val stale = h.summary.fetchSummary(rev + 99, starId)
            assertEquals("grant_changed", (stale as OrbisAtlasSummaryLookupResult.AuthInvalid).reason)
        }
    }

    @Test fun concurrentRevokeDuringSummaryEnableOrFetchNeverDeadlocksOrPersistsStaleProof() = runBlocking {
        withTimeout(5_000) {
            Harness().use { h ->
                val p = provider()
                assertTrue(h.bootstrap.connect(p.id.toString()) { listOf(p) })
                val probeEntered = CompletableDeferred<Unit>()
                val releaseProbe = CompletableDeferred<Unit>()
                h.summaryTransport.beforeAuthorizeReturn = {
                    probeEntered.complete(Unit)
                    releaseProbe.await()
                }
                val enableJob = async(Dispatchers.Default) {
                    h.summary.enableWithKey(gatewayKey)
                }
                probeEntered.await()
                // Revoke while summary enable is mid-probe: must not deadlock and must block stale write.
                assertTrue(h.bootstrap.revoke())
                releaseProbe.complete(Unit)
                assertFalse(enableJob.await())
                assertFalse(h.summary.state.value.enabled)
                assertNull(h.summaryMem.storedValue)
            }
        }
    }
}
