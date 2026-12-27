package com.lover.connect

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.math.ceil

const val LOCK_SCREEN_GRACE_PREF_KEY = "lock_screen_grace_seconds"
const val LOCK_SCREEN_GENTLE_HOME_PREF_KEY = "lock_screen_gentle_home_first"
const val LOCK_SCREEN_MAX_GRACE_SECONDS = 300
const val LOCK_SCREEN_DEFAULT_GRACE_SECONDS = 0
val LOCK_SCREEN_GRACE_PRESETS: List<Int> = listOf(0, 30, 60, 120)
const val LOCK_SCREEN_COUNTDOWN_CHANNEL_ID = "lc_lock_countdown"
const val LOCK_SCREEN_COUNTDOWN_NOTIFICATION_ID = 54099
internal fun lockCountdownNotificationTag(sessionId: Long): String = "orbis_lock_$sessionId"
const val ACTION_CANCEL_PENDING_LOCK = "com.lover.connect.ACTION_CANCEL_PENDING_LOCK"
const val ACTION_LOCK_NOW_PENDING_LOCK = "com.lover.connect.ACTION_LOCK_NOW_PENDING_LOCK"
const val EXTRA_LOCK_SESSION_ID = "lock_session_id"

data class PendingLockScreenSession(
    val sessionId: Long,
    val createdAtElapsedMs: Long,
    val deadlineElapsedMs: Long,
    val deadlineWallMs: Long,
    val graceSeconds: Int,
    val message: String,
    val gentleHomePerformed: Boolean,
) {
    fun remainingSeconds(nowElapsedMs: Long): Int =
        ceil(((deadlineElapsedMs - nowElapsedMs).coerceAtLeast(0L)) / 1000.0).toInt()
}

fun readLockScreenGraceSeconds(prefs: SharedPreferences): Int =
    runCatching { prefs.getInt(LOCK_SCREEN_GRACE_PREF_KEY, LOCK_SCREEN_DEFAULT_GRACE_SECONDS) }
        .getOrDefault(LOCK_SCREEN_DEFAULT_GRACE_SECONDS)
        .coerceIn(0, LOCK_SCREEN_MAX_GRACE_SECONDS)

fun readLockScreenGentleHomeFirst(prefs: SharedPreferences): Boolean =
    runCatching { prefs.getBoolean(LOCK_SCREEN_GENTLE_HOME_PREF_KEY, false) }.getOrDefault(false)

/**
 * Human preset grace is a floor that AI cannot reduce or bypass.
 * AI may only request an equal or gentler (longer) grace period within [0..300]s.
 */
fun computeEffectiveLockGraceSeconds(humanPresetSeconds: Int, aiRequestedSeconds: Int?): Int {
    val floor = humanPresetSeconds.coerceIn(0, LOCK_SCREEN_MAX_GRACE_SECONDS)
    val requested = (aiRequestedSeconds ?: 0).coerceIn(0, LOCK_SCREEN_MAX_GRACE_SECONDS)
    return maxOf(floor, requested)
}

fun sanitizeLockScreenMessage(raw: String?): String =
    Regex("[\\r\\n\\p{Cntrl}]+")
        .replace(raw.orEmpty(), " ")
        .trim()
        .take(80)
        .ifEmpty { "晚安，倒计时结束后将自动锁屏" }

internal interface LockScreenCancelable {
    fun cancel()
}

internal interface LockScreenRuntimeHost {
    fun isDeviceAdminActive(): Boolean
    fun isServiceEnabled(): Boolean
    fun isDeviceAlreadyLockedOrScreenOff(): Boolean
    fun canPostCountdownNotification(): Boolean
    fun postCountdownNotification(session: PendingLockScreenSession): Boolean
    fun dismissCountdownNotification(sessionId: Long)
    fun tryGentleReturnHome(): Boolean
    fun lockNow(): Boolean
    fun scheduleDelay(delayMs: Long, action: () -> Unit): LockScreenCancelable
}

/**
 * Pure, deterministic state machine for immediate or bedtime-grace lock_screen execution (#39).
 * Prevents concurrent duplicate lock calls from shortening an active human grace window,
 * and uses generation-bound session IDs so cancelled or stale notifications can never lock later.
 */
internal class LockScreenGraceEngine(
    private val host: LockScreenRuntimeHost,
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
    private val wallClock: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var nextSessionId: Long = 1L
    private var activeSession: PendingLockScreenSession? = null
    private var activeTimer: LockScreenCancelable? = null

    fun currentPendingSession(): PendingLockScreenSession? = synchronized(lock) { activeSession }

    fun requestLock(
        humanPresetSeconds: Int,
        humanGentleHomeEnabled: Boolean,
        aiRequestedGraceSeconds: Int? = null,
        aiMessage: String? = null,
        aiRequestedReturnHome: Boolean? = null,
    ): String {
        if (!host.isDeviceAdminActive()) {
            return "锁屏失败：未激活设备管理员，请在App中点击激活"
        }
        val effectiveGrace = computeEffectiveLockGraceSeconds(humanPresetSeconds, aiRequestedGraceSeconds)
        val sanitizedMessage = sanitizeLockScreenMessage(aiMessage)

        val scheduledSession: PendingLockScreenSession = synchronized(lock) {
            val existing = activeSession
            if (existing != null) {
                val remain = existing.remainingSeconds(elapsedClock())
                return "已有晚安锁屏宽限倒计时正在进行（剩余 ${remain} 秒，编号 #${existing.sessionId}），期间人类可随时取消；未重复排期或缩短倒计时。"
            }
            if (effectiveGrace == 0) {
                return try {
                    if (host.lockNow()) "已锁屏" else "锁屏失败：设备管理员未生效"
                } catch (e: Exception) {
                    "锁屏失败：${e.message ?: "unknown"}"
                }
            }
            if (!host.canPostCountdownNotification()) {
                return "锁屏失败：宽限倒计时需要开启通知权限及「晚安锁屏倒计时」通知渠道，以便人类随时取消"
            }
            val nowElapsed = elapsedClock()
            val nowWall = wallClock()
            val sessionId = nextSessionId++
            val gentleHomePerformed = if (humanGentleHomeEnabled && aiRequestedReturnHome != false) {
                runCatching { host.tryGentleReturnHome() }.getOrDefault(false)
            } else false
            val session = PendingLockScreenSession(
                sessionId = sessionId,
                createdAtElapsedMs = nowElapsed,
                deadlineElapsedMs = nowElapsed + effectiveGrace * 1000L,
                deadlineWallMs = nowWall + effectiveGrace * 1000L,
                graceSeconds = effectiveGrace,
                message = sanitizedMessage,
                gentleHomePerformed = gentleHomePerformed,
            )
            val posted = runCatching { host.postCountdownNotification(session) }.getOrDefault(false)
            if (!posted) {
                return "锁屏失败：宽限倒计时通知发送失败，为避免无提示锁屏已中止"
            }
            activeSession = session
            activeTimer = host.scheduleDelay(effectiveGrace * 1000L) {
                onTimerFired(sessionId)
            }
            session
        }

        val homeNote = if (scheduledSession.gentleHomePerformed) "已温柔返回桌面，" else ""
        return "已启动晚安锁屏宽限倒计时（${scheduledSession.graceSeconds} 秒后自动锁屏，编号 #${scheduledSession.sessionId}）：${homeNote}已发送可随时取消的倒计时通知（人类可点「取消锁屏」或「立即锁屏」；尚未锁定屏幕）。"
    }

    fun cancel(expectedSessionId: Long? = null): Boolean {
        synchronized(lock) {
            val current = activeSession ?: return false
            if (expectedSessionId != null && current.sessionId != expectedSessionId) return false
            val dismissedSessionId = current.sessionId
            val handleToCancel = activeTimer
            activeSession = null
            activeTimer = null
            runCatching { handleToCancel?.cancel() }
            runCatching { host.dismissCountdownNotification(dismissedSessionId) }
        }
        return true
    }

    fun lockNowFromCountdown(expectedSessionId: Long): Boolean {
        synchronized(lock) {
            val current = activeSession ?: return false
            if (current.sessionId != expectedSessionId) return false
            val handleToCancel = activeTimer
            activeSession = null
            activeTimer = null
            runCatching { handleToCancel?.cancel() }
            runCatching { host.dismissCountdownNotification(expectedSessionId) }
            if (!host.isDeviceAdminActive()) return false
            if (host.isDeviceAlreadyLockedOrScreenOff()) return true
            return runCatching { host.lockNow() }.getOrDefault(false)
        }
    }

    internal fun onTimerFired(sessionId: Long) {
        synchronized(lock) {
            val current = activeSession ?: return
            if (current.sessionId != sessionId) return
            activeSession = null
            activeTimer = null
            runCatching { host.dismissCountdownNotification(sessionId) }
            if (!host.isServiceEnabled()) return
            if (!host.isDeviceAdminActive()) return
            if (host.isDeviceAlreadyLockedOrScreenOff()) return
            runCatching { host.lockNow() }
        }
    }
}

object AndroidCompanionLockScreen {
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "orbis-lock-grace").apply { isDaemon = true }
    }
    @Volatile
    private var appContextRef: Context? = null

    private val engine by lazy {
        LockScreenGraceEngine(
            host = object : LockScreenRuntimeHost {
                private fun ctx(): Context? = appContextRef

                override fun isDeviceAdminActive(): Boolean {
                    val context = ctx() ?: return false
                    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    return dpm.isAdminActive(ComponentName(context, LockScreenReceiver::class.java))
                }

                override fun isServiceEnabled(): Boolean {
                    val context = ctx() ?: return false
                    return McpServiceController.isEnabled(context) && McpService.instance != null
                }

                override fun isDeviceAlreadyLockedOrScreenOff(): Boolean {
                    val context = ctx() ?: return true
                    val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    return km.isDeviceLocked || !pm.isInteractive
                }

                override fun canPostCountdownNotification(): Boolean {
                    val context = ctx() ?: return false
                    return hasCountdownNotificationPermission(context)
                }

                override fun postCountdownNotification(session: PendingLockScreenSession): Boolean {
                    val context = ctx() ?: return false
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    ensureCountdownChannel(nm)
                    val cancelIntent = Intent(context, LockScreenCountdownReceiver::class.java).apply {
                        action = ACTION_CANCEL_PENDING_LOCK
                        putExtra(EXTRA_LOCK_SESSION_ID, session.sessionId)
                    }
                    val lockNowIntent = Intent(context, LockScreenCountdownReceiver::class.java).apply {
                        action = ACTION_LOCK_NOW_PENDING_LOCK
                        putExtra(EXTRA_LOCK_SESSION_ID, session.sessionId)
                    }
                    val cancelPi = PendingIntent.getBroadcast(
                        context,
                        (54100 + (session.sessionId % 1000)).toInt(),
                        cancelIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    val lockNowPi = PendingIntent.getBroadcast(
                        context,
                        (55100 + (session.sessionId % 1000)).toInt(),
                        lockNowIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    val builder = Notification.Builder(context, LOCK_SCREEN_COUNTDOWN_CHANNEL_ID)
                        .setSmallIcon(android.R.drawable.ic_lock_idle_lock)
                        .setContentTitle("晚安锁屏倒计时（${session.graceSeconds} 秒）")
                        .setContentText(session.message)
                        .setStyle(
                            Notification.BigTextStyle().bigText(
                                "${session.message}\n将在倒计时结束后自动锁屏，可随时点「取消锁屏」跳过本次。"
                            )
                        )
                        .setOngoing(true)
                        .setAutoCancel(false)
                        .setOnlyAlertOnce(true)
                        .setWhen(session.deadlineWallMs)
                        .setShowWhen(true)
                        .setUsesChronometer(true)
                        .setChronometerCountDown(true)
                        .addAction(
                            Notification.Action.Builder(null, "取消锁屏", cancelPi).build()
                        )
                        .addAction(
                            Notification.Action.Builder(null, "立即锁屏", lockNowPi).build()
                        )
                    nm.notify(lockCountdownNotificationTag(session.sessionId), LOCK_SCREEN_COUNTDOWN_NOTIFICATION_ID, builder.build())
                    return true
                }

                override fun dismissCountdownNotification(sessionId: Long) {
                    val context = ctx() ?: return
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(lockCountdownNotificationTag(sessionId), LOCK_SCREEN_COUNTDOWN_NOTIFICATION_ID)
                }

                override fun tryGentleReturnHome(): Boolean {
                    val context = ctx() ?: return false
                    if (!DeviceCompatibility.activeAppInterventionsSupported()) return false
                    if (isDeviceAlreadyLockedOrScreenOff()) return false
                    val service = LCAccessibilityService.instance ?: return false
                    return service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                }

                override fun lockNow(): Boolean {
                    val context = ctx() ?: return false
                    val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
                    val componentName = ComponentName(context, LockScreenReceiver::class.java)
                    if (!dpm.isAdminActive(componentName)) return false
                    dpm.lockNow()
                    return true
                }

                override fun scheduleDelay(delayMs: Long, action: () -> Unit): LockScreenCancelable {
                    val future: ScheduledFuture<*> = scheduler.schedule(action, delayMs, TimeUnit.MILLISECONDS)
                    return object : LockScreenCancelable {
                        override fun cancel() {
                            future.cancel(false)
                        }
                    }
                }
            }
        )
    }

    fun ensureCountdownChannel(nm: NotificationManager) {
        val channel = NotificationChannel(
            LOCK_SCREEN_COUNTDOWN_CHANNEL_ID,
            "晚安锁屏倒计时",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "锁屏宽限倒计时提醒，提供「取消锁屏」与「立即锁屏」快捷操作"
        }
        nm.createNotificationChannel(channel)
    }

    fun hasCountdownNotificationPermission(context: Context): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return false
        if (!nm.areNotificationsEnabled()) return false
        ensureCountdownChannel(nm)
        return nm.getNotificationChannel(LOCK_SCREEN_COUNTDOWN_CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun currentPendingSession(): PendingLockScreenSession? = engine.currentPendingSession()

    fun requestLock(context: Context, args: JSONObject): String {
        appContextRef = context.applicationContext
        val prefs = context.applicationContext.getSharedPreferences("lc_config", Context.MODE_PRIVATE)
        val humanPreset = readLockScreenGraceSeconds(prefs)
        val humanGentleHome = readLockScreenGentleHomeFirst(prefs)
        val aiGrace = if (args.has("grace_seconds") && !args.isNull("grace_seconds")) {
            (args.opt("grace_seconds") as? Number)?.toInt()
        } else null
        val aiMessage = if (args.has("message") && !args.isNull("message")) {
            args.opt("message") as? String
        } else null
        val aiReturnHome = if (args.has("return_home") && !args.isNull("return_home")) {
            args.opt("return_home") as? Boolean
        } else null
        return engine.requestLock(
            humanPresetSeconds = humanPreset,
            humanGentleHomeEnabled = humanGentleHome,
            aiRequestedGraceSeconds = aiGrace,
            aiMessage = aiMessage,
            aiRequestedReturnHome = aiReturnHome,
        )
    }

    fun cancel(context: Context, sessionId: Long? = null): Boolean {
        appContextRef = context.applicationContext
        return engine.cancel(sessionId)
    }

    fun lockNowFromCountdown(context: Context, sessionId: Long): Boolean {
        appContextRef = context.applicationContext
        return engine.lockNowFromCountdown(sessionId)
    }

    fun cancelAll(context: Context) {
        appContextRef = context.applicationContext
        engine.cancel(null)
    }
}
