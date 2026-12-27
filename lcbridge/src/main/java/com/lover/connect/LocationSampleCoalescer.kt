package com.lover.connect

/**
 * Short-window best-sample selector for simultaneous multi-provider callbacks
 * (e.g. coarse NETWORK arriving 2 ms before a fine GPS fix).
 * Holds at most one candidate for [windowMs] and submits the highest-accuracy
 * sample once to the pure geofence state machine.
 */
internal class LocationSampleCoalescer(
    val windowMs: Long = DEFAULT_WINDOW_MS,
) {
    enum class Decision { START_WINDOW, REPLACED_BETTER, KEPT_EXISTING }

    private var pendingBest: LocationSample? = null
    private var windowStartedElapsedMs: Long = UNSET

    fun submit(sample: LocationSample, nowElapsedMs: Long): Decision {
        val current = pendingBest
        if (current == null) {
            pendingBest = sample
            windowStartedElapsedMs = nowElapsedMs
            return Decision.START_WINDOW
        }
        val isBetter = sample.accuracyMeters < current.accuracyMeters ||
            (sample.accuracyMeters == current.accuracyMeters && sample.observedAt >= current.observedAt)
        return if (isBetter) {
            pendingBest = sample
            Decision.REPLACED_BETTER
        } else {
            Decision.KEPT_EXISTING
        }
    }

    fun hasPending(): Boolean = pendingBest != null

    fun flushIfDue(nowElapsedMs: Long): LocationSample? {
        val current = pendingBest ?: return null
        if (windowStartedElapsedMs == UNSET || nowElapsedMs - windowStartedElapsedMs < windowMs) return null
        return flushNow()
    }

    fun flushNow(): LocationSample? {
        val current = pendingBest
        pendingBest = null
        windowStartedElapsedMs = UNSET
        return current
    }

    fun clear() {
        pendingBest = null
        windowStartedElapsedMs = UNSET
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 1_000L
        private const val UNSET = -1L
    }
}
