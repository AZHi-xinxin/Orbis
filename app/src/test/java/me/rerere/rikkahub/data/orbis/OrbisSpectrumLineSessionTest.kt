package me.rerere.rikkahub.data.orbis

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasSummaryLookupResult
import org.junit.Assert.*
import org.junit.Test

/** Pure JVM tests for prompt parsing, rapid star switching, late-reply dropping, snapshot change & pause/disable. */
class OrbisSpectrumLineSessionTest {
    private val stamp = "2026-12-15T10:20:00Z"
    private fun star(i: Int, type: String = "情感") = Atlas.Star(i.toString(16).padStart(64, '0'), type, stamp)
    private fun snapshot(count: Int) = Atlas.Snapshot(
        stars = List(count) { star(it + 1) },
        edges = emptyList(),
        generatedAt = stamp,
        truncated = false,
    )

    @Test fun parsesValidIndexNoncePromptsAndRejectsMalformedOrOutOfBounds() {
        assertEquals(0 to 1, parseSpectrumLinePrompt("0:1", 3))
        assertEquals(2 to 999999999, parseSpectrumLinePrompt("2:999999999", 3))
        assertEquals(1999 to 42, parseSpectrumLinePrompt("1999:42", 2000))

        listOf(
            null, "", "0:0", "-1:1", "01:1", "0:01", "3:1", "2000:1",
            "0:1000000000", "abc:1", "0:1:2", "0:1 ", " 0:1", "0:1;alert(1)",
        ).forEach { bad ->
            assertNull("Expected null for $bad", parseSpectrumLinePrompt(bad, 3))
        }
        assertNull(parseSpectrumLinePrompt("0:1", 0))
    }

    @Test fun formatsLineStateAndJsonEncodedLineCallbacksSafely() {
        assertEquals(
            "typeof window.orbisLineState==='function' && window.orbisLineState(true)",
            formatSpectrumLineStateScript(true),
        )
        assertEquals(
            "typeof window.orbisLine==='function' && window.orbisLine(7,null)",
            formatSpectrumLineScript(7, null),
        )
        assertEquals(
            "typeof window.orbisLine==='function' && window.orbisLine(8,\"那年初雪\\\"引号\\\"\\\\反斜杠\")",
            formatSpectrumLineScript(8, "那年初雪\"引号\"\\反斜杠"),
        )
    }

    @Test fun rapidStarSwitchCancelsFirstAndDeliversOnlyLatest() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val jsCalls = mutableListOf<String>()
            val requestedIds = mutableListOf<String>()
            val firstGate = CompletableDeferred<OrbisAtlasSummaryLookupResult>()
            val secondGate = CompletableDeferred<OrbisAtlasSummaryLookupResult>()
            val coord = OrbisSpectrumLineCoordinator(
                scope = scope,
                isHostActive = { true },
                isSummaryAuthorized = { true },
                evalJs = { jsCalls += it },
                fetchSummary = { id ->
                    requestedIds += id
                    if (requestedIds.size == 1) firstGate.await() else secondGate.await()
                },
                onNotice = {},
            )
            val snap = snapshot(3)
            coord.attachSnapshot(snap, summaryAllowed = true)
            assertEquals(listOf(formatSpectrumLineStateScript(true)), jsCalls)

            // User taps star 0 (nonce 1), then rapidly switches to star 2 (nonce 2) before star 0 returns
            coord.requestLine(0, 1)
            coord.requestLine(2, 2)
            firstGate.complete(OrbisAtlasSummaryLookupResult.Loaded("旧星句"))
            secondGate.complete(OrbisAtlasSummaryLookupResult.Loaded("新星句"))

            assertEquals(listOf(snap.stars[0].id, snap.stars[2].id), requestedIds)
            assertFalse(jsCalls.any { it.contains("orbisLine(1,") || it.contains("旧星句") })
            assertTrue(jsCalls.contains(formatSpectrumLineScript(2, "新星句")))
        } finally {
            scope.cancel()
        }
    }

    @Test fun missingSummaryDeliversNullAndKeepsLineEnabled() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val jsCalls = mutableListOf<String>()
            val coord = OrbisSpectrumLineCoordinator(
                scope = scope,
                isHostActive = { true },
                isSummaryAuthorized = { true },
                evalJs = { jsCalls += it },
                fetchSummary = { OrbisAtlasSummaryLookupResult.Loaded(null) },
                onNotice = {},
            )
            coord.attachSnapshot(snapshot(2), summaryAllowed = true)
            coord.requestLine(0, 11)
            assertEquals(
                listOf(formatSpectrumLineStateScript(true), formatSpectrumLineScript(11, null)),
                jsCalls,
            )
        } finally {
            scope.cancel()
        }
    }

    @Test fun disablePauseAndSnapshotReplacementDropLateRepliesAndEmitFalse() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val jsCalls = mutableListOf<String>()
            val gate1 = CompletableDeferred<OrbisAtlasSummaryLookupResult>()
            val gate2 = CompletableDeferred<OrbisAtlasSummaryLookupResult>()
            var call = 0
            val coord = OrbisSpectrumLineCoordinator(
                scope = scope,
                isHostActive = { true },
                isSummaryAuthorized = { true },
                evalJs = { jsCalls += it },
                fetchSummary = { if (++call == 1) gate1.await() else gate2.await() },
                onNotice = {},
            )
            coord.attachSnapshot(snapshot(2), summaryAllowed = true)
            coord.requestLine(0, 1)
            // Snapshot replaced while in flight -> drops gate1 and re-sends lineState
            coord.attachSnapshot(snapshot(4), summaryAllowed = true)
            gate1.complete(OrbisAtlasSummaryLookupResult.Loaded("旧快照迟到回包"))
            assertFalse(jsCalls.any { it.contains("旧快照迟到回包") })

            // Disable/detach while in flight -> emits orbisLineState(false) and drops gate2
            coord.requestLine(1, 2)
            coord.detach()
            gate2.complete(OrbisAtlasSummaryLookupResult.Loaded("关闭后迟到回包"))
            assertFalse(jsCalls.any { it.contains("关闭后迟到回包") })
            assertEquals(formatSpectrumLineStateScript(false), jsCalls.last())
        } finally {
            scope.cancel()
        }
    }

    @Test fun authInvalidDowngradesLineStateWithNoticeWhileUnavailableReturnsNullQuietly() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val jsCalls = mutableListOf<String>()
            val notices = mutableListOf<String>()
            var result: OrbisAtlasSummaryLookupResult = OrbisAtlasSummaryLookupResult.Unavailable
            val coord = OrbisSpectrumLineCoordinator(
                scope = scope,
                isHostActive = { true },
                isSummaryAuthorized = { true },
                evalJs = { jsCalls += it },
                fetchSummary = { result },
                onNotice = { notices += it },
            )
            coord.attachSnapshot(snapshot(2), summaryAllowed = true)
            coord.requestLine(0, 1)
            assertEquals(formatSpectrumLineScript(1, null), jsCalls.last())
            assertTrue(notices.isEmpty())

            // Auth invalid (401/403/404/405) disables lineState & notifies user
            result = OrbisAtlasSummaryLookupResult.AuthInvalid("unsupported", "当前 ST 版本暂未提供一句话摘要，请先更新 ST。")
            coord.requestLine(1, 2)
            assertTrue(jsCalls.contains(formatSpectrumLineScript(2, null)))
            assertEquals(formatSpectrumLineStateScript(false), jsCalls.last())
            assertEquals(listOf("当前 ST 版本暂未提供一句话摘要，请先更新 ST。"), notices)
        } finally {
            scope.cancel()
        }
    }

    @Test fun unchangedLineStateDuringRotationRecompositionPreservesInFlightAndDisplayedSummary() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val jsCalls = mutableListOf<String>()
            val gate = CompletableDeferred<OrbisAtlasSummaryLookupResult>()
            val coord = OrbisSpectrumLineCoordinator(
                scope = scope,
                isHostActive = { true },
                isSummaryAuthorized = { true },
                evalJs = { jsCalls += it },
                fetchSummary = { gate.await() },
                onNotice = {},
            )
            coord.attachSnapshot(snapshot(2), summaryAllowed = true)
            assertEquals(listOf(formatSpectrumLineStateScript(true)), jsCalls)

            coord.requestLine(0, 7)
            // Simulated orientation/insets recomposition calls setLineEnabled(true) with unchanged state:
            // must NOT cancel the in-flight summary lookup or resend orbisLineState(true) (which wipes #line).
            coord.setLineEnabled(true)
            coord.setLineEnabled(true)
            assertEquals(1, jsCalls.size)

            gate.complete(OrbisAtlasSummaryLookupResult.Loaded("旋转后仍在眼前的一句话。"))
            assertEquals(
                listOf(
                    formatSpectrumLineStateScript(true),
                    formatSpectrumLineScript(7, "旋转后仍在眼前的一句话。"),
                ),
                jsCalls,
            )

            // Snapshot replacement still re-emits orbisLineState(true) per protocol.
            coord.attachSnapshot(snapshot(3), summaryAllowed = true)
            assertEquals(formatSpectrumLineStateScript(true), jsCalls.last())
            assertEquals(3, jsCalls.size)
        } finally {
            scope.cancel()
        }
    }

    @Test fun orbitFetchesOnEnableDedupsOnRotationAndDropsLateReplyOnDetach() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val jsCalls = mutableListOf<String>()
            val orbitGate1 = CompletableDeferred<String?>()
            val orbitGate2 = CompletableDeferred<String?>()
            var orbitCalls = 0
            val coord = OrbisSpectrumLineCoordinator(
                scope = scope,
                isHostActive = { true },
                isSummaryAuthorized = { true },
                evalJs = { jsCalls += it },
                fetchSummary = { OrbisAtlasSummaryLookupResult.Unavailable },
                fetchOrbit = {
                    if (++orbitCalls == 1) orbitGate1.await() else orbitGate2.await()
                },
                onNotice = {},
            )
            val snap = snapshot(2)
            coord.attachSnapshot(snap, summaryAllowed = true)
            assertEquals(1, orbitCalls)

            // Unchanged state during rotation must not trigger duplicate orbit fetch
            coord.setLineEnabled(true)
            assertEquals(1, orbitCalls)

            val payload = """{"identity":["自我定义"],"identityMore":false,"merges":[{"into":0,"t":1700000000000,"count":2}],"transient":[]}"""
            orbitGate1.complete(payload)
            assertEquals(
                listOf(
                    formatSpectrumLineStateScript(true),
                    formatSpectrumOrbitScript(payload),
                ),
                jsCalls,
            )

            // Snapshot replacement cancels old orbit & starts a fresh fetch; detach before completion drops it
            coord.attachSnapshot(snapshot(3), summaryAllowed = true)
            assertEquals(2, orbitCalls)
            coord.detach()
            orbitGate2.complete("""{"identity":["迟到"],"identityMore":false,"merges":[],"transient":[]}""")
            assertFalse(jsCalls.any { it.contains("迟到") })
            assertTrue(jsCalls.contains(formatSpectrumOrbitScript(null)))
            assertEquals(formatSpectrumLineStateScript(false), jsCalls.last())
        } finally {
            scope.cancel()
        }
    }
}
