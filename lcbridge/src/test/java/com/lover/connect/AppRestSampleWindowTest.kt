package com.lover.connect

import org.junit.Assert.*
import org.junit.Test

class AppRestSampleWindowTest {
    private val reader = "com.example.reader"

    @Test fun delayedPollRecoversOnlyRecentResumeAndStartsFromZero() {
        val window = checkNotNull(appRestSampleWindow(10_000, 1_000, 80_000, 71_000, true))
        assertTrue(window.restart)
        assertEquals(65_000L, window.beginMs)
        val gate = AppRestEventGate().apply { reset(10_000) }
        assertFalse(gate.allowsResume(reader, 64_999, 80_000))
        assertTrue(gate.allowsResume(reader, 77_000, 80_000))
        val usage = CompanionNonChatUsageTracker()
        usage.observeForeground(reader, window.eventElapsedMs(77_000))
        assertEquals(0L, usage.observation(71_000, 80_000)!!.continuousDurationMs)
        for (i in 1..60) {
            val confirmed = i * 5_000L
            usage.observeForeground(reader, 71_000L + confirmed)
            assertEquals(confirmed, usage.observation(71_000L + confirmed, 80_000L + confirmed)!!.continuousDurationMs)
        }
    }

    @Test fun negativeWindowEvidenceAndFreshnessSurviveSlowPoll() {
        val gate = AppRestEventGate().apply { reset(10_000); blockThrough(78_000) }
        val window = checkNotNull(appRestSampleWindow(10_000, 1_000, 80_000, 71_000, true))
        assertTrue(window.restart)
        assertFalse(gate.allowsResume(reader, 77_000, 80_000))
        assertFalse(gate.allowsResume(reader, 78_000, 80_000))
        assertTrue(gate.allowsResume(reader, 79_000, 80_000))
        assertFalse(gate.allowsResume(reader, 79_000, 94_001))
    }

    @Test fun clockChangesAndLegacyOnlySamplingStillReset() {
        assertNull(appRestSampleWindow(10_000, 1_000, 80_000, 71_000, false))
        assertNull(appRestSampleWindow(10_000, 1_000, 80_251, 71_000, true))
        assertNull(appRestSampleWindow(10_000, 1_000, 9_999, 1_000, true))
        assertNull(appRestSampleWindow(10_000, 1_000, 10_000, 999, true))
    }

    @Test fun normalSampleKeepsBoundedOverlapAndMonotonicTimestamp() {
        val window = checkNotNull(appRestSampleWindow(20_000, 11_000, 35_000, 26_000, true))
        assertFalse(window.restart)
        assertEquals(5_000L, window.beginMs)
        assertEquals(26_000L, window.eventElapsedMs(19_999))
        assertEquals(14_500L, window.eventElapsedMs(23_500))
        assertTrue(checkNotNull(appRestSampleWindow(20_000, 11_000, 35_001, 26_001, true)).restart)
    }
}
