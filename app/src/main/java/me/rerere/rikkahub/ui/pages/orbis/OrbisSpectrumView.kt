package me.rerere.rikkahub.ui.pages.orbis

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.JsPromptResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.ByteArrayInputStream
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.OrbisSpectrumLineCoordinator
import me.rerere.rikkahub.data.orbis.OrbisSpectrumOrientationController
import me.rerere.rikkahub.data.orbis.SPECTRUM_EXIT_MESSAGE
import me.rerere.rikkahub.data.orbis.SPECTRUM_ORIENTATION_MESSAGE
import me.rerere.rikkahub.data.orbis.copyRefForPrompt
import me.rerere.rikkahub.data.orbis.formatSpectrumHostChromeScript
import me.rerere.rikkahub.data.orbis.integration.OrbisAtlasSummaryLookupResult
import me.rerere.rikkahub.data.orbis.parseSpectrumExitPrompt
import me.rerere.rikkahub.data.orbis.parseSpectrumLinePrompt
import me.rerere.rikkahub.data.orbis.parseSpectrumOrientationPrompt
import me.rerere.rikkahub.data.orbis.spectrumPayload
import me.rerere.rikkahub.ui.theme.LocalImmersiveFullscreen
import me.rerere.rikkahub.ui.theme.LocalStatusBarAppearanceOverride

internal const val SPECTRUM_URL = "file:///android_asset/orbis/atlas/spectrum.html"

private tailrec fun Context.findSpectrumHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext?.findSpectrumHostActivity()
    else -> null
}

private fun activityOrientationController(activity: Activity?): OrbisSpectrumOrientationController =
    OrbisSpectrumOrientationController(
        canApply = {
            activity != null && !activity.isFinishing && !activity.isDestroyed && !activity.isInMultiWindowMode
        },
        readOrientation = { checkNotNull(activity).requestedOrientation },
        writeOrientation = { target ->
            val host = activity ?: return@OrbisSpectrumOrientationController false
            if (host.isDestroyed) return@OrbisSpectrumOrientationController false
            host.requestedOrientation = target
            true
        },
    )

@Composable
internal fun OrbisSpectrumView(
    snapshot: Atlas.Snapshot,
    authorized: () -> Boolean,
    summaryAuthorized: () -> Boolean = { false },
    summaryEnabled: Boolean = false,
    loadSummary: suspend (String) -> OrbisAtlasSummaryLookupResult = { OrbisAtlasSummaryLookupResult.Unavailable },
    loadOrbit: suspend (List<String>) -> String? = { null },
    onSummaryNotice: (String) -> Unit = {},
    orientationControllerOverride: OrbisSpectrumOrientationController? = null,
    close: () -> Unit,
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val view = LocalView.current
    val configuration = LocalConfiguration.current
    val statusBarOverride = LocalStatusBarAppearanceOverride.current
    val immersiveFullscreen = LocalImmersiveFullscreen.current
    val currentStatusBarOverride = statusBarOverride?.value
    val hostActivity = remember(context) { context.findSpectrumHostActivity() }
    val orientationController = remember(hostActivity, orientationControllerOverride) {
        orientationControllerOverride ?: activityOrientationController(hostActivity)
    }
    DisposableEffect(statusBarOverride, immersiveFullscreen) {
        val previousStatus = statusBarOverride?.value
        val previousImmersive = immersiveFullscreen?.value
        immersiveFullscreen?.value = true
        statusBarOverride?.value = false
        onDispose {
            if (immersiveFullscreen?.value == true) {
                immersiveFullscreen.value = previousImmersive ?: false
            }
            if (statusBarOverride?.value == false) {
                statusBarOverride.value = previousStatus
            }
        }
    }
    LaunchedEffect(statusBarOverride, currentStatusBarOverride) {
        if (statusBarOverride != null && currentStatusBarOverride != false) {
            statusBarOverride.value = false
        }
    }
    @Suppress("DEPRECATION")
    DisposableEffect(hostActivity, view) {
        val window = hostActivity?.window
        if (window == null) return@DisposableEffect onDispose {}
        val controller = WindowCompat.getInsetsController(window, view)
        val previousInsets = ViewCompat.getRootWindowInsets(view)
        val previousStatusVisible = previousInsets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
        val previousNavVisible = previousInsets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true
        val previousBehavior = controller.systemBarsBehavior
        val previousLightStatus = controller.isAppearanceLightStatusBars
        val previousLightNav = controller.isAppearanceLightNavigationBars
        val previousCutout = if (Build.VERSION.SDK_INT >= 28) window.attributes.layoutInDisplayCutoutMode else 0
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= 30) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.systemBarsBehavior = previousBehavior
            controller.isAppearanceLightStatusBars = previousLightStatus
            controller.isAppearanceLightNavigationBars = previousLightNav
            if (previousStatusVisible) controller.show(WindowInsetsCompat.Type.statusBars())
            else controller.hide(WindowInsetsCompat.Type.statusBars())
            if (previousNavVisible) controller.show(WindowInsetsCompat.Type.navigationBars())
            else controller.hide(WindowInsetsCompat.Type.navigationBars())
            if (Build.VERSION.SDK_INT >= 28) {
                window.attributes = window.attributes.apply {
                    layoutInDisplayCutoutMode = previousCutout
                }
            }
        }
    }
    LaunchedEffect(hostActivity, view, configuration.orientation) {
        val window = hostActivity?.window ?: return@LaunchedEffect
        val controller = WindowCompat.getInsetsController(window, view)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }
    val holder = remember { arrayOfNulls<SpectrumFrame>(1) }
    val latestAuthorized by rememberUpdatedState(authorized)
    val latestSummaryAuthorized by rememberUpdatedState(summaryAuthorized)
    val latestLoadSummary by rememberUpdatedState(loadSummary)
    val latestLoadOrbit by rememberUpdatedState(loadOrbit)
    val latestNotice by rememberUpdatedState(onSummaryNotice)
    val latestClose by rememberUpdatedState(close)
    var rendered by remember { mutableStateOf<Pair<Atlas.Snapshot, String>?>(null) }

    fun exit() {
        orientationController.restore()
        holder[0]?.release()
        latestClose()
    }
    BackHandler {
        val frame = holder[0]
        if (frame == null) exit() else frame.back()
    }
    DisposableEffect(lifecycle, orientationController) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) exit()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            orientationController.restore()
            holder[0]?.release()
            holder[0] = null
        }
    }
    LaunchedEffect(snapshot) {
        if (rendered != null && rendered?.first !== snapshot) {
            holder[0]?.detachLines()
        }
        val payload = withContext(Dispatchers.Default) { runCatching { spectrumPayload(snapshot) }.getOrNull() }
        if (payload == null) {
            Toast.makeText(context, "这份快照请用原星盘查看", Toast.LENGTH_SHORT).show()
            exit()
        } else if (latestAuthorized()) {
            rendered = snapshot to payload
        } else {
            exit()
        }
    }
    LaunchedEffect(summaryEnabled) {
        holder[0]?.updateSummaryEnabled(summaryEnabled)
    }
    Box(Modifier.fillMaxSize().background(Color(0xFF040609)), contentAlignment = Alignment.Center) {
        val active = rendered
        if (active == null) Text("正在点亮星海", color = AtlasInk)
        else AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                SpectrumFrame(
                    context = ctx,
                    authorized = { latestAuthorized() },
                    summaryAuthorized = { latestSummaryAuthorized() },
                    loadSummary = { starId -> latestLoadSummary(starId) },
                    loadOrbit = { starIds -> latestLoadOrbit(starIds) },
                    onSummaryNotice = { msg -> latestNotice(msg) },
                    orientationController = orientationController,
                    close = { latestClose() },
                ).also {
                    holder[0] = it
                    it.open(active.first, active.second, summaryEnabled)
                }
            },
            update = { frame ->
                frame.updateSnapshot(active.first, active.second, summaryEnabled)
            },
            onRelease = {
                if (holder[0] === it) holder[0] = null
                it.release()
            },
        )
    }
}

private class SpectrumFrame(
    context: Context,
    private val authorized: () -> Boolean,
    private val summaryAuthorized: () -> Boolean,
    private val loadSummary: suspend (String) -> OrbisAtlasSummaryLookupResult,
    private val loadOrbit: suspend (List<String>) -> String?,
    private val onSummaryNotice: (String) -> Unit,
    private val orientationController: OrbisSpectrumOrientationController,
    private val close: () -> Unit,
) : FrameLayout(context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var page: WebView? = null
    private var released = false
    private var generation = 0
    private var sent = false
    private var readingBack = false
    private var currentSnapshot: Atlas.Snapshot? = null
    private var currentPayload: String? = null
    private var currentSummaryEnabled: Boolean = false
    private var cutoutTopCss: Int = 0
    private var cutoutRightCss: Int = 0
    private var cutoutBottomCss: Int = 0
    private var cutoutLeftCss: Int = 0
    private var chromeReady: Boolean = false
    private val timeLimit = Runnable { end(failed = true) }

    init {
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            updateCutoutInsets(insets)
            insets
        }
    }

    private fun updateCutoutInsets(insets: WindowInsetsCompat?) {
        val cutout = insets?.getInsets(WindowInsetsCompat.Type.displayCutout()) ?: return
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val nextTop = (cutout.top / density).roundToInt().coerceIn(0, 200)
        val nextRight = (cutout.right / density).roundToInt().coerceIn(0, 200)
        val nextBottom = (cutout.bottom / density).roundToInt().coerceIn(0, 200)
        val nextLeft = (cutout.left / density).roundToInt().coerceIn(0, 200)
        if (nextTop != cutoutTopCss || nextRight != cutoutRightCss ||
            nextBottom != cutoutBottomCss || nextLeft != cutoutLeftCss
        ) {
            cutoutTopCss = nextTop
            cutoutRightCss = nextRight
            cutoutBottomCss = nextBottom
            cutoutLeftCss = nextLeft
            if (chromeReady && sent && !released) {
                applyHostChrome(showExitHint = false)
            }
        }
    }

    private fun applyHostChrome(showExitHint: Boolean) {
        val web = page ?: return
        if (released || !sent || web.url != SPECTRUM_URL || !authorized()) return
        val script = formatSpectrumHostChromeScript(
            cutoutTopCssPx = cutoutTopCss,
            cutoutRightCssPx = cutoutRightCss,
            cutoutBottomCssPx = cutoutBottomCss,
            cutoutLeftCssPx = cutoutLeftCss,
            showExitHint = showExitHint,
        )
        web.evaluateJavascript(script, null)
    }

    private val lineCoordinator = OrbisSpectrumLineCoordinator(
        scope = scope,
        isHostActive = { !released && sent && page?.url == SPECTRUM_URL && authorized() },
        isSummaryAuthorized = { authorized() && summaryAuthorized() },
        evalJs = { script -> page?.evaluateJavascript(script, null) },
        fetchSummary = { starId -> loadSummary(starId) },
        fetchOrbit = { starIds -> loadOrbit(starIds) },
        onNotice = { msg -> onSummaryNotice(msg) },
    )

    fun release() {
        if (released) return
        orientationController.restore()
        lineCoordinator.detach()
        released = true
        removeCallbacks(timeLimit)
        scope.cancel()
        val web = page ?: return
        page = null
        removeView(web)
        web.destroy()
    }

    private fun end(failed: Boolean = false) {
        if (released) return
        release()
        if (failed) Toast.makeText(context, "星海暂时无法显示，已回到原星盘", Toast.LENGTH_SHORT).show()
        close()
    }

    fun back() {
        val web = page
        if (web == null || !sent || readingBack || !authorized()) return end()
        val epoch = generation
        readingBack = true
        web.evaluateJavascript("typeof window.orbisBack==='function' && window.orbisBack()===true") { used ->
            if (page === web && generation == epoch) {
                readingBack = false
                if (used != "true") end()
            }
        }
    }

    fun detachLines() {
        if (!released) lineCoordinator.detach()
    }

    fun updateSummaryEnabled(enabled: Boolean) {
        currentSummaryEnabled = enabled
        if (!released && sent) {
            lineCoordinator.setLineEnabled(enabled)
        }
    }

    fun updateSnapshot(snapshot: Atlas.Snapshot, payload: String, summaryEnabled: Boolean) {
        currentSummaryEnabled = summaryEnabled
        if (released) return
        if (snapshot === currentSnapshot && payload == currentPayload) {
            if (sent) lineCoordinator.setLineEnabled(summaryEnabled)
            return
        }
        currentSnapshot = snapshot
        currentPayload = payload
        val web = page ?: return
        if (sent && web.url == SPECTRUM_URL) {
            deliverAtlas(web, snapshot, payload)
        }
    }

    private fun deliverAtlas(view: WebView, snapshot: Atlas.Snapshot, payload: String) {
        if (released || view !== page) return
        if (!authorized() || view.url != SPECTRUM_URL) return end()
        val epoch = ++generation
        lineCoordinator.detach()
        sent = true
        view.evaluateJavascript("typeof window.orbisAtlas==='function' && window.orbisAtlas($payload,$epoch)===true") { result ->
            if (released || view !== page || generation != epoch) return@evaluateJavascript
            removeCallbacks(timeLimit)
            if (result != "true" || !authorized() || view.url != SPECTRUM_URL) {
                end(failed = result != "true")
            } else {
                updateCutoutInsets(ViewCompat.getRootWindowInsets(this))
                chromeReady = true
                applyHostChrome(showExitHint = true)
                view.requestFocus()
                lineCoordinator.attachSnapshot(snapshot, currentSummaryEnabled)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    fun open(snapshot: Atlas.Snapshot, payload: String, summaryEnabled: Boolean) {
        if (released) return
        currentSnapshot = snapshot
        currentPayload = payload
        currentSummaryEnabled = summaryEnabled
        if (!authorized()) {
            post { end() }
            return
        }
        val web = try {
            WebView(context)
        } catch (_: Exception) {
            post { end(failed = true) }
            return
        }
        page = web
        web.isSaveEnabled = false
        web.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isClickable = true
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                }
            }
            false
        }
        web.setBackgroundColor(0xff040609.toInt())
        with(web.settings) {
            userAgentString += " OrbisSpectrum/1 OrbisAtlasHost/1"
            javaScriptEnabled = true
            allowFileAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            allowContentAccess = false
            blockNetworkLoads = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            textZoom = 100
            setSupportZoom(false)
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsPrompt(
                view: WebView,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult,
            ): Boolean {
                if (view !== page || released || !sent ||
                    url != SPECTRUM_URL || view.url != SPECTRUM_URL || !authorized()
                ) {
                    result.cancel()
                    return true
                }
                when (message) {
                    "spectrum.copyRef" -> {
                        val ref = currentSnapshot?.copyRefForPrompt(defaultValue, generation)
                        if (copyAtlasReference(context, ref)) result.confirm("ok") else result.cancel()
                        return true
                    }
                    "spectrum.line" -> {
                        val snap = currentSnapshot
                        val parsed = snap?.let { parseSpectrumLinePrompt(defaultValue, it.stars.size) }
                        if (parsed == null) {
                            result.cancel()
                            return true
                        }
                        result.confirm("")
                        val (index, nonce) = parsed
                        val epoch = generation
                        view.post {
                            if (!released && view === page && generation == epoch &&
                                view.url == SPECTRUM_URL && authorized()
                            ) {
                                lineCoordinator.requestLine(index, nonce)
                            }
                        }
                        return true
                    }
                    SPECTRUM_ORIENTATION_MESSAGE -> {
                        val orientation = parseSpectrumOrientationPrompt(defaultValue)
                        if (orientation != null && orientationController.apply(orientation)) {
                            result.confirm("ok")
                        } else {
                            result.cancel()
                        }
                        return true
                    }
                    SPECTRUM_EXIT_MESSAGE -> {
                        if (parseSpectrumExitPrompt(defaultValue)) {
                            result.confirm("ok")
                            view.post { end() }
                        } else {
                            result.cancel()
                        }
                        return true
                    }
                    else -> {
                        result.cancel()
                        return true
                    }
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                !request.isForMainFrame || request.url.toString() != SPECTRUM_URL

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                if (view !== page) return
                if (url != SPECTRUM_URL || !authorized()) return end()
                // WebGL context recovery reloads this same local asset.
                lineCoordinator.detach()
                chromeReady = false
                generation++
                readingBack = false
                sent = false
                removeCallbacks(timeLimit)
                postDelayed(timeLimit, 20000)
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.toString() == SPECTRUM_URL || uri.scheme == "data" || uri.scheme == "blob") return null
                return WebResourceResponse("text/plain", "utf-8", 403, "Offline", emptyMap(),
                    ByteArrayInputStream(byteArrayOf()))
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (view !== page || sent) return
                if (!authorized() || url != SPECTRUM_URL || view.url != SPECTRUM_URL) return end()
                val snap = currentSnapshot ?: return end()
                val raw = currentPayload ?: return end()
                deliverAtlas(view, snap, raw)
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view === page) end(failed = true)
                return true
            }
        }
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        postDelayed(timeLimit, 20000)
        web.loadUrl(SPECTRUM_URL)
    }
}
