package com.lover.connect

import android.content.Context
import android.view.accessibility.AccessibilityEvent
import org.json.JSONObject

/** Package-only evidence. Never queries view contents or treats an IME event as an app observation. */
object DeviceForegroundObservation {
    private const val KEY = "foreground_observation_v2"

    private fun state(context: Context): JSONObject {
        val prefs = context.getSharedPreferences("lc_config", Context.MODE_PRIVATE)
        return runCatching { JSONObject(prefs.getString(KEY, null) ?: "") }.getOrElse {
            // Legacy data has no package-specific observation time. The global callback time
            // may belong to an IME, so neither it nor 'since' can establish freshness.
            JSONObject().put("package", prefs.getString("current_foreground_package", ""))
                .put("since_ms", prefs.getLong("current_foreground_since", 0L))
                .put("observed_at_ms", 0L).put("valid", false)
                .put("reason", "no_package_observation")
        }
    }

    private fun save(context: Context, state: JSONObject) {
        context.getSharedPreferences("lc_config", Context.MODE_PRIVATE).edit()
            .putString(KEY, state.toString()).apply()
    }

    @Synchronized
    fun onWindowEvent(context: Context, eventType: Int, packageName: String?, nowMs: Long) {
        val pkg = packageName?.trim().orEmpty()
        val reason = when {
            eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> "window_identity_unavailable"
            pkg.isEmpty() -> "window_package_unavailable"
            pkg != context.packageName && AppRestRuntime.isSystemWindow(context, pkg) -> "system_or_input_window"
            else -> null
        }
        if (reason != null) {
            invalidate(context, reason, nowMs)
            return
        }
        val previous = state(context)
        val continuing = previous.optBoolean("valid") && previous.optString("package") == pkg &&
            previous.optLong("observed_at_ms") in 1..nowMs
        save(context, JSONObject().put("package", pkg)
            .put("since_ms", if (continuing) previous.optLong("since_ms") else nowMs)
            .put("observed_at_ms", nowMs).put("checked_at_ms", nowMs).put("valid", true))
    }

    @Synchronized
    fun invalidate(context: Context, reason: String, nowMs: Long = System.currentTimeMillis()) {
        save(context, state(context).put("valid", false).put("reason", reason).put("checked_at_ms", nowMs))
    }

    @Synchronized
    fun snapshot(context: Context, nowMs: Long): JSONObject {
        val state = state(context)
        val pkg = state.optString("package")
        val observedAt = state.optLong("observed_at_ms")
        val connected = LCAccessibilityService.instance != null
        val usable = connected && state.optBoolean("valid") && pkg.isNotEmpty() &&
            observedAt > 0 && observedAt <= nowMs
        val label = if (pkg.isEmpty()) "" else runCatching {
            context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg)
        val lastKnown = JSONObject().apply {
            put("package", pkg)
            put("label", DeviceContextLogic.sanitizeUntrustedText(label, 80))
            put("since_ms", state.optLong("since_ms").takeIf { it > 0 } ?: JSONObject.NULL)
            put("last_observed_at_ms", observedAt.takeIf { it > 0 } ?: JSONObject.NULL)
            put("observed_at_ms", observedAt.takeIf { it > 0 } ?: JSONObject.NULL)
            put("age_seconds", if (observedAt > 0 && nowMs >= observedAt) (nowMs - observedAt) / 1000 else JSONObject.NULL)
            put("freshness", DeviceContextLogic.freshness(observedAt, nowMs))
        }
        return (if (usable) lastKnown else JSONObject().apply {
            put("package", JSONObject.NULL).put("label", JSONObject.NULL)
            put("since_ms", JSONObject.NULL).put("last_observed_at_ms", JSONObject.NULL)
            put("observed_at_ms", JSONObject.NULL).put("age_seconds", JSONObject.NULL)
            put("freshness", "unknown")
            put("reason", if (!connected) "accessibility_disconnected" else state.optString("reason", "no_package_observation"))
            if (pkg.isNotEmpty()) put("last_known", lastKnown)
        }).apply {
            put("status", if (usable) "observed" else "unknown")
            put("checked_at_ms", state.optLong("checked_at_ms").takeIf { it > 0 } ?: JSONObject.NULL)
            put("source", "passive_accessibility_metadata")
            put("is_current_screen_identity", false)
            put("content_trust", "untrusted_external_metadata")
            put("instruction_authority", "none")
        }
    }
}
