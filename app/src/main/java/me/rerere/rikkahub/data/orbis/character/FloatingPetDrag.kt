package me.rerere.rikkahub.data.orbis.character

import kotlin.math.abs

/** Optional full sprites for desktop movement and resting places. */
internal enum class DragPose(val tag: String) {
    PICK("pose-pick"),
    LEFT("pose-drag-left"),
    RIGHT("pose-drag-right"),
    UP("pose-drag-up"),
    DOWN("pose-drag-down"),
    LAND("pose-land"),
    STAND("pose-stand"),
    STAND_BLINK("pose-stand-blink"),
    SIDE("pose-side"),
    SIDE_BLINK("pose-side-blink"),
    TOP("pose-top"),
    TOP_WAVE("pose-top-wave"),
    LIFT_A("pose-lift-a"),
    LIFT_B("pose-lift-b"),
    LIFT_C("pose-lift-c"),
    REST("pose-rest"),
    REST_BLINK("pose-rest-blink"),
    DOZE("pose-doze");

    val isAmbient: Boolean get() = ordinal >= STAND.ordinal

    companion object {
        private val byTag = entries.associateBy { it.tag }
        fun of(asset: CharacterAsset) = if (asset.kind == CharacterAssetKind.POSE) byTag[asset.tag] else null
    }
}

/** Ordinary galleries can independently use e.g. pose-stand as a custom label. */
internal val CharacterPresentation.hasAmbientArt: Boolean
    get() = assets.any { DragPose.of(it) == DragPose.STAND } &&
        assets.any { val pose = DragPose.of(it); pose != null && pose.isAmbient && pose != DragPose.STAND }

internal fun CharacterPresentation.selectableSprites(): List<CharacterAsset> {
    val ambient = hasAmbientArt
    return assets.filter {
        (it.kind == CharacterAssetKind.POSE || it.kind == CharacterAssetKind.EXPRESSION) &&
            (!ambient || DragPose.of(it) == null)
    }
}

internal fun CharacterPresentation.dragAssets(now: Long): Map<DragPose, CharacterAsset> {
    val ambient = hasAmbientArt
    val allowed = expressionPolicy?.takeIf { now < it.expiresAt }?.allowed
    val candidates = assets.filter {
        it.kind == CharacterAssetKind.POSE && (allowed == null || it.emotion in allowed)
    }
    return buildMap {
        for (pose in DragPose.entries) {
            if (pose.isAmbient && !ambient) continue
            // Skip ambiguous tags instead of guessing between multiple characters.
            candidates.singleOrNull { it.tag == pose.tag }?.let { put(pose, it) }
        }
    }
}

/** One gesture. Distances are in dp relative to ACTION_DOWN, times are monotonic ms. */
internal class FloatingPetDrag(private val art: Set<DragPose>, start: Long) {
    data class Frame(val pose: DragPose?, val nextInMs: Long? = null)

    private val lifted = if (DragPose.PICK in art) DragPose.PICK else null
    private val liftUntil = start + if (lifted == null) 0L else 76L
    private var x = 0f
    private var y = 0f
    private var direction: DragPose? = null
    private var lastMotion = start
    private var facing: DragPose? = null
    private var turnAfter = 0L
    private var landAt: Long? = null

    fun move(dx: Float, dy: Float, now: Long): Boolean {
        if (landAt != null) return false
        val vx = dx - x
        val vy = dy - y
        val ax = abs(vx)
        val ay = abs(vy)
        if (maxOf(ax, ay) < 5f) return false

        // Follow the latest travel, including a reversal before crossing the start.
        // A nearly diagonal movement keeps the previous axis.
        val horizontal = when (direction) {
            DragPose.LEFT, DragPose.RIGHT -> ax * 1.3f >= ay
            DragPose.UP, DragPose.DOWN -> ax > ay * 1.3f
            else -> ax >= ay
        }
        direction = if (horizontal) {
            if (vx < 0) DragPose.LEFT else DragPose.RIGHT
        } else {
            if (vy < 0) DragPose.UP else DragPose.DOWN
        }
        x = dx
        y = dy
        lastMotion = now
        return true
    }

    fun lean(now: Long): Float = when {
        now - lastMotion >= 185L -> 0f
        direction == DragPose.RIGHT -> 8f
        direction == DragPose.LEFT -> -8f
        else -> 0f
    }

    fun release(now: Long) {
        // A fast flick still has time for the directional frame between lift and landing.
        val earliest = if (direction?.let { it in art } == true) liftUntil + 90L else liftUntil
        landAt = maxOf(now, earliest)
    }

    /** nextInMs schedules only pending transitions. No idle polling. */
    fun frame(now: Long): Frame {
        val drop = landAt
        if (drop != null && now >= drop) {
            val remaining = drop + 240L - now
            return if (DragPose.LAND in art && remaining > 0) Frame(DragPose.LAND, remaining)
                else Frame(null)
        }
        if (now < liftUntil) return Frame(lifted, liftUntil - now)
        val pause = lastMotion + 230L
        if (lifted != null && now >= pause) {
            facing = null
            turnAfter = 0L
            return Frame(lifted)
        }
        var next = drop ?: if (lifted != null) pause else null
        if (direction != facing) {
            if (now >= turnAfter) {
                facing = direction
                turnAfter = now + 72L
            } else {
                next = minOf(turnAfter, next ?: Long.MAX_VALUE)
            }
        }
        return Frame(facing?.takeIf { it in art } ?: lifted, next?.minus(now))
    }
}
