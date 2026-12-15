package me.rerere.rikkahub.ui.floating

import android.annotation.SuppressLint
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.Dp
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
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.RouteActivity
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.service.ChatService
import me.rerere.rikkahub.service.OrbisFloatingChatTracker
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.theme.RikkahubTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private const val TAG = "OrbisFloatingWindows"
private const val PREF_NAME = "orbis_floating_chat_window"
private const val KEY_BUBBLE_RIGHT = "bubble_on_right"
private const val KEY_BUBBLE_Y = "bubble_y"
private const val PANEL_TOP_OFFSET_DP = 10f
private const val BUBBLE_EDGE_MARGIN_DP = 8f

/**
 * Orbis 原生系统悬浮窗宿主：
 * - 收起态：贴边可拖动的当前 AI 头像悬浮球（自动贴靠左右边缘并记住位置）；
 * - 展开态：固定顶部的快速查看 / 工具审批 / 快速回复面板，支持弹起输入法与返回键收起。
 *
 * 使用纯 Android WindowManager + ComposeView 实现，不与现有悬浮窗库冲突，
 * 无悬浮窗权限时静默跳过，不会在后台拉起异常界面。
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
    private val prefs by lazy { context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE) }

    private var bubbleHost: OverlayWindowHandle? = null
    private var panelHost: OverlayWindowHandle? = null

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
            bubbleHost?.setVisible(false)
            val panel = panelHost ?: createPanelWindow().also { panelHost = it }
            panel.setVisible(true)
        } else {
            panelHost?.setVisible(false)
            val bubble = bubbleHost ?: createBubbleWindow().also { bubbleHost = it }
            bubble.setVisible(true)
        }
    }

    private fun destroyWindows() {
        bubbleHost?.destroy()
        panelHost?.destroy()
        bubbleHost = null
        panelHost = null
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
            WindowContent { state -> OrbisFloatingBubble(state = state) }
        }
    }

    private fun createPanelWindow(): OverlayWindowHandle {
        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(PANEL_TOP_OFFSET_DP).roundToInt()
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    tracker.collapse()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }

        return attachOverlayWindow(root, params) {
            WindowContent { state ->
                val conversationId = state.conversationId
                OrbisFloatingPanel(
                    state = state,
                    maxHeight = rememberPanelMaxHeight(),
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
    private fun WindowContent(content: @Composable (OrbisFloatingChatUiState) -> Unit) {
        val state by uiState.collectAsStateWithLifecycle(minActiveState = Lifecycle.State.RESUMED)
        val settings by settingsStore.settingsFlow.collectAsStateWithLifecycle()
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
                state?.let { content(it) }
            }
        }
    }

    @Composable
    private fun rememberPanelMaxHeight(): Dp {
        val configuration = LocalConfiguration.current
        val density = LocalDensity.current
        return remember(configuration, density) {
            with(density) { (safeScreenHeight() - dp(PANEL_TOP_OFFSET_DP * 2f)).coerceAtLeast(dp(240f)).toDp() }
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

private class OverlayComposeLifecycleOwner :
    LifecycleOwner,
    SavedStateRegistryOwner,
    ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val viewModelStore: ViewModelStore = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    fun onCreate() {
        savedStateController.performAttach()
        savedStateController.performRestore(Bundle())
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
        if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.CREATED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        }
        viewModelStore.clear()
    }
}
