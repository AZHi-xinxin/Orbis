package me.rerere.rikkahub.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.view.Gravity
import android.graphics.Rect
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import kotlin.math.roundToInt

// Work in screen coordinates. Insets on a small moving overlay can be clipped to its
// own rectangle, so prefer the display's insets and the system's visible frame.
internal fun petKeyboardTop(
    bottom: Int,
    density: Float,
    nav: Int,
    ime: Int,
    frameBottom: Int,
    frameWidth: Int,
    screenWidth: Int,
): Int? {
    if (bottom <= 0 || screenWidth <= 0 || !density.isFinite() || density <= 0f) return null
    val minGap = (72 * density).roundToInt()
    fun docked(height: Int) =
        height >= minGap && height - nav >= (40 * density).roundToInt() && height < bottom - minGap
    if (docked(ime)) return bottom - ime
    if (frameWidth >= screenWidth * .8f && frameBottom > 0 && docked(bottom - frameBottom)) return frameBottom
    return null
}

internal class PetImeObserver(
    private val view: View,
    private val onTop: (Int?) -> Unit,
) {
    private val windows = view.context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val power = view.context.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val frame = Rect()
    private var ruler: View? = null
    private var observedInsets: WindowInsets? = null
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            view.removeCallbacks(delayed)
            if (active && intent.action == Intent.ACTION_SCREEN_ON) view.post(delayed)
        }
    }
    private val legacy = DisplayMetrics()
    private var active = false
    private var previous: Int? = null
    private var measuredAt = 0L
    private val delayed = Runnable { sample() }
    private val layout = ViewTreeObserver.OnGlobalLayoutListener {
        if (SystemClock.uptimeMillis() - measuredAt >= 80L) sample()
    }

    fun start() {
        if (active) return
        active = true
        view.viewTreeObserver.addOnGlobalLayoutListener(layout)
        view.setOnApplyWindowInsetsListener { v, insets ->
            v.removeCallbacks(delayed)
            v.postDelayed(delayed, 24)
            v.onApplyWindowInsets(insets)
        }
        // A small overlay may sit entirely above a keyboard owned by another app.
        // Measure in display coordinates without asking for input focus or receiving touches.
        val measure = View(view.context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnApplyWindowInsetsListener { v, insets ->
                observedInsets = insets
                view.removeCallbacks(delayed)
                if (active) view.postDelayed(delayed, 24)
                v.onApplyWindowInsets(insets)
            }
        }
        val params = WindowManager.LayoutParams(
            1, WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            alpha = 0f
            if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
        }
        runCatching { windows.addView(measure, params) }.onSuccess {
            ruler = measure
            measure.viewTreeObserver.addOnGlobalLayoutListener(layout)
            measure.requestApplyInsets()
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }
        if (Build.VERSION.SDK_INT >= 33) view.context.registerReceiver(screen, filter, Context.RECEIVER_NOT_EXPORTED)
        else view.context.registerReceiver(screen, filter)
        view.requestApplyInsets()
        view.post(delayed)
    }

    fun stop() {
        if (!active) return
        active = false
        view.removeCallbacks(delayed)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnGlobalLayoutListener(layout)
        view.setOnApplyWindowInsetsListener(null)
        runCatching { view.context.unregisterReceiver(screen) }
        ruler?.let {
            it.setOnApplyWindowInsetsListener(null)
            if (it.viewTreeObserver.isAlive) it.viewTreeObserver.removeOnGlobalLayoutListener(layout)
            runCatching { windows.removeViewImmediate(it) }
        }
        ruler = null
        observedInsets = null
        previous = null
    }

    private fun sample() {
        if (!active) return
        view.removeCallbacks(delayed)
        measuredAt = SystemClock.uptimeMillis()
        val awake = power?.isInteractive != false && view.isShown && view.isAttachedToWindow
        if (awake) {
            val next = try { measureTop() } catch (_: RuntimeException) { previous }
            if (previous != next) {
                previous = next
                onTop(next)
            }
        }
        // A keyboard belonging to another app may leave the overlay layout unchanged.
        if (active && power?.isInteractive != false) view.postDelayed(delayed, if (ruler == null) 500L else 1500L)
    }

    @Suppress("DEPRECATION")
    private fun measureTop(): Int? {
        val density = view.resources.displayMetrics.density
        val attached = ruler?.takeIf { it.isAttachedToWindow }
        (attached ?: view).getWindowVisibleDisplayFrame(frame)
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets
            val bounds = metrics.bounds
            val ime = WindowInsets.Type.ime()
            val fullInsets = attached?.rootWindowInsets ?: observedInsets
            var height = if (insets.isVisible(ime)) insets.getInsets(ime).bottom else 0
            if (fullInsets != null && fullInsets.isVisible(ime) && attached != null) {
                val local = fullInsets.getInsets(ime).bottom
                if (local > 0 && attached.height > 0) {
                    val origin = IntArray(2)
                    attached.getLocationOnScreen(origin)
                    height = maxOf(height, bounds.bottom - origin[1] - attached.height + local)
                }
            }
            return petKeyboardTop(
                bounds.bottom, density, insets.getInsets(WindowInsets.Type.navigationBars()).bottom,
                height,
                frame.bottom, frame.width(), bounds.width(),
            )
        }
        (view.display ?: return null).getRealMetrics(legacy)
        return petKeyboardTop(legacy.heightPixels, density, 0, 0, frame.bottom, frame.width(), legacy.widthPixels)
    }
}
