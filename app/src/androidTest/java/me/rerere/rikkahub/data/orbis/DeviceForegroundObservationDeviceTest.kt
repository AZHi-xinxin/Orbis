package me.rerere.rikkahub.data.orbis

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lover.connect.DeviceContextSnapshot
import com.lover.connect.LCAccessibilityService
import me.rerere.rikkahub.data.ai.IsolatedGenerationLoopRunner
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.UUID

/** Exercises the real callback and public snapshots, with isolated preferences and no system binding. */
@RunWith(AndroidJUnit4::class)
class DeviceForegroundObservationDeviceTest {
    private lateinit var context: Context
    private lateinit var service: LCAccessibilityService
    private val names = mutableSetOf<String>()
    private val fixture = "foreground-${UUID.randomUUID()}-"
    private val oldApp = "com.miui.securitycenter"

    @Before fun setup() {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst is IsolatedGenerationLoopRunner)
        check(inst.targetContext.applicationContext.javaClass == Application::class.java)
        check(Build.FINGERPRINT.contains("generic", true) || Build.MODEL.contains("sdk", true))
        check(LCAccessibilityService.instance == null)
        context = object : ContextWrapper(inst.targetContext) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
                names.add(fixture + name)
                return super.getSharedPreferences(fixture + name, mode)
            }
        }
        prefs("lc_device_context_config").edit().putBoolean("enabled", true).commit()
        service = LCAccessibilityService()
        ContextWrapper::class.java.getDeclaredMethod("attachBaseContext", Context::class.java).apply {
            isAccessible = true
        }.invoke(service, context)
        LCAccessibilityService.instance = service
    }

    @After fun cleanup() {
        LCAccessibilityService.instance = null
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        names.forEach { target.deleteSharedPreferences(it) }
    }

    private fun prefs(name: String = "lc_config") = context.getSharedPreferences(name, 0)
    private fun event(pkg: String?, type: Int = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
        @Suppress("DEPRECATION") val event = AccessibilityEvent.obtain(type)
        try { event.packageName = pkg; service.onAccessibilityEvent(event) }
        finally { @Suppress("DEPRECATION") event.recycle() }
        assertFalse(prefs("lc_diagnostics").contains("accessibility_last_callback_error"))
    }
    private fun foreground(now: Long = System.currentTimeMillis()): JSONObject =
        DeviceContextSnapshot.build(context, 0, 0, now).getJSONObject("observations").getJSONObject("foreground_app")
    private fun assertUnknown() {
        val fact = foreground()
        assertTrue(fact.isNull("package"))
        assertEquals("unknown", fact.getString("freshness"))
        assertFalse(DeviceContextSnapshot.pluginForeground(context).getBoolean("ok"))
    }

    @Test fun returningToHostReplacesOldExternalPackage() {
        event(oldApp)
        event(context.packageName)
        assertEquals(context.packageName, foreground().getString("package"))
        assertEquals("fresh", foreground().getString("freshness"))
    }

    @Test fun imeCannotRefreshOrCarryThePreviousAppAsCurrent() {
        event(oldApp)
        val observed = foreground().getLong("last_observed_at_ms")
        val ime = ComponentName.unflattenFromString(Settings.Secure.getString(context.contentResolver,
            Settings.Secure.DEFAULT_INPUT_METHOD))!!.packageName
        event(ime)
        assertUnknown()
        val last = foreground().getJSONObject("last_known")
        assertEquals(oldApp, last.getString("package"))
        assertEquals(observed, last.getLong("last_observed_at_ms"))
        event(context.packageName)
        assertEquals(context.packageName, foreground().getString("package"))
    }

    @Test fun unrelatedDiagnosticTimestampDoesNotMakeAnOldObservationFresh() {
        event(oldApp)
        val future = System.currentTimeMillis() + 10 * 60_000L
        prefs("lc_diagnostics").edit().putLong("accessibility_last_event_at", future).commit()
        assertEquals("recent", foreground(future).getString("freshness"))
        assertTrue(foreground(future).getLong("age_seconds") >= 600)
    }

    @Test fun unknownWindowChangeClearsCurrentIdentity() {
        event(oldApp)
        event(null, AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        assertUnknown()
    }

    @Test fun repeatingSameApplicationRefreshesOnlyItsOwnObservation() {
        event(oldApp)
        val first = foreground()
        android.os.SystemClock.sleep(20)
        event(oldApp)
        val second = foreground()
        assertEquals(first.getLong("since_ms"), second.getLong("since_ms"))
        assertTrue(second.getLong("last_observed_at_ms") > first.getLong("last_observed_at_ms"))
        assertFalse(second.getBoolean("is_current_screen_identity"))
    }

    @Test fun legacyPackageCannotBorrowGlobalCallbackFreshness() {
        prefs().edit().putString("current_foreground_package", oldApp)
            .putLong("current_foreground_since", System.currentTimeMillis() - 600_000L).commit()
        prefs("lc_diagnostics").edit().putLong("accessibility_last_event_at", System.currentTimeMillis()).commit()
        assertUnknown()
        assertEquals("unknown", foreground().getJSONObject("last_known").getString("freshness"))
    }

    @Test fun interruptionAndDisconnectionInvalidateEvidence() {
        event(oldApp)
        service.onInterrupt()
        assertUnknown()
        event(context.packageName)
        assertEquals("fresh", foreground().getString("freshness"))
        LCAccessibilityService.instance = null
        assertUnknown()
    }

    @Test fun disabledDeviceContextDoesNotExposeForegroundData() {
        event(oldApp)
        prefs("lc_device_context_config").edit().putBoolean("enabled", false).commit()
        assertFalse(DeviceContextSnapshot.pluginForeground(context).getBoolean("ok"))
        assertFalse(DeviceContextSnapshot.build(context, 0, 0).has("observations"))
    }
}
