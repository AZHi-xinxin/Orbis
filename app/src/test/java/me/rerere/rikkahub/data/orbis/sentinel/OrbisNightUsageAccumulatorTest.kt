package me.rerere.rikkahub.data.orbis.sentinel

import com.lover.connect.CompanionSentinelPhoneFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbisNightUsageAccumulatorTest {

    private fun phone(
        nowMs: Long,
        interactive: Boolean = true,
        unlocked: Boolean = true,
        usageGranted: Boolean = true,
        pkg: String? = null,
        continuousMs: Long? = null,
        available: Boolean = true,
    ) = CompanionSentinelPhoneFacts(
        observedAtMs = nowMs,
        screenInteractive = interactive,
        unlocked = unlocked,
        continuousScreenOnMs = if (interactive && unlocked) 60_000L else 0L,
        nonChatPackage = pkg,
        nonChatUsageMs = continuousMs,
        usageObservedAtMs = if (pkg != null) nowMs else null,
        usageAccessGranted = usageGranted,
        batteryPercent = 80,
        charging = false,
        isAvailable = available,
    )

    @Test
    fun briefHopToOrbisOrLauncherDoesNotResetAndContinuesAccumulatingExternalTime() {
        val acc = OrbisNightUsageAccumulator(screenOffGraceMs = 240_000L)
        var t = 1_000_000L

        // 1. User scrolls Xiaohongshu for 4 minutes (raw continuous climbs 60s -> 240s)
        val r1 = acc.observe(t, phone(t, pkg = "com.xingin.xhs", continuousMs = 60_000L), insideWindow = true)
        assertEquals(60_000L, r1.effectiveUsageMs)
        t += 60_000L
        acc.observe(t, phone(t, pkg = "com.xingin.xhs", continuousMs = 120_000L), insideWindow = true)
        t += 60_000L
        acc.observe(t, phone(t, pkg = "com.xingin.xhs", continuousMs = 180_000L), insideWindow = true)
        t += 60_000L
        val r4 = acc.observe(t, phone(t, pkg = "com.xingin.xhs", continuousMs = 240_000L), insideWindow = true)
        assertEquals(240_000L, r4.effectiveUsageMs)
        assertFalse(r4.survivedBriefHops)

        // 2. User hops back into Orbis for 10 seconds to try to reset timer!
        // Raw companion tracker resets to 0L / null package while screen stays ON.
        t += 10_000L
        val duringHop = acc.observe(t, phone(t, pkg = null, continuousMs = 0L), insideWindow = true)
        // Must NOT return 0L (which would RESET the sentinel) and must NOT add the 10s in Orbis.
        assertNull(duringHop.effectiveUsageMs)
        assertEquals(240_000L, duringHop.cumulativeExternalMs)
        assertTrue(duringHop.survivedBriefHops)

        // 3. User switches back to Xiaohongshu for 1 more minute -> raw continuous restarts at 60s,
        // but cumulative total hits 300s (5 minutes) and triggers!
        t += 60_000L
        val afterReturn = acc.observe(t, phone(t, pkg = "com.xingin.xhs", continuousMs = 60_000L), insideWindow = true)
        assertEquals(300_000L, afterReturn.effectiveUsageMs)
        assertEquals("com.xingin.xhs", afterReturn.primaryPackage)
        assertTrue(afterReturn.survivedBriefHops)
    }

    @Test
    fun briefScreenOffPreservesTimerWhileContinuousScreenOffBeyondGraceResetsCleanly() {
        val acc = OrbisNightUsageAccumulator(screenOffGraceMs = 240_000L)
        var t = 2_000_000L

        acc.observe(t, phone(t, pkg = "com.xingin.xhs", continuousMs = 120_000L), insideWindow = true)
        // Screen off for 2 minutes (< 4m grace): paused (null), NOT reset!
        t += 10_000L
        val off1 = acc.observe(t, phone(t, interactive = false, unlocked = false, continuousMs = 0L), insideWindow = true)
        assertNull(off1.effectiveUsageMs)
        assertEquals(120_000L, off1.cumulativeExternalMs)

        t += 120_000L
        val off2 = acc.observe(t, phone(t, interactive = false, unlocked = false, continuousMs = 0L), insideWindow = true)
        assertNull(off2.effectiveUsageMs)
        assertEquals(120_000L, off2.cumulativeExternalMs)

        // Picks phone back up before 4m grace expires -> continues accumulating!
        t += 30_000L
        val resumed = acc.observe(t, phone(t, pkg = "com.ss.android.ugc.aweme", continuousMs = 60_000L), insideWindow = true)
        assertEquals(180_000L, resumed.effectiveUsageMs)
        // Xiaohongshu (120s) is still dominant over Douyin (60s), while current is Douyin!
        assertEquals("com.xingin.xhs", resumed.primaryPackage)
        assertEquals("com.ss.android.ugc.aweme", resumed.currentPackage)

        // Now truly puts phone down for >= 4 minutes -> resets to 0L (RESET)
        t += 10_000L
        assertNull(acc.observe(t, phone(t, interactive = false, unlocked = false, continuousMs = 0L), insideWindow = true).effectiveUsageMs)
        t += 240_000L
        val resetReading = acc.observe(t, phone(t, interactive = false, unlocked = false, continuousMs = 0L), insideWindow = true)
        assertEquals(0L, resetReading.effectiveUsageMs)
        assertEquals(0L, resetReading.cumulativeExternalMs)
        assertNull(resetReading.primaryPackage)
    }

    @Test
    fun leavingNightWindowResetsImmediatelyAndObservedFactIncludesPackageAndNeutralLockHint() {
        val acc = OrbisNightUsageAccumulator()
        val t = 3_000_000L
        acc.observe(t, phone(t, pkg = "com.xingin.xhs", continuousMs = 120_000L), insideWindow = true)
        val outside = acc.observe(t + 10_000L, phone(t + 10_000L, pkg = "com.xingin.xhs", continuousMs = 130_000L), insideWindow = false)
        assertEquals(0L, outside.effectiveUsageMs)
        assertEquals(0L, outside.cumulativeExternalMs)

        val factEnabled = buildNightUsageObservedFact(
            cumulativeUsageMs = 420_000L,
            primaryPackage = "com.xingin.xhs",
            primaryAppLabel = "小红书",
            currentPackage = "com.xingin.xhs",
            currentAppLabel = "小红书",
            survivedBriefHops = true,
            companionLockEnabled = true,
        )
        assertTrue(factEnabled.contains("7 分钟"))
        assertTrue(factEnabled.contains("小红书 (com.xingin.xhs)"))
        assertTrue(factEnabled.contains("companion_lock_app"))
        assertTrue(factEnabled.contains("由你自行判断"))
        assertFalse(factEnabled.contains("必须锁"))

        val factDisabled = buildNightUsageObservedFact(
            cumulativeUsageMs = 300_000L,
            primaryPackage = "com.xingin.xhs",
            primaryAppLabel = "小红书",
            currentPackage = "com.ss.android.ugc.aweme",
            currentAppLabel = "抖音",
            survivedBriefHops = false,
            companionLockEnabled = false,
        )
        assertTrue(factDisabled.contains("小红书 (com.xingin.xhs)"))
        assertTrue(factDisabled.contains("抖音 (com.ss.android.ugc.aweme)"))
        assertTrue(factDisabled.contains("companion_setup"))
        assertTrue(factDisabled.contains("app_lock"))
    }
}
