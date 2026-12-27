package com.lover.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationCallbackWatchdogTest {
    @Test
    fun `subscription policy does not require movement`() {
        assertEquals(0f, LocationSamplingPolicy.MIN_DISTANCE_METERS)
        assertEquals(30_000L, LocationSamplingPolicy.INTERVAL_MS)
        assertEquals(120_000L, LocationSamplingPolicy.CALLBACK_STALE_AFTER_MS)
    }

    @Test
    fun `watchdog requests initial registration`() {
        val watchdog = LocationCallbackWatchdog(staleAfterMs = 100L)

        assertTrue(watchdog.shouldReregister(nowElapsedMs = 1_000L))
    }

    @Test
    fun `registration attempt is not retried before timeout`() {
        val watchdog = LocationCallbackWatchdog(staleAfterMs = 100L)
        watchdog.onRegistrationAttempt(nowElapsedMs = 1_000L)

        assertFalse(watchdog.shouldReregister(nowElapsedMs = 1_099L))
        assertTrue(watchdog.shouldReregister(nowElapsedMs = 1_100L))
    }

    @Test
    fun `raw callback resets stale deadline even when sample is later rejected`() {
        val watchdog = LocationCallbackWatchdog(staleAfterMs = 100L)
        watchdog.onRegistrationAttempt(nowElapsedMs = 1_000L)
        watchdog.onRawCallback(nowElapsedMs = 1_080L)

        assertFalse(watchdog.shouldReregister(nowElapsedMs = 1_179L))
        assertTrue(watchdog.shouldReregister(nowElapsedMs = 1_180L))
    }

    @Test
    fun `clock rollback never triggers immediate retry`() {
        val watchdog = LocationCallbackWatchdog(staleAfterMs = 100L)
        watchdog.onRegistrationAttempt(nowElapsedMs = 1_000L)

        assertFalse(watchdog.shouldReregister(nowElapsedMs = 900L))
    }

    @Test
    fun `consecutive timeout recoveries back off up to cap ignore rejected post-recovery bursts and reset on accepted sample`() {
        val watchdog = LocationCallbackWatchdog(staleAfterMs = 120_000L, maxRecoveryStaleAfterMs = 600_000L)
        // Initial / automaticRestore startup is NOT a timeout recovery -> first stale window stays 120s
        watchdog.onRegistrationAttempt(nowElapsedMs = 0L, timeoutRecovery = false)
        assertEquals(0, watchdog.recoveryStreak)
        assertEquals(120_000L, watchdog.currentStaleAfterMs())
        assertFalse(watchdog.shouldReregister(nowElapsedMs = 119_999L))
        assertTrue(watchdog.shouldReregister(nowElapsedMs = 120_000L))

        // 1st timeout recovery -> 240s backoff
        watchdog.onRegistrationAttempt(nowElapsedMs = 120_000L, timeoutRecovery = true)
        assertEquals(1, watchdog.recoveryStreak)
        assertEquals(240_000L, watchdog.currentStaleAfterMs())
        // An immediate rejected 2ms burst callback must NOT clear backoff back to 120s
        watchdog.onRawCallback(nowElapsedMs = 120_002L)
        assertEquals(1, watchdog.recoveryStreak)
        assertEquals(240_000L, watchdog.currentStaleAfterMs())
        assertFalse(watchdog.shouldReregister(nowElapsedMs = 360_001L))
        assertTrue(watchdog.shouldReregister(nowElapsedMs = 360_002L))

        // 2nd timeout recovery -> 480s backoff
        watchdog.onRegistrationAttempt(nowElapsedMs = 360_002L, timeoutRecovery = true)
        assertEquals(2, watchdog.recoveryStreak)
        assertEquals(480_000L, watchdog.currentStaleAfterMs())

        // 3rd timeout recovery -> capped at 600s
        watchdog.onRegistrationAttempt(nowElapsedMs = 840_002L, timeoutRecovery = true)
        assertEquals(3, watchdog.recoveryStreak)
        assertEquals(600_000L, watchdog.currentStaleAfterMs())
        assertFalse(watchdog.shouldReregister(nowElapsedMs = 1_440_001L))
        assertTrue(watchdog.shouldReregister(nowElapsedMs = 1_440_002L))

        // Real accepted sample resets streak back to 120s
        watchdog.onRawCallback(nowElapsedMs = 1_450_000L)
        watchdog.onAcceptedSample()
        assertEquals(0, watchdog.recoveryStreak)
        assertEquals(120_000L, watchdog.currentStaleAfterMs())
        assertFalse(watchdog.shouldReregister(nowElapsedMs = 1_569_999L))
        assertTrue(watchdog.shouldReregister(nowElapsedMs = 1_570_000L))
    }
}
