package me.rerere.rikkahub.ui.floating

import android.annotation.SuppressLint
import android.app.Application
import android.app.Dialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.net.toUri
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.OrbisFloatingChatTracker
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import java.util.function.Consumer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val TAG = "OrbisFloatingWindows"
private const val KEY_BUBBLE_RIGHT = "bubble_on_right"
private const val KEY_BUBBLE_Y = "bubble_y"
private const val BUBBLE_EDGE_MARGIN_DP = 8f

/**
 * Orbis 原生系统悬浮窗宿主：
 * - 收起态：贴边可拖动的纯粹圆形 AI 头像悬浮球（不戴头像框，生成中恢复经典花瓣动态旋转）；
 * - 展开态：基于透明 Overlay Dialog 的一体化悬浮回复窗，支持 Android 12+ 公开 API
 *   `Window.setBackgroundBlurRadius` 真实时毛玻璃、硬件级 `MotionEvent.rawX/rawY` 顺滑拖动/缩放、
 *   内置基础款和三种透光玻璃与 Orbis 市场独立下载的 `popup_skin` 皮肤。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OrbisFloatingChatWindows(
    private val context: Application,
    private val appScope: AppScope,
    private val tracker: OrbisFloatingChatTracker,
    private val settingsStore: SettingsStore,
    lazyChatService: Lazy<ChatService>,
) {
    private val chatService by lazyChatService
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val prefs by lazy { context.getSharedPreferences(FLOATING_CHAT_PREF_NAME, Context.MODE_PRIVATE) }
    private val skinStore by lazy { PopupSkinStore(context) }

    private var bubbleHost: OverlayWindowHandle? = null
    private var panelHost: PanelDialogHandle? = null
    private var currentPanelBounds = OrbisFloatingPanelBounds(x = 0, y = 0, width = 900, height = 700)
    private var dragStartBounds: OrbisFloatingPanelBounds? = null
    private var resizeStartBounds: OrbisFloatingPanelBounds? = null

    private val sizePresetState = MutableStateFlow(OrbisFloatingSizePreset.BALANCED)
    /** Only width/height is emitted to Compose so pure (x, y) dragging causes ZERO recompositions. */
    private val panelSizeState = MutableStateFlow(900 to 700)
    private val isResizingState = MutableStateFlow(false)
    private val hasManualHeightState = MutableStateFlow(false)
    private val crossWindowBlurEnabled = MutableStateFlow(queryCrossWindowBlurEnabled())
    private var blurListener: Consumer<Boolean>? = null

    private val uiState: StateFlow<OrbisFloatingChatUiState?> = tracker.window
        .map { it?.conversationId }
        .distinctUntilChanged()
        .flatMapLatest { id -> if (id == null) flowOf(null) else chatState(id) }
        .stateIn(appScope, SharingStarted.Eagerly, null)

    private val uriHandler = object : UriHandler {
        override fun openUri(uri: String) {
            val intent = Intent(Intent.ACTION_VIEW, uri.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(intent)
            } catch (e: ActivityNotFoundException) {
                Log.w(TAG, "openUri: no activity for $uri", e)
            }
        }
    }

    init {
        appScope.launch(Dispatchers.Main.immediate) {
            tracker.window
                .map { it?.expanded }
                .distinctUntilChanged()
                .collect(::render)
        }
    }

    private fun queryCrossWindowBlurEnabled(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { windowManager.isCrossWindowBlurEnabled }.getOrDefault(false)
        } else {
            false
        }

    private fun registerBlurListenerIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || blurListener != null) return
        val listener = Consumer<Boolean> { enabled -> crossWindowBlurEnabled.value = enabled }
        runCatching {
            windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
            blurListener = listener
            crossWindowBlurEnabled.value = windowManager.isCrossWindowBlurEnabled
        }
    }

    private fun unregisterBlurListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        blurListener?.let { listener ->
            runCatching { windowManager.removeCrossWindowBlurEnabledListener(listener) }
        }
        blurListener = null
    }

    private fun chatState(id: Uuid): Flow<OrbisFloatingChatUiState> {
        val error = combine(chatService.errors, chatService.getGenerationStartedAtFlow(id)) { errors, since ->
            since?.let { errors.lastOrNull { e -> e.conversationId == id && e.timestamp >= since } }
        }
        val conversationAndAssistant = combine(
            chatService.getDisplayedConversationFlow(id),
            settingsStore.settingsFlow.map { it.assistants to it.displaySetting.floatingChatBubbleAvatarUri }.distinctUntilChanged(),
        ) { conversation, (assistants, customBubbleAvatarUri) ->
            Triple(
                conversation,
                assistants.firstOrNull { it.id == conversation.assistantId },
                customBubbleAvatarUri,
            )
        }
        return combine(
            conversationAndAssistant,
            chatService.getGenerationJobStateFlow(id).map { it != null },
            chatService.getProcessingStatusFlow(id),
            chatService.getMessageQueueFlow(id),
            error,
        ) { (conversation, assistant, customBubbleAvatarUri), generating, processingStatus, queue, currentError ->
            buildOrbisFloatingChatUiState(
                conversation = conversation,
                assistant = assistant,
                generating = generating,
                processingStatus = processingStatus,
                queue = queue,
                error = currentError,
                customBubbleAvatarUri = customBubbleAvatarUri,
            )
        }.flowOn(Dispatchers.Default)
    }

    private fun render(expanded: Boolean?) {
        if (expanded == null || !Settings.canDrawOverlays(context)) {
            destroyWindows()
            return
        }
        if (expanded) {
            registerBlurListenerIfNeeded()
            bubbleHost?.setVisible(false)
            val panel = panelHost ?: createPanelDialog().also { panelHost = it }
            syncPanelBoundsFromPrefs()
            panel.setVisible(true)
        } else {
            panelHost?.setVisible(false)
            val bubble = bubbleHost ?: createBubbleWindow().also { bubbleHost = it }
            bubble.setVisible(true)
        }
    }

    private fun destroyWindows() {
        unregisterBlurListener()
        bubbleHost?.destroy()
        panelHost?.destroy()
        bubbleHost = null
        panelHost = null
        isResizingState.value = false
        hasManualHeightState.value = false
    }

    private fun loadPanelBounds(): Pair<OrbisFloatingSizePreset, OrbisFloatingPanelBounds> {
        val screenW = safeScreenWidth()
        val screenH = safeScreenHeight()
        val density = context.resources.displayMetrics.density
        val preset = OrbisFloatingSizePreset.fromKey(prefs.getString(KEY_PANEL_SIZE_PRESET, null))
        val fallback = OrbisFloatingPanelGeometry.defaultBounds(preset, screenW, screenH, density)
        if (!prefs.getBoolean(KEY_PANEL_HAS_CUSTOM_BOUNDS, false)) {
            return preset to fallback
        }
        val saved = OrbisFloatingPanelBounds(
            x = prefs.getInt(KEY_PANEL_X, fallback.x),
            y = prefs.getInt(KEY_PANEL_Y, fallback.y),
            width = prefs.getInt(KEY_PANEL_W, fallback.width),
            height = prefs.getInt(KEY_PANEL_H, fallback.height),
        )
        return preset to OrbisFloatingPanelGeometry.clamp(saved, screenW, screenH, density)
    }

    private fun syncPanelBoundsFromPrefs() {
        val (preset, bounds) = loadPanelBounds()
        sizePresetState.value = preset
        applyPanelBounds(bounds, persist = false, positionOnly = false)
    }

    private fun applyPanelBounds(
        bounds: OrbisFloatingPanelBounds,
        persist: Boolean,
        positionOnly: Boolean = false,
    ) {
        currentPanelBounds = bounds
        if (!positionOnly) {
            val nextSize = bounds.width to bounds.height
            if (panelSizeState.value != nextSize) {
                panelSizeState.value = nextSize
            }
        }
        panelHost?.updateBounds(bounds.x, bounds.y, bounds.width)
        if (persist) {
            prefs.edit()
                .putInt(KEY_PANEL_X, bounds.x)
                .putInt(KEY_PANEL_Y, bounds.y)
                .putInt(KEY_PANEL_W, bounds.width)
                .putInt(KEY_PANEL_H, bounds.height)
                .putString(KEY_PANEL_SIZE_PRESET, sizePresetState.value.key)
                .putBoolean(KEY_PANEL_HAS_CUSTOM_BOUNDS, true)
                .apply()
        }
    }

    private fun handleSelectSizePreset(preset: OrbisFloatingSizePreset) {
        val screenW = safeScreenWidth()
        val screenH = safeScreenHeight()
        val density = context.resources.displayMetrics.density
        sizePresetState.value = preset
        hasManualHeightState.value = true
        val next = OrbisFloatingPanelGeometry.applySizePreset(
            preset = preset,
            current = currentPanelBounds,
            screenW = screenW,
            screenH = screenH,
            density = density,
        )
        applyPanelBounds(next, persist = true, positionOnly = false)
    }

    private fun handleResetBounds() {
        resetOrbisFloatingPanelBoundsPrefs(prefs)
        val screenW = safeScreenWidth()
        val screenH = safeScreenHeight()
        val density = context.resources.displayMetrics.density
        sizePresetState.value = OrbisFloatingSizePreset.BALANCED
        hasManualHeightState.value = false
        val defaults = OrbisFloatingPanelGeometry.defaultBounds(
            preset = OrbisFloatingSizePreset.BALANCED,
            screenW = screenW,
            screenH = screenH,
            density = density,
        )
        applyPanelBounds(defaults, persist = false, positionOnly = false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleWindow(): OverlayWindowHandle {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val screenW = safeScreenWidth()
        val screenH = safeScreenHeight()
        val marginPx = dp(BUBBLE_EDGE_MARGIN_DP).roundToInt()
        val bubblePx = dp(66f).roundToInt()
        val defaultOnRight = prefs.getBoolean(KEY_BUBBLE_RIGHT, true)
        val savedY = prefs.getInt(KEY_BUBBLE_Y, (screenH * 0.28f).roundToInt())
            .coerceIn(marginPx, (screenH - bubblePx - marginPx).coerceAtLeast(marginPx))

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (defaultOnRight) (screenW - bubblePx - marginPx).coerceAtLeast(marginPx) else marginPx
            y = savedY
        }

        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        val root = object : FrameLayout(context) {
            private var downRawX = 0f
            private var downRawY = 0f
            private var startX = 0
            private var startY = 0
            private var dragging = false

            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = true

            override fun onTouchEvent(event: MotionEvent): Boolean {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downRawX = event.rawX
                        downRawY = event.rawY
                        startX = params.x
                        startY = params.y
                        dragging = false
                        return true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downRawX
                        val dy = event.rawY - downRawY
                        if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                            dragging = true
                        }
                        if (dragging) {
                            val currentW = safeScreenWidth()
                            val currentH = safeScreenHeight()
                            val viewW = width.takeIf { it > 0 } ?: bubblePx
                            val viewH = height.takeIf { it > 0 } ?: bubblePx
                            params.x = (startX + dx.roundToInt()).coerceIn(marginPx, (currentW - viewW - marginPx).coerceAtLeast(marginPx))
                            params.y = (startY + dy.roundToInt()).coerceIn(marginPx, (currentH - viewH - marginPx).coerceAtLeast(marginPx))
                            runCatching { windowManager.updateViewLayout(this, params) }
                        }
                        return true
                    }

                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (!dragging && event.actionMasked == MotionEvent.ACTION_UP) {
                            tracker.expand()
                        } else if (dragging) {
                            val currentW = safeScreenWidth()
                            val viewW = width.takeIf { it > 0 } ?: bubblePx
                            val snapRight = params.x + viewW / 2 >= currentW / 2
                            params.x = if (snapRight) {
                                (currentW - viewW - marginPx).coerceAtLeast(marginPx)
                            } else {
                                marginPx
                            }
                            runCatching { windowManager.updateViewLayout(this, params) }
                            prefs.edit()
                                .putBoolean(KEY_BUBBLE_RIGHT, snapRight)
                                .putInt(KEY_BUBBLE_Y, params.y)
                                .apply()
                        }
                        dragging = false
                        return true
                    }
                }
                return super.onTouchEvent(event)
            }
        }

        return attachOverlayWindow(root, params) {
            WindowContent { state, _, _ ->
                // Collapsed bubble is ALWAYS a pure circle + classic dynamic spin; never wears avatar frames.
                OrbisFloatingBubble(state = state)
            }
        }
    }

    /**
     * Expanded popup hosted in a transparent overlay `Dialog` so Android 12+ public
     * `Window.setBackgroundBlurRadius(px)` applies real-time SurfaceFlinger backdrop blur clipped to rounded corners.
     */
    private fun createPanelDialog(): PanelDialogHandle {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val (initialPreset, initialBounds) = loadPanelBounds()
        sizePresetState.value = initialPreset
        currentPanelBounds = initialBounds
        panelSizeState.value = initialBounds.width to initialBounds.height

        val themedContext = ContextThemeWrapper(context, android.R.style.Theme_Translucent_NoTitleBar)
        val dialog = Dialog(themedContext).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCancelable(false)
            setCanceledOnTouchOutside(false)
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    tracker.collapse()
                    true
                } else {
                    false
                }
            }
        }

        val lifecycleOwner = OverlayComposeLifecycleOwner()
        val touchRoot = PanelRawTouchFrameLayout(themedContext)
        val composeView = ComposeView(themedContext).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                WindowContent { state, style, installedSkins ->
                    val conversationId = state.conversationId
                    val (panelWidthPx, panelHeightPx) = panelSizeState.collectAsStateWithLifecycle().value
                    val sizePreset by sizePresetState.collectAsStateWithLifecycle()
                    val isResizing by isResizingState.collectAsStateWithLifecycle()
                    val hasManualHeight by hasManualHeightState.collectAsStateWithLifecycle()
                    val settings = LocalSettings.current
                    val density = LocalDensity.current
                    val panelWidthDp = with(density) { panelWidthPx.toDp() }
                    val panelHeightDp = with(density) { panelHeightPx.toDp() }

                    // Sync Android 12+ real-time rounded backdrop blur onto the overlay Dialog Window.
                    LaunchedEffect(
                        style.blurRadiusDp,
                        style.cornerRadiusDp,
                        style.containerBg,
                        density.density,
                    ) {
                        val win = dialog.window ?: return@LaunchedEffect
                        val cornerPx = style.cornerRadiusDp * density.density
                        val blurPx = if (style.blurRadiusDp > 0) {
                            (style.blurRadiusDp * density.density).roundToInt().coerceIn(1, 150)
                        } else {
                            0
                        }
                        // Use a near-invisible tinted GradientDrawable ONLY to supply rounded-rect outline to
                        // PhoneWindow's BackgroundBlurDrawable without double-stacking opacity with Compose.
                        val bgRgb = style.containerBg.toArgb() and 0x00FFFFFF
                        val outlineTint = if (blurPx > 0) (0x02 shl 24) or bgRgb else AndroidColor.TRANSPARENT
                        win.setBackgroundDrawable(
                            GradientDrawable().apply {
                                shape = GradientDrawable.RECTANGLE
                                cornerRadius = cornerPx
                                setColor(outlineTint)
                            }
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            runCatching { win.setBackgroundBlurRadius(blurPx) }
                        }
                    }

                    OrbisFloatingPanel(
                        state = state,
                        style = style,
                        installedSkins = installedSkins,
                        panelWidth = panelWidthDp,
                        panelHeight = panelHeightDp,
                        isResizing = isResizing,
                        hasManualHeight = hasManualHeight,
                        sizePreset = sizePreset,
                        userOpacityOverride = settings.displaySetting.floatingChatOpacity,
                        userTextColorOverride = settings.displaySetting.floatingChatTextColor,
                        rawPointerProvider = touchRoot::latestRawPointer,
                        onDragStart = { dragStartBounds = currentPanelBounds },
                        onDragDelta = { dx, dy ->
                            val start = dragStartBounds ?: currentPanelBounds
                            val visibleH = dialog.window?.decorView?.height?.takeIf { it > 0 }
                            val next = OrbisFloatingPanelGeometry.applyDragDelta(
                                start = start,
                                dxPx = dx,
                                dyPx = dy,
                                screenW = safeScreenWidth(),
                                screenH = safeScreenHeight(),
                                density = context.resources.displayMetrics.density,
                                visibleHeightOverride = visibleH,
                            )
                            applyPanelBounds(next, persist = false, positionOnly = true)
                        },
                        onDragEnd = {
                            dragStartBounds = null
                            applyPanelBounds(currentPanelBounds, persist = true, positionOnly = true)
                        },
                        onResizeStart = {
                            resizeStartBounds = currentPanelBounds
                            isResizingState.value = true
                        },
                        onResizeDelta = { dx, dy ->
                            val start = resizeStartBounds ?: currentPanelBounds
                            val next = OrbisFloatingPanelGeometry.applyResizeDelta(
                                start = start,
                                dxPx = dx,
                                dyPx = dy,
                                screenW = safeScreenWidth(),
                                screenH = safeScreenHeight(),
                                density = context.resources.displayMetrics.density,
                            )
                            applyPanelBounds(next, persist = false, positionOnly = false)
                        },
                        onResizeEnd = {
                            resizeStartBounds = null
                            isResizingState.value = false
                            hasManualHeightState.value = true
                            applyPanelBounds(currentPanelBounds, persist = true, positionOnly = false)
                        },
                        onCycleSizePreset = { handleSelectSizePreset(sizePresetState.value.next()) },
                        onSelectSizePreset = ::handleSelectSizePreset,
                        onResetBounds = ::handleResetBounds,
                        onSelectStylePreset = { preset ->
                            appScope.launch {
                                settingsStore.update { cur ->
                                    // Switching style resets opacity & text-color overrides so pack defaults show cleanly.
                                    cur.copy(
                                        displaySetting = cur.displaySetting.copy(
                                            floatingChatStyle = preset.key,
                                            floatingChatSkinId = null,
                                            floatingChatOpacity = null,
                                            floatingChatTextColor = null,
                                        )
                                    )
                                }
                            }
                        },
                        onSelectSkin = { skinId ->
                            appScope.launch {
                                settingsStore.update { cur ->
                                    cur.copy(
                                        displaySetting = cur.displaySetting.copy(
                                            floatingChatSkinId = skinId,
                                            floatingChatOpacity = null,
                                            floatingChatTextColor = null,
                                        )
                                    )
                                }
                            }
                        },
                        onChangeOpacity = { opacity ->
                            appScope.launch {
                                settingsStore.update { cur ->
                                    cur.copy(
                                        displaySetting = cur.displaySetting.copy(
                                            floatingChatOpacity = opacity?.coerceIn(
                                                FLOATING_CARD_MIN_OPACITY,
                                                FLOATING_CARD_MAX_OPACITY,
                                            ),
                                        )
                                    )
                                }
                            }
                        },
                        onChangeTextColor = { colorSpec ->
                            appScope.launch {
                                settingsStore.update { cur ->
                                    cur.copy(
                                        displaySetting = cur.displaySetting.copy(
                                            floatingChatTextColor = colorSpec
                                                ?.trim()
                                                ?.takeUnless { it.isEmpty() || it.equals("auto", ignoreCase = true) },
                                        )
                                    )
                                }
                            }
                        },
                        onCollapse = tracker::collapse,
                        onDismiss = tracker::dismiss,
                        onOpenConversation = { openConversation(conversationId) },
                        onToolApproval = { toolCallId, approved ->
                            chatService.handleToolApproval(conversationId, toolCallId, approved)
                        },
                        onStop = { appScope.launch { chatService.stopGeneration(conversationId) } },
                        onSend = { text ->
                            chatService.sendMessage(conversationId, listOf(UIMessagePart.Text(text)))
                        },
                        onResumeQueue = { chatService.resumeMessageQueue(conversationId) },
                    )
                }
            }
        }
        touchRoot.addView(
            composeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        dialog.setContentView(touchRoot)

        val window = dialog.window
        if (window != null) {
            window.setType(overlayType)
            window.clearFlags(
                WindowManager.LayoutParams.FLAG_DIM_BEHIND or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            )
            window.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            )
            window.setBackgroundDrawable(GradientDrawable().apply { setColor(AndroidColor.TRANSPARENT) })
            window.decorView.setPadding(0, 0, 0, 0)
            window.decorView.setViewTreeLifecycleOwner(lifecycleOwner)
            window.decorView.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
            window.decorView.setViewTreeViewModelStoreOwner(lifecycleOwner)
            window.attributes = window.attributes.apply {
                gravity = Gravity.TOP or Gravity.START
                x = initialBounds.x
                y = initialBounds.y
                width = initialBounds.width
                height = WindowManager.LayoutParams.WRAP_CONTENT
                format = PixelFormat.TRANSLUCENT
                dimAmount = 0f
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            }
        }
        touchRoot.setViewTreeLifecycleOwner(lifecycleOwner)
        touchRoot.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
        touchRoot.setViewTreeViewModelStoreOwner(lifecycleOwner)

        lifecycleOwner.onCreate()
        return PanelDialogHandle(dialog, lifecycleOwner)
    }

    private fun attachOverlayWindow(
        root: FrameLayout,
        params: WindowManager.LayoutParams,
        content: @Composable () -> Unit,
    ): OverlayWindowHandle {
        val lifecycleOwner = OverlayComposeLifecycleOwner()
        root.setViewTreeLifecycleOwner(lifecycleOwner)
        root.setViewTreeSavedStateRegistryOwner(lifecycleOwner)
        root.setViewTreeViewModelStoreOwner(lifecycleOwner)

        val composeView = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent(content)
        }
        root.addView(
            composeView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        lifecycleOwner.onCreate()
        var attached = false
        try {
            windowManager.addView(root, params)
            attached = true
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to attach floating window", e)
            lifecycleOwner.onDestroy()
        }
        return OverlayWindowHandle(
            windowManager = windowManager,
            root = root,
            lifecycleOwner = lifecycleOwner,
            attached = attached,
        )
    }

    @Composable
    private fun WindowContent(
        content: @Composable (OrbisFloatingChatUiState, ResolvedFloatingCardStyle, List<LoadedPopupSkin>) -> Unit,
    ) {
        val state by uiState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
        val blurEnabled by crossWindowBlurEnabled.collectAsStateWithLifecycle()
        val skinRevision by skinStore.changes.collectAsState()
        val loadedSkinsState by produceState<List<LoadedPopupSkin>?>(initialValue = null, skinRevision) {
            value = withContext(Dispatchers.IO) { runCatching { skinStore.list() }.getOrDefault(emptyList()) }
        }
        val installedSkins = loadedSkinsState.orEmpty()
        val activeSkin = remember(settings.displaySetting.floatingChatSkinId, installedSkins) {
            val wantedId = settings.displaySetting.floatingChatSkinId
            if (wantedId.isNullOrBlank()) null else installedSkins.firstOrNull { it.id == wantedId }
        }
        // Self-heal stale active skin ID once the skin store has finished loading (e.g., last owner deleted the skin).
        LaunchedEffect(settings.displaySetting.floatingChatSkinId, loadedSkinsState) {
            val wantedId = settings.displaySetting.floatingChatSkinId
            val loaded = loadedSkinsState ?: return@LaunchedEffect
            if (!wantedId.isNullOrBlank() && loaded.none { it.id == wantedId }) {
                settingsStore.update { cur ->
                    if (cur.displaySetting.floatingChatSkinId == wantedId) {
                        cur.copy(displaySetting = cur.displaySetting.copy(floatingChatSkinId = null))
                    } else cur
                }
            }
        }

        val view = LocalView.current
        val generating = state?.generating == true
        DisposableEffect(view, generating) {
            view.keepScreenOn = generating
            onDispose { view.keepScreenOn = false }
        }

        CompositionLocalProvider(
            LocalSettings provides settings,
            LocalUriHandler provides uriHandler,
        ) {
            RikkahubTheme(settingsOverride = settings) {
                val resolvedStyle = resolveOrbisFloatingCardStyle(
                    presetKey = settings.displaySetting.floatingChatStyle,
                    userOpacityOverride = settings.displaySetting.floatingChatOpacity,
                    userTextColorOverride = settings.displaySetting.floatingChatTextColor,
                    hardwareBlurAvailable = blurEnabled,
                    activeSkin = activeSkin,
                )
                state?.let { content(it, resolvedStyle, installedSkins) }
            }
        }
    }

    private fun safeScreenWidth(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return context.resources.displayMetrics.widthPixels
        val metrics = windowManager.currentWindowMetrics
        val insets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
            .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        return (metrics.bounds.width() - insets.left - insets.right).coerceAtLeast(1)
    }

    private fun safeScreenHeight(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return context.resources.displayMetrics.heightPixels
        val metrics = windowManager.currentWindowMetrics
        val insets = WindowInsetsCompat.toWindowInsetsCompat(metrics.windowInsets)
            .getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        return (metrics.bounds.height() - insets.top - insets.bottom).coerceAtLeast(1)
    }

    private fun openConversation(conversationId: Uuid) {
        tracker.collapse()
        val intent = Intent(context, RouteActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("conversationId", conversationId.toString())
        }
        runCatching { context.startActivity(intent) }
            .onFailure { Log.w(TAG, "openConversation failed for $conversationId", it) }
    }

    private fun dp(value: Float): Float = value * context.resources.displayMetrics.density
}

/**
 * Captures hardware-stamped screen coordinates (`MotionEvent.rawX` / `rawY`) before Compose dispatches pointer events,
 * so dragging/resizing an overlay window NEVER oscillates against async `WindowManager.updateViewLayout` IPC.
 */
private class PanelRawTouchFrameLayout(context: Context) : FrameLayout(context) {
    private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
    private var rawX: Float = 0f
    private var rawY: Float = 0f

    fun latestRawPointer(): Pair<Float, Float> = rawX to rawY

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = ev.getPointerId(0)
                rawX = ev.rawX
                rawY = ev.rawY
            }

            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val idx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                    ev.findPointerIndex(activePointerId)
                } else {
                    0
                }
                if (idx >= 0) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        rawX = ev.getRawX(idx)
                        rawY = ev.getRawY(idx)
                    } else {
                        rawX = ev.rawX
                        rawY = ev.rawY
                    }
                }
                if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }
}

private class PanelDialogHandle(
    private val dialog: Dialog,
    private val lifecycleOwner: OverlayComposeLifecycleOwner,
) {
    private var shownOnce = false

    fun setVisible(visible: Boolean) {
        if (visible) {
            if (!shownOnce) {
                runCatching {
                    dialog.show()
                    shownOnce = true
                }.onFailure { Log.w(TAG, "Failed to show floating panel dialog", it) }
            } else {
                dialog.window?.decorView?.visibility = View.VISIBLE
            }
            if (shownOnce) lifecycleOwner.onResume()
        } else {
            if (shownOnce) {
                dialog.window?.decorView?.visibility = View.GONE
            }
            lifecycleOwner.onPause()
        }
    }

    fun updateBounds(x: Int, y: Int, width: Int) {
        val win = dialog.window ?: return
        val attrs = win.attributes ?: return
        if (attrs.x == x && attrs.y == y && attrs.width == width) return
        attrs.x = x
        attrs.y = y
        attrs.width = width
        runCatching { win.attributes = attrs }
    }

    fun destroy() {
        runCatching {
            if (dialog.isShowing) dialog.dismiss()
        }
        lifecycleOwner.onDestroy()
    }
}

private class OverlayWindowHandle(
    private val windowManager: WindowManager,
    private val root: View,
    private val lifecycleOwner: OverlayComposeLifecycleOwner,
    private var attached: Boolean,
) {
    fun setVisible(visible: Boolean) {
        if (!attached) return
        root.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) lifecycleOwner.onResume() else lifecycleOwner.onPause()
    }

    fun destroy() {
        if (attached) {
            attached = false
            runCatching { windowManager.removeViewImmediate(root) }
        }
        lifecycleOwner.onDestroy()
    }
}

private class OverlayComposeLifecycleOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    fun onCreate() {
        savedStateRegistryController.performRestore(Bundle())
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    fun onResume() {
        if (lifecycleRegistry.currentState != Lifecycle.State.RESUMED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }
    }

    fun onPause() {
        if (lifecycleRegistry.currentState == Lifecycle.State.RESUMED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
    }

    fun onDestroy() {
        if (lifecycleRegistry.currentState == Lifecycle.State.RESUMED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        }
        if (lifecycleRegistry.currentState != Lifecycle.State.DESTROYED) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        store.clear()
    }
}
