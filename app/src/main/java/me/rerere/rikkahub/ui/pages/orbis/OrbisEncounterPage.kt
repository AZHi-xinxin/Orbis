package me.rerere.rikkahub.ui.pages.orbis

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets as AndroidWindowInsets
import android.widget.Toast
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.graphics.Insets as CoreInsets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.getAssistantById
import me.rerere.rikkahub.data.orbis.encounter.ENCOUNTER_ALLOWED_ORIGIN
import me.rerere.rikkahub.data.orbis.encounter.ENCOUNTER_DEFAULT_ENTRY_URL
import me.rerere.rikkahub.data.orbis.encounter.ENCOUNTER_IMAGE_SAVE_MESSAGE_OBJECT
import me.rerere.rikkahub.data.orbis.encounter.ENCOUNTER_WEB_MESSAGE_OBJECT
import me.rerere.rikkahub.data.orbis.encounter.EncounterBlobDownloadTokenStore
import me.rerere.rikkahub.data.orbis.encounter.EncounterBridgeCallResponse
import me.rerere.rikkahub.data.orbis.encounter.EncounterBridgeIncomingMessage
import me.rerere.rikkahub.data.orbis.encounter.EncounterCompanionMode
import me.rerere.rikkahub.data.orbis.encounter.EncounterConversationHost
import me.rerere.rikkahub.data.orbis.encounter.EncounterDownloadKind
import me.rerere.rikkahub.data.orbis.encounter.EncounterImageExport
import me.rerere.rikkahub.data.orbis.encounter.EncounterImageSaveRequest
import me.rerere.rikkahub.data.orbis.encounter.EncounterManualReconnectResult
import me.rerere.rikkahub.data.orbis.encounter.EncounterNavigationDecision
import me.rerere.rikkahub.data.orbis.encounter.EncounterPngSaveResult
import me.rerere.rikkahub.data.orbis.encounter.EncounterPngSaveStatus
import me.rerere.rikkahub.data.orbis.encounter.EncounterPolicy
import me.rerere.rikkahub.data.orbis.encounter.EncounterWebBridge
import me.rerere.rikkahub.data.orbis.encounter.exportEncounterPngBytesToGallery
import me.rerere.rikkahub.data.repository.ConversationRepository
import org.koin.compose.koinInject
import java.io.ByteArrayInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

internal enum class EncounterChromeMode {
    PORTRAIT_FULL_HEADER,
    LANDSCAPE_COMPACT_OVERLAY,
    FLOATING_STRIP,
}

internal data class EncounterViewportChromeState(
    val mode: EncounterChromeMode,
    val hideStatusBar: Boolean,
    val applyRootSafeAreaOnce: Boolean,
    val applyPortraitHeaderInsets: Boolean,
    val applyPortraitWebSlotInsets: Boolean,
    val stripWebViewSafeAreaInsets: Boolean,
    val renderHeaderChrome: Boolean = true,
    val renderErrorBanner: Boolean = true,
)

/**
 * Pure chrome & safe-area layout decision for Encounter across portrait fullscreen,
 * landscape fullscreen, floating small-window, and hidden background keep-alive states.
 * Guarantees safe-area insets are applied at most once on any edge, never subscribes
 * to insets while hidden in background keep-alive mode, and collapses header/error chrome
 * to 0dp when hidden so the 64x64dp keep-alive WebView never shrinks to 0px height.
 */
internal fun resolveEncounterViewportChrome(
    isLandscape: Boolean,
    floatingMode: Boolean,
    hostVisible: Boolean,
): EncounterViewportChromeState {
    if (floatingMode) {
        return EncounterViewportChromeState(
            mode = EncounterChromeMode.FLOATING_STRIP,
            hideStatusBar = false,
            applyRootSafeAreaOnce = false,
            applyPortraitHeaderInsets = false,
            applyPortraitWebSlotInsets = false,
            stripWebViewSafeAreaInsets = true,
            renderHeaderChrome = hostVisible,
            renderErrorBanner = hostVisible,
        )
    }
    if (isLandscape) {
        return EncounterViewportChromeState(
            mode = EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY,
            hideStatusBar = hostVisible,
            applyRootSafeAreaOnce = hostVisible,
            applyPortraitHeaderInsets = false,
            applyPortraitWebSlotInsets = false,
            stripWebViewSafeAreaInsets = true,
            renderHeaderChrome = false,
            renderErrorBanner = hostVisible,
        )
    }
    return EncounterViewportChromeState(
        mode = EncounterChromeMode.PORTRAIT_FULL_HEADER,
        hideStatusBar = false,
        applyRootSafeAreaOnce = false,
        applyPortraitHeaderInsets = hostVisible,
        applyPortraitWebSlotInsets = hostVisible,
        stripWebViewSafeAreaInsets = true,
        renderHeaderChrome = hostVisible,
        renderErrorBanner = hostVisible,
    )
}

internal fun resolveLandscapeControlsExpanded(
    currentlyExpanded: Boolean,
    chromeMode: EncounterChromeMode,
    hostVisible: Boolean,
): Boolean = currentlyExpanded && hostVisible && chromeMode == EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY

internal data class EncounterOverlayVisibilityState(
    val landscapeControlsExpanded: Boolean,
    val menuExpanded: Boolean,
    val modeMenuExpanded: Boolean,
)

/**
 * Reconciles expanded landscape panel and both dropdown menus whenever viewport chrome mode
 * or host visibility changes (e.g. rotating from portrait with a menu open into visible landscape
 * dismisses both menus so they never unexpectedly pop back on the first landscape expand).
 */
internal fun reconcileEncounterOverlayStateOnViewportChange(
    previousMode: EncounterChromeMode?,
    currentMode: EncounterChromeMode,
    hostVisible: Boolean,
    landscapeControlsExpanded: Boolean,
    menuExpanded: Boolean,
    modeMenuExpanded: Boolean,
): EncounterOverlayVisibilityState {
    val nextLandscapeExpanded = resolveLandscapeControlsExpanded(
        currentlyExpanded = landscapeControlsExpanded,
        chromeMode = currentMode,
        hostVisible = hostVisible,
    )
    val dismissMenus = !hostVisible || (previousMode != null && previousMode != currentMode)
    return EncounterOverlayVisibilityState(
        landscapeControlsExpanded = nextLandscapeExpanded,
        menuExpanded = if (dismissMenus) false else menuExpanded,
        modeMenuExpanded = if (dismissMenus) false else modeMenuExpanded,
    )
}

internal const val ENCOUNTER_LANDSCAPE_HANDLE_WIDTH_DP = 22
internal const val ENCOUNTER_LANDSCAPE_HANDLE_HEIGHT_DP = 48

internal fun formatLandscapeCompactEntryLabel(
    companionMode: EncounterCompanionMode,
    seated: Boolean,
    pageReady: Boolean,
): String = if (!seated && pageReady) {
    "展开《相遇》控制栏（待接回）"
} else {
    "展开《相遇》控制栏（${companionMode.shortLabel}）"
}

/**
 * Splits the expanded landscape top panel into two tidy rows on narrow landscape viewports
 * (or when the reconnect button is also visible) so no action pill wraps or clips text.
 */
internal fun shouldUseTwoRowLandscapePanel(
    availableWidthDp: Float,
    showReconnect: Boolean,
): Boolean = availableWidthDp < if (showReconnect) 640f else 560f

@Composable
private fun EncounterLandscapeSystemBars(
    hideStatusBar: Boolean,
    activity: Activity?,
) {
    val view = LocalView.current
    DisposableEffect(hideStatusBar, view, activity) {
        val window = (view.parent as? DialogWindowProvider)?.window ?: activity?.window
        if (!hideStatusBar || window == null) return@DisposableEffect onDispose { }
        val controller = WindowCompat.getInsetsController(window, view)
        val previous = ViewCompat.getRootWindowInsets(view)
        val previousStatusVisible = previous?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
        val previousBehavior = controller.systemBarsBehavior
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.statusBars())
        onDispose {
            controller.systemBarsBehavior = previousBehavior
            if (previousStatusVisible) {
                controller.show(WindowInsetsCompat.Type.statusBars())
            } else {
                controller.hide(WindowInsetsCompat.Type.statusBars())
            }
        }
    }
}

internal object EncounterBackgroundRafThrottle {
    const val VISIBLE_DELAY_MS = 0
    const val BACKGROUND_ACTIVE_TOOL_DELAY_MS = 40
    const val BACKGROUND_IDLE_DELAY_MS = 500
    const val IDLE_DOWNGRADE_GRACE_MS = 2_000L

    fun buildSetDelayJs(delayMs: Int): String {
        val safeDelay = delayMs.coerceIn(0, 2000)
        return """
            (function(){
              try {
                if (!window.__orbisBgRafControl && typeof window.requestAnimationFrame === 'function') {
                  var origRaf = window.requestAnimationFrame.bind(window);
                  var origCancel = (typeof window.cancelAnimationFrame === 'function' ? window.cancelAnimationFrame.bind(window) : function(){});
                  var nextId = 100000000;
                  var timers = Object.create(null);
                  var callbacks = Object.create(null);
                  var delay = 0;
                  window.requestAnimationFrame = function(cb) {
                    if (delay <= 0) return origRaf(cb);
                    var id = ++nextId;
                    callbacks[id] = cb;
                    timers[id] = setTimeout(function() {
                      var fn = callbacks[id];
                      delete timers[id];
                      delete callbacks[id];
                      if (typeof fn === 'function') origRaf(fn);
                    }, delay);
                    return id;
                  };
                  window.cancelAnimationFrame = function(id) {
                    if (timers[id]) {
                      clearTimeout(timers[id]);
                      delete timers[id];
                      delete callbacks[id];
                      return;
                    }
                    return origCancel(id);
                  };
                  window.__orbisBgRafControl = {
                    setDelay: function(ms) {
                      delay = (ms | 0);
                      if (delay <= 0) {
                        var ids = Object.keys(timers);
                        for (var i = 0; i < ids.length; i++) {
                          var k = ids[i];
                          clearTimeout(timers[k]);
                          var fn = callbacks[k];
                          delete timers[k];
                          delete callbacks[k];
                          if (typeof fn === 'function') origRaf(fn);
                        }
                      }
                    }
                  };
                }
                if (window.__orbisBgRafControl) {
                  window.__orbisBgRafControl.setDelay($safeDelay);
                }
              } catch (_) {}
            })();
        """.trimIndent()
    }
}

/**
 * Main-frame-only async bridge between Kotlin Encounter tools and `window.EncounterCompanion.call(...)`.
 * All WebMessage callbacks are verified by Chromium's `isMainFrame`, `sourceOrigin`, and current URL path.
 */
private class EncounterWebViewBridgeController(
    private val sessionId: String,
    private val host: EncounterConversationHost,
    initialHostVisible: Boolean = true,
) : EncounterWebBridge {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val aliveFlag = AtomicBoolean(true)
    private val pending = ConcurrentHashMap<String, CompletableDeferred<EncounterBridgeCallResponse>>()
    private val blobDownloadTokens = EncounterBlobDownloadTokenStore()
    private val saveInFlight = AtomicBoolean(false)
    @Volatile
    private var lastSaveCompletedAtMs: Long = 0L
    @Volatile
    private var hostVisibleFlag: Boolean = initialHostVisible
    private val activeCallsCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val idleThrottleRunnable = Runnable {
        applyBackgroundThrottleOnMain()
    }

    fun updateHostVisible(visible: Boolean) {
        hostVisibleFlag = visible
        mainHandler.removeCallbacks(idleThrottleRunnable)
        mainHandler.post { applyBackgroundThrottleOnMain() }
    }

    fun applyThrottleOnPageFinished() {
        mainHandler.post { applyBackgroundThrottleOnMain() }
    }

    private fun applyBackgroundThrottleOnMain() {
        val currentView = webView ?: return
        if (!aliveFlag.get()) return
        val delayMs = when {
            hostVisibleFlag -> EncounterBackgroundRafThrottle.VISIBLE_DELAY_MS
            activeCallsCount.get() > 0 -> EncounterBackgroundRafThrottle.BACKGROUND_ACTIVE_TOOL_DELAY_MS
            else -> EncounterBackgroundRafThrottle.BACKGROUND_IDLE_DELAY_MS
        }
        runCatching {
            currentView.evaluateJavascript(EncounterBackgroundRafThrottle.buildSetDelayJs(delayMs), null)
        }
    }

    fun issueBlobDownloadToken(suggestedFileName: String?): String =
        blobDownloadTokens.issue(suggestedFileName)

    fun clearDownloadTokens() {
        blobDownloadTokens.clear()
    }

    fun handlePngDataUrlSave(
        context: Context,
        view: EncounterKeepAliveWebView,
        reqId: String?,
        rawFileName: String?,
        dataUrl: String?,
    ) {
        fun replyAndToast(result: EncounterPngSaveResult) {
            mainHandler.post {
                val ok = result.status == EncounterPngSaveStatus.SAVED
                if (aliveFlag.get() && webView === view) {
                    view.evaluateJavascript(
                        EncounterImageExport.buildSaveResultCallbackJs(reqId, ok, result.fileName, result.message),
                        null,
                    )
                }
                Toast.makeText(context.applicationContext, result.message, Toast.LENGTH_SHORT).show()
            }
        }
        if (!aliveFlag.get() || !view.allowTouchInput) {
            replyAndToast(EncounterPngSaveResult(EncounterPngSaveStatus.FAILED, null, "请在打开的《相遇》画面中点击保存原图"))
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastSaveCompletedAtMs < 600L || !saveInFlight.compareAndSet(false, true)) {
            replyAndToast(EncounterPngSaveResult(EncounterPngSaveStatus.FAILED, null, "正在保存原图，请稍候…"))
            return
        }
        Thread {
            try {
                val validated = EncounterImageExport.decodeAndValidatePngDataUrl(dataUrl)
                val result = if (validated == null) {
                    EncounterPngSaveResult(
                        EncounterPngSaveStatus.FAILED,
                        null,
                        "图片格式或体积不合要求（仅支持 16 MiB 以内的本地 PNG 原图）",
                    )
                } else {
                    exportEncounterPngBytesToGallery(
                        context = context,
                        activity = context.findEncounterActivity(),
                        validated = validated,
                        rawFileName = rawFileName,
                    )
                }
                lastSaveCompletedAtMs = System.currentTimeMillis()
                replyAndToast(result)
            } catch (_: Exception) {
                lastSaveCompletedAtMs = System.currentTimeMillis()
                replyAndToast(EncounterPngSaveResult(EncounterPngSaveStatus.FAILED, null, "保存原图失败，请稍后重试"))
            } finally {
                saveInFlight.set(false)
            }
        }.start()
    }

    fun handleImageWebMessage(context: Context, view: EncounterKeepAliveWebView, rawData: String?) {
        if (!aliveFlag.get()) return
        when (val req = EncounterImageExport.parseBridgeMessage(rawData)) {
            is EncounterImageSaveRequest.DirectSave -> {
                handlePngDataUrlSave(context, view, req.reqId, req.fileName, req.dataUrl)
            }
            is EncounterImageSaveRequest.BlobDownload -> {
                val (valid, tokenName) = blobDownloadTokens.consume(req.token)
                if (!valid) return
                if (!req.error.isNullOrBlank() || req.dataUrl.isNullOrBlank()) {
                    mainHandler.post {
                        val msg = "保存原图失败，请重新点击保存"
                        if (aliveFlag.get() && webView === view) {
                            view.evaluateJavascript(
                                EncounterImageExport.buildSaveResultCallbackJs(null, false, tokenName, msg),
                                null,
                            )
                        }
                        Toast.makeText(context.applicationContext, msg, Toast.LENGTH_SHORT).show()
                    }
                    return
                }
                val fileName = req.fileName?.takeIf { it.isNotBlank() } ?: tokenName
                handlePngDataUrlSave(context, view, null, fileName, req.dataUrl)
            }
            null -> Unit
        }
    }

    @Volatile
    private var webView: WebView? = null

    override val isAlive: Boolean
        get() = aliveFlag.get() && webView != null

    fun bindWebView(view: WebView) {
        webView = view
        aliveFlag.set(true)
        host.attachBridge(sessionId, this)
    }

    fun failAllPending(reason: String) {
        val err = EncounterBridgeCallResponse(
            result = buildJsonObject {
                put("ok", false)
                put("说明", reason)
            },
            observedAtMs = null,
        )
        val iterator = pending.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            iterator.remove()
            entry.value.complete(err)
        }
    }

    fun close(reason: String = "《相遇》页面已关闭，请重新打开后再试。") {
        aliveFlag.set(false)
        mainHandler.removeCallbacks(idleThrottleRunnable)
        blobDownloadTokens.clear()
        host.detachBridge(sessionId, this)
        webView = null
        failAllPending(reason)
    }

    fun handleWebMessage(rawData: String?) {
        if (!aliveFlag.get()) return
        when (val msg = EncounterPolicy.parseIncomingBridgeMessage(rawData)) {
            is EncounterBridgeIncomingMessage.CallResult -> {
                pending.remove(msg.reqId)?.complete(EncounterBridgeCallResponse(msg.result, msg.observedAtMs))
            }
            is EncounterBridgeIncomingMessage.CompanionEvent -> {
                host.onCompanionEvent(sessionId, msg.seq, msg.signals)
            }
            EncounterBridgeIncomingMessage.SeatLost -> {
                host.onSeatLost(sessionId)
            }
            null -> Unit
        }
    }

    override suspend fun invokeCompanion(toolName: String, args: JsonObject, timeoutMs: Long): JsonObject =
        invokeCompanionWithMeta(toolName, args, timeoutMs).result

    override fun setThinking(active: Boolean, opaqueAssistantId: String, roomCode: String) {
        val view = webView?.takeIf { !active || aliveFlag.get() } ?: return
        val js = EncounterPolicy.buildSetThinkingJs(active, opaqueAssistantId, roomCode)
        val runEval = {
            val currentView = webView
            if (currentView === view && (!active || aliveFlag.get())) {
                val currentUrl = currentView.url.orEmpty()
                if (EncounterPolicy.isAllowedEncounterUrl(currentUrl)) {
                    runCatching {
                        currentView.evaluateJavascript(EncounterPolicy.TOP_FRAME_BRIDGE_BOOTSTRAP_JS, null)
                        currentView.evaluateJavascript(js, null)
                    }
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runEval()
        } else {
            mainHandler.post(runEval)
        }
    }

    override suspend fun invokeCompanionWithMeta(
        toolName: String,
        args: JsonObject,
        timeoutMs: Long,
    ): EncounterBridgeCallResponse {
        val view = webView?.takeIf { aliveFlag.get() }
            ?: return EncounterBridgeCallResponse(failJson("《相遇》页面尚未打开或已关闭。"), null)
        val reqId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<EncounterBridgeCallResponse>()
        pending[reqId] = deferred
        activeCallsCount.incrementAndGet()
        mainHandler.removeCallbacks(idleThrottleRunnable)
        val js = EncounterPolicy.buildInvokeCallJs(reqId, toolName, args.toString())
        mainHandler.post {
            val currentView = webView
            if (!aliveFlag.get() || currentView !== view) {
                pending.remove(reqId)?.complete(EncounterBridgeCallResponse(failJson("《相遇》页面已关闭。"), null))
                return@post
            }
            val currentUrl = currentView.url.orEmpty()
            if (!EncounterPolicy.isAllowedEncounterUrl(currentUrl)) {
                pending.remove(reqId)?.complete(EncounterBridgeCallResponse(failJson("当前页面不在《相遇》官方路径内，已拒绝调用。"), null))
                return@post
            }
            // Ensure Chromium's renderer & JS timer queue are awake before running background companion calls.
            runCatching {
                currentView.onResume()
                currentView.resumeTimers()
                if (!hostVisibleFlag) {
                    currentView.evaluateJavascript(
                        EncounterBackgroundRafThrottle.buildSetDelayJs(
                            EncounterBackgroundRafThrottle.BACKGROUND_ACTIVE_TOOL_DELAY_MS,
                        ),
                        null,
                    )
                    currentView.postInvalidateOnAnimation()
                }
            }
            currentView.evaluateJavascript(EncounterPolicy.TOP_FRAME_BRIDGE_BOOTSTRAP_JS, null)
            currentView.evaluateJavascript(js, null)
        }
        val response = try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(reqId) // Also release a cancelled caller before a late image part arrives.
            if (activeCallsCount.decrementAndGet() <= 0 && !hostVisibleFlag) {
                mainHandler.removeCallbacks(idleThrottleRunnable)
                mainHandler.postDelayed(
                    idleThrottleRunnable,
                    EncounterBackgroundRafThrottle.IDLE_DOWNGRADE_GRACE_MS,
                )
            }
        }
        if (response == null) {
            return EncounterBridgeCallResponse(failJson("等待《相遇》页面回应超时，请确认网络畅通且游戏页面已完成加载。"), null)
        }
        return response
    }

    private fun failJson(message: String): JsonObject = buildJsonObject {
        put("ok", false)
        put("说明", message)
    }
}

private fun Context.findEncounterActivity(): Activity? {
    var cur: Context? = this
    while (cur is ContextWrapper && cur !is Activity) {
        cur = cur.baseContext
    }
    return cur as? Activity
}

/**
 * Custom WebView that keeps Chromium timers & frame ticks responsive while Encounter runs
 * in Orbis's background keep-alive slot, while completely rejecting touch/focus input
 * whenever the host container is not visually shown to the user.
 */
@SuppressLint("ViewConstructor")
private class EncounterKeepAliveWebView(context: Context) : WebView(context) {
    @Volatile
    var allowTouchInput: Boolean = true

    @Volatile
    var keepAliveInBackground: Boolean = false

    @Volatile
    var hostConsumedSafeArea: Boolean = true

    override fun onApplyWindowInsets(insets: AndroidWindowInsets): AndroidWindowInsets {
        if (!hostConsumedSafeArea) return super.onApplyWindowInsets(insets)
        val stripped = runCatching {
            val compat = WindowInsetsCompat.toWindowInsetsCompat(insets, this)
            val builder = WindowInsetsCompat.Builder(compat)
                .setInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
                    CoreInsets.NONE,
                )
                .setDisplayCutout(null)
            runCatching {
                builder.setInsetsIgnoringVisibility(
                    WindowInsetsCompat.Type.systemBars(),
                    CoreInsets.NONE,
                )
            }
            builder.build().toWindowInsets()
        }.getOrNull()
        return super.onApplyWindowInsets(stripped ?: insets)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (!allowTouchInput) return false
        return super.dispatchTouchEvent(ev)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        if (!allowTouchInput) return false
        return super.onTouchEvent(event)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        val effective = if (keepAliveInBackground && visibility != View.VISIBLE) View.VISIBLE else visibility
        super.onWindowVisibilityChanged(effective)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        val effective = if (keepAliveInBackground && visibility != View.VISIBLE) View.VISIBLE else visibility
        super.onVisibilityChanged(changedView, effective)
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Suppress("DEPRECATION")
private fun createEncounterWebView(
    context: Context,
    entryUrl: String,
    bridge: EncounterWebViewBridgeController,
    initialHostVisible: Boolean,
    initialKeepAlive: Boolean,
    initialStripSafeArea: Boolean,
    onLoadingChanged: (Boolean) -> Unit,
    onNetworkError: (String?) -> Unit,
    onPageStartedReset: () -> Unit,
    onPageReady: (Boolean) -> Unit,
    onRendererGone: () -> Unit,
): EncounterKeepAliveWebView = EncounterKeepAliveWebView(context).apply {
    layoutParams = ViewGroup.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.MATCH_PARENT,
    )
    allowTouchInput = initialHostVisible
    isFocusable = initialHostVisible
    isFocusableInTouchMode = initialHostVisible
    keepAliveInBackground = initialKeepAlive
    hostConsumedSafeArea = initialStripSafeArea
    runCatching {
        setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
    }
    setBackgroundColor(android.graphics.Color.parseColor("#1B2D2A"))
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    settings.databaseEnabled = true
    settings.useWideViewPort = true
    settings.loadWithOverviewMode = true
    settings.textZoom = 100
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.allowFileAccessFromFileURLs = false
    settings.allowUniversalAccessFromFileURLs = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    settings.javaScriptCanOpenWindowsAutomatically = false
    settings.setSupportMultipleWindows(false)
    settings.setGeolocationEnabled(false)
    settings.mediaPlaybackRequiresUserGesture = true
    settings.cacheMode = WebSettings.LOAD_DEFAULT
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)

    webChromeClient = object : WebChromeClient() {
        override fun onPermissionRequest(request: PermissionRequest) {
            request.deny()
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
            callback?.invoke(origin, false, false)
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?,
        ): Boolean {
            filePathCallback?.onReceiveValue(null)
            return true
        }
    }
    setDownloadListener { url, _, contentDisposition, mimetype, _ ->
        val currentUrl = this.url.orEmpty()
        if (!allowTouchInput || !EncounterPolicy.isAllowedEncounterUrl(currentUrl)) return@setDownloadListener
        val suggestedName = EncounterImageExport.extractFileNameFromContentDisposition(contentDisposition)
        when (EncounterImageExport.classifyDownloadUrl(url, mimetype)) {
            EncounterDownloadKind.DATA_PNG -> {
                bridge.handlePngDataUrlSave(context, this, null, suggestedName, url)
            }
            EncounterDownloadKind.SAME_ORIGIN_BLOB -> {
                val token = bridge.issueBlobDownloadToken(suggestedName)
                evaluateJavascript(EncounterImageExport.buildBlobFetchJs(url, token, suggestedName), null)
            }
            EncounterDownloadKind.UNSUPPORTED -> {
                Toast.makeText(
                    context.applicationContext,
                    "当前内嵌页仅支持保存本地生成的 PNG 原图",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    val supportsSecureBridge =
        WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    if (!supportsSecureBridge) {
        settings.javaScriptEnabled = false
        onLoadingChanged(false)
        onPageReady(false)
        onNetworkError("当前系统的 Android System WebView 版本过旧，无法启用顶层隔离桥接；请更新系统 WebView 后再打开《相遇》。")
        return@apply
    }

    WebViewCompat.addDocumentStartJavaScript(
        this,
        EncounterPolicy.TOP_FRAME_BRIDGE_BOOTSTRAP_JS,
        setOf(ENCOUNTER_ALLOWED_ORIGIN),
    )
    WebViewCompat.addDocumentStartJavaScript(
        this,
        EncounterImageExport.TOP_FRAME_IMAGE_SAVER_BOOTSTRAP_JS,
        setOf(ENCOUNTER_ALLOWED_ORIGIN),
    )
    WebViewCompat.addWebMessageListener(
        this,
        ENCOUNTER_WEB_MESSAGE_OBJECT,
        setOf(ENCOUNTER_ALLOWED_ORIGIN),
    ) { view, message, sourceOrigin, isMainFrame, _ ->
        // Hard top-frame, exact origin, and /encounter/ path gate enforced natively by Chromium.
        if (!isMainFrame) return@addWebMessageListener
        if (!EncounterPolicy.isAllowedOrigin(sourceOrigin.toString())) return@addWebMessageListener
        if (!EncounterPolicy.isAllowedEncounterUrl(view.url.orEmpty())) return@addWebMessageListener
        bridge.handleWebMessage(message.data)
    }
    WebViewCompat.addWebMessageListener(
        this,
        ENCOUNTER_IMAGE_SAVE_MESSAGE_OBJECT,
        setOf(ENCOUNTER_ALLOWED_ORIGIN),
    ) { view, message, sourceOrigin, isMainFrame, _ ->
        if (!isMainFrame) return@addWebMessageListener
        if (!EncounterPolicy.isAllowedOrigin(sourceOrigin.toString())) return@addWebMessageListener
        if (!EncounterPolicy.isAllowedEncounterUrl(view.url.orEmpty())) return@addWebMessageListener
        bridge.handleImageWebMessage(context, this, message.data)
    }

    webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val targetUrl = request.url?.toString().orEmpty()
            return when (EncounterPolicy.classifyNavigation(targetUrl, request.isForMainFrame)) {
                EncounterNavigationDecision.ALLOW_IN_WEBVIEW -> false
                EncounterNavigationDecision.OPEN_EXTERNAL -> {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    true
                }
                EncounterNavigationDecision.BLOCK -> true
            }
        }

        @Deprecated("Deprecated in Java")
        override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
            val targetUrl = url.orEmpty()
            return when (EncounterPolicy.classifyNavigation(targetUrl, isForMainFrame = true)) {
                EncounterNavigationDecision.ALLOW_IN_WEBVIEW -> false
                EncounterNavigationDecision.OPEN_EXTERNAL -> {
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    true
                }
                EncounterNavigationDecision.BLOCK -> true
            }
        }

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            val targetUrl = request.url?.toString().orEmpty()
            if (EncounterPolicy.shouldAllowSubresourceRequest(targetUrl, request.isForMainFrame)) {
                return null
            }
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                403,
                "Blocked",
                mapOf("Cache-Control" to "no-store"),
                ByteArrayInputStream(ByteArray(0)),
            )
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            onLoadingChanged(true)
            onNetworkError(null)
            onPageStartedReset()
            bridge.clearDownloadTokens()
            bridge.failAllPending("《相遇》页面正在重新加载，请稍候片刻再试。")
        }

        override fun onPageFinished(view: WebView, url: String?) {
            onLoadingChanged(false)
            runCatching { CookieManager.getInstance().flush() }
            if (EncounterPolicy.isAllowedEncounterUrl(url)) {
                view.evaluateJavascript(EncounterPolicy.TOP_FRAME_BRIDGE_BOOTSTRAP_JS, null)
                view.evaluateJavascript(EncounterImageExport.TOP_FRAME_IMAGE_SAVER_BOOTSTRAP_JS, null)
                bridge.applyThrottleOnPageFinished()
                onPageReady(true)
            } else {
                onPageReady(false)
            }
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) {
                onLoadingChanged(false)
                onPageReady(false)
                onNetworkError("暂时未能连上《相遇》小屋（${error.description}），请检查网络后点刷新重试。")
            }
        }

        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            bridge.close("《相遇》渲染进程已中断，请点击重新加载。")
            onPageStartedReset()
            onRendererGone()
            return true
        }
    }

    bridge.bindWebView(this)
    if (initialKeepAlive) {
        runCatching {
            onResume()
            resumeTimers()
            if (!initialHostVisible) postInvalidateOnAnimation()
        }
    }
    val safeUrl = entryUrl.takeIf { EncounterPolicy.isAllowedEncounterUrl(it) } ?: ENCOUNTER_DEFAULT_ENTRY_URL
    loadUrl(safeUrl)
}

@Composable
internal fun OrbisEncounterPage(
    assistantId: String,
    originConversationId: String?,
    entryUrl: String = ENCOUNTER_DEFAULT_ENTRY_URL,
    close: () -> Unit,
    useDialog: Boolean = true,
    floatingMode: Boolean = false,
    hostVisible: Boolean = true,
    workspaceSessionId: String? = null,
    onRequestFloat: (() -> Unit)? = null,
    onRequestClosePermanently: (() -> Unit)? = null,
) {
    val content: @Composable () -> Unit = {
        OrbisEncounterBody(
            assistantId = assistantId,
            originConversationId = originConversationId,
            entryUrl = entryUrl,
            close = close,
            floatingMode = floatingMode,
            hostVisible = hostVisible,
            workspaceSessionId = workspaceSessionId,
            onRequestFloat = onRequestFloat,
            onRequestClosePermanently = onRequestClosePermanently,
        )
    }
    if (useDialog) {
        Dialog(
            onDismissRequest = close,
            properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnBackPress = true),
        ) {
            Box(Modifier.fillMaxSize()) {
                content()
                OrbisGlobalDialogFloatingChatOverlay(ownerAssistantId = assistantId)
            }
        }
    } else {
        content()
    }
}

@Composable
private fun OrbisEncounterBody(
    assistantId: String,
    originConversationId: String?,
    entryUrl: String,
    close: () -> Unit,
    floatingMode: Boolean,
    hostVisible: Boolean,
    workspaceSessionId: String?,
    onRequestFloat: (() -> Unit)?,
    onRequestClosePermanently: (() -> Unit)?,
) {
    val context = LocalContext.current
    val settingsStore = koinInject<SettingsStore>()
    val conversationRepository = koinInject<ConversationRepository>()
    val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
    val workspace = LocalOrbisWorkspace.current
    val host = remember(context) { EncounterConversationHost.get(context) }
    val gameArchiveStore = remember(context) { me.rerere.rikkahub.data.orbis.tabletop.TabletopArchiveStore(context) }
    var autoArchiveSummary by remember { mutableStateOf(gameArchiveStore.enabled()) }
    val sessionState by host.sessionFlow.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    val assistantUuid = remember(assistantId) { runCatching { Uuid.parse(assistantId) }.getOrNull() }
    val assistant = assistantUuid?.let { settings.getAssistantById(it) }
    val assistantName = assistant?.name?.ifBlank { "当前助手" } ?: "当前助手"
    val resolvedSessionId = workspaceSessionId ?: OrbisActiveGameSession.encounterSessionId(assistantId)

    var loading by remember(resolvedSessionId) { mutableStateOf(true) }
    var networkError by remember(resolvedSessionId) { mutableStateOf<String?>(null) }
    var rendererCrashed by remember(resolvedSessionId) { mutableStateOf(false) }
    var reloadNonce by remember(resolvedSessionId) { mutableIntStateOf(0) }
    var menuExpanded by remember { mutableStateOf(false) }
    var modeMenuExpanded by remember { mutableStateOf(false) }
    var landscapeControlsExpanded by remember(resolvedSessionId) { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }
    var forcedLandscape by remember(resolvedSessionId) { mutableStateOf(false) }

    val activity = remember(context) {
        var cur: Context? = context
        while (cur is ContextWrapper && cur !is Activity) {
            cur = cur.baseContext
        }
        cur as? Activity
    }
    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val chromeState = resolveEncounterViewportChrome(
        isLandscape = isLandscape,
        floatingMode = floatingMode,
        hostVisible = hostVisible,
    )

    EncounterLandscapeSystemBars(
        hideStatusBar = chromeState.hideStatusBar,
        activity = activity,
    )

    var previousChromeMode by remember(resolvedSessionId) { mutableStateOf<EncounterChromeMode?>(null) }
    LaunchedEffect(chromeState.mode, hostVisible) {
        val next = reconcileEncounterOverlayStateOnViewportChange(
            previousMode = previousChromeMode,
            currentMode = chromeState.mode,
            hostVisible = hostVisible,
            landscapeControlsExpanded = landscapeControlsExpanded,
            menuExpanded = menuExpanded,
            modeMenuExpanded = modeMenuExpanded,
        )
        previousChromeMode = chromeState.mode
        landscapeControlsExpanded = next.landscapeControlsExpanded
        menuExpanded = next.menuExpanded
        modeMenuExpanded = next.modeMenuExpanded
    }

    // Restore orientation cleanly whenever leaving fullscreen or closing Encounter;
    // RouteActivity declares configChanges="orientation|screenSize|..." so WebView never recreates.
    DisposableEffect(activity, forcedLandscape, floatingMode, hostVisible) {
        val hostActivity = activity
        val applyLandscape = forcedLandscape && !floatingMode && hostVisible
        val previous = if (applyLandscape && hostActivity != null) {
            val prev = hostActivity.requestedOrientation
            hostActivity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            prev
        } else null
        onDispose {
            if (applyLandscape && hostActivity != null && previous != null) {
                hostActivity.requestedOrientation = previous
            }
        }
    }

    val webViewHolder = remember(resolvedSessionId) { arrayOfNulls<EncounterKeepAliveWebView>(1) }
    val bridge = remember(resolvedSessionId, reloadNonce, host) {
        EncounterWebViewBridgeController(resolvedSessionId, host, initialHostVisible = hostVisible)
    }
    val safeEntryUrl = remember(entryUrl) {
        entryUrl.takeIf { EncounterPolicy.isAllowedEncounterUrl(it) } ?: ENCOUNTER_DEFAULT_ENTRY_URL
    }

    fun reloadEncounterPage() {
        networkError = null
        rendererCrashed = false
        val view = webViewHolder[0]
        if (view != null) {
            if (EncounterPolicy.isAllowedEncounterUrl(view.url)) {
                view.reload()
            } else {
                view.loadUrl(safeEntryUrl)
            }
        } else {
            reloadNonce++
        }
    }

    // Bind active assistant & original conversation immediately (then refine title/fallback from DB)
    LaunchedEffect(resolvedSessionId, assistantId, originConversationId, assistantName) {
        host.openOrBind(
            sessionId = resolvedSessionId,
            assistantId = assistantId,
            assistantName = assistantName,
            conversationId = originConversationId,
            conversationTitle = "当前聊天",
            entryUrl = safeEntryUrl,
        )
        val (convId, convTitle) = withContext(Dispatchers.IO) {
            val explicit = originConversationId?.let { runCatching { Uuid.parse(it) }.getOrNull() }
                ?.let { runCatching { conversationRepository.getConversationById(it) }.getOrNull() }
                ?.takeIf { it.assistantId.toString() == assistantId && !it.isConsultation }
            val chosen = explicit ?: assistantUuid?.let { uid ->
                runCatching { conversationRepository.getConversationsOfAssistantPage(uid, 0, 10) }
                    .getOrNull()?.items?.firstOrNull { !it.isConsultation }
            }
            chosen?.id?.toString() to (chosen?.title?.ifBlank { "未命名聊天" } ?: "当前聊天")
        }
        host.openOrBind(
            sessionId = resolvedSessionId,
            assistantId = assistantId,
            assistantName = assistantName,
            conversationId = convId ?: originConversationId,
            conversationTitle = convTitle,
            entryUrl = safeEntryUrl,
        )
        if (bridge.isAlive) {
            host.attachBridge(resolvedSessionId, bridge)
        }
    }

    // Ensure the live WebView bridge stays attached across reloadNonce changes and session rebinds
    LaunchedEffect(resolvedSessionId, reloadNonce, bridge, sessionState?.sessionId) {
        if (bridge.isAlive && sessionState?.sessionId == resolvedSessionId) {
            host.attachBridge(resolvedSessionId, bridge)
        }
    }

    // Rebind automatically when the user selects a chat in Orbis's floating chat picker
    DisposableEffect(workspace, resolvedSessionId, assistantId) {
        workspace?.registerConversationHook(resolvedSessionId) { convId, convTitle ->
            host.rebindConversation(assistantId, convId, convTitle)
        }
        onDispose {
            workspace?.unregisterConversationHook(resolvedSessionId)
        }
    }

    // Separate lifecycle forwarding from permanent session teardown.
    // While the companion is actively seated (e.g. human playing on PC), avoid pausing WebView JS timers
    // on transient backgrounding/screen-off so the blue seat stays synced; always flush cookies.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, resolvedSessionId, host) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    if (!host.isSeatedForSession(resolvedSessionId)) {
                        webViewHolder[0]?.onPause()
                    }
                    runCatching { CookieManager.getInstance().flush() }
                }
                Lifecycle.Event.ON_RESUME -> webViewHolder[0]?.onResume()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
        }
    }
    DisposableEffect(resolvedSessionId) {
        onDispose {
            host.closeSession(resolvedSessionId)
        }
    }

    val currentSession = sessionState?.takeIf { it.sessionId == resolvedSessionId }
    val followTag = if (currentSession?.seated == true && currentSession.following == true) " · 跟随中" else ""
    val seatStatusText = when {
        currentSession?.seated == true && !currentSession.roomCode.isNullOrBlank() -> "同游中 · ${currentSession.roomCode}$followTag"
        currentSession?.seated == true -> "已入座$followTag"
        loading -> "正在前往草甸…"
        else -> "待助手入座"
    }
    val companionMode = currentSession?.companionMode ?: host.getCompanionMode(assistantId)
    val boundConvTitle = currentSession?.conversationTitle ?: "当前聊天"
    var manualReconnecting by remember(resolvedSessionId) { mutableStateOf(false) }

    fun triggerManualReconnect() {
        if (manualReconnecting) return
        manualReconnecting = true
        scope.launch {
            try {
                when (val outcome = host.manualReconnectBoundPartner(resolvedSessionId)) {
                    is EncounterManualReconnectResult.Connected -> {
                        val msg = if (outcome.alreadySeated) {
                            "${assistantName} 已在原小屋（${outcome.roomCode}）就位"
                        } else {
                            "已将 ${assistantName} 接回原小屋（${outcome.roomCode}）"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                    is EncounterManualReconnectResult.Failed -> {
                        Toast.makeText(context, outcome.message, Toast.LENGTH_LONG).show()
                    }
                }
            } finally {
                manualReconnecting = false
            }
        }
    }

    fun requestPermanentExit() {
        scope.launch {
            host.leaveIfSeatedBestEffort(resolvedSessionId)
            webViewHolder[0]?.let { wv ->
                wv.keepAliveInBackground = false
                wv.allowTouchInput = false
            }
            bridge.close("已退出《相遇》。")
            host.closeSession(resolvedSessionId)
            (onRequestClosePermanently ?: close).invoke()
        }
    }

    fun handleBackAction() {
        landscapeControlsExpanded = false
        if (currentSession?.seated == true || onRequestFloat != null) {
            showExitConfirm = true
        } else {
            requestPermanentExit()
        }
    }

    if (hostVisible && !floatingMode) {
        BackHandler {
            if (landscapeControlsExpanded) {
                landscapeControlsExpanded = false
                menuExpanded = false
                modeMenuExpanded = false
                return@BackHandler
            }
            val view = webViewHolder[0]
            if (view != null && view.canGoBack()) {
                view.goBack()
            } else {
                handleBackAction()
            }
        }
    }

    val renderModeSelector: @Composable () -> Unit = {
        Box {
            val modeActive = companionMode != EncounterCompanionMode.SILENT
            Surface(
                shape = RoundedCornerShape(50),
                color = when (companionMode) {
                    EncounterCompanionMode.SILENT -> Color(0x26FFFFFF)
                    EncounterCompanionMode.FOLLOW -> Color(0x3D6EE7B7)
                    EncounterCompanionMode.LIGHT -> Color(0x3893C5FD)
                    EncounterCompanionMode.FREE -> Color(0x3DFCD34D)
                },
                border = BorderStroke(
                    1.dp,
                    when (companionMode) {
                        EncounterCompanionMode.SILENT -> Color(0x40FFFFFF)
                        EncounterCompanionMode.FOLLOW -> Color(0x997CE0B8)
                        EncounterCompanionMode.LIGHT -> Color(0x9993C5FD)
                        EncounterCompanionMode.FREE -> Color(0x99FCD34D)
                    },
                ),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(role = Role.Button) {
                        modeMenuExpanded = true
                    }
                    .testTag("encounter-wake-toggle"),
            ) {
                Text(
                    text = "${companionMode.shortLabel} ▾",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (modeActive) Color(0xFFFFF8E1) else Color(0xB8FFFFFF),
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                )
            }
            DropdownMenu(
                expanded = modeMenuExpanded,
                onDismissRequest = { modeMenuExpanded = false },
            ) {
                EncounterCompanionMode.entries.forEach { mode ->
                    val selected = mode == companionMode
                    DropdownMenuItem(
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = (if (selected) "✓ " else "") + mode.title,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    fontSize = 13.sp,
                                )
                                Text(
                                    text = mode.description,
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                )
                            }
                        },
                        onClick = {
                            modeMenuExpanded = false
                            host.setCompanionMode(assistantId, mode)
                        },
                    )
                }
            }
        }
    }

    val renderMoreMenu: @Composable () -> Unit = {
        Box {
            Surface(
                shape = CircleShape,
                color = Color(0x26FFF5DB),
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { menuExpanded = true }
                    .testTag("encounter-more-btn"),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("⋯", fontSize = 16.sp, color = Color(0xFFFFF5DB))
                }
            }
            DropdownMenu(
                expanded = menuExpanded,
                onDismissRequest = { menuExpanded = false },
            ) {
                if (currentSession != null && !currentSession.seated) {
                    DropdownMenuItem(
                        text = { Text(if (manualReconnecting) "正在接回原搭档…" else "接回原搭档（$assistantName）") },
                        enabled = !manualReconnecting,
                        onClick = {
                            menuExpanded = false
                            landscapeControlsExpanded = false
                            triggerManualReconnect()
                        },
                    )
                }
                if (workspace != null) {
                    DropdownMenuItem(
                        text = { Text("切换绑定聊天窗口") },
                        onClick = {
                            menuExpanded = false
                            landscapeControlsExpanded = false
                            workspace.openChatPicker(assistantId)
                        },
                    )
                }
                if (activity != null) {
                    DropdownMenuItem(
                        text = { Text(if (forcedLandscape) "恢复随手机旋转" else "横屏游玩") },
                        onClick = {
                            menuExpanded = false
                            landscapeControlsExpanded = false
                            forcedLandscape = !forcedLandscape
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text(if (autoArchiveSummary) "玩完自动总结归档：开" else "玩完自动总结归档：关") },
                    onClick = {
                        val next = !autoArchiveSummary
                        autoArchiveSummary = next
                        gameArchiveStore.setEnabled(next)
                        menuExpanded = false
                    },
                )
                DropdownMenuItem(
                    text = { Text("重新加载页面") },
                    onClick = {
                        menuExpanded = false
                        landscapeControlsExpanded = false
                        reloadEncounterPage()
                    },
                )
                DropdownMenuItem(
                    text = { Text("结束并退出《相遇》", color = MaterialTheme.colorScheme.error) },
                    onClick = {
                        menuExpanded = false
                        landscapeControlsExpanded = false
                        requestPermanentExit()
                    },
                )
            }
        }
    }

    OrbisInterfaceTheme {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .testTag("orbis-encounter-page"),
            color = Color(0xFF162724),
        ) {
            // In landscape fullscreen mode, apply displayCutout + navigationBars + ime ONCE on the
            // outer container and consume safeDrawing for all children so status bar takes 0 height
            // and neither WebView nor the compact overlay double-counts safe-area insets.
            val rootBoxModifier = Modifier
                .fillMaxSize()
                .then(
                    if (chromeState.applyRootSafeAreaOnce) {
                        val landscapeSafeInsets = WindowInsets.displayCutout
                            .union(WindowInsets.navigationBars)
                            .union(WindowInsets.ime)
                        Modifier
                            .windowInsetsPadding(landscapeSafeInsets)
                            .consumeWindowInsets(WindowInsets.safeDrawing)
                    } else Modifier
                )
            Box(modifier = rootBoxModifier) {
                Column(Modifier.fillMaxSize()) {
                    // Slot 0: Header / floating strip container (0dp when hidden in background keep-alive or
                    // in landscape compact mode so the WebView slot at index 2 keeps a non-zero 64x64dp
                    // viewport while hidden and never changes composition identity across mode switches).
                    Box(Modifier.fillMaxWidth()) {
                        if (chromeState.renderHeaderChrome) {
                            when (chromeState.mode) {
                            EncounterChromeMode.PORTRAIT_FULL_HEADER -> {
                                Surface(
                                    color = Color(0xFF1A312D),
                                    contentColor = Color(0xFFFFF5DB),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .then(
                                                if (chromeState.applyPortraitHeaderInsets) {
                                                    Modifier.windowInsetsPadding(
                                                        WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                                                    )
                                                } else Modifier
                                            )
                                            .padding(horizontal = 10.dp, vertical = 7.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Surface(
                                            shape = CircleShape,
                                            color = Color(0x26FFF5DB),
                                            modifier = Modifier
                                                .size(34.dp)
                                                .clip(CircleShape)
                                                .clickable(role = Role.Button) { handleBackAction() }
                                                .testTag("encounter-back-btn"),
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Text("‹", fontSize = 22.sp, color = Color(0xFFFFF5DB))
                                            }
                                        }
                                        Column(Modifier.weight(1f)) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Text(
                                                    text = "相遇",
                                                    fontSize = 15.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Color(0xFFFFF5DB),
                                                )
                                                Surface(
                                                    shape = RoundedCornerShape(50),
                                                    color = if (currentSession?.seated == true) Color(0xFF2D7A67) else Color(0x33FFD58B),
                                                ) {
                                                    Text(
                                                        text = seatStatusText,
                                                        fontSize = 11.sp,
                                                        color = if (currentSession?.seated == true) Color(0xFFE8FFF6) else Color(0xFFFFE5A8),
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                        maxLines = 1,
                                                    )
                                                }
                                            }
                                            Text(
                                                text = "绑定 $assistantName · $boundConvTitle",
                                                fontSize = 11.sp,
                                                color = Color(0xB8FFF5DB),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (currentSession != null && !currentSession.seated && currentSession.pageReady) {
                                            Surface(
                                                shape = RoundedCornerShape(50),
                                                color = Color(0xFF2B6F5F),
                                                border = BorderStroke(1.dp, Color(0xAA9EF0D2)),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(50))
                                                    .clickable(enabled = !manualReconnecting, role = Role.Button) {
                                                        triggerManualReconnect()
                                                    }
                                                    .testTag("encounter-reconnect-btn"),
                                            ) {
                                                Text(
                                                    text = if (manualReconnecting) "接回中…" else "接回搭档",
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Color(0xFFE8FFF6),
                                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                                )
                                            }
                                        }
                                        renderModeSelector()
                                        if (onRequestFloat != null) {
                                            Surface(
                                                shape = RoundedCornerShape(50),
                                                color = Color(0x30FFD58B),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(50))
                                                    .clickable(role = Role.Button, onClick = onRequestFloat)
                                                    .testTag("encounter-float-btn"),
                                            ) {
                                                Text(
                                                    text = "小窗",
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = Color(0xFFFFE5A8),
                                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                                                )
                                            }
                                        }
                                        renderMoreMenu()
                                    }
                                }
                            }
                            EncounterChromeMode.FLOATING_STRIP -> {
                                // Minimal single-line status strip inside floating mode
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .background(Color(0xFF1A312D))
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "$assistantName · $seatStatusText",
                                        fontSize = 11.sp,
                                        color = Color(0xE6FFF5DB),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        if (currentSession != null && !currentSession.seated && currentSession.pageReady) {
                                            Text(
                                                text = if (manualReconnecting) "接回中" else "接回",
                                                fontSize = 11.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                color = Color(0xFFE8FFF6),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(Color(0xFF2B6F5F))
                                                    .clickable(enabled = !manualReconnecting) { triggerManualReconnect() }
                                                    .padding(horizontal = 7.dp, vertical = 2.dp),
                                            )
                                        }
                                        Box {
                                            Text(
                                                text = "${companionMode.shortLabel} ▾",
                                                fontSize = 11.sp,
                                                color = if (companionMode != EncounterCompanionMode.SILENT) Color(0xFFA7F3D0) else Color(0x99FFFFFF),
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .clickable { modeMenuExpanded = true }
                                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                                            )
                                            DropdownMenu(
                                                expanded = modeMenuExpanded,
                                                onDismissRequest = { modeMenuExpanded = false },
                                            ) {
                                                EncounterCompanionMode.entries.forEach { mode ->
                                                    val selected = mode == companionMode
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(
                                                                text = (if (selected) "✓ " else "") + mode.title,
                                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                                fontSize = 12.sp,
                                                            )
                                                        },
                                                        onClick = {
                                                            modeMenuExpanded = false
                                                            host.setCompanionMode(assistantId, mode)
                                                        },
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY -> Unit
                            }
                        }
                    }

                    // Slot 1: Network error strip (0dp while hidden in background keep-alive)
                    Box(Modifier.fillMaxWidth()) {
                        if (chromeState.renderErrorBanner) {
                            networkError?.let { err ->
                            Surface(
                                color = Color(0xFF42211C),
                                contentColor = Color(0xFFFFE4DE),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        text = err,
                                        fontSize = 12.sp,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(
                                        onClick = { reloadEncounterPage() },
                                        colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFFFFD58B)),
                                    ) {
                                        Text("重试", fontSize = 12.sp)
                                    }
                                }
                            }
                            }
                        }
                    }

                    // Slot 2: Single persistent WebView slot across portrait <-> landscape <-> floating <-> background
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .then(
                                if (chromeState.applyPortraitWebSlotInsets) {
                                    Modifier.windowInsetsPadding(
                                        WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                                    )
                                } else Modifier
                            ),
                    ) {
                        if (rendererCrashed) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(24.dp),
                                verticalArrangement = Arrangement.Center,
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text("《相遇》页面渲染进程已重置", color = Color(0xFFFFF5DB), fontSize = 15.sp)
                                Spacer(Modifier.height(10.dp))
                                Button(onClick = {
                                    rendererCrashed = false
                                    networkError = null
                                    reloadNonce++
                                }) {
                                    Text("重新打开《相遇》")
                                }
                            }
                        } else {
                            key(resolvedSessionId, reloadNonce) {
                                val activeBridge = bridge
                                AndroidView(
                                    modifier = Modifier.fillMaxSize(),
                                    factory = { ctx ->
                                        createEncounterWebView(
                                            context = ctx,
                                            entryUrl = entryUrl,
                                            bridge = activeBridge,
                                            initialHostVisible = hostVisible,
                                            initialKeepAlive = !rendererCrashed,
                                            initialStripSafeArea = chromeState.stripWebViewSafeAreaInsets,
                                            onLoadingChanged = { loading = it },
                                            onNetworkError = { networkError = it },
                                            onPageStartedReset = { host.onMainDocumentReloaded(resolvedSessionId) },
                                            onPageReady = { host.markPageReady(resolvedSessionId, it) },
                                            onRendererGone = { rendererCrashed = true },
                                        ).also { webViewHolder[0] = it }
                                    },
                                    update = { view ->
                                        if (view.layoutParams?.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                                            view.layoutParams?.height != ViewGroup.LayoutParams.MATCH_PARENT
                                        ) {
                                            view.layoutParams = ViewGroup.LayoutParams(
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                                ViewGroup.LayoutParams.MATCH_PARENT,
                                            )
                                        }
                                        val keepAlive = !rendererCrashed
                                        val visibilityChanged = view.allowTouchInput != hostVisible
                                        val keepAliveChanged = view.keepAliveInBackground != keepAlive
                                        val safeAreaStripChanged = view.hostConsumedSafeArea != chromeState.stripWebViewSafeAreaInsets
                                        view.allowTouchInput = hostVisible
                                        view.isFocusable = hostVisible
                                        view.isFocusableInTouchMode = hostVisible
                                        view.keepAliveInBackground = keepAlive
                                        view.hostConsumedSafeArea = chromeState.stripWebViewSafeAreaInsets
                                        if (safeAreaStripChanged) {
                                            view.requestApplyInsets()
                                        }
                                        if (visibilityChanged || keepAliveChanged) {
                                            activeBridge.updateHostVisible(hostVisible)
                                            if (keepAlive) {
                                                runCatching {
                                                    view.onResume()
                                                    view.resumeTimers()
                                                    if (!hostVisible) view.postInvalidateOnAnimation()
                                                }
                                            }
                                        }
                                    },
                                    onRelease = { view ->
                                        view.keepAliveInBackground = false
                                        view.allowTouchInput = false
                                        if (webViewHolder[0] === view) {
                                            webViewHolder[0] = null
                                        }
                                        activeBridge.close("《相遇》页面已释放。")
                                        runCatching {
                                            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                                                WebViewCompat.removeWebMessageListener(view, ENCOUNTER_WEB_MESSAGE_OBJECT)
                                                WebViewCompat.removeWebMessageListener(view, ENCOUNTER_IMAGE_SAVE_MESSAGE_OBJECT)
                                            }
                                        }
                                        view.stopLoading()
                                        view.destroy()
                                    },
                                )
                            }
                        }
                        if (hostVisible && loading && !rendererCrashed) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .align(Alignment.TopCenter),
                                color = Color(0xFFFFD58B),
                                trackColor = Color(0x33FFFFFF),
                            )
                        }
                    }
                }

                // Landscape compact left-center edge handle & expandable top control panel
                // (inherits the single root safe-area padding without adding a second inset layer;
                // leaves top-center clear for Monster Valley HP bars and right-center clear for chat).
                if (chromeState.mode == EncounterChromeMode.LANDSCAPE_COMPACT_OVERLAY && hostVisible) {
                    if (landscapeControlsExpanded) {
                        val showReconnectBtn = currentSession != null && !currentSession.seated && currentSession.pageReady
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.22f))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    landscapeControlsExpanded = false
                                    menuExpanded = false
                                    modeMenuExpanded = false
                                }
                                .testTag("encounter-landscape-scrim"),
                        )
                        val renderActionChips: @Composable () -> Unit = {
                            if (showReconnectBtn) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = Color(0xFF2B6F5F),
                                    border = BorderStroke(1.dp, Color(0xAA9EF0D2)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .clickable(enabled = !manualReconnecting, role = Role.Button) {
                                            landscapeControlsExpanded = false
                                            triggerManualReconnect()
                                        }
                                        .testTag("encounter-reconnect-btn"),
                                ) {
                                    Text(
                                        text = if (manualReconnecting) "接回中…" else "接回搭档",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFE8FFF6),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                    )
                                }
                            }
                            if (workspace != null) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = Color(0x26FFF5DB),
                                    border = BorderStroke(1.dp, Color(0x4DFFF5DB)),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .clickable(role = Role.Button) {
                                            landscapeControlsExpanded = false
                                            workspace.openChatPicker(assistantId)
                                        }
                                        .testTag("encounter-bind-btn"),
                                ) {
                                    Text(
                                        text = "绑定",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Color(0xFFFFF5DB),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                    )
                                }
                            }
                            renderModeSelector()
                            if (onRequestFloat != null) {
                                Surface(
                                    shape = RoundedCornerShape(50),
                                    color = Color(0x30FFD58B),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(50))
                                        .clickable(role = Role.Button) {
                                            landscapeControlsExpanded = false
                                            onRequestFloat()
                                        }
                                        .testTag("encounter-float-btn"),
                                ) {
                                    Text(
                                        text = "小窗",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Color(0xFFFFE5A8),
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                    )
                                }
                            }
                            renderMoreMenu()
                        }
                        BoxWithConstraints(
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .fillMaxWidth()
                                .padding(top = 6.dp, start = 10.dp, end = 10.dp),
                            contentAlignment = Alignment.TopCenter,
                        ) {
                            val useTwoRow = shouldUseTwoRowLandscapePanel(
                                availableWidthDp = maxWidth.value,
                                showReconnect = showReconnectBtn,
                            )
                            Surface(
                                shape = RoundedCornerShape(18.dp),
                                color = Color(0xF51A312D),
                                contentColor = Color(0xFFFFF5DB),
                                border = BorderStroke(1.dp, Color(0x55FFD58B)),
                                shadowElevation = 8.dp,
                                modifier = Modifier
                                    .widthIn(max = 720.dp)
                                    .fillMaxWidth()
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                    ) {}
                                    .testTag("encounter-landscape-panel"),
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Surface(
                                            shape = CircleShape,
                                            color = Color(0x26FFF5DB),
                                            modifier = Modifier
                                                .size(32.dp)
                                                .clip(CircleShape)
                                                .clickable(role = Role.Button) { handleBackAction() }
                                                .testTag("encounter-back-btn"),
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Text("‹", fontSize = 20.sp, color = Color(0xFFFFF5DB))
                                            }
                                        }
                                        Column(
                                            modifier = Modifier
                                                .weight(1f)
                                                .clip(RoundedCornerShape(10.dp))
                                                .then(
                                                    if (workspace != null) {
                                                        Modifier.clickable(role = Role.Button) {
                                                            landscapeControlsExpanded = false
                                                            workspace.openChatPicker(assistantId)
                                                        }
                                                    } else Modifier
                                                )
                                                .padding(horizontal = 4.dp, vertical = 1.dp),
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            ) {
                                                Text(
                                                    text = "相遇",
                                                    fontSize = 14.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Color(0xFFFFF5DB),
                                                    maxLines = 1,
                                                    softWrap = false,
                                                )
                                                Surface(
                                                    shape = RoundedCornerShape(50),
                                                    color = if (currentSession?.seated == true) Color(0xFF2D7A67) else Color(0x33FFD58B),
                                                ) {
                                                    Text(
                                                        text = seatStatusText,
                                                        fontSize = 10.sp,
                                                        color = if (currentSession?.seated == true) Color(0xFFE8FFF6) else Color(0xFFFFE5A8),
                                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                            Text(
                                                text = "绑定 $assistantName · $boundConvTitle",
                                                fontSize = 10.sp,
                                                color = Color(0xB8FFF5DB),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                        if (!useTwoRow) {
                                            renderActionChips()
                                        }
                                        Surface(
                                            shape = CircleShape,
                                            color = Color(0x22FFF5DB),
                                            modifier = Modifier
                                                .size(30.dp)
                                                .clip(CircleShape)
                                                .clickable(role = Role.Button) {
                                                    landscapeControlsExpanded = false
                                                    menuExpanded = false
                                                    modeMenuExpanded = false
                                                }
                                                .testTag("encounter-landscape-collapse-btn"),
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Text("▴", fontSize = 14.sp, color = Color(0xFFFFF5DB))
                                            }
                                        }
                                    }
                                    if (useTwoRow) {
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .horizontalScroll(rememberScrollState()),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                                        ) {
                                            renderActionChips()
                                        }
                                    }
                                }
                            }
                        }
                    } else {
                        val handleDescription = formatLandscapeCompactEntryLabel(
                            companionMode = companionMode,
                            seated = currentSession?.seated == true,
                            pageReady = currentSession?.pageReady == true,
                        )
                        val handleShape = RoundedCornerShape(topEnd = 12.dp, bottomEnd = 12.dp)
                        Surface(
                            shape = handleShape,
                            color = Color(0xCC1A312D),
                            contentColor = Color(0xFFFFF5DB),
                            border = BorderStroke(
                                1.dp,
                                if (currentSession != null && !currentSession.seated && currentSession.pageReady) {
                                    Color(0xAA9EF0D2)
                                } else {
                                    Color(0x66FFD58B)
                                },
                            ),
                            shadowElevation = 4.dp,
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .width(ENCOUNTER_LANDSCAPE_HANDLE_WIDTH_DP.dp)
                                .height(ENCOUNTER_LANDSCAPE_HANDLE_HEIGHT_DP.dp)
                                .clip(handleShape)
                                .semantics { contentDescription = handleDescription }
                                .clickable(role = Role.Button) {
                                    landscapeControlsExpanded = true
                                }
                                .testTag("encounter-landscape-entry"),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxSize(),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (currentSession?.seated == true) Color(0xFF34D399)
                                            else Color(0xFFFFD58B)
                                        ),
                                )
                                Text(
                                    text = "›",
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFFFF5DB),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showExitConfirm) {
            AlertDialog(
                onDismissRequest = { showExitConfirm = false },
                title = { Text("要怎么切出《相遇》？") },
                text = {
                    Text(
                        if (currentSession?.seated == true) {
                            "$assistantName 正在和你在《相遇》同游。切为悬浮小窗或先收进后台都不会断线，你可以回聊天继续对话。"
                        } else {
                            "可以把《相遇》转为悬浮小窗边玩边聊，或者直接收进后台保留页面。"
                        },
                    )
                },
                confirmButton = {
                    if (onRequestFloat != null) {
                        TextButton(onClick = {
                            showExitConfirm = false
                            onRequestFloat()
                        }) { Text("转为悬浮小窗") }
                    } else {
                        TextButton(onClick = {
                            showExitConfirm = false
                            close()
                        }) { Text("先收进后台") }
                    }
                },
                dismissButton = {
                    Row {
                        if (onRequestFloat != null) {
                            TextButton(onClick = {
                                showExitConfirm = false
                                close()
                            }) { Text("后台保留") }
                        }
                        TextButton(onClick = {
                            showExitConfirm = false
                            requestPermanentExit()
                        }) { Text("结束并退出", color = MaterialTheme.colorScheme.error) }
                    }
                },
            )
        }
    }
}
