package me.rerere.rikkahub.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkahub.R
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.orbis.body.OrbisBody
import me.rerere.rikkahub.data.orbis.character.CharacterAsset
import me.rerere.rikkahub.data.orbis.character.CharacterAssetKind
import me.rerere.rikkahub.data.orbis.character.CharacterColors
import me.rerere.rikkahub.data.orbis.character.CharacterFloatingPetRuntime
import me.rerere.rikkahub.data.orbis.character.CharacterFloatingPetStore
import me.rerere.rikkahub.data.orbis.character.CharacterRules
import me.rerere.rikkahub.data.orbis.character.DragPose
import me.rerere.rikkahub.data.orbis.character.FLOATING_PET_MAX_EDGE
import me.rerere.rikkahub.data.orbis.character.FloatingPetConfig
import me.rerere.rikkahub.data.orbis.character.FloatingPetDrag
import me.rerere.rikkahub.data.orbis.character.FloatingPetPolicy
import me.rerere.rikkahub.data.orbis.character.WidgetTouchThrottle
import me.rerere.rikkahub.data.orbis.character.WidgetTouchZone
import me.rerere.rikkahub.data.orbis.character.cycleFromPetTap
import me.rerere.rikkahub.data.orbis.character.decodeCharacterBounded
import me.rerere.rikkahub.data.orbis.character.dragAssets
import me.rerere.rikkahub.data.orbis.character.ensureBuiltinCharacter
import me.rerere.rikkahub.data.orbis.character.openCharacterStore
import me.rerere.rikkahub.data.orbis.character.openCharacterWardrobe
import me.rerere.rikkahub.data.orbis.character.resolveCharacterOwner
import me.rerere.rikkahub.data.orbis.character.widgetLayers
import me.rerere.rikkahub.ui.activity.OrbisCharacterActivity
import me.rerere.rikkahub.ui.widget.OrbisCharacterWidget
import me.rerere.rikkahub.ui.widget.characterColoredSprite
import me.rerere.rikkahub.ui.widget.characterFaceComposite
import org.koin.core.context.GlobalContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Widget-integrated draggable floating desktop pet service (#36).
 *
 * - Launched explicitly by the human from Character Widget or Widget Settings ("从小部件放出到桌面").
 * - Reuses the exact same character assets, colors, greeting/today-care note, and touch-to-body hook.
 * - Requires explicit `Settings.canDrawOverlays` permission; fails closed without crashing if revoked.
 * - Docks cleanly back into the Character Widget at any time via pet menu, widget corner button,
 *   settings card, or foreground notification action.
 */
class CharacterFloatingPetService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var bubbleView: TextView? = null
    private var spriteView: ImageView? = null
    private var menuBar: LinearLayout? = null
    private var currentBitmap: Bitmap? = null
    private var dragSources = emptyMap<DragPose, CharacterAsset>()
    private var dragColors: CharacterColors? = null
    private var dragImages = emptyMap<DragPose, Bitmap>()
    private var stage: PetStageHost? = null
    private var restChip: TextView? = null
    private var outfitChip: TextView? = null
    private var wardrobeOutfitCount: Int = 0
    private var dragMotion: FloatingPetDrag? = null
    private var displayedPose: DragPose? = null
    private val advanceDrag = Runnable { displayDragFrame() }
    private var activeOwner: String? = null
    private var activeName: String = "伙伴"
    private var sessionGeneration: Long = 0L
    private var currentConfig: FloatingPetConfig = FloatingPetConfig()
    private var bubbleHideJob: Job? = null
    private var refreshJob: Job? = null
    private var tapCounter: Int = 0

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WindowManager::class.java)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "桌面悬浮桌宠", NotificationManager.IMPORTANCE_LOW).apply {
                description = "小部件放出的桌面悬浮陪伴，可随时一键放回小部件"
                setShowBadge(false)
            }
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DOCK_BACK -> {
                performDockBack()
                return START_NOT_STICKY
            }
            ACTION_REFRESH -> {
                if (activeOwner == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!Settings.canDrawOverlays(this)) {
                    performDockBack()
                    return START_NOT_STICKY
                }
                val latest = CharacterFloatingPetRuntime.reload(this)
                if (!latest.active || latest.owner != activeOwner) {
                    performDockBack()
                    return START_NOT_STICKY
                }
                currentConfig = latest
                applyOverlayScaleAndAlpha()
                scheduleSpriteReload(showBubble = false)
                return START_NOT_STICKY
            }
            ACTION_POP_OUT -> {
                val requestedOwner = intent.getStringExtra(EXTRA_OWNER)?.takeIf(CharacterRules::owner)
                val requestedName = intent.getStringExtra(EXTRA_NAME).orEmpty().ifBlank { "伙伴" }
                if (!Settings.canDrawOverlays(this)) {
                    performDockBack()
                    return START_NOT_STICKY
                }
                if (requestedOwner == null) {
                    if (activeOwner == null) stopSelf()
                    return START_NOT_STICKY
                }
                val ownerChanged = activeOwner != null && activeOwner != requestedOwner
                sessionGeneration += 1L
                stopDragMotion()
                if (ownerChanged) {
                    resetVisualStateForOwnerSwitch(requestedName)
                }
                activeOwner = requestedOwner
                activeName = requestedName
                currentConfig = CharacterFloatingPetStore.forContext(this).read()
                startForegroundWithDockAction(requestedName)
                if (!ensureOverlayAttached(requestedOwner)) {
                    return START_NOT_STICKY
                }
                val saved = CharacterFloatingPetStore.forContext(this).popOut(requestedOwner, requestedName)
                currentConfig = saved
                CharacterFloatingPetRuntime.markOverlayAttached(requestedOwner)
                CharacterFloatingPetRuntime.publish(saved)
                scheduleSpriteReload(showBubble = true)
                OrbisCharacterWidget.refresh(this)
                return START_NOT_STICKY
            }
            else -> {
                if (activeOwner == null) stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        stage?.let {
            applyOverlayScaleAndAlpha()
            return
        }
        val params = layoutParams ?: return
        val root = rootView ?: return
        val wm = windowManager ?: return
        val (sw, sh) = screenSizePx()
        val sizePx = FloatingPetPolicy.computePixelSize(resources.displayMetrics.density, currentConfig.scale)
        val marginPx = (FloatingPetPolicy.EDGE_MARGIN_DP * resources.displayMetrics.density).roundToInt()
        val (nx, ny) = FloatingPetPolicy.denormalizePosition(
            currentConfig.normalizedX,
            currentConfig.normalizedY,
            sw,
            sh,
            sizePx,
            sizePx,
            topInset = statusBarInsetPx(),
            bottomInset = navBarInsetPx(),
            marginPx = marginPx,
        )
        params.x = nx
        params.y = ny
        runCatching { wm.updateViewLayout(root, params) }
    }

    override fun onDestroy() {
        sessionGeneration += 1L
        refreshJob?.cancel()
        bubbleHideJob?.cancel()
        removeOverlay()
        CharacterFloatingPetRuntime.markOverlayDetached()
        val docked = runCatching { CharacterFloatingPetStore.forContext(this).dockBack() }.getOrNull()
        if (docked != null) CharacterFloatingPetRuntime.publish(docked)
        currentBitmap?.recycle()
        currentBitmap = null
        scope.cancel()
        OrbisCharacterWidget.refresh(this)
        super.onDestroy()
    }

    private fun resetVisualStateForOwnerSwitch(nextName: String) {
        clearDragImages()
        refreshJob?.cancel()
        refreshJob = null
        bubbleHideJob?.cancel()
        bubbleHideJob = null
        bubbleView?.apply {
            text = ""
            visibility = View.GONE
        }
        menuBar?.visibility = View.GONE
        outfitChip?.visibility = View.GONE
        wardrobeOutfitCount = 0
        spriteView?.apply {
            setImageResource(R.mipmap.ic_launcher)
            contentDescription = "$nextName 桌面悬浮桌宠"
        }
        currentBitmap?.recycle()
        currentBitmap = null
    }

    private fun startForegroundWithDockAction(name: String) {
        val dockIntent = Intent(this, CharacterFloatingPetService::class.java).setAction(ACTION_DOCK_BACK)
        val dockPending = PendingIntent.getService(
            this,
            3601,
            dockIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openIntent = Intent(this, OrbisCharacterActivity::class.java)
            .putExtra("character_owner", activeOwner)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPending = PendingIntent.getActivity(
            this,
            3602,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_orbis)
            .setContentTitle("$name · 桌面悬浮桌宠")
            .setContentText("已从小部件放出；长按桌宠或点此可随时放回小部件。")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setSilent(true)
            .addAction(0, "放回小部件", dockPending)
            .build()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
    }

    private fun ensureOverlayAttached(owner: String): Boolean {
        if (rootView != null) {
            spriteView?.contentDescription = "$activeName 桌面悬浮桌宠"
            applyOverlayScaleAndAlpha()
            CharacterFloatingPetRuntime.markOverlayAttached(owner)
            return true
        }
        val wm = windowManager ?: return false
        val density = resources.displayMetrics.density
        val sizePx = FloatingPetPolicy.computePixelSize(density, currentConfig.scale)
        val marginPx = (FloatingPetPolicy.EDGE_MARGIN_DP * density).roundToInt()
        val (sw, sh) = screenSizePx()
        val (initX, initY) = FloatingPetPolicy.denormalizePosition(
            currentConfig.normalizedX,
            currentConfig.normalizedY,
            sw,
            sh,
            sizePx,
            sizePx,
            topInset = statusBarInsetPx(),
            bottomInset = navBarInsetPx(),
            marginPx = marginPx,
        )

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            alpha = currentConfig.alpha
        }

        val bubble = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTextColor(Color.parseColor("#1E293B"))
            maxLines = 3
            maxWidth = (180f * density).roundToInt()
            val padH = (10f * density).roundToInt()
            val padV = (6f * density).roundToInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.argb(238, 255, 255, 255))
                cornerRadius = 14f * density
                setStroke((1f * density).roundToInt().coerceAtLeast(1), Color.argb(45, 30, 41, 59))
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = (4f * density).roundToInt()
            }
        }
        bubbleView = bubble
        container.addView(bubble)

        val sprite = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "$activeName 桌面悬浮桌宠"
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        }
        spriteView = sprite
        container.addView(sprite)

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val padH = (6f * density).roundToInt()
            val padV = (4f * density).roundToInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.argb(232, 24, 30, 44))
                cornerRadius = 16f * density
            }
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = (4f * density).roundToInt()
            }
            addView(buildActionChip("表情", density) {
                cycleAssetFromPet(CharacterAssetKind.EXPRESSION)
                visibility = View.GONE
            })
            addView(buildActionChip("动作", density) {
                cycleAssetFromPet(CharacterAssetKind.POSE)
                visibility = View.GONE
            })
            restChip = buildActionChip("趴下", density) {
                visibility = View.GONE
                stage?.toggleRest()
            }.also {
                it.visibility = View.GONE
                addView(it)
            }
            outfitChip = buildActionChip("换装", density) {
                visibility = View.GONE
                cycleOutfitFromPet()
            }.also {
                it.visibility = View.GONE
                addView(it)
            }
            addView(buildActionChip("聊天", density) {
                visibility = View.GONE
                openBoundAssistantChat()
            })
            addView(buildActionChip("放回", density, accent = true) {
                performDockBack()
            })
        }
        menuBar = bar
        container.addView(bar)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START; if (android.os.Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            x = initX
            y = initY
        }

        attachDragAndTapTouchListener(sprite, params, container)

        try {
            wm.addView(container, params)
            rootView = container
            layoutParams = params
            CharacterFloatingPetRuntime.markOverlayAttached(owner)
            return true
        } catch (_: Exception) {
            performDockBack()
            return false
        }
    }

    private fun buildActionChip(label: String, density: Float, accent: Boolean = false, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(if (accent) Color.parseColor("#FFD7E6") else Color.WHITE)
            val padH = (7f * density).roundToInt()
            val padV = (4f * density).roundToInt()
            setPadding(padH, padV, padH, padV)
            setOnClickListener { onClick() }
        }

    private fun stopDragMotion() {
        spriteView?.removeCallbacks(advanceDrag)
        dragMotion = null
        if (displayedPose != null) spriteView?.setImageBitmap(currentBitmap)
        displayedPose = null
    }

    private fun clearDragImages() {
        stage?.close()
        stage = null
        restChip?.visibility = View.GONE
        stopDragMotion()
        dragImages.values.forEach { it.recycle() }
        dragSources = emptyMap()
        dragColors = null
        dragImages = emptyMap()
    }

    private fun displayDragFrame() {
        val sprite = spriteView ?: return
        val frame = dragMotion?.frame(SystemClock.uptimeMillis()) ?: return
        sprite.removeCallbacks(advanceDrag)
        if (frame.pose != displayedPose) {
            // Each drag pose already has its own face. Leave the widget selection intact.
            sprite.setImageBitmap(frame.pose?.let(dragImages::get) ?: currentBitmap)
            displayedPose = frame.pose
        }
        frame.nextInMs?.let { sprite.postDelayed(advanceDrag, it) }
    }

    private suspend fun preloadDragImages(
        owner: String,
        generation: Long,
        sources: Map<DragPose, CharacterAsset>,
        colors: CharacterColors,
    ) {
        if (sources == dragSources && colors == dragColors) return
        clearDragImages()
        if (sources.isEmpty()) return
        // Keep the partial map visible to finally, including cancellation on the dispatch back to Main.
        val decoded = mutableMapOf<DragPose, Bitmap>()
        var accepted = false
        try {
            withContext(Dispatchers.IO) {
                val store = openCharacterStore(this@CharacterFloatingPetService, owner)
                for ((pose, asset) in sources) {
                    ensureActive()
                    val bitmap = runCatching {
                        // Bounded thumbnails. Compact pet sprites (e.g. 384/432px) stay crisp at 1x,
                        // and recolorable poses follow the assistant's active hair/eye palette.
                        val raw = decodeCharacterBounded(store.assetBytes(asset), FLOATING_PET_MAX_EDGE)
                        if (raw != null) {
                            val colored = characterColoredSprite(raw, asset, colors, asset.emotion)
                            if (colored !== raw) raw.recycle()
                            colored
                        } else null
                    }.getOrNull()
                    if (bitmap != null) decoded[pose] = bitmap
                }
            }
            if (!FloatingPetPolicy.shouldApplyAsyncResult(owner, generation, activeOwner, sessionGeneration)) return
            accepted = true
        } finally {
            if (!accepted) decoded.values.forEach { it.recycle() }
        }
        dragSources = sources
        dragColors = colors
        dragImages = decoded
        if (DragPose.STAND in decoded) {
            stage = PetStageHost(
                rootView ?: return, spriteView ?: return, layoutParams ?: return, windowManager ?: return,
                decoded, currentBitmap ?: return, currentConfig, bubbleView, menuBar,
            ).also { it.start() }
        }
    }

    private fun attachDragAndTapTouchListener(
        target: View,
        params: WindowManager.LayoutParams,
        container: View,
    ) {
        val density = resources.displayMetrics.density
        val dragSlopPx = FloatingPetPolicy.DRAG_SLOP_DP * density
        val marginPx = (FloatingPetPolicy.EDGE_MARGIN_DP * density).roundToInt()
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        var longPressed = false
        var longPressJob: Job? = null
        var gestureGeneration = -1L
        var heldStage: PetStageHost? = null

        target.setOnTouchListener { _, event ->
            if (target !== spriteView || (event.actionMasked != MotionEvent.ACTION_DOWN &&
                    gestureGeneration != sessionGeneration)) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    stopDragMotion()
                    gestureGeneration = sessionGeneration
                    heldStage = null
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    longPressed = false
                    longPressJob?.cancel()
                    longPressJob = scope.launch {
                        delay(420L)
                        if (!dragged && target === spriteView && gestureGeneration == sessionGeneration) {
                            longPressed = true
                            toggleQuickMenu()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragged && (abs(dx) > dragSlopPx || abs(dy) > dragSlopPx)) {
                        dragged = true
                        heldStage = stage
                        val held = heldStage
                        if (held != null) {
                            bubbleHideJob?.cancel()
                            bubbleView?.visibility = View.GONE
                            val start = held.take()
                            startX = start.x
                            startY = start.y
                        } else if (dragImages.isNotEmpty()) {
                            dragMotion = FloatingPetDrag(dragImages.keys, SystemClock.uptimeMillis())
                        }
                        longPressJob?.cancel()
                        menuBar?.visibility = View.GONE
                    }
                    if (dragged && heldStage !== stage) return@setOnTouchListener true
                    if (dragged && heldStage != null) {
                        heldStage?.move(
                            (startX + dx).roundToInt(), (startY + dy).roundToInt(),
                            dx / density, dy / density,
                        )
                    } else if (dragged) {
                        val (sw, sh) = screenSizePx()
                        val w = container.width.takeIf { it > 0 }
                            ?: FloatingPetPolicy.computePixelSize(density, currentConfig.scale)
                        val h = container.height.takeIf { it > 0 } ?: w
                        if (dragMotion?.move(dx / density, dy / density, SystemClock.uptimeMillis()) == true) {
                            displayDragFrame()
                        }
                        val (cx, cy) = FloatingPetPolicy.clampPosition(
                            x = (startX + dx).roundToInt(),
                            y = (startY + dy).roundToInt(),
                            screenWidth = sw,
                            screenHeight = sh,
                            petWidth = w,
                            petHeight = h,
                            topInset = statusBarInsetPx(),
                            bottomInset = navBarInsetPx(),
                            marginPx = marginPx,
                        )
                        params.x = cx
                        params.y = cy
                        runCatching { windowManager?.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    longPressJob?.cancel()
                    if (dragged && heldStage !== stage) {
                        heldStage = null
                        return@setOnTouchListener true
                    }
                    if (dragged && heldStage != null) {
                        heldStage?.release(event.actionMasked == MotionEvent.ACTION_CANCEL)?.let { (x, y) ->
                            rememberPosition(x, y)
                        }
                        heldStage = null
                    } else if (dragged) {
                        val (sw, sh) = screenSizePx()
                        val w = container.width.takeIf { it > 0 }
                            ?: FloatingPetPolicy.computePixelSize(density, currentConfig.scale)
                        val h = container.height.takeIf { it > 0 } ?: w
                        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                            stopDragMotion()
                        } else {
                            dragMotion?.release(SystemClock.uptimeMillis())
                            displayDragFrame()
                        }
                        val snappedX = FloatingPetPolicy.snapX(params.x, sw, w, marginPx, currentConfig.snapToEdge)
                        params.x = snappedX
                        runCatching { windowManager?.updateViewLayout(container, params) }
                        val (nx, ny) = FloatingPetPolicy.normalizePosition(params.x, params.y, sw, sh, w, h)
                        rememberPosition(nx, ny)
                    } else if (!longPressed && event.actionMasked == MotionEvent.ACTION_UP) {
                        handleSpriteTap()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun rememberPosition(nx: Float, ny: Float) {
        val owner = activeOwner ?: return
        val generation = sessionGeneration
        scope.launch {
            val updated = withContext(Dispatchers.IO) {
                if (CharacterFloatingPetRuntime.currentLiveOwner() != owner) return@withContext null
                CharacterFloatingPetStore.forContext(this@CharacterFloatingPetService).savePosition(nx, ny)
            } ?: return@launch
            if (updated.owner == owner && updated.active &&
                FloatingPetPolicy.shouldApplyAsyncResult(owner, generation, activeOwner, sessionGeneration)
            ) {
                currentConfig = updated
                CharacterFloatingPetRuntime.publish(updated)
            }
        }
    }

    private fun toggleQuickMenu() {
        val bar = menuBar ?: return
        val pet = stage
        val chip = restChip
        val swapChip = outfitChip
        if (bar.visibility != View.VISIBLE) {
            if (chip != null) {
                if (pet?.canRest == true) {
                    chip.text = if (pet.resting) "站好" else "趴下"
                    chip.visibility = View.VISIBLE
                } else {
                    chip.visibility = View.GONE
                }
            }
            if (swapChip != null) {
                swapChip.visibility = if (wardrobeOutfitCount >= 2) View.VISIBLE else View.GONE
            }
            val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            bar.measure(unspecified, unspecified)
            val maxW = screenSizePx().first
            if (bar.measuredWidth > maxW && chip?.visibility == View.VISIBLE) {
                chip.visibility = View.GONE
                bar.measure(unspecified, unspecified)
            }
            if (bar.measuredWidth > maxW && swapChip?.visibility == View.VISIBLE) {
                swapChip.visibility = View.GONE
            }
        }
        bar.visibility = if (bar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    }

    private fun cycleOutfitFromPet() {
        val expectedOwner = activeOwner ?: return
        val expectedGen = sessionGeneration
        scope.launch {
            val nextOutfit = withContext(Dispatchers.IO) {
                runCatching {
                    val store = openCharacterStore(this@CharacterFloatingPetService, expectedOwner)
                    val wardrobe = openCharacterWardrobe(this@CharacterFloatingPetService, expectedOwner)
                    wardrobe.cycleNextOutfit(store)
                }.getOrNull()
            } ?: return@launch
            if (!FloatingPetPolicy.shouldApplyAsyncResult(expectedOwner, expectedGen, activeOwner, sessionGeneration)) {
                return@launch
            }
            OrbisCharacterWidget.refresh(this@CharacterFloatingPetService)
            scheduleSpriteReload(showBubble = false, preview = false)
            if (currentConfig.showGreetingBubbleOnTap) {
                showBubble("已换装：${nextOutfit.name}")
            }
        }
    }

    private fun handleSpriteTap() {
        if (menuBar?.visibility == View.VISIBLE) {
            menuBar?.visibility = View.GONE
            return
        }
        stage?.pokeWhileResting()
        tapCounter++
        val kind = if (tapCounter % 2 == 1) CharacterAssetKind.EXPRESSION else CharacterAssetKind.POSE
        cycleAssetFromPet(kind)
    }

    private fun cycleAssetFromPet(kind: CharacterAssetKind) {
        val expectedOwner = activeOwner ?: return
        val expectedGen = sessionGeneration
        val tapElapsedMs = SystemClock.elapsedRealtime()
        val tapWallMs = System.currentTimeMillis()
        scope.launch {
            val bubbleText = withContext(Dispatchers.IO) {
                runCatching {
                    val settings = withTimeoutOrNull(2_000) {
                        GlobalContext.get().get<SettingsStore>().settingsFlow.first { !it.init }
                    }
                    val boundOwner = if (settings != null) {
                        resolveCharacterOwner(expectedOwner, settings.assistants.map { it.id.toString() }, true)
                    } else expectedOwner
                    val assistant = settings?.assistants?.firstOrNull { it.id.toString() == boundOwner }
                    if (boundOwner == null) return@runCatching null
                    val store = openCharacterStore(this@CharacterFloatingPetService, boundOwner)
                    val profile = ensureBuiltinCharacter(this@CharacterFloatingPetService, store)
                    val cycled = profile.presentation.cycleFromPetTap(kind, tapWallMs)
                    if (cycled != profile.presentation) {
                        runCatching { store.save(profile.copy(presentation = cycled), profile.revision) }
                    }
                    if (profile.presentation.widgetTouchBodyEnabled && assistant?.orbisBodyEnabled == true) {
                        val zone = if (kind == CharacterAssetKind.EXPRESSION) WidgetTouchZone.HEAD else WidgetTouchZone.HAND
                        val events = WidgetTouchThrottle.recordTap(boundOwner, zone, tapElapsedMs)
                        events.forEach { eventName ->
                            runCatching {
                                OrbisBody.dispatchWidgetTouchIfExists(
                                    this@CharacterFloatingPetService,
                                    boundOwner,
                                    eventName,
                                    tapWallMs,
                                )
                            }
                        }
                    }
                    me.rerere.rikkahub.ui.widget.resolveWidgetDisplayText(
                        this@CharacterFloatingPetService,
                        boundOwner,
                        cycled,
                    )
                }.getOrNull()
            }
            if (!FloatingPetPolicy.shouldApplyAsyncResult(expectedOwner, expectedGen, activeOwner, sessionGeneration)) {
                return@launch
            }
            OrbisCharacterWidget.refresh(this@CharacterFloatingPetService)
            scheduleSpriteReload(showBubble = false, preview = true)
            if (currentConfig.showGreetingBubbleOnTap && !bubbleText.isNullOrBlank()) {
                showBubble(bubbleText)
            }
        }
    }

    private fun openBoundAssistantChat() {
        val owner = activeOwner ?: return
        val intent = Intent(this, OrbisCharacterActivity::class.java)
            .putExtra("open_chat_owner", owner)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(intent) }
    }

    private fun applyOverlayScaleAndAlpha() {
        val density = resources.displayMetrics.density
        val sizePx = FloatingPetPolicy.computePixelSize(density, currentConfig.scale)
        spriteView?.let { img ->
            val lp = img.layoutParams
            if (lp.width != sizePx || lp.height != sizePx) {
                lp.width = sizePx
                lp.height = sizePx
                img.layoutParams = lp
            }
        }
        rootView?.let { root ->
            root.alpha = currentConfig.alpha
            layoutParams?.let { params ->
                runCatching { windowManager?.updateViewLayout(root, params) }
            }
        }
        stage?.resize(currentConfig.snapToEdge)
    }

    private fun scheduleSpriteReload(showBubble: Boolean, preview: Boolean = false) {
        val expectedOwner = activeOwner ?: return
        val expectedGen = sessionGeneration
        refreshJob?.cancel()
        refreshJob = scope.launch {
            var bmp: Bitmap? = null
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val settings = withTimeoutOrNull(3_000) {
                        GlobalContext.get().get<SettingsStore>().settingsFlow.first { !it.init }
                    }
                    val validIds = settings?.assistants?.map { it.id.toString() }.orEmpty()
                    if (settings != null && resolveCharacterOwner(expectedOwner, validIds, true) == null) {
                        return@withContext null
                    }
                    val store = openCharacterStore(this@CharacterFloatingPetService, expectedOwner)
                    val profile = ensureBuiltinCharacter(this@CharacterFloatingPetService, store)
                    val now = System.currentTimeMillis()
                    val layers = profile.presentation.widgetLayers(now)
                    val pose = layers.pose
                    if (pose != null) {
                        bmp = decodeCharacterBounded(store.assetBytes(pose), FLOATING_PET_MAX_EDGE)
                        layers.expression?.let { expr ->
                            val face = decodeCharacterBounded(store.assetBytes(expr), FLOATING_PET_MAX_EDGE)
                            if (face != null) {
                                try {
                                    bmp?.let { orig ->
                                        bmp = characterFaceComposite(
                                            orig,
                                            face,
                                            requireNotNull(pose.faceAnchor),
                                            requireNotNull(expr.faceAnchor),
                                        )
                                        orig.recycle()
                                    }
                                } finally {
                                    face.recycle()
                                }
                            }
                        }
                        bmp?.let { orig ->
                            val colored = characterColoredSprite(
                                orig,
                                pose,
                                profile.presentation.colors,
                                layers.expression?.emotion ?: pose.emotion,
                            )
                            bmp = colored
                            if (colored !== orig) orig.recycle()
                        }
                    }
                    val greeting = me.rerere.rikkahub.ui.widget.resolveWidgetDisplayText(
                        this@CharacterFloatingPetService,
                        expectedOwner,
                        profile.presentation,
                    )
                    val outfitCount = runCatching {
                        openCharacterWardrobe(this@CharacterFloatingPetService, expectedOwner).read().outfits.size
                    }.getOrDefault(0)
                    PetReloadPayload(bmp, greeting, profile.presentation.dragAssets(now), profile.presentation.colors, outfitCount)
                }
                if (!FloatingPetPolicy.shouldApplyAsyncResult(expectedOwner, expectedGen, activeOwner, sessionGeneration)) {
                    return@launch
                }
                if (loaded == null) {
                    performDockBack()
                    return@launch
                }
                val (newBmp, greeting, dragAssets, colors, outfitCount) = loaded
                wardrobeOutfitCount = outfitCount
                stopDragMotion()
                if (newBmp == null || dragAssets != dragSources || colors != dragColors) clearDragImages()
                val oldBmp = currentBitmap
                currentBitmap = newBmp
                bmp = null // Ownership transferred to the overlay.
                if (newBmp != null) {
                    stage?.updateBase(newBmp, preview) ?: spriteView?.setImageBitmap(newBmp)
                } else {
                    spriteView?.setImageResource(R.mipmap.ic_launcher)
                }
                if (oldBmp !== newBmp) oldBmp?.recycle()
                if (showBubble && currentConfig.showGreetingBubbleOnTap && greeting.isNotBlank()) {
                    showBubble(greeting)
                }
                if (newBmp != null) {
                    preloadDragImages(expectedOwner, expectedGen, dragAssets, colors)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep existing sprite if transient read fails.
            } finally {
                bmp?.recycle()
            }
        }
    }

    private fun showBubble(text: String) {
        val view = bubbleView ?: return
        val clean = text.trim().take(72)
        if (clean.isEmpty()) return
        view.text = clean
        view.visibility = View.VISIBLE
        bubbleHideJob?.cancel()
        bubbleHideJob = scope.launch {
            delay(FloatingPetPolicy.BUBBLE_AUTO_HIDE_MS)
            bubbleView?.visibility = View.GONE
        }
    }

    private fun performDockBack() {
        sessionGeneration += 1L
        refreshJob?.cancel()
        bubbleHideJob?.cancel()
        activeOwner = null
        removeOverlay()
        CharacterFloatingPetRuntime.markOverlayDetached()
        val updated = CharacterFloatingPetStore.forContext(this).dockBack()
        currentConfig = updated
        CharacterFloatingPetRuntime.publish(updated)
        OrbisCharacterWidget.refresh(this)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun removeOverlay() {
        clearDragImages()
        val root = rootView ?: return
        rootView = null
        layoutParams = null
        bubbleView = null
        spriteView = null
        menuBar = null
        restChip = null
        outfitChip = null
        wardrobeOutfitCount = 0
        runCatching { windowManager?.removeViewImmediate(root) }
    }

    private data class PetReloadPayload(
        val bitmap: Bitmap?,
        val greeting: String,
        val dragAssets: Map<DragPose, CharacterAsset>,
        val colors: CharacterColors,
        val outfitCount: Int,
    )

    private fun screenSizePx(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(320) to dm.heightPixels.coerceAtLeast(480)
    }

    private fun statusBarInsetPx(): Int = (28f * resources.displayMetrics.density).roundToInt()
    private fun navBarInsetPx(): Int = (24f * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val CHANNEL_ID = "orbis_floating_pet"
        private const val NOTIFICATION_ID = 3600
        internal const val ACTION_POP_OUT = "org.orbis.character.FLOATING_PET_POP_OUT"
        internal const val ACTION_DOCK_BACK = "org.orbis.character.FLOATING_PET_DOCK_BACK"
        internal const val ACTION_REFRESH = "org.orbis.character.FLOATING_PET_REFRESH"
        private const val EXTRA_OWNER = "pet_owner"
        private const val EXTRA_NAME = "pet_name"

        fun popOut(context: Context, owner: String, assistantName: String): Boolean {
            val app = context.applicationContext
            if (!CharacterRules.owner(owner) || !Settings.canDrawOverlays(app)) return false
            val cleanName = assistantName.ifBlank { "伙伴" }
            val intent = Intent(app, CharacterFloatingPetService::class.java)
                .setAction(ACTION_POP_OUT)
                .putExtra(EXTRA_OWNER, owner)
                .putExtra(EXTRA_NAME, cleanName)
            return runCatching {
                ContextCompat.startForegroundService(app, intent)
                true
            }.getOrElse {
                // Only clear persisted active state when NO live overlay window is attached; never clobber
                // an already-attached assistant A overlay if starting B throws.
                val liveOwner = CharacterFloatingPetRuntime.currentLiveOwner()
                if (FloatingPetPolicy.shouldClearPersistedActiveWhenDispatchFails(liveOwner)) {
                    val rolledBack = CharacterFloatingPetStore.forContext(app).dockBack()
                    CharacterFloatingPetRuntime.publish(rolledBack)
                } else {
                    CharacterFloatingPetRuntime.publish(CharacterFloatingPetRuntime.reload(app))
                }
                OrbisCharacterWidget.refresh(app)
                false
            }
        }

        fun dockBack(context: Context): Boolean {
            val app = context.applicationContext
            val liveOwner = CharacterFloatingPetRuntime.currentLiveOwner()
            if (FloatingPetPolicy.shouldClearPersistedActiveWhenDispatchFails(liveOwner)) {
                val updated = CharacterFloatingPetStore.forContext(app).dockBack()
                CharacterFloatingPetRuntime.publish(updated)
                OrbisCharacterWidget.refresh(app)
                return true
            }
            // Let the running service detach the actual WindowManager overlay before writing back docked state.
            val intent = Intent(app, CharacterFloatingPetService::class.java).setAction(ACTION_DOCK_BACK)
            val dispatched = runCatching { app.startService(intent) != null }.getOrDefault(false)
            if (dispatched) return true
            val stopped = runCatching { app.stopService(Intent(app, CharacterFloatingPetService::class.java)) }.getOrDefault(false)
            if (!stopped && FloatingPetPolicy.shouldClearPersistedActiveWhenDispatchFails(CharacterFloatingPetRuntime.currentLiveOwner())) {
                val updated = CharacterFloatingPetStore.forContext(app).dockBack()
                CharacterFloatingPetRuntime.publish(updated)
                OrbisCharacterWidget.refresh(app)
                return true
            }
            CharacterFloatingPetRuntime.publish(CharacterFloatingPetRuntime.reload(app))
            OrbisCharacterWidget.refresh(app)
            return stopped
        }

        fun refreshIfRunning(context: Context) {
            val app = context.applicationContext
            if (CharacterFloatingPetRuntime.currentLiveOwner() == null) return
            val intent = Intent(app, CharacterFloatingPetService::class.java).setAction(ACTION_REFRESH)
            runCatching { app.startService(intent) }
        }
    }
}
