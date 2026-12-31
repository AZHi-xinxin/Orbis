package me.rerere.rikkahub.service

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import me.rerere.rikkahub.data.orbis.character.DragPose
import me.rerere.rikkahub.data.orbis.character.FloatingPetConfig
import me.rerere.rikkahub.data.orbis.character.FloatingPetDrag
import me.rerere.rikkahub.data.orbis.character.PetBounds
import me.rerere.rikkahub.data.orbis.character.PetIdle
import me.rerere.rikkahub.data.orbis.character.PetKeyboardSession
import me.rerere.rikkahub.data.orbis.character.PetPlace
import me.rerere.rikkahub.data.orbis.character.PetSpot
import kotlin.math.roundToInt

/** One attached window and one character. Bitmap ownership stays with the service. */
internal class PetStageHost(
    private val root: LinearLayout,
    private val sprite: ImageView,
    private val params: WindowManager.LayoutParams,
    private val wm: WindowManager,
    private val images: Map<DragPose, Bitmap>,
    private var base: Bitmap,
    config: FloatingPetConfig,
    private val bubble: View? = null,
    private val menu: View? = null,
) {
    private var closed = false
    private val keyboard = PetKeyboardSession()
    private var bounds = measure(config.snapToEdge)
    private var home = bounds.restore(config.normalizedX, config.normalizedY)
    private var position = home
    private var drag: FloatingPetDrag? = null
    private var dragKeyboardSnapshot: PetKeyboardSession.Snapshot? = null
    private var since = SystemClock.uptimeMillis()
    private var peekUntil = 0L
    private var displayed: Bitmap? = null
    private var animator: ValueAnimator? = null
    private var ime: PetImeObserver? = null
    private val advance = Runnable { render() }
    private var pendingPlacement = false
    private val reposition = Runnable { if (!closed) place(position) }
    private val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        root.removeCallbacks(reposition)
        root.post(reposition)
    }
    private val swinging = images.keys.containsAll(listOf(DragPose.LIFT_A, DragPose.LIFT_B, DragPose.LIFT_C))

    val canRest get() = DragPose.REST in images
    val resting get() = keyboard.resting(home, bounds)
    val dragging get() = drag != null

    fun start() {
        root.addOnLayoutChangeListener(onLayout)
        sprite.addOnLayoutChangeListener(onLayout)
        place(home)
        render()
        if (canRest) {
            ime = PetImeObserver(root) { newTop ->
                if (closed || newTop == keyboard.top) return@PetImeObserver
                keyboard.update(newTop, dragging)
                if (!dragging) settle(animate = true)
            }.also { it.start() }
        }
    }

    fun close() {
        closed = true
        ime?.stop()
        ime = null
        animator?.cancel()
        root.removeOnLayoutChangeListener(onLayout)
        sprite.removeOnLayoutChangeListener(onLayout)
        root.setHorizontalGravity(Gravity.CENTER_HORIZONTAL)
        arrangeExtras(bubbleBelow = false, menuAbove = false)
        excludeBackGesture(false)
        sprite.scaleType = ImageView.ScaleType.FIT_CENTER
        root.removeCallbacks(reposition)
        sprite.removeCallbacks(advance)
        sprite.animate().cancel()
        sprite.scaleX = 1f
        sprite.rotation = 0f
        sprite.setImageBitmap(base)
    }

    fun updateBase(bitmap: Bitmap, peek: Boolean) {
        base = bitmap
        // A tap shows the selected widget action/face before returning to this perch,
        // except when lying on the keyboard: stay perched (waking gently from dozing) instead of standing up.
        if (peek && !dragging) {
            since = SystemClock.uptimeMillis()
            peekUntil = if (position.place == PetPlace.KEYBOARD) 0L else since + 3_200L
        }
        render()
    }

    /** Immediate tap feedback while resting on the keyboard: wake from dozing without standing up. */
    fun pokeWhileResting() {
        if (closed || dragging || position.place != PetPlace.KEYBOARD) return
        since = SystemClock.uptimeMillis()
        peekUntil = 0L
        render()
    }

    fun resize(snap: Boolean) {
        val updated = measure(snap)
        if (updated == bounds) return
        val (px, py) = bounds.normalized(home)
        bounds = updated
        home = bounds.restore(px, py)
        if (!dragging) settle(animate = false)
    }

    fun toggleRest() {
        if (!canRest || dragging) return
        keyboard.toggleRest(home, bounds)
        settle(animate = false)
    }

    fun take(): PetSpot {
        animator?.cancel()
        dragKeyboardSnapshot = keyboard.snapshot()
        keyboard.takeAway()
        peekUntil = 0L
        since = SystemClock.uptimeMillis()
        drag = FloatingPetDrag(images.keys, since)
        return position
    }

    fun move(x: Int, y: Int, dx: Float, dy: Float) {
        val motion = drag ?: return
        place(bounds.clampForKeyboard(x, y, keyboard.top))
        if (motion.move(dx, dy, SystemClock.uptimeMillis())) render()
    }

    fun release(cancelled: Boolean): Pair<Float, Float>? {
        if (!dragging) return null
        drag = null
        val priorSnapshot = dragKeyboardSnapshot
        dragKeyboardSnapshot = null
        if (cancelled) {
            priorSnapshot?.let(keyboard::restore)
            settle(animate = false)
            return null
        }
        val landedOnKeyboard = keyboard.placeAfterDrag(position, bounds)
        if (!landedOnKeyboard) {
            home = bounds.dock(position.x, position.y)
        }
        settle(animate = landedOnKeyboard)
        return if (landedOnKeyboard) null else bounds.normalized(home)
    }

    private fun settle(animate: Boolean) {
        val target = keyboard.spot(home, bounds)
        val from = position
        if (from == target && animator == null) {
            place(target)
            return
        }
        animator?.cancel()
        since = SystemClock.uptimeMillis()
        peekUntil = 0L
        if (!animate || (from.x == target.x && from.y == target.y)) {
            place(target)
            render()
            return
        }
        // Advance the actual touch window together with the art, without saving transient coordinates.
        position = from.copy(place = target.place)
        render()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 260L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                val p = it.animatedFraction
                place(target.copy(
                    x = (from.x + (target.x - from.x) * p).roundToInt(),
                    y = (from.y + (target.y - from.y) * p).roundToInt(),
                ))
            }
            start()
        }
    }

    private fun render() {
        if (closed) return
        sprite.removeCallbacks(advance)
        val now = SystemClock.uptimeMillis()
        val elapsed = (now - since).coerceAtLeast(0)
        val motion = drag
        val pose: DragPose?
        val next: Long?
        var tilt = 0f
        when {
            motion != null && swinging -> {
                val frame = PetIdle.lift(elapsed)
                pose = frame.pose
                next = frame.nextInMs
                tilt = motion.lean(now)
            }
            motion != null -> {
                val frame = motion.frame(now)
                pose = frame.pose
                next = frame.nextInMs
            }
            now < peekUntil -> {
                pose = null
                next = peekUntil - now
            }
            else -> {
                val frame = PetIdle.frame(position.place, elapsed)
                pose = frame.pose.takeIf { it in images } ?: when (position.place) {
                    PetPlace.TOP -> DragPose.TOP
                    PetPlace.LEFT, PetPlace.RIGHT -> DragPose.SIDE
                    PetPlace.KEYBOARD -> DragPose.REST
                    PetPlace.STANDING -> DragPose.STAND
                }
                next = frame.nextInMs
            }
        }
        val bitmap = if (pose == null) base else images[pose] ?: images[DragPose.STAND] ?: base
        if (bitmap !== displayed) {
            sprite.setImageBitmap(bitmap)
            displayed = bitmap
        }
        val sidePose = pose == DragPose.SIDE || pose == DragPose.SIDE_BLINK
        val topPose = pose == DragPose.TOP || pose == DragPose.TOP_WAVE
        sprite.scaleType = if ((sidePose && bitmap.width < bitmap.height) ||
            (topPose && bitmap.height < bitmap.width)) ImageView.ScaleType.FIT_START else ImageView.ScaleType.FIT_CENTER
        if (sidePose) {
            // The hands in this drawing meet the edge. Never rotate them away after a fast drag.
            sprite.animate().cancel()
            previousTilt = 0f
            sprite.rotation = 0f
            sprite.pivotX = bounds.side * .5f
        }
        sprite.scaleX = if (position.place == PetPlace.RIGHT && sidePose) -1f else 1f
        if (tilt != previousTilt) {
            previousTilt = tilt
            sprite.pivotY = sprite.height * .2f
            sprite.animate().rotation(tilt).setDuration(105L).start()
        }
        next?.let { sprite.postDelayed(advance, it) }
    }

    private var previousTilt = 0f

    // Reorder only the auxiliary views. Removing the sprite would cancel a held pointer.
    private fun arrangeExtras(bubbleBelow: Boolean, menuAbove: Boolean) {
        fun move(view: View?, above: Boolean, outer: Boolean) {
            if (view == null || view.parent !== root) return
            if ((root.indexOfChild(view) < root.indexOfChild(sprite)) == above) return
            val lp = view.layoutParams as LinearLayout.LayoutParams
            val gap = maxOf(lp.bottomMargin, lp.topMargin)
            lp.bottomMargin = if (above) gap else 0
            lp.topMargin = if (above) 0 else gap
            root.removeView(view)
            val index = if (outer) {
                if (above) 0 else root.childCount
            } else root.indexOfChild(sprite) + if (above) 0 else 1
            root.addView(view, index, lp)
        }
        move(bubble, above = !bubbleBelow, outer = !bubbleBelow)
        move(menu, above = menuAbove, outer = !menuAbove)
    }

    private var excludedSize = 0
    private fun excludeBackGesture(side: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val size = if (side) bounds.side else 0
        if (size == excludedSize) return
        excludedSize = size
        val span = minOf(size, (root.resources.displayMetrics.density * 200).roundToInt())
        val start = (size - span) / 2
        sprite.systemGestureExclusionRects = if (side) listOf(Rect(0, start, size, start + span)) else emptyList()
    }

    private fun place(spot: PetSpot) {
        position = spot
        val edge = spot.place
        excludeBackGesture(edge == PetPlace.LEFT || edge == PetPlace.RIGHT)
        val effectiveBottom = keyboard.top?.let(bounds::keyboardMaxY) ?: bounds.bottom
        val menuAbove = edge == PetPlace.KEYBOARD ||
            (edge != PetPlace.TOP && effectiveBottom - spot.y < bounds.side / 2)
        arrangeExtras(bubbleBelow = !menuAbove && spot.y - bounds.top < bounds.side, menuAbove = menuAbove)
        // A greeting or menu can be wider than the sprite. Keep the drawing against its screen edge.
        root.setHorizontalGravity(when (spot.place) {
            PetPlace.LEFT -> Gravity.LEFT
            PetPlace.RIGHT -> Gravity.RIGHT
            else -> Gravity.CENTER_HORIZONTAL
        })
        val maxX = (bounds.right + bounds.side - root.width).coerceAtLeast(bounds.left)
        val maxY = (bounds.bottom + bounds.side - root.height).coerceAtLeast(bounds.top)
        val x = (spot.x - sprite.left).coerceIn(bounds.left, maxX)
        val y = (spot.y - sprite.top).coerceIn(bounds.top, maxY)
        if (pendingPlacement || x != params.x || y != params.y) {
            params.x = x
            params.y = y
            // WM copies the initial parameters before delivery of the attach callback.
            pendingPlacement = !root.isAttachedToWindow || runCatching { wm.updateViewLayout(root, params) }.isFailure
        }
    }

    private fun measure(snap: Boolean): PetBounds {
        val dm = root.resources.displayMetrics
        val size = sprite.layoutParams.width.coerceAtLeast(1)
        var width = dm.widthPixels
        var height = dm.heightPixels
        var top = (28 * dm.density).roundToInt()
        var bottom = (24 * dm.density).roundToInt()
        var left = 0
        var right = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            width = metrics.bounds.width()
            height = metrics.bounds.height()
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            top = bars.top
            bottom = bars.bottom
            left = bars.left
            right = bars.right
        }
        return PetBounds(
            left, top, (width - size - right).coerceAtLeast(left), (height - size - bottom).coerceAtLeast(top),
            size, (18 * dm.density).roundToInt(), snap,
        )
    }
}
