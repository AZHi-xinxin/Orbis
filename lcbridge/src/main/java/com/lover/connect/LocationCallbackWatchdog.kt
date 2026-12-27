package com.lover.connect

/**
 * Pure elapsed-time policy for recovering a foreground location subscription.
 * It deliberately knows nothing about coordinates or Android framework objects.
 */
internal class LocationCallbackWatchdog(
    private val staleAfterMs: Long = LocationSamplingPolicy.CALLBACK_STALE_AFTER_MS,
    private val maxRecoveryStaleAfterMs: Long = LocationSamplingPolicy.MAX_RECOVERY_STALE_AFTER_MS,
) {
    private var lastRegistrationAttemptElapsedMs: Long = UNSET
    private var lastRawCallbackElapsedMs: Long = UNSET
    private var consecutiveRecoveryAttempts: Int = 0

    val recoveryStreak: Int get() = consecutiveRecoveryAttempts

    fun onRegistrationAttempt(nowElapsedMs: Long, timeoutRecovery: Boolean = false) {
        lastRegistrationAttemptElapsedMs = nowElapsedMs
        consecutiveRecoveryAttempts = if (timeoutRecovery) {
            (consecutiveRecoveryAttempts + 1).coerceAtMost(MAX_BACKOFF_STEPS)
        } else {
            0
        }
    }

    /** Raw callbacks extend the stale deadline, but rejected post-recovery bursts do not clear backoff. */
    fun onRawCallback(nowElapsedMs: Long) {
        lastRawCallbackElapsedMs = nowElapsedMs
    }

    /** Only a genuinely accepted sample resets consecutive timeout-recovery backoff. */
    fun onAcceptedSample() {
        consecutiveRecoveryAttempts = 0
    }

    fun currentStaleAfterMs(): Long {
        if (consecutiveRecoveryAttempts <= 0) return staleAfterMs
        val cap = maxOf(staleAfterMs, maxRecoveryStaleAfterMs)
        var scaled = staleAfterMs
        repeat(consecutiveRecoveryAttempts.coerceAtMost(MAX_BACKOFF_STEPS)) {
            scaled = if (scaled >= cap / 2) cap else scaled * 2
        }
        return scaled.coerceAtMost(cap)
    }

    fun shouldReregister(nowElapsedMs: Long): Boolean {
        if (lastRegistrationAttemptElapsedMs == UNSET) return true
        val baseline = maxOf(lastRegistrationAttemptElapsedMs, lastRawCallbackElapsedMs)
        if (nowElapsedMs < baseline) return false
        return nowElapsedMs - baseline >= currentStaleAfterMs()
    }

    companion object {
        private const val UNSET = -1L
        private const val MAX_BACKOFF_STEPS = 4
    }
}

internal object LocationSamplingPolicy {
    const val INTERVAL_MS = 30_000L
    const val MIN_DISTANCE_METERS = 0f
    const val WATCHDOG_CHECK_INTERVAL_MS = 30_000L
    const val CALLBACK_STALE_AFTER_MS = 120_000L
    const val MAX_RECOVERY_STALE_AFTER_MS = 600_000L
}
