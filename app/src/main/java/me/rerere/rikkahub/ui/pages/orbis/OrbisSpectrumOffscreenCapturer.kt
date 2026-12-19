package me.rerere.rikkahub.ui.pages.orbis

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.data.orbis.AtlasCapturedJpeg
import me.rerere.rikkahub.data.orbis.AtlasSnapshotAspect
import me.rerere.rikkahub.data.orbis.AtlasSnapshotException
import me.rerere.rikkahub.data.orbis.AtlasSpectrumViewPreset
import me.rerere.rikkahub.data.orbis.OrbisAtlasBitmapRenderer
import me.rerere.rikkahub.data.orbis.OrbisForegroundActivityTracker
import me.rerere.rikkahub.data.orbis.OrbisMemoryAtlas as Atlas
import me.rerere.rikkahub.data.orbis.ResolvedSpectrumStar
import me.rerere.rikkahub.data.orbis.SPECTRUM_CAPTURE_DONE_PROMPT
import me.rerere.rikkahub.data.orbis.SPECTRUM_CAPTURE_FAULT_PROMPT
import me.rerere.rikkahub.data.orbis.SPECTRUM_CAPTURE_READY_PROMPT
import me.rerere.rikkahub.data.orbis.buildSpectrumCaptureViewScript
import me.rerere.rikkahub.data.orbis.buildSpectrumTriggerCaptureScript
import me.rerere.rikkahub.data.orbis.formatSpectrumLineStateScript
import me.rerere.rikkahub.data.orbis.formatSpectrumOrbitScript
import me.rerere.rikkahub.data.orbis.injectSpectrumCaptureBootstrap
import me.rerere.rikkahub.data.orbis.spectrumPayload

/**
 * Ephemeral offscreen 3D WebGL2 capturer for `assets/orbis/atlas/spectrum.html`.
 *
 * Keeps the on-disk `spectrum.html` byte-identical, enforces strict offline WebView isolation,
 * renders a clean UI-free WebGL frame via `spectrum.html`'s own `#shot` / `draw(1.67)` path,
 * validates non-blank JPEG output, and always detaches & destroys the WebView on exit.
 */
internal object OrbisSpectrumOffscreenCapturer {
    private val captureMutex = Mutex()
    private const val CAPTURE_TIMEOUT_MS = 14_000L

    private class CaptureHostFrame(
        context: Context,
        private val exactWidthPx: Int,
        private val exactHeightPx: Int,
    ) : FrameLayout(context) {
        init {
            // 0.01f alpha stays above HWUI/Chromium zero-opacity culling while imperceptible to users.
            alpha = 0.01f
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        override fun dispatchTouchEvent(ev: MotionEvent?): Boolean = false

        override fun onInterceptTouchEvent(ev: MotionEvent?): Boolean = false

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val wSpec = MeasureSpec.makeMeasureSpec(exactWidthPx, MeasureSpec.EXACTLY)
            val hSpec = MeasureSpec.makeMeasureSpec(exactHeightPx, MeasureSpec.EXACTLY)
            super.onMeasure(wSpec, hSpec)
            setMeasuredDimension(exactWidthPx, exactHeightPx)
        }
    }

    suspend fun capture(
        context: Context,
        snapshot: Atlas.Snapshot,
        preset: AtlasSpectrumViewPreset,
        resolvedStar: ResolvedSpectrumStar?,
        aspect: AtlasSnapshotAspect,
        orbitPayload: String? = null,
        activityOverride: Activity? = null,
    ): AtlasCapturedJpeg? = captureMutex.withLock {
        val activity = activityOverride ?: OrbisForegroundActivityTracker.currentResumedActivity()
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            return@withLock null
        }
        val payload = withContext(Dispatchers.Default) {
            runCatching { spectrumPayload(snapshot) }.getOrNull()
        } ?: return@withLock null

        val instrumentedHtml = withContext(Dispatchers.IO) {
            val raw = context.assets.open("orbis/atlas/spectrum.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
            injectSpectrumCaptureBootstrap(raw)
        }

        val outcome = CompletableDeferred<ByteArray>()
        val stageRef = java.util.concurrent.atomic.AtomicReference("init")
        var hostFrame: CaptureHostFrame? = null
        var webView: WebView? = null
        var decorRoot: ViewGroup? = null

        try {
            val jpegBytes = try {
                withTimeout(CAPTURE_TIMEOUT_MS) {
                    withContext(Dispatchers.Main) {
                        if (activity.isFinishing || activity.isDestroyed) {
                            outcome.completeExceptionally(AtlasSnapshotException("atlas_capture_failed"))
                            return@withContext
                        }
                        val root = activity.window?.decorView as? ViewGroup
                        if (root == null) {
                            outcome.completeExceptionally(AtlasSnapshotException("atlas_capture_failed"))
                            return@withContext
                        }
                        decorRoot = root
                        stageRef.set("creating_webview")
                        val frame = CaptureHostFrame(activity, aspect.widthPx, aspect.heightPx)
                        val web = createCaptureWebView(
                            activity = activity,
                            payload = payload,
                            preset = preset,
                            resolvedStar = resolvedStar,
                            aspect = aspect,
                            orbitPayload = orbitPayload,
                            stageRef = stageRef,
                            outcome = outcome,
                        )
                        hostFrame = frame
                        webView = web
                        frame.addView(web, FrameLayout.LayoutParams(aspect.widthPx, aspect.heightPx))
                        root.addView(frame, ViewGroup.LayoutParams(aspect.widthPx, aspect.heightPx))
                        stageRef.set("loading_html")
                        web.loadDataWithBaseURL(SPECTRUM_URL, instrumentedHtml, "text/html", "utf-8", SPECTRUM_URL)
                    }
                    outcome.await()
                }
            } catch (timeout: kotlinx.coroutines.TimeoutCancellationException) {
                val diag = runCatching {
                    withContext(NonCancellable + Dispatchers.Main) {
                        val w = webView ?: return@withContext "no_web"
                        val d = CompletableDeferred<String>()
                        w.evaluateJavascript(
                            "JSON.stringify({cap:window.__orbisCap?{ready:window.__orbisCap.ready,lastPhase:window.__orbisCap.lastPhase,fault:window.__orbisCap.fault}:null,load:document.querySelector('#load')?.textContent,hidden:document.hidden,w:innerWidth,h:innerHeight})"
                        ) { d.complete(it ?: "null") }
                        withTimeout(800L) { d.await() }
                    }
                }.getOrDefault("diag_unavailable")
                throw AtlasSnapshotException("atlas_capture_timeout", "星海 WebGL 渲染超时（stage=${stageRef.get()}, diag=$diag）")
            }
            val dims = withContext(Dispatchers.Default) {
                OrbisAtlasBitmapRenderer.validateCapturedJpeg(jpegBytes)
            } ?: throw AtlasSnapshotException("atlas_capture_blank")
            AtlasCapturedJpeg(
                bytes = jpegBytes,
                widthPx = dims.first,
                heightPx = dims.second,
            )
        } finally {
            withContext(NonCancellable + Dispatchers.Main) {
                val web = webView
                val frame = hostFrame
                val root = decorRoot
                webView = null
                hostFrame = null
                decorRoot = null
                if (web != null) {
                    runCatching { web.stopLoading() }
                    runCatching { web.webChromeClient = null }
                    runCatching { web.webViewClient = WebViewClient() }
                    runCatching { frame?.removeView(web) }
                    runCatching { web.destroy() }
                }
                if (frame != null && root != null) {
                    runCatching { root.removeView(frame) }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun createCaptureWebView(
        activity: Activity,
        payload: String,
        preset: AtlasSpectrumViewPreset,
        resolvedStar: ResolvedSpectrumStar?,
        aspect: AtlasSnapshotAspect,
        orbitPayload: String?,
        stageRef: java.util.concurrent.atomic.AtomicReference<String>,
        outcome: CompletableDeferred<ByteArray>,
    ): WebView {
        val web = WebView(activity)
        web.isSaveEnabled = false
        web.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        web.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.setBackgroundColor(0xFF040609.toInt())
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

        var atlasDelivered = false
        var spectrumReady = false
        var shotTriggered = false

        fun maybeShoot(view: WebView) {
            if (shotTriggered || !atlasDelivered || !spectrumReady || outcome.isCompleted) return
            shotTriggered = true
            stageRef.set("shooting")
            if (orbitPayload != null) {
                view.evaluateJavascript(formatSpectrumLineStateScript(true), null)
                view.evaluateJavascript(formatSpectrumOrbitScript(orbitPayload), null)
            }
            if (preset != AtlasSpectrumViewPreset.SPIRAL || resolvedStar != null) {
                view.evaluateJavascript(buildSpectrumCaptureViewScript(preset, resolvedStar), null)
            }
            view.evaluateJavascript(buildSpectrumTriggerCaptureScript(aspect.widthPx, aspect.heightPx), null)
        }

        fun fail(code: String, detail: String? = null) {
            if (!outcome.isCompleted) {
                val msg = if (detail != null) "$code:$detail" else code
                outcome.completeExceptionally(AtlasSnapshotException(code, msg))
            }
        }

        fun isAllowedCaptureUrl(u: String?): Boolean =
            u == SPECTRUM_URL || u?.startsWith("file:///android_asset/orbis/atlas/") == true || u?.startsWith("data:") == true

        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                val msg = consoleMessage?.message() ?: return false
                if (consoleMessage.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    stageRef.set("console_err:${msg.take(120)}")
                }
                return false
            }

            override fun onJsPrompt(
                view: WebView,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult,
            ): Boolean {
                if (view !== web || !isAllowedCaptureUrl(url) || !isAllowedCaptureUrl(view.url)) {
                    result.cancel()
                    return true
                }
                when (message) {
                    SPECTRUM_CAPTURE_READY_PROMPT -> {
                        result.confirm("ok")
                        view.post {
                            stageRef.set("ready_prompt")
                            spectrumReady = true
                            maybeShoot(view)
                        }
                        return true
                    }
                    SPECTRUM_CAPTURE_DONE_PROMPT -> {
                        result.confirm("ok")
                        view.post {
                            if (outcome.isCompleted) return@post
                            stageRef.set("reading_data_url")
                            view.evaluateJavascript("window.__orbisCap && window.__orbisCap.dataUrl") { raw ->
                                if (outcome.isCompleted) return@evaluateJavascript
                                val dataUrl = runCatching {
                                    Json.parseToJsonElement(raw ?: "null").jsonPrimitive.contentOrNull
                                }.getOrNull()
                                val b64 = dataUrl?.substringAfter("data:image/jpeg;base64,", "")
                                    ?.takeIf { it.isNotEmpty() }
                                if (b64 == null) {
                                    fail("atlas_capture_blank", "empty_data_url")
                                } else {
                                    val decoded = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull()
                                    if (decoded == null || decoded.isEmpty()) fail("atlas_capture_blank", "base64_decode")
                                    else outcome.complete(decoded)
                                }
                            }
                        }
                        return true
                    }
                    SPECTRUM_CAPTURE_FAULT_PROMPT -> {
                        result.confirm("ok")
                        fail("atlas_capture_failed", defaultValue)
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
                stageRef.set("page_started:$url")
                if (!isAllowedCaptureUrl(url)) fail("atlas_capture_failed", "bad_url")
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.toString() == SPECTRUM_URL || uri.scheme == "data" || uri.scheme == "blob") return null
                return WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    403,
                    "Offline",
                    emptyMap(),
                    ByteArrayInputStream(byteArrayOf()),
                )
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (view !== web || !isAllowedCaptureUrl(url) || outcome.isCompleted) return
                stageRef.set("page_finished")
                view.evaluateJavascript("typeof window.orbisAtlas==='function' && window.orbisAtlas($payload)===true") { res ->
                    if (outcome.isCompleted) return@evaluateJavascript
                    if (res != "true") {
                        fail("atlas_capture_failed", "orbisAtlas=$res")
                        return@evaluateJavascript
                    }
                    atlasDelivered = true
                    stageRef.set("atlas_delivered")
                    view.evaluateJavascript("Boolean(window.__orbisCap && window.__orbisCap.ready)") { readyRes ->
                        if (readyRes == "true") spectrumReady = true
                        maybeShoot(view)
                    }
                }
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail("atlas_capture_failed")
                return true
            }
        }
        return web
    }
}
