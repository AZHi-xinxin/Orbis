package me.rerere.rikkahub.data.orbis.character

import kotlin.math.roundToInt

internal enum class PetPlace { STANDING, LEFT, RIGHT, TOP, KEYBOARD }

internal data class PetSpot(val x: Int, val y: Int, val place: PetPlace = PetPlace.STANDING)

/** Pixel limits for the sprite's top-left corner, excluding the system bars only. */
internal data class PetBounds(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val side: Int, val reach: Int, val snap: Boolean,
) {
    fun clamp(x: Int, y: Int) = PetSpot(x.coerceIn(left, right), y.coerceIn(top, bottom))

    fun dock(x: Int, y: Int): PetSpot {
        val (cx, cy) = clamp(x, y)
        val distance = if (snap) reach else 0
        return when {
            cy - top <= distance -> PetSpot(cx, top, PetPlace.TOP)
            bottom - cy <= distance -> PetSpot(cx, bottom)
            cx - left <= distance -> PetSpot(left, cy, PetPlace.LEFT)
            right - cx <= distance -> PetSpot(right, cy, PetPlace.RIGHT)
            else -> PetSpot(cx, cy)
        }
    }

    fun restore(px: Float, py: Float): PetSpot {
        // Same normalized range as the existing settings, with exact top and bottom endpoints.
        val y = when {
            py <= FloatingPetPolicy.MIN_NORM_Y -> top
            py >= FloatingPetPolicy.MAX_NORM_Y -> bottom
            else -> top + ((py - FloatingPetPolicy.MIN_NORM_Y) * (bottom - top) /
                (FloatingPetPolicy.MAX_NORM_Y - FloatingPetPolicy.MIN_NORM_Y)).roundToInt()
        }
        return dock(left + (px * (right - left)).roundToInt(), y)
    }

    fun normalized(spot: PetSpot): Pair<Float, Float> =
        ((spot.x - left).toFloat() / (right - left).coerceAtLeast(1)).coerceIn(0f, 1f) to
            (FloatingPetPolicy.MIN_NORM_Y +
                ((spot.y - top).toFloat() / (bottom - top).coerceAtLeast(1)).coerceIn(0f, 1f) *
                (FloatingPetPolicy.MAX_NORM_Y - FloatingPetPolicy.MIN_NORM_Y))

    fun onKeyboard(x: Int, keyboardTop: Int): PetSpot? =
        if (keyboardTop - side in top..bottom) PetSpot(x.coerceIn(left, right), keyboardTop - side, PetPlace.KEYBOARD)
        else null

    fun keyboardMaxY(keyboardTop: Int): Int = (keyboardTop - side).coerceIn(top, bottom)

    /** Keep the overlay strictly above the IME window (which sits on a higher OS Z-layer) while dragging. */
    fun clampForKeyboard(x: Int, y: Int, keyboardTop: Int?): PetSpot {
        val maxY = keyboardTop?.let(::keyboardMaxY) ?: bottom
        return PetSpot(x.coerceIn(left, right), y.coerceIn(top, maxY))
    }

    /** True when a pet at [y] sits in or overlaps the rising keyboard area and should be lifted onto it. */
    fun coveredByKeyboard(y: Int, keyboardTop: Int): Boolean =
        keyboardTop - side in top..bottom && y + side >= keyboardTop

    /** True when released near the open keyboard's top rim, so horizontal repositioning stays perched. */
    fun nearKeyboard(y: Int, keyboardTop: Int): Boolean {
        val targetY = keyboardTop - side
        if (targetY !in top..bottom) return false
        val band = maxOf(reach * 2, side / 2)
        return y >= targetY - band
    }
}

/** The saved position is always the last hand-placed spot, never the transient keyboard height. */
internal class PetKeyboardSession {
    internal data class Snapshot(val dismissed: Boolean, val manual: Boolean, val perchX: Int?)

    var top: Int? = null
        private set
    private var dismissed = false
    var manual = false
        private set
    private var perchX: Int? = null

    fun snapshot() = Snapshot(dismissed = dismissed, manual = manual, perchX = perchX)

    fun restore(snapshot: Snapshot) {
        dismissed = snapshot.dismissed
        manual = snapshot.manual
        perchX = snapshot.perchX
    }

    fun update(newTop: Int?, dragging: Boolean) {
        top = newTop
        if (newTop == null) {
            dismissed = false
            perchX = null
        } else if (dragging) {
            manual = false
            dismissed = true
            perchX = null
        }
    }

    fun takeAway() {
        manual = false
        perchX = null
        dismissed = top != null
    }

    /** If dropped along the open keyboard edge, keep resting there at the new X; otherwise leave the keyboard. */
    fun placeAfterDrag(spot: PetSpot, bounds: PetBounds): Boolean {
        val keyboardTop = top
        if (keyboardTop != null && bounds.nearKeyboard(spot.y, keyboardTop)) {
            manual = false
            dismissed = false
            perchX = spot.x.coerceIn(bounds.left, bounds.right)
            return true
        }
        manual = false
        perchX = null
        dismissed = keyboardTop != null
        return false
    }

    private fun perchedOnKeyboard(home: PetSpot, bounds: PetBounds): Boolean {
        val keyboardTop = top ?: return false
        if (dismissed) return false
        return perchX != null || bounds.coveredByKeyboard(home.y, keyboardTop)
    }

    fun toggleRest(home: PetSpot, bounds: PetBounds) {
        if (resting(home, bounds)) {
            takeAway()
        } else {
            manual = true
            perchX = null
            dismissed = top != null
        }
    }

    fun resting(home: PetSpot, bounds: PetBounds) = manual || perchedOnKeyboard(home, bounds)

    fun spot(home: PetSpot, bounds: PetBounds): PetSpot {
        val keyboardTop = top
        if (keyboardTop != null && perchedOnKeyboard(home, bounds)) {
            bounds.onKeyboard(perchX ?: home.x, keyboardTop)?.let { return it }
        }
        val visibleHome = if (keyboardTop != null && bounds.coveredByKeyboard(home.y, keyboardTop)) {
            val clampedY = bounds.keyboardMaxY(keyboardTop)
            val place = if (home.place == PetPlace.LEFT || home.place == PetPlace.RIGHT) home.place else PetPlace.STANDING
            PetSpot(home.x.coerceIn(bounds.left, bounds.right), clampedY, place)
        } else {
            home
        }
        return if (manual) visibleHome.copy(place = PetPlace.KEYBOARD) else visibleHome
    }
}

/** A finite hold for each drawing. Only visible frames request a timed callback. */
internal object PetIdle {
    data class Frame(val pose: DragPose, val nextInMs: Long)

    fun frame(place: PetPlace, elapsed: Long): Frame {
        val t = elapsed.coerceAtLeast(0)
        return when (place) {
            PetPlace.TOP -> when (val phase = t % 3_720L) {
                in 0L..1_999L -> Frame(DragPose.TOP, 2_000L - phase)
                in 2_000L..2_279L -> Frame(DragPose.TOP_WAVE, 2_280L - phase)
                in 2_280L..2_539L -> Frame(DragPose.TOP, 2_540L - phase)
                in 2_540L..2_839L -> Frame(DragPose.TOP_WAVE, 2_840L - phase)
                else -> Frame(DragPose.TOP, 3_720L - phase)
            }
            PetPlace.KEYBOARD -> {
                val phase = t % 23_000L
                if (phase >= 18_000L) Frame(DragPose.DOZE, 23_000L - phase) else {
                    val blink = blink(phase, DragPose.REST, DragPose.REST_BLINK)
                    blink.copy(nextInMs = minOf(blink.nextInMs, 18_000L - phase))
                }
            }
            PetPlace.LEFT, PetPlace.RIGHT -> blink(t, DragPose.SIDE, DragPose.SIDE_BLINK)
            PetPlace.STANDING -> blink(t, DragPose.STAND, DragPose.STAND_BLINK)
        }
    }

    private fun blink(t: Long, open: DragPose, shut: DragPose): Frame =
        when (val phase = t % 7_420L) {
            in 0L..3_099L -> Frame(open, 3_100L - phase)
            in 3_100L..3_239L -> Frame(shut, 3_240L - phase)
            in 3_240L..7_279L -> Frame(open, 7_280L - phase)
            else -> Frame(shut, 7_420L - phase)
        }

    fun lift(elapsed: Long): Frame {
        val phase = elapsed.coerceAtLeast(0) % 640L
        val pose = when (phase / 160L) {
            0L -> DragPose.LIFT_A
            2L -> DragPose.LIFT_C
            else -> DragPose.LIFT_B
        }
        return Frame(pose, 160L - phase % 160L)
    }
}
