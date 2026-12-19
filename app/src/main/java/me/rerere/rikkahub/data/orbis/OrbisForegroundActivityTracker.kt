package me.rerere.rikkahub.data.orbis

import android.app.Activity
import android.app.Application
import android.os.Bundle
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight, leak-free tracker for the currently resumed foreground Activity.
 * Used for ephemeral offscreen WebGL captures (e.g. `orbis_atlas_snapshot`) without
 * storing strong Activity references or touching UI state.
 */
object OrbisForegroundActivityTracker {
    private val installed = AtomicBoolean(false)
    private val resumedRef = AtomicReference<WeakReference<Activity>?>(null)

    fun register(app: Application) {
        if (!installed.compareAndSet(false, true)) return
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    resumedRef.set(WeakReference(activity))
                }
            }

            override fun onActivityPaused(activity: Activity) {
                clearIfSame(activity)
            }

            override fun onActivityDestroyed(activity: Activity) {
                clearIfSame(activity)
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
        })
    }

    fun currentResumedActivity(): Activity? {
        val act = resumedRef.get()?.get() ?: return null
        return act.takeUnless { it.isFinishing || it.isDestroyed }
    }

    private fun clearIfSame(activity: Activity) {
        val current = resumedRef.get()
        if (current?.get() === activity) {
            resumedRef.compareAndSet(current, null)
        }
    }
}
