package com.lover.connect

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CompanionLockScreenControllerTest {
    @get:Rule val temporary = TemporaryFolder()

    private class FakeLockHost : LockScreenRuntimeHost {
        var adminActive = true
        var serviceEnabled = true
        var alreadyLocked = false
        var canNotify = true
        var postShouldSucceed = true
        var gentleHomeAvailable = true
        var lockCalls = 0
        var homeCalls = 0
        var dismissedCalls = 0
        val dismissedSessionIds = mutableListOf<Long>()
        val activeNotifications = mutableSetOf<Long>()
        val postedSessions = mutableListOf<PendingLockScreenSession>()
        val scheduled = mutableListOf<ScheduledTask>()

        class ScheduledTask(val delayMs: Long, val action: () -> Unit) : LockScreenCancelable {
            var cancelled = false
            override fun cancel() { cancelled = true }
            fun fire() { if (!cancelled) action() }
        }

        override fun isDeviceAdminActive() = adminActive
        override fun isServiceEnabled() = serviceEnabled
        override fun isDeviceAlreadyLockedOrScreenOff() = alreadyLocked
        override fun canPostCountdownNotification() = canNotify
        override fun postCountdownNotification(session: PendingLockScreenSession): Boolean {
            if (!postShouldSucceed) return false
            postedSessions += session
            activeNotifications += session.sessionId
            return true
        }
        override fun dismissCountdownNotification(sessionId: Long) {
            dismissedCalls++
            dismissedSessionIds += sessionId
            activeNotifications -= sessionId
        }
        override fun tryGentleReturnHome(): Boolean {
            if (!gentleHomeAvailable) return false
            homeCalls++
            return true
        }
        override fun lockNow(): Boolean {
            if (!adminActive) return false
            lockCalls++
            return true
        }
        override fun scheduleDelay(delayMs: Long, action: () -> Unit): LockScreenCancelable =
            ScheduledTask(delayMs, action).also { scheduled += it }
    }

    @Test fun immediateModeLocksImmediatelyWhenHumanAndAiBothZero() {
        val host = FakeLockHost()
        val engine = LockScreenGraceEngine(host, { 1_000L }, { 1_700_000_000_000L })
        val reply = engine.requestLock(humanPresetSeconds = 0, humanGentleHomeEnabled = false)
        assertEquals("已锁屏", reply)
        assertEquals(1, host.lockCalls)
        assertTrue(host.postedSessions.isEmpty())
        assertNull(engine.currentPendingSession())
    }

    @Test fun humanPresetIsStrictFloorThatAiCannotShortenOrBypass() {
        var now = 10_000L
        val host = FakeLockHost()
        val engine = LockScreenGraceEngine(host, { now }, { 1_700_000_000_000L + now })

        // Human preset is 60s; AI requests 0s -> effective MUST stay 60s.
        val first = engine.requestLock(
            humanPresetSeconds = 60,
            humanGentleHomeEnabled = true,
            aiRequestedGraceSeconds = 0,
            aiMessage = "晚安\n早点睡",
        )
        assertTrue(first.contains("60 秒后自动锁屏"))
        assertEquals(0, host.lockCalls)
        assertEquals(1, host.homeCalls)
        assertEquals(1, host.postedSessions.size)
        assertEquals("晚安 早点睡", host.postedSessions.single().message)
        assertEquals(60_000L, host.scheduled.single().delayMs)

        // Duplicate immediate lock attempt during active countdown MUST NOT bypass or shorten!
        now += 15_000L
        val dup = engine.requestLock(humanPresetSeconds = 0, humanGentleHomeEnabled = false, aiRequestedGraceSeconds = 0)
        assertTrue(dup.contains("剩余 45 秒"))
        assertEquals(0, host.lockCalls)
        assertEquals(1, host.scheduled.size)

        // Firing the scheduled task locks cleanly once.
        now += 45_000L
        host.scheduled.single().fire()
        assertEquals(1, host.lockCalls)
        assertEquals(1, host.dismissedCalls)
        assertNull(engine.currentPendingSession())
    }

    @Test fun humanCancelStopsPendingLockAndStaleSessionTapCannotAffectNextSession() {
        val host = FakeLockHost()
        val engine = LockScreenGraceEngine(host, { 1_000L }, { 1_700_000_000_000L })

        engine.requestLock(humanPresetSeconds = 60, humanGentleHomeEnabled = false)
        val firstSession = engine.currentPendingSession()!!
        val firstTask = host.scheduled.last()

        // Human cancels session 1.
        assertTrue(engine.cancel(firstSession.sessionId))
        assertTrue(firstTask.cancelled)
        assertNull(engine.currentPendingSession())
        // Even if timer callback were invoked concurrently after cancel, it must no-op.
        engine.onTimerFired(firstSession.sessionId)
        assertEquals(0, host.lockCalls)

        // Start session 2; stale session 1 cancel/lockNow buttons MUST be ignored!
        engine.requestLock(humanPresetSeconds = 60, humanGentleHomeEnabled = false)
        val secondSession = engine.currentPendingSession()!!
        assertNotEquals(firstSession.sessionId, secondSession.sessionId)
        assertFalse(engine.cancel(firstSession.sessionId))
        assertFalse(engine.lockNowFromCountdown(firstSession.sessionId))
        assertNotNull(engine.currentPendingSession())
        assertEquals(0, host.lockCalls)

        // Clicking lockNow for active session 2 locks immediately and cancels its timer.
        assertTrue(engine.lockNowFromCountdown(secondSession.sessionId))
        assertEquals(1, host.lockCalls)
        assertTrue(host.scheduled.last().cancelled)
        assertNull(engine.currentPendingSession())
    }

    @Test fun missingNotificationPermissionOrStoppedServiceFailsClosedWithoutStealthLock() {
        val host = FakeLockHost().apply { canNotify = false }
        val engine = LockScreenGraceEngine(host, { 1_000L }, { 1_700_000_000_000L })

        val denied = engine.requestLock(humanPresetSeconds = 60, humanGentleHomeEnabled = false)
        assertTrue(denied.startsWith("锁屏失败"))
        assertEquals(0, host.lockCalls)
        assertTrue(host.scheduled.isEmpty())

        // Re-enable notification, schedule, then disable service before expiry -> no lock.
        host.canNotify = true
        engine.requestLock(humanPresetSeconds = 30, humanGentleHomeEnabled = false)
        host.serviceEnabled = false
        host.scheduled.single().fire()
        assertEquals(0, host.lockCalls)
        assertNull(engine.currentPendingSession())

        // Already locked device at expiry skips lockNow cleanly.
        host.serviceEnabled = true
        engine.requestLock(humanPresetSeconds = 30, humanGentleHomeEnabled = false)
        host.alreadyLocked = true
        host.scheduled.last().fire()
        assertEquals(0, host.lockCalls)
    }

    @Test fun gentleReturnHomeRequiresHumanToggleAndRejectsInvalidToolArguments() = runTest {
        val host = FakeLockHost()
        val engine = LockScreenGraceEngine(host, { 1_000L }, { 1_700_000_000_000L })

        // Human toggle OFF + AI requests return_home=true -> must NOT go home!
        engine.requestLock(humanPresetSeconds = 0, humanGentleHomeEnabled = false, aiRequestedGraceSeconds = 45, aiRequestedReturnHome = true)
        assertEquals(0, host.homeCalls)
        assertTrue(engine.cancel())

        // Validate schema enforcement through CompanionNativeTools.
        val runtime = object : CompanionRuntimeGateway {
            var calls = 0
            override fun available() = true
            override fun permissionProblem(name: String, arguments: org.json.JSONObject): String? = null
            override fun execute(name: String, arguments: org.json.JSONObject): String {
                calls++
                return "已启动晚安锁屏宽限倒计时"
            }
        }
        val bridge = CompanionNativeTools(runtime, CompanionMemoryStore(temporary.root), StandardTestDispatcher(testScheduler))
        assertEquals("invalid_arguments", bridge.execute("lock_screen", """{"grace_seconds":-1}""").errorCode)
        assertEquals("invalid_arguments", bridge.execute("lock_screen", """{"grace_seconds":301}""").errorCode)
        assertEquals("invalid_arguments", bridge.execute("lock_screen", """{"message":"${"a".repeat(81)}"}""").errorCode)
        assertEquals("invalid_arguments", bridge.execute("lock_screen", """{"return_home":"yes"}""").errorCode)
        assertEquals(0, runtime.calls)

        val valid = bridge.execute("lock_screen", """{"grace_seconds":60,"message":"早点睡","return_home":true}""")
        assertTrue(valid.ok)
        assertEquals(1, runtime.calls)
    }

    @Test fun interleavedCancelAndRescheduleNeverDismissesNewSessionNotification() {
        val host = FakeLockHost()
        val engine = LockScreenGraceEngine(host, { 1_000L }, { 1_700_000_000_000L })

        engine.requestLock(humanPresetSeconds = 60, humanGentleHomeEnabled = false)
        val first = engine.currentPendingSession()!!
        assertTrue(first.sessionId in host.activeNotifications)

        // Cancel session 1 then immediately schedule session 2.
        assertTrue(engine.cancel(first.sessionId))
        assertEquals(listOf(first.sessionId), host.dismissedSessionIds)
        assertFalse(first.sessionId in host.activeNotifications)

        engine.requestLock(humanPresetSeconds = 60, humanGentleHomeEnabled = false)
        val second = engine.currentPendingSession()!!
        assertNotEquals(first.sessionId, second.sessionId)
        assertEquals(setOf(second.sessionId), host.activeNotifications)

        // Late timer fire or late cancel for session 1 must NOT touch session 2's notification!
        engine.onTimerFired(first.sessionId)
        assertFalse(engine.cancel(first.sessionId))
        assertEquals(setOf(second.sessionId), host.activeNotifications)
        assertNotEquals(lockCountdownNotificationTag(first.sessionId), lockCountdownNotificationTag(second.sessionId))

        // Vivo passive compatibility policy disables active app interventions (including gentle home).
        assertEquals(
            DeviceCompatibility.AppInterventionMode.OEM_PASSIVE_COMPAT,
            DeviceCompatibility.appInterventionMode("vivo", "vivo"),
        )
    }

    @Test fun timerFireAndImmediateLockSerializeWithConcurrentReschedule() {
        val enteredServiceCheck = java.util.concurrent.CountDownLatch(1)
        val allowFinishLock = java.util.concurrent.CountDownLatch(1)
        val bFinished = java.util.concurrent.CountDownLatch(1)
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val scheduled = mutableListOf<() -> Unit>()
        var lockCalls = 0

        val host = object : LockScreenRuntimeHost {
            override fun isDeviceAdminActive() = true
            override fun isServiceEnabled(): Boolean {
                events += "a_check"
                enteredServiceCheck.countDown()
                allowFinishLock.await(3, java.util.concurrent.TimeUnit.SECONDS)
                return true
            }
            override fun isDeviceAlreadyLockedOrScreenOff() = false
            override fun canPostCountdownNotification() = true
            override fun postCountdownNotification(session: PendingLockScreenSession): Boolean {
                events += "post_${session.sessionId}"
                return true
            }
            override fun dismissCountdownNotification(sessionId: Long) {}
            override fun tryGentleReturnHome() = false
            override fun lockNow(): Boolean {
                lockCalls++
                events += "lock_$lockCalls"
                return true
            }
            override fun scheduleDelay(delayMs: Long, action: () -> Unit): LockScreenCancelable {
                scheduled += action
                return object : LockScreenCancelable { override fun cancel() {} }
            }
        }

        val engine = LockScreenGraceEngine(host, { 1_000L }, { 1_700_000_000_000L })
        engine.requestLock(humanPresetSeconds = 60, humanGentleHomeEnabled = false)
        assertEquals(1L, engine.currentPendingSession()?.sessionId)

        val threadA = Thread { scheduled.first().invoke() }
        threadA.start()
        assertTrue(enteredServiceCheck.await(3, java.util.concurrent.TimeUnit.SECONDS))

        // While A is mid-lock execution, B tries to schedule a new 60s countdown -> must BLOCK until A finishes!
        val threadB = Thread {
            engine.requestLock(humanPresetSeconds = 60, humanGentleHomeEnabled = false)
            bFinished.countDown()
        }
        threadB.start()
        assertFalse(bFinished.await(150, java.util.concurrent.TimeUnit.MILLISECONDS))

        allowFinishLock.countDown()
        threadA.join(3_000L)
        threadB.join(3_000L)
        assertEquals(1, lockCalls)
        assertEquals(2L, engine.currentPendingSession()?.sessionId)
        // Strict ordering: A's lock_1 MUST finish BEFORE B's post_2 is even accepted!
        assertTrue(events.indexOf("lock_1") < events.indexOf("post_2"))
    }
}
