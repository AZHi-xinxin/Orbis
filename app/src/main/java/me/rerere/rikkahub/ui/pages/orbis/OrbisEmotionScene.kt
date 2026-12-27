package me.rerere.rikkahub.ui.pages.orbis

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.data.orbis.theme.*
import me.rerere.rikkahub.ui.components.message.LocalThemeMotionActive
import me.rerere.rikkahub.ui.components.message.LocalThemeMotionClock
import me.rerere.rikkahub.ui.components.message.LocalThemePreviewTime
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.random.Random

/** Kept by the chat's single motion provider, including when a lazy row leaves composition. */
internal class ExpressionPlayhead {
    private var origin: Long? = null
    private var entered = false
    fun leave() { entered = false }
    fun sample(now: Long, eligible: Boolean, playback: ThemeExpressionPlayback?): Long {
        if (!eligible) { leave(); return 0 }
        if (origin == null || (!entered && playback?.restartOnEnter == true)) origin = now
        entered = true
        return expressionPlaybackTime((now - (origin ?: now)).coerceAtLeast(0), playback)
    }
}

internal fun expressionPlaybackTime(elapsed: Long, playback: ThemeExpressionPlayback?): Long = when {
    playback == null -> elapsed.coerceAtLeast(0)
    playback.mode == "once" -> elapsed.coerceIn(0, playback.durationMs.toLong())
    else -> elapsed.coerceAtLeast(0) % playback.durationMs
}

/** ThemeMotion wraps at exact cycle boundaries; a completed once holds the prior endpoint. */
internal fun expressionMotionTime(elapsed: Long, playback: ThemeExpressionPlayback): Long =
    if (playback.mode == "once" && elapsed >= playback.durationMs)
        (playback.durationMs.toLong() - 1L).coerceAtLeast(0) else elapsed

/** Clip only. Both viewport planes keep the wallpaper's original coordinate system. */
internal fun expressionViewportClip(width: Float, height: Float, left: Float, top: Float,
    right: Float, bottom: Float): Rect {
    val x = left.coerceIn(0f, width)
    val y = top.coerceIn(0f, height)
    return Rect(x, y, (width - right).coerceIn(x, width), (height - bottom).coerceIn(y, height))
}

internal fun Modifier.emotionViewportClip(padding: PaddingValues): Modifier = drawWithContent {
    val rect = expressionViewportClip(size.width, size.height,
        padding.calculateLeftPadding(layoutDirection).toPx(), padding.calculateTopPadding().toPx(),
        padding.calculateRightPadding(layoutDirection).toPx(), padding.calculateBottomPadding().toPx())
    clipRect(rect.left, rect.top, rect.right, rect.bottom) { this@drawWithContent.drawContent() }
}

internal class ExpressionPlayheads {
    private val entries = object : LinkedHashMap<Pair<String, ThemeExpression?>, ExpressionPlayhead>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, ThemeExpression?>, ExpressionPlayhead>?) = size > 256
    }
    fun leaveAll() { entries.values.forEach { it.leave() } }
    fun get(id: String, effects: ThemeExpression?) = entries.getOrPut(id to effects) { ExpressionPlayhead() }
}

internal val LocalExpressionPlayheads = staticCompositionLocalOf<ExpressionPlayheads?> { null }
private data class ExpressionPlaybackScope(
    val effects: ThemeExpression?,
    val eligible: Boolean,
    val playhead: ExpressionPlayhead,
)
private val LocalExpressionPlaybackScope = staticCompositionLocalOf<ExpressionPlaybackScope?> { null }
private val LocalMessageSceneAllowed = staticCompositionLocalOf { true }

/** Same sampled time for every paragraph and both scene planes in one message.
 * Never reads the 30Hz motion clock in composition: static messages stay 0 recompositions/sec,
 * and only active expression consumers sample the shared playhead on demand. */
@Composable internal fun EmotionMessagePlayback(
    id: String, assistant: Boolean, latest: Boolean, visible: Boolean, content: @Composable () -> Unit,
) {
    val effects = LocalEmotionDisplay.current.effects
    val eligible = assistant && visible && LocalThemeMotionActive.current &&
        (effects?.playback?.target == "visible" || latest)
    val registry = LocalExpressionPlayheads.current
    val playhead = remember(registry, id, effects) { registry?.get(id, effects) ?: ExpressionPlayhead() }
    DisposableEffect(playhead) { onDispose { playhead.leave() } }
    SideEffect { if (!eligible) playhead.leave() }
    val playbackScope = remember(effects, eligible, playhead) {
        ExpressionPlaybackScope(effects, eligible, playhead)
    }
    CompositionLocalProvider(LocalEmotionAnimate provides eligible,
        LocalMessageSceneAllowed provides assistant,
        LocalExpressionPlaybackScope provides playbackScope, content = content)
}

/** Draw-phase friendly sampler: returns a lambda that reads the clock only when invoked. */
@Composable internal fun rememberExpressionElapsedSampler(
    effects: ThemeExpression?,
    eligible: Boolean = true,
): () -> Long {
    val preview = LocalThemePreviewTime.current
    val motionActive = LocalThemeMotionActive.current
    val shared = LocalExpressionPlaybackScope.current?.takeIf { it.effects == effects }
    val ownPlayhead = remember(effects) { ExpressionPlayhead() }
    val clock = LocalThemeMotionClock.current
    val active = eligible && motionActive && (shared?.eligible ?: true)
    SideEffect { if (!active) (shared?.playhead ?: ownPlayhead).leave() }
    return remember(effects, preview, active, shared, ownPlayhead, clock) {
        {
            when {
                effects?.animate == false -> 0L
                preview != null -> expressionPlaybackTime(preview, effects?.playback)
                !active -> 0L
                else -> (shared?.playhead ?: ownPlayhead).sample(clock?.value ?: 0L, true, effects?.playback)
            }
        }
    }
}

/** No timer here: the chat clock is already suspended while hidden/backgrounded. */
@Composable internal fun expressionElapsedMillis(effects: ThemeExpression?, eligible: Boolean = true): Long {
    if (effects?.animate == false) return 0L
    LocalThemePreviewTime.current?.let { return expressionPlaybackTime(it, effects?.playback) }
    val active = eligible && LocalThemeMotionActive.current
    val shared = LocalExpressionPlaybackScope.current?.takeIf { it.effects == effects }
    if (!active || shared?.eligible == false) {
        shared?.playhead?.leave()
        return 0L
    }
    val playhead = shared?.playhead ?: remember(effects) { ExpressionPlayhead() }
    return playhead.sample(LocalThemeMotionClock.current?.value ?: 0L, true, effects?.playback)
}

/** Code points avoid splitting emoji/supplementary characters in authored alphabets. */
internal fun expressionNoise(noise: ThemeNoiseText, elapsed: Long): String {
    val alphabet = noise.alphabet.codePoints().toArray()
    if (alphabet.isEmpty()) return ""
    val bucket = if (noise.refreshMs > 0) elapsed / noise.refreshMs else 0L
    val random = Random(noise.seed.toLong() xor (bucket * -7046029254386353131L))
    return buildString { repeat(noise.length) { appendCodePoint(alphabet[random.nextInt(alphabet.size)]) } }
}

/** Decorative pixels only: no semantics, pointer input, message mutation, or remote loading. */
@Composable internal fun ThemeEmotionScene(scope: String, plane: String, modifier: Modifier = Modifier) {
    val display = LocalEmotionDisplay.current
    val effects = display.effects?.takeIf { display.enabled } ?: return
    if (scope == "message" && !LocalMessageSceneAllowed.current) return
    val layers = remember(effects.scene, scope, plane) { effects.scene.filter { it.scope == scope && it.plane == plane } }
    if (layers.isEmpty()) return
    val hasDynamicLayer = remember(layers) { layers.any { it.motion != null || it.noise != null } }
    val sampleElapsed = rememberExpressionElapsedSampler(
        effects = effects,
        eligible = hasDynamicLayer && (scope != "message" || LocalEmotionAnimate.current),
    )
    val density = LocalDensity.current
    val painter = remember(layers, density) { SceneTextPainter() }
    DisposableEffect(painter) { onDispose { painter.clear() } }
    Canvas(modifier.clipToBounds()) {
        val elapsed = if (hasDynamicLayer) sampleElapsed() else 0L
        drawIntoCanvas { canvas ->
            val native = canvas.nativeCanvas
            layers.forEach { layer ->
                val motionTime = expressionMotionTime(elapsed, effects.playback)
                val frame = layer.motion?.at(motionTime) ?: ThemeKeyframe(0f)
                val text = layer.noise?.let { painter.noise(layer.id, it, elapsed) } ?: layer.text.orEmpty()
                val layout = painter.layout(layer.id, text, (size.width * layer.width / 100f).roundToInt().coerceIn(1, 4096),
                    with(density) { layer.fontSize.sp.toPx() }, themeArgb(layer.color), layer.blur * density.density,
                    size.height.roundToInt().coerceIn(1, 2048))
                native.save()
                native.translate(size.width * (layer.x + frame.x) / 100f, size.height * (layer.y + frame.y) / 100f)
                native.rotate(layer.rotation + frame.rotation, layout.width / 2f, layout.height / 2f)
                native.scale(frame.scale, frame.scale, layout.width / 2f, layout.height / 2f)
                layout.draw(native, layer.opacity * frame.opacity)
                native.restore()
            }
        }
    }
}

/** Layouts survive animation frames; generated text changes only in authored refresh buckets. */
private class SceneTextPainter {
    private data class NoiseCache(val noise: ThemeNoiseText, val bucket: Long, val text: String)
    private data class Key(val text: String, val width: Int, val size: Float, val color: Int, val blur: Float, val maxHeight: Int)
    private val noises = mutableMapOf<String, NoiseCache>()
    private val layouts = mutableMapOf<String, Pair<Key, PaintedText>>()
    fun noise(id: String, noise: ThemeNoiseText, time: Long): String {
        val bucket = if (noise.refreshMs > 0) time / noise.refreshMs else 0L
        return noises[id]?.takeIf { it.noise == noise && it.bucket == bucket }?.text
            ?: expressionNoise(noise, time).also { noises[id] = NoiseCache(noise, bucket, it) }
    }
    fun layout(id: String, text: String, width: Int, size: Float, color: Int, blur: Float, maxHeight: Int): PaintedText {
        val key = Key(text, width, size, color, blur, maxHeight)
        return layouts[id]?.takeIf { it.first == key }?.second ?: run {
            layouts.remove(id)?.second?.close()
            // Each optional blur raster is capped at 256K pixels (24 layers <= 24 MiB).
            val result = PaintedText(text, width, size, color, blur, maxHeight)
            layouts[id] = key to result
            result
        }
    }
    fun clear() { layouts.values.forEach { it.second.close() }; layouts.clear(); noises.clear() }
}

private class PaintedText(text: String, val width: Int, size: Float, color: Int, blur: Float, maxHeight: Int) {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = size; this.color = color }
    private val layout = StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).setMaxLines(24).build()
    val height = layout.height.coerceAtMost(maxHeight)
    private val pad = ceil(blur * 2f).toInt()
    private val scale = if (blur > 0) minOf(1f, kotlin.math.sqrt(262144f / ((width + pad * 2).toFloat() * (height + pad * 2)))) else 1f
    private var bitmap: Bitmap? = if (blur > 0) Bitmap.createBitmap(
        ceil((width + pad * 2) * scale).toInt().coerceAtLeast(1),
        ceil((height + pad * 2) * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also {
        val canvas = android.graphics.Canvas(it)
        canvas.scale(scale, scale); canvas.translate(pad.toFloat(), pad.toFloat())
        paint.maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
        layout.draw(canvas); paint.maskFilter = null
    } else null
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val authoredAlpha = android.graphics.Color.alpha(color)
    fun draw(canvas: android.graphics.Canvas, opacity: Float) {
        canvas.save(); canvas.clipRect(-pad, -pad, width + pad, height + pad)
        val image = bitmap
        if (image != null) {
            bitmapPaint.alpha = (255 * opacity).roundToInt().coerceIn(0, 255)
            canvas.translate(-pad.toFloat(), -pad.toFloat()); canvas.scale(1f / scale, 1f / scale)
            canvas.drawBitmap(image, 0f, 0f, bitmapPaint)
        } else { paint.alpha = (authoredAlpha * opacity).roundToInt().coerceIn(0, 255); layout.draw(canvas) }
        canvas.restore()
    }
    // HW display lists can still reference a previous frame; let Bitmap release safely by GC.
    fun close() { bitmap = null }
}
