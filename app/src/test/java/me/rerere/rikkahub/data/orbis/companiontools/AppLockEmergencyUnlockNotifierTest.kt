package me.rerere.rikkahub.data.orbis.companiontools

import com.lover.connect.AppLockEmergencyUnlockRecord
import me.rerere.ai.ui.HostUserAddress
import me.rerere.rikkahub.data.orbis.isAppLockUnlockEventSource
import me.rerere.rikkahub.ui.components.message.orbisEventSourceLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

class AppLockEmergencyUnlockNotifierTest {

    @Test fun `event source validates strict assistant and conversation UUID pair`() {
        val assistantId = UUID.randomUUID().toString()
        val conversationId = UUID.randomUUID().toString()
        val source = buildAppLockEmergencyUnlockEventSource(assistantId, conversationId)
        assertNotNull(source)
        assertTrue(isAppLockUnlockEventSource(source!!))
        assertEquals("应用锁强制解锁提醒", orbisEventSourceLabel(source))

        assertNull(buildAppLockEmergencyUnlockEventSource("not-a-uuid", conversationId))
        assertFalse(isAppLockUnlockEventSource("app_lock_unlock.$assistantId"))
        assertFalse(isAppLockUnlockEventSource("app_lock_unlock.$assistantId.extra.id"))
    }

    @Test fun `feedback message includes Chinese app names, trigger app, source, and custom address`() {
        val at = Instant.parse("2026-12-26T16:32:10Z").toEpochMilli()
        val record = AppLockEmergencyUnlockRecord(
            triggerPackageName = "com.xingin.xhs",
            unlockedPackages = listOf("com.ss.android.ugc.aweme", "com.xingin.xhs"),
            assistantId = UUID.randomUUID().toString(),
            conversationId = UUID.randomUUID().toString(),
            lockerName = "助手",
            unlockSource = "overlay_double_tap",
            unlockedAtMs = at,
        )
        val labels = mapOf(
            "com.xingin.xhs" to "小红书",
            "com.ss.android.ugc.aweme" to "抖音",
        )
        val text = formatAppLockEmergencyUnlockFeedback(
            record = record,
            resolveAppLabel = { labels[it] ?: it },
            hostAddress = HostUserAddress("用户"),
            zoneId = ZoneId.of("Asia/Shanghai"),
        )
        assertTrue(text.contains("[应用锁强制解锁提醒]"))
        assertTrue(text.contains("用户刚刚在全屏拦人页双击触发了「紧急解除全部锁定」"))
        assertTrue(text.contains("当时尝试打开的应用：小红书（com.xingin.xhs）"))
        assertTrue(text.contains("已解除锁定的应用：抖音（com.ss.android.ugc.aweme）、小红书（com.xingin.xhs）"))
        assertTrue(text.contains("解除时间：2026-12-27 00:32:10"))

        val notifText = formatAppLockEmergencyUnlockFeedback(
            record = record.copy(triggerPackageName = null, unlockSource = "notification_unlock_all"),
            resolveAppLabel = { labels[it] ?: it },
            hostAddress = HostUserAddress(),
            zoneId = ZoneId.of("Asia/Shanghai"),
        )
        assertTrue(notifText.contains("通过系统通知栏触发了「紧急解除全部锁定」"))
        assertFalse(notifText.contains("当时尝试打开的应用"))
    }
}
