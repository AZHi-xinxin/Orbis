package me.rerere.rikkahub.data.orbis.body

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.AtomicFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.orbis.sentinel.OrbisSentinelPresence
import me.rerere.rikkahub.service.OrbisVoiceCallRuntime
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Lightweight, permission-free observer of objective phone-side facts only:
 * screen/lock/Orbis-foreground, charging, voice-call activity, and low-power
 * hardware TYPE_SIGNIFICANT_MOTION while screen is off.
 * Never reads home devices, cameras, geofences, or UsageStats.
 */
class OrbisBodyDeviceObserver private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val file = AtomicFile(File(appContext.noBackupFilesDir, "orbis-device-facts-v1.json"))
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(String?) -> Unit>()
    private val userPresentListeners = CopyOnWriteArrayList<() -> Unit>()

    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
    private val sensorManager = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val significantMotionSensor: Sensor? =
        runCatching { sensorManager?.getDefaultSensor(Sensor.TYPE_SIGNIFICANT_MOTION) }.getOrNull()

    private val lock = Any()
    private var timeline: BodyDeviceTimeline = loadPersisted()
    private var chargingKnown: Boolean? = readStickyCharging()
    private var inCallActive: Boolean = false
    private var motionArmed: Boolean = false
    private var motionMovingUntil: Long = 0L

    private val motionSettleRunnable = Runnable {
        refresh(OrbisSentinelPresence.currentVisibleConversationId())
    }

    private val motionListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {
            val now = System.currentTimeMillis()
            synchronized(lock) {
                motionArmed = false
                motionMovingUntil = now + MOTION_COOLDOWN_MS
            }
            mainHandler.removeCallbacks(motionSettleRunnable)
            mainHandler.postDelayed(motionSettleRunnable, MOTION_COOLDOWN_MS)
            refresh(OrbisSentinelPresence.currentVisibleConversationId(), nowOverride = now)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            synchronized(lock) {
                when (action) {
                    Intent.ACTION_POWER_CONNECTED -> chargingKnown = true
                    Intent.ACTION_POWER_DISCONNECTED -> chargingKnown = false
                }
            }
            refresh(OrbisSentinelPresence.currentVisibleConversationId())
            if (action == Intent.ACTION_USER_PRESENT) {
                scope.launch {
                    runCatching { me.rerere.rikkahub.ui.widget.OrbisCharacterWidget.onDeviceUnlocked(appContext) }
                    userPresentListeners.forEach { listener -> runCatching { listener() } }
                }
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                appContext.registerReceiver(receiver, filter)
            }
        }
        OrbisSentinelPresence.addVisibilityListener { _, conversationId ->
            refresh(conversationId)
        }
        scope.launch {
            runCatching {
                OrbisVoiceCallRuntime.get(appContext).callState
                    .map { it.isActive }
                    .distinctUntilChanged()
                    .collect { active ->
                        synchronized(lock) { inCallActive = active }
                        refresh(OrbisSentinelPresence.currentVisibleConversationId())
                    }
            }
        }
        refresh(OrbisSentinelPresence.currentVisibleConversationId())
    }

    fun addTransitionListener(listener: (String?) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun addUserPresentListener(listener: () -> Unit) {
        userPresentListeners.addIfAbsent(listener)
    }

    fun snapshot(now: Long = System.currentTimeMillis()): BodyDeviceTimeline {
        val changed = refreshInternal(OrbisSentinelPresence.currentVisibleConversationId(), now)
        if (changed) notifyListeners(OrbisSentinelPresence.currentVisibleConversationId())
        return synchronized(lock) { timeline }
    }

    fun refresh(activeConversationId: String? = null, nowOverride: Long? = null) {
        val now = nowOverride ?: System.currentTimeMillis()
        val changed = refreshInternal(activeConversationId, now)
        if (changed) notifyListeners(activeConversationId)
    }

    private fun refreshInternal(activeConversationId: String?, now: Long): Boolean {
        val interactive = runCatching { powerManager?.isInteractive }.getOrNull() ?: true
        val locked = runCatching { keyguardManager?.isKeyguardLocked }.getOrNull() ?: false
        val orbisVisible = activeConversationId != null || OrbisSentinelPresence.hasVisible()
        val liveCharging = readStickyCharging()
        val liveInCall = runCatching { OrbisVoiceCallRuntime.get(appContext).callState.value.isActive }.getOrNull()
        val screen = when {
            !interactive -> BodyDeviceScreen.SCREEN_OFF
            locked -> BodyDeviceScreen.SCREEN_ON_LOCKED
            orbisVisible -> BodyDeviceScreen.UNLOCKED_ORBIS
            else -> BodyDeviceScreen.UNLOCKED_OTHER
        }

        val snapshotToSave: BodyDeviceTimeline?
        val changed: Boolean
        synchronized(lock) {
            if (liveCharging != null) chargingKnown = liveCharging
            if (liveInCall != null) inCallActive = liveInCall
            // If Doze delayed the post-motion cooldown callback, commit the exact STILL transition timestamp first
            // while preserving the charging/inCall facts that held at motionMovingUntil.
            val prevSnapshot = timeline.segments.lastOrNull()?.snapshot
            if (screen == BodyDeviceScreen.SCREEN_OFF && significantMotionSensor != null &&
                motionMovingUntil in 1L..now &&
                prevSnapshot?.motion == BodyDeviceMotion.MOVING
            ) {
                timeline = timeline.record(
                    motionMovingUntil,
                    prevSnapshot.copy(screen = BodyDeviceScreen.SCREEN_OFF, motion = BodyDeviceMotion.STILL),
                )
            }

            val motion = when {
                screen != BodyDeviceScreen.SCREEN_OFF -> {
                    cancelMotionTriggerLocked()
                    motionMovingUntil = 0L
                    BodyDeviceMotion.UNKNOWN
                }
                significantMotionSensor == null -> BodyDeviceMotion.UNKNOWN
                now < motionMovingUntil -> BodyDeviceMotion.MOVING
                else -> {
                    armMotionTriggerLocked()
                    BodyDeviceMotion.STILL
                }
            }

            val currentSnapshot = BodyDeviceSnapshot(
                screen = screen,
                motion = motion,
                charging = chargingKnown,
                inCall = inCallActive,
            )
            val before = timeline
            val after = before.record(now, currentSnapshot)
            changed = after != before
            timeline = after
            snapshotToSave = if (changed) after else null
        }

        if (snapshotToSave != null) {
            scope.launch { persist(snapshotToSave) }
        }
        return changed
    }

    private fun armMotionTriggerLocked() {
        if (motionArmed) return
        val sensor = significantMotionSensor ?: return
        val manager = sensorManager ?: return
        motionArmed = runCatching { manager.requestTriggerSensor(motionListener, sensor) }.getOrDefault(false)
    }

    private fun cancelMotionTriggerLocked() {
        if (!motionArmed) return
        val sensor = significantMotionSensor ?: return
        val manager = sensorManager ?: return
        runCatching { manager.cancelTriggerSensor(motionListener, sensor) }
        motionArmed = false
    }

    private fun notifyListeners(conversationId: String?) {
        if (listeners.isEmpty()) return
        scope.launch {
            listeners.forEach { listener -> runCatching { listener(conversationId) } }
        }
    }

    private fun readStickyCharging(): Boolean? = runCatching {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1)
        if (plugged < 0) null else plugged != 0
    }.getOrNull()

    private fun loadPersisted(): BodyDeviceTimeline = runCatching {
        if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) return BodyDeviceTimeline.EMPTY
        val text = file.openRead().use { it.readBytes().toString(Charsets.UTF_8) }
        json.decodeFromString<BodyDeviceTimeline>(text)
    }.getOrDefault(BodyDeviceTimeline.EMPTY)

    private fun persist(data: BodyDeviceTimeline) {
        runCatching {
            val encoded = json.encodeToString(data).toByteArray(Charsets.UTF_8)
            val out = file.startWrite()
            try {
                out.write(encoded)
                file.finishWrite(out)
            } catch (error: Throwable) {
                file.failWrite(out)
                throw error
            }
        }
    }

    companion object {
        private const val MOTION_COOLDOWN_MS = 120_000L

        @Volatile private var instance: OrbisBodyDeviceObserver? = null

        fun get(context: Context): OrbisBodyDeviceObserver = instance ?: synchronized(this) {
            instance ?: OrbisBodyDeviceObserver(context.applicationContext).also { instance = it }
        }
    }
}
