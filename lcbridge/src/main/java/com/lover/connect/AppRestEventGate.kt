package com.lover.connect

import kotlin.math.abs

/** A delayed sample may recover a fresh resume, but contributes no usage from the missing interval. */
internal data class AppRestSampleWindow(
    val beginMs: Long,
    val restart: Boolean,
    private val cursorWallMs: Long,
    private val cursorElapsedMs: Long,
    private val wallMs: Long,
    private val elapsedMs: Long,
) {
    fun eventElapsedMs(eventWallMs: Long): Long =
        if (restart || eventWallMs < cursorWallMs) elapsedMs
        else (elapsedMs - (wallMs - eventWallMs)).coerceIn(cursorElapsedMs, elapsedMs)
}

internal fun appRestSampleWindow(
    cursorWallMs: Long,
    cursorElapsedMs: Long,
    wallMs: Long,
    elapsedMs: Long,
    hostObservationEnabled: Boolean,
): AppRestSampleWindow? {
    val gap = elapsedMs - cursorElapsedMs
    val wallGap = wallMs - cursorWallMs
    if (gap < 0 || wallGap < 0 || abs(wallGap - gap) > 250L) return null
    val maxGap = AppRestTracker.DEFAULT_MAX_CONTINUATION_GAP_MS
    val restart = gap > maxGap
    if (restart && !hostObservationEnabled) return null
    val begin = if (restart) maxOf(cursorWallMs, wallMs - maxGap) else cursorWallMs - maxGap
    return AppRestSampleWindow(begin.coerceAtLeast(0L), restart, cursorWallMs, cursorElapsedMs, wallMs, elapsedMs)
}

/** Orders negative window hints against authoritative usage events, without reading UI contents. */
class AppRestEventGate {
    private var blockedThroughMs = Long.MIN_VALUE
    private var hintPackage: String? = null
    private var hintAtMs = Long.MIN_VALUE

    fun reset(wallMs: Long) {
        blockedThroughMs = wallMs
        hintPackage = null
        hintAtMs = Long.MIN_VALUE
    }

    fun blockThrough(wallMs: Long) {
        blockedThroughMs = maxOf(blockedThroughMs, wallMs)
        hintPackage = null
        hintAtMs = Long.MIN_VALUE
    }

    fun expect(packageName: String, wallMs: Long) {
        if (wallMs < hintAtMs) return
        hintPackage = packageName
        hintAtMs = wallMs
    }

    fun allowsResume(packageName: String?, eventAtMs: Long, observedAtMs: Long): Boolean {
        if (packageName.isNullOrBlank() || eventAtMs <= blockedThroughMs ||
            eventAtMs > observedAtMs || observedAtMs - eventAtMs > AppRestTracker.DEFAULT_MAX_CONTINUATION_GAP_MS) return false
        // A normal window callback can arrive just AFTER its resume event. A matching,
        // bounded-late usage event is evidence; the window callback by itself is not.
        return hintPackage == null || packageName == hintPackage || eventAtMs > hintAtMs
    }
}
