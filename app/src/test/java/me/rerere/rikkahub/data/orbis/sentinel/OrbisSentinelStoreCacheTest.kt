package me.rerere.rikkahub.data.orbis.sentinel

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OrbisSentinelStoreCacheTest {
    @get:Rule val temporary = TemporaryFolder()

    private val binding = OrbisSentinelBinding(
        "11111111-1111-4111-8111-111111111111",
        "22222222-2222-4222-8222-222222222222",
    )

    private fun atomicWrite(base: File, text: String) {
        val tmp = File(base.path + ".tmp-write")
        tmp.writeText(text, Charsets.UTF_8)
        Files.move(tmp.toPath(), base.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    private fun sampleRule(id: String = "rule-1") = OrbisSentinelRule(
        id = id,
        assistantId = binding.assistantId,
        conversationId = binding.conversationId,
        type = OrbisSentinelType.INTERVAL,
        intervalMs = 60_000L,
        prompt = "synthetic reminder",
        enabled = true,
        createdAtMs = 1_000L,
        updatedAtMs = 1_000L,
        scheduleSinceMs = 1_000L,
        cooldownMs = 60_000L,
    )

    @Test fun `unchanged atomic file skips repeated disk reads across polling calls`() {
        val base = File(temporary.root, "orbis-sentinel-rules-v1.json")
        var reads = 0
        val lock = Any()
        val store = OrbisSentinelRuleStore(
            read = { reads++; readSentinelAtomicText(base) { base.inputStream() } },
            write = { atomicWrite(base, it) },
            lock = lock,
            fingerprint = { sentinelAtomicFileFingerprint(base) },
        )
        store.create(sampleRule("rule-1"))
        val readsAfterCreate = reads
        repeat(50) {
            assertEquals(1, store.refresh().rules.size)
            assertEquals(1, store.list().size)
            assertNull(store.evaluateAndReserve("rule-1", "evt-$it", OrbisSentinelObservation(nowMs = 2_000L)))
        }
        assertEquals("unchanged file must not reread disk during idle polling", readsAfterCreate, reads)
    }

    @Test fun `atomic replacement by another instance invalidates fingerprint cache immediately`() {
        val base = File(temporary.root, "orbis-sentinel-rules-v1.json")
        val lock = Any()
        var readsA = 0
        val storeA = OrbisSentinelRuleStore(
            read = { readsA++; readSentinelAtomicText(base) { base.inputStream() } },
            write = { atomicWrite(base, it) },
            lock = lock,
            fingerprint = { sentinelAtomicFileFingerprint(base) },
        )
        val storeB = OrbisSentinelRuleStore(
            read = { readSentinelAtomicText(base) { base.inputStream() } },
            write = { atomicWrite(base, it) },
            lock = lock,
            fingerprint = { sentinelAtomicFileFingerprint(base) },
        )
        storeA.create(sampleRule("rule-a"))
        assertEquals(listOf("rule-a"), storeA.list().map { it.id })
        val readsBeforeExternalWrite = readsA

        storeB.create(sampleRule("rule-b"))
        assertEquals(listOf("rule-a", "rule-b"), storeA.list().map { it.id })
        assertTrue("external atomic write must trigger reload", readsA > readsBeforeExternalWrite)
    }

    @Test fun `backup or unfinished sidecar forces null fingerprint so recovery is never bypassed`() {
        val base = File(temporary.root, "orbis-sentinel-rules-v1.json")
        base.writeText("{}")
        assertNotNull(sentinelAtomicFileFingerprint(base))

        val bak = File(base.path + ".bak").apply { writeText("{}") }
        assertNull(sentinelAtomicFileFingerprint(base))
        bak.delete()
        assertNotNull(sentinelAtomicFileFingerprint(base))

        val unfinished = File(base.path + ".new").apply { writeText("{}") }
        assertNull(sentinelAtomicFileFingerprint(base))
        unfinished.delete()
        assertNotNull(sentinelAtomicFileFingerprint(base))
    }

    @Test fun `deleted persisted store still throws sentinel_store_disappeared despite cache`() {
        val base = File(temporary.root, "orbis-sentinel-rules-v1.json")
        val store = OrbisSentinelRuleStore(
            read = { readSentinelAtomicText(base) { base.inputStream() } },
            write = { atomicWrite(base, it) },
            lock = Any(),
            fingerprint = { sentinelAtomicFileFingerprint(base) },
        )
        store.create(sampleRule("rule-1"))
        assertTrue(base.delete())
        val err = runCatching { store.refresh() }.exceptionOrNull()
        assertEquals("sentinel_store_disappeared", err?.message)
    }

    @Test fun `write failure after commit invalidates cache and subsequent read sees committed state`() {
        val base = File(temporary.root, "orbis-sentinel-rules-v1.json")
        var failAfterWrite = false
        val store = OrbisSentinelRuleStore(
            read = { readSentinelAtomicText(base) { base.inputStream() } },
            write = {
                atomicWrite(base, it)
                if (failAfterWrite) throw IOException("crash_after_commit")
            },
            lock = Any(),
            fingerprint = { sentinelAtomicFileFingerprint(base) },
        )
        store.create(sampleRule("rule-1"))
        failAfterWrite = true
        assertTrue(runCatching { store.create(sampleRule("rule-2")) }.isFailure)
        failAfterWrite = false
        assertEquals(listOf("rule-1", "rule-2"), store.list().map { it.id })
    }

    @Test fun `pure validators enforce exact boundary rules for ids events packages and uuids`() {
        var raw: String? = null
        val store = OrbisSentinelRuleStore({ raw }, { raw = it }, Any())
        // Valid package name
        val validApp = sampleRule("App_1-ok").copy(
            type = OrbisSentinelType.APP_USAGE,
            intervalMs = null,
            thresholdMs = 60_000L,
            appPackage = "com.example.app_1",
        )
        store.create(validApp)
        assertNotNull(store.reserveFire("App_1-ok", "native:a.b_c-1", 10_000L))

        // Invalid rule id (leading hyphen)
        assertEquals(
            "invalid_sentinel_rule_id",
            runCatching { store.create(sampleRule("-bad")) }.exceptionOrNull()?.message,
        )
        // Invalid package (trailing dot or single segment)
        assertEquals(
            "invalid_sentinel_app_condition",
            runCatching { store.create(validApp.copy(id = "badpkg1", appPackage = "com.example.")) }.exceptionOrNull()?.message,
        )
        assertEquals(
            "invalid_sentinel_app_condition",
            runCatching { store.create(validApp.copy(id = "badpkg2", appPackage = "single")) }.exceptionOrNull()?.message,
        )
        // Non-canonical UUID rejected
        assertEquals(
            "invalid_sentinel_binding",
            runCatching { store.create(sampleRule("baduuid").copy(assistantId = "1-2-3-4-5")) }.exceptionOrNull()?.message,
        )
        // Invalid error code (starts with digit)
        assertEquals(
            "invalid_sentinel_error_code",
            runCatching { store.abandonPending("App_1-ok", "native:a.b_c-1", 11_000L, "1bad_code") }.exceptionOrNull()?.message,
        )
    }

    @Test fun `location and ingress stores cache unchanged files and observe writes`() {
        val locFile = File(temporary.root, "orbis-sentinel-locations-v1.json")
        var locReads = 0
        val locations = OrbisSentinelLocationStore(
            read = { locReads++; readSentinelAtomicText(locFile) { locFile.inputStream() } },
            write = { atomicWrite(locFile, it) },
            fingerprint = { sentinelAtomicFileFingerprint(locFile) },
        )
        assertTrue(
            locations.accept(
                "geo-1",
                """{"event_id":"ev1","away_session_id":"s1","type":"zone_exit_confirmed","occurred_at":1000,"zone_label":"家"}""",
                1000L,
                allowNotices = true,
            ),
        )
        val readsAfterAccept = locReads
        repeat(20) {
            locations.cancelInactive(setOf("geo-1"), null)
            assertEquals(1, locations.due(2000L).size)
        }
        assertEquals(readsAfterAccept, locReads)

        val ingFile = File(temporary.root, "orbis-sentinel-ingress-v1.json")
        var ingReads = 0
        val ingress = OrbisSentinelIngressStore(
            read = { ingReads++; readSentinelAtomicText(ingFile) { ingFile.inputStream() } },
            write = { atomicWrite(ingFile, it) },
            fingerprint = { sentinelAtomicFileFingerprint(ingFile) },
        )
        val (receipt, duplicate) = ingress.begin("touch", "touch-1", "1000", 1000L, 1000L)
        assertFalse(duplicate)
        assertEquals("processing", receipt.status)
        val ingReadsAfterBegin = ingReads
        repeat(20) {
            assertEquals("touch-1", ingress.latest("touch")?.eventId)
            assertEquals("processing", ingress.receipt("touch", "touch-1")?.status)
        }
        assertEquals(ingReadsAfterBegin, ingReads)
    }
}
