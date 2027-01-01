package me.rerere.rikkahub.ui.pages.orbis.plugins

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

private const val PLUGIN_WEB_PREFS_NAME = "orbis_plugin_web_prefs"

internal enum class PluginWebBackAction {
    EXIT_FULLSCREEN,
    CLOSE_PAGE,
}

internal fun pluginWebFullscreenPrefKey(owner: String, pluginId: String): String =
    "fs:${owner.trim()}:${pluginId.trim()}"

internal fun resolvePluginWebBackAction(fullscreen: Boolean): PluginWebBackAction =
    if (fullscreen) PluginWebBackAction.EXIT_FULLSCREEN else PluginWebBackAction.CLOSE_PAGE

internal fun resolvePluginWebJsFullscreenChange(
    requested: Boolean,
    humanExitedFullscreen: Boolean,
): Boolean? = when {
    !requested -> false
    humanExitedFullscreen -> null
    else -> true
}

internal fun pluginWebFullscreenToggleLabel(fullscreen: Boolean): String =
    if (fullscreen) "退出全屏" else "全屏"

internal object PluginWebFullscreenPrefs {
    fun isPreferred(context: Context, owner: String, pluginId: String): Boolean = runCatching {
        context.applicationContext
            .getSharedPreferences(PLUGIN_WEB_PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(pluginWebFullscreenPrefKey(owner, pluginId), false)
    }.getOrDefault(false)

    fun setPreferred(context: Context, owner: String, pluginId: String, fullscreen: Boolean) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(PLUGIN_WEB_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(pluginWebFullscreenPrefKey(owner, pluginId), fullscreen)
                .apply()
        }
    }
}

/**
 * Manages immersive system bars and display-cutout coverage for a personal plugin web dialog.
 * Restores all prior window flags and system bar visibility on exit or disposal.
 */
@Suppress("DEPRECATION")
@Composable
internal fun PluginWebSystemBarsEffect(fullscreen: Boolean) {
    val view = LocalView.current
    val window = (view.parent as? DialogWindowProvider)?.window
    DisposableEffect(view, window, fullscreen) {
        if (window == null) return@DisposableEffect onDispose { }
        val controller = WindowCompat.getInsetsController(window, view)
        val rootInsets = ViewCompat.getRootWindowInsets(view)
        val statusVisible = rootInsets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
        val navVisible = rootInsets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true
        val statusColor = window.statusBarColor
        val navColor = window.navigationBarColor
        val prevBehavior = controller.systemBarsBehavior
        val statusContrast = if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else false
        val navContrast = if (Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced else false
        val cutout = if (Build.VERSION.SDK_INT >= 28) window.attributes.layoutInDisplayCutoutMode else 0

        if (fullscreen) {
            if (Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    } else {
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                    }
                }
            }
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            WindowCompat.setDecorFitsSystemWindows(window, false)
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = false
                window.isNavigationBarContrastEnforced = false
            }
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }

        onDispose {
            window.statusBarColor = statusColor
            window.navigationBarColor = navColor
            controller.systemBarsBehavior = prevBehavior
            if (Build.VERSION.SDK_INT >= 29) {
                window.isStatusBarContrastEnforced = statusContrast
                window.isNavigationBarContrastEnforced = navContrast
            }
            if (Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = cutout
                }
            }
            if (statusVisible) controller.show(WindowInsetsCompat.Type.statusBars())
            else controller.hide(WindowInsetsCompat.Type.statusBars())
            if (navVisible) controller.show(WindowInsetsCompat.Type.navigationBars())
            else controller.hide(WindowInsetsCompat.Type.navigationBars())
        }
    }
}
