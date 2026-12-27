package me.rerere.rikkahub.data.orbis.sentinel

import com.lover.connect.CompanionSentinelPhoneFacts

internal data class OrbisNightUsageReading(
    val effectiveUsageMs: Long?,
    val primaryPackage: String?,
    val currentPackage: String?,
    val cumulativeExternalMs: Long,
    val survivedBriefHops: Boolean,
)

/**
 * Anti-cheese cumulative tracker for `night_usage` sentinels.
 *
 * Unlike raw single-episode tracking (which resets to 0 the instant a user switches back to Orbis
 * or the launcher for 1 second), this accumulator:
 * - Never counts time spent in Orbis, the launcher, or while the screen is off.
 * - Preserves accumulated external-app duration across brief switches back to Orbis/launcher and
 *   across brief screen-off dips shorter than [screenOffGraceMs] (default 4 minutes).
 * - Resets to 0 (emitting `effectiveUsageMs = 0L` -> `OrbisSentinelCondition.RESET`) only when the
 *   screen stays continuously off/locked for at least [screenOffGraceMs], or when outside the
 *   configured night window.
 * - Tracks per-package accumulated durations so the wake fact always identifies the dominant
 *   external app (`packageName`) alongside any newly switched foreground app.
 */
internal class OrbisNightUsageAccumulator(
    private val screenOffGraceMs: Long = DEFAULT_SCREEN_OFF_GRACE_MS,
    private val maxSingleIncrementMs: Long = DEFAULT_MAX_SINGLE_INCREMENT_MS,
    private val maxContinuationPollGapMs: Long = DEFAULT_MAX_CONTINUATION_POLL_GAP_MS,
    private val maxUnavailableRetentionMs: Long = DEFAULT_MAX_UNAVAILABLE_RETENTION_MS,
) {
    private var cumulativeExternalMs: Long = 0L
    private val packageDurationsMs = linkedMapOf<String, Long>()
    private var currentExternalPackage: String? = null
    private var survivedBriefHops: Boolean = false

    private var lastSamplePackage: String? = null
    private var lastSampleContinuousMs: Long? = null
    private var lastSampleObservedAtMs: Long? = null
    private var lastPollWallMs: Long? = null

    private var screenOffSinceMs: Long? = null
    private var unavailableSinceMs: Long? = null

    fun observe(
        nowMs: Long,
        phone: CompanionSentinelPhoneFacts?,
        insideWindow: Boolean,
    ): OrbisNightUsageReading {
        if (!insideWindow) {
            reset()
            return OrbisNightUsageReading(
                effectiveUsageMs = 0L,
                primaryPackage = null,
                currentPackage = null,
                cumulativeExternalMs = 0L,
                survivedBriefHops = false,
            )
        }

        if (phone == null || !phone.isAvailable || !phone.usageAccessGranted) {
            clearRawSampleTracking()
            val since = unavailableSinceMs ?: nowMs.also { unavailableSinceMs = it }
            if (nowMs - since >= maxUnavailableRetentionMs || nowMs < since) {
                resetEpisodeOnly()
            }
            return OrbisNightUsageReading(
                effectiveUsageMs = null,
                primaryPackage = dominantPackage(),
                currentPackage = currentExternalPackage,
                cumulativeExternalMs = cumulativeExternalMs,
                survivedBriefHops = survivedBriefHops,
            )
        }
        unavailableSinceMs = null

        if (!phone.screenInteractive || !phone.unlocked) {
            clearRawSampleTracking()
            val offSince = screenOffSinceMs ?: nowMs.also { screenOffSinceMs = it }
            if (nowMs < offSince) {
                screenOffSinceMs = nowMs
                return OrbisNightUsageReading(
                    effectiveUsageMs = null,
                    primaryPackage = dominantPackage(),
                    currentPackage = currentExternalPackage,
                    cumulativeExternalMs = cumulativeExternalMs,
                    survivedBriefHops = survivedBriefHops,
                )
            }
            if (nowMs - offSince >= screenOffGraceMs) {
                resetEpisodeOnly()
                return OrbisNightUsageReading(
                    effectiveUsageMs = 0L,
                    primaryPackage = null,
                    currentPackage = null,
                    cumulativeExternalMs = 0L,
                    survivedBriefHops = false,
                )
            }
            // Still inside screen-off grace window: do not reset accumulated usage,
            // and do not falsely fire while screen is off.
            return OrbisNightUsageReading(
                effectiveUsageMs = null,
                primaryPackage = dominantPackage(),
                currentPackage = currentExternalPackage,
                cumulativeExternalMs = cumulativeExternalMs,
                survivedBriefHops = survivedBriefHops,
            )
        }

        // Screen is interactive and unlocked.
        screenOffSinceMs = null
        val pkg = phone.nonChatPackage?.trim()?.takeIf { it.isNotEmpty() }
        val rawContinuousMs = phone.nonChatUsageMs

        if (pkg != null && rawContinuousMs != null && rawContinuousMs > 0L) {
            val prevContinuous = lastSampleContinuousMs
            val prevObservedAt = lastSampleObservedAtMs
            val prevPoll = lastPollWallMs
            val curObservedAt = phone.usageObservedAtMs
            val isDuplicateSample = prevObservedAt != null && curObservedAt != null &&
                curObservedAt == prevObservedAt &&
                prevContinuous == rawContinuousMs &&
                lastSamplePackage == pkg

            val delta: Long = when {
                isDuplicateSample -> 0L
                prevContinuous != null &&
                    rawContinuousMs >= prevContinuous &&
                    prevPoll != null &&
                    nowMs >= prevPoll &&
                    nowMs - prevPoll <= maxContinuationPollGapMs -> {
                    (rawContinuousMs - prevContinuous).coerceIn(0L, maxSingleIncrementMs)
                }
                else -> {
                    if (cumulativeExternalMs > 0L) survivedBriefHops = true
                    rawContinuousMs.coerceIn(0L, maxSingleIncrementMs)
                }
            }

            if (delta > 0L) {
                cumulativeExternalMs = safeAdd(cumulativeExternalMs, delta)
                packageDurationsMs[pkg] = safeAdd(packageDurationsMs[pkg] ?: 0L, delta)
            } else if (pkg !in packageDurationsMs) {
                packageDurationsMs[pkg] = 0L
            }
            currentExternalPackage = pkg
            lastSamplePackage = pkg
            lastSampleContinuousMs = rawContinuousMs
            lastSampleObservedAtMs = curObservedAt
            lastPollWallMs = nowMs

            return OrbisNightUsageReading(
                effectiveUsageMs = cumulativeExternalMs,
                primaryPackage = dominantPackage() ?: pkg,
                currentPackage = pkg,
                cumulativeExternalMs = cumulativeExternalMs,
                survivedBriefHops = survivedBriefHops,
            )
        }

        // User is currently in Orbis, launcher, or a transient system window while screen is still ON.
        // Do NOT reset accumulated external usage (prevents 1-second switch-back cheese), and do NOT
        // add Orbis/launcher time to the external counter.
        clearRawSampleTracking()
        if (cumulativeExternalMs == 0L) {
            return OrbisNightUsageReading(
                effectiveUsageMs = 0L,
                primaryPackage = null,
                currentPackage = null,
                cumulativeExternalMs = 0L,
                survivedBriefHops = false,
            )
        }
        survivedBriefHops = true
        return OrbisNightUsageReading(
            effectiveUsageMs = null,
            primaryPackage = dominantPackage(),
            currentPackage = currentExternalPackage,
            cumulativeExternalMs = cumulativeExternalMs,
            survivedBriefHops = true,
        )
    }

    fun reset() {
        resetEpisodeOnly()
        screenOffSinceMs = null
        unavailableSinceMs = null
    }

    private fun resetEpisodeOnly() {
        cumulativeExternalMs = 0L
        packageDurationsMs.clear()
        currentExternalPackage = null
        survivedBriefHops = false
        clearRawSampleTracking()
    }

    private fun clearRawSampleTracking() {
        lastSamplePackage = null
        lastSampleContinuousMs = null
        lastSampleObservedAtMs = null
        lastPollWallMs = null
    }

    private fun dominantPackage(): String? =
        packageDurationsMs.entries.maxByOrNull { it.value }?.key ?: currentExternalPackage

    private fun safeAdd(left: Long, right: Long): Long =
        if (right > Long.MAX_VALUE - left) Long.MAX_VALUE else left + right

    companion object {
        /** 4 minutes continuous screen-off/locked required before resetting a night-usage episode. */
        const val DEFAULT_SCREEN_OFF_GRACE_MS = 240_000L
        const val DEFAULT_MAX_SINGLE_INCREMENT_MS = 120_000L
        const val DEFAULT_MAX_CONTINUATION_POLL_GAP_MS = 90_000L
        const val DEFAULT_MAX_UNAVAILABLE_RETENTION_MS = 600_000L
    }
}

/**
 * Formats the objective wake fact for `night_usage` sentinels with dominant app name + `package_name`,
 * cumulative external duration, and a gentle non-coercive note about `companion_lock_app`.
 */
internal fun buildNightUsageObservedFact(
    cumulativeUsageMs: Long,
    primaryPackage: String?,
    primaryAppLabel: String?,
    currentPackage: String?,
    currentAppLabel: String?,
    survivedBriefHops: Boolean,
    companionLockEnabled: Boolean,
    graceMinutes: Int = (OrbisNightUsageAccumulator.DEFAULT_SCREEN_OFF_GRACE_MS / 60_000L).toInt(),
): String {
    val minutes = (cumulativeUsageMs / 60_000L).coerceAtLeast(1L)
    fun formatApp(pkg: String?, label: String?): String {
        val cleanPkg = pkg?.trim().orEmpty()
        val cleanLabel = label?.trim().orEmpty()
        return when {
            cleanPkg.isEmpty() -> "未知外部应用"
            cleanLabel.isNotEmpty() && cleanLabel != cleanPkg -> "$cleanLabel ($cleanPkg)"
            else -> cleanPkg
        }
    }
    val targetPkg = primaryPackage?.trim()?.takeIf { it.isNotEmpty() }
        ?: currentPackage?.trim()?.takeIf { it.isNotEmpty() }
    val primaryDisplay = formatApp(targetPkg, primaryAppLabel)
    val extraCurrent = currentPackage?.trim()
        ?.takeIf { it.isNotEmpty() && it != targetPkg }
        ?.let { curPkg -> "；当前前台：${formatApp(curPkg, currentAppLabel)}" }
        .orEmpty()
    val hopNote = if (survivedBriefHops) "（中途短暂切回聊天或桌面未清零，持续息屏 ${graceMinutes} 分钟以上才重置）" else ""
    val capabilityHint = when {
        targetPkg == null -> ""
        companionLockEnabled ->
            " 当前助手已开启原生陪伴工具，可用包名 $targetPkg 调用 companion_lock_app 锁定或直接聊天提醒；是否锁定、锁多久与怎么开口由你自行判断。"
        else ->
            " 如你判断需要锁定应用但当前尚未开启原生陪伴工具，可发 orbis_offer_action(kind=\"companion_setup\", setup_target=\"app_lock\") 卡片给人类一键开启后再按包名 $targetPkg 锁定，也可直接提醒；是否需要由你自行判断。"
    }
    return "当前处于设置的夜间时段，本轮已累计使用外部应用 $minutes 分钟$hopNote。主要应用：$primaryDisplay$extraCurrent。$capabilityHint"
}
