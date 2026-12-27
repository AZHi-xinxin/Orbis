package com.lover.connect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLockOverlayPolicyTest {

    @Test
    fun doubleTapUnlockGateArmsOnFirstTapAndConfirmsWithinWindow() {
        val gate = DoubleTapUnlockGate(windowMs = 5_000L)
        assertFalse(gate.isArmedAt(nowMs = 1_000L))

        // First tap arms, does not unlock yet
        assertEquals(DoubleTapUnlockOutcome.ARMED, gate.onTap(nowMs = 1_000L))
        assertTrue(gate.isArmedAt(nowMs = 3_500L))

        // Second tap within 5 seconds confirms unlock and clears armed state
        assertEquals(DoubleTapUnlockOutcome.CONFIRMED, gate.onTap(nowMs = 5_900L))
        assertFalse(gate.isArmedAt(nowMs = 5_950L))
    }

    @Test
    fun doubleTapUnlockGateExpiresAfterWindowAndRequiresFreshDoubleTap() {
        val gate = DoubleTapUnlockGate(windowMs = 5_000L)
        assertEquals(DoubleTapUnlockOutcome.ARMED, gate.onTap(nowMs = 1_000L))
        assertFalse(gate.isArmedAt(nowMs = 6_001L))

        // Tap after timeout re-arms instead of unlocking
        assertEquals(DoubleTapUnlockOutcome.ARMED, gate.onTap(nowMs = 6_100L))
        assertTrue(gate.isArmedAt(nowMs = 7_000L))
        assertEquals(DoubleTapUnlockOutcome.CONFIRMED, gate.onTap(nowMs = 8_000L))
    }

    @Test
    fun doubleTapUnlockGateResetClearsArmedState() {
        val gate = DoubleTapUnlockGate(windowMs = 5_000L)
        assertEquals(DoubleTapUnlockOutcome.ARMED, gate.onTap(nowMs = 1_000L))
        assertTrue(gate.isArmedAt(nowMs = 2_000L))
        gate.reset()
        assertFalse(gate.isArmedAt(nowMs = 2_100L))
        assertEquals(DoubleTapUnlockOutcome.ARMED, gate.onTap(nowMs = 2_200L))
    }

    @Test
    fun formatLockUnlockCountdownHandlesExpiredMinutesAndHours() {
        val now = 1_700_000_000_000L
        assertTrue(formatLockUnlockCountdown(now - 1_000L, now).contains("即将恢复"))
        assertTrue(formatLockUnlockCountdown(now + 12 * 60_000L, now).contains("12 分钟"))
        val hoursText = formatLockUnlockCountdown(now + 95 * 60_000L, now)
        assertTrue(hoursText.contains("1 小时 35 分钟"))
        assertTrue(hoursText.contains("自动解锁"))
    }

    @Test
    fun emergencyUnlockGroupingRoutesEachLockToItsOriginalConversationAndSkipsExpiredOrUnowned() {
        val now = 2_000_000_000_000L
        val records = groupEmergencyUnlockRecords(
            snapshots = listOf(
                LockedAppOriginSnapshot("com.xingin.xhs", now + 60_000L, "assistant-a", "conv-1", "A"),
                LockedAppOriginSnapshot("com.ss.android.ugc.aweme", 0L, "assistant-a", "conv-1", "A"),
                LockedAppOriginSnapshot("tv.danmaku.bili", now + 120_000L, "assistant-b", "conv-2", "B"),
                // Already expired lock must not trigger notification
                LockedAppOriginSnapshot("com.expired.app", now - 1_000L, "assistant-a", "conv-1", "A"),
                // Manual self-lock without assistant/conversation origin must not trigger notification
                LockedAppOriginSnapshot("com.manual.selflock", now + 60_000L, null, null, null),
            ),
            triggerPackageName = "com.xingin.xhs",
            unlockSource = "overlay_double_tap",
            nowMs = now,
        )
        assertEquals(2, records.size)
        val first = records[0]
        assertEquals("assistant-a", first.assistantId)
        assertEquals("conv-1", first.conversationId)
        assertEquals("com.xingin.xhs", first.triggerPackageName)
        assertEquals(listOf("com.ss.android.ugc.aweme", "com.xingin.xhs"), first.unlockedPackages)
        assertEquals("overlay_double_tap", first.unlockSource)

        val second = records[1]
        assertEquals("assistant-b", second.assistantId)
        assertEquals("conv-2", second.conversationId)
        assertEquals(null, second.triggerPackageName)
        assertEquals(listOf("tv.danmaku.bili"), second.unlockedPackages)
    }
}
