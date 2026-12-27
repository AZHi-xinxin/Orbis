package me.rerere.rikkahub.ui.components.message

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.layer.CompositingStrategy
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.ceil
import kotlin.math.floor

/** A draw-only transition. No second message, input, semantics tree or model request is composed. */
internal data class ThemeVisualTransition(val epoch: Long, val fraction: State<Float>)
internal val LocalThemeVisualTransition = staticCompositionLocalOf<ThemeVisualTransition?> { null }

@Composable internal fun rememberThemeVisualTransition(key: Any?, visible: Boolean): ThemeVisualTransition {
    val progress = remember { Animatable(1f) }
    var epoch by remember { mutableLongStateOf(0L) }
    var priorKey by remember { mutableStateOf(key) }
    var wasVisible by remember { mutableStateOf(false) }
    LaunchedEffect(key, visible) {
        val changed = priorKey != key
        val animate = changed && visible && wasVisible
        priorKey = key
        wasVisible = visible
        if (changed) {
            // Reset before invalidating the epoch, so a new style cannot flash at full opacity.
            progress.snapTo(if (animate) 0f else 1f)
            epoch++
        }
        if (!visible) progress.snapTo(1f)
        else if (animate) progress.animateTo(1f, tween(700))
    }
    return ThemeVisualTransition(epoch, progress.asState())
}

private class TransitionLayers {
    var epoch: Long? = null
    var size = IntSize.Zero
    var origin = Offset.Zero
    var recorded = false
    var capturing by mutableStateOf(false)
    var previous by mutableStateOf<ImageBitmap?>(null)
}

/** Apply only to a background/decorative layer, never a Column containing message text. */
@Composable internal fun themeVisualTransitionModifier(): Modifier {
    val transition = LocalThemeVisualTransition.current ?: return Modifier
    val current = rememberGraphicsLayer()
    val frame = rememberGraphicsLayer()
    val memory = remember { TransitionLayers() }
    val scope = rememberCoroutineScope()
    var bounds by remember { mutableStateOf<Rect?>(null) }
    return Modifier.onGloballyPositioned { coordinates ->
        bounds = coordinates.boundsInWindow().translate(-coordinates.positionInWindow())
    }.drawWithContent {
        val shown = (bounds ?: Rect(Offset.Zero, size)).intersect(Rect(Offset.Zero, size))
        if (shown.isEmpty) return@drawWithContent
        val origin = Offset(floor(shown.left), floor(shown.top))
        val extent = IntSize(ceil(shown.right - origin.x).toInt().coerceAtLeast(1),
            ceil(shown.bottom - origin.y).toInt().coerceAtLeast(1))
        if (extent.width > 4096 || extent.height > 4096 || extent.width.toLong() * extent.height > 16_777_216L) {
            memory.recorded = false
            memory.previous = null
            drawContent()
            return@drawWithContent
        }
        val compatible = memory.recorded && memory.size == extent && memory.origin == origin
        val fraction = transition.fraction.value.coerceIn(0f, 1f)
        if (memory.capturing) {
            // Keep the last rendered background until its immutable snapshot is ready.
            // It contains no message text, composer, controls or semantics.
            memory.epoch = transition.epoch
            translate(memory.origin.x, memory.origin.y) { drawLayer(frame) }
            return@drawWithContent
        }
        if (memory.epoch != transition.epoch) {
            memory.epoch = transition.epoch
            if (compatible && fraction < 1f) {
                memory.capturing = true
                scope.launch {
                    try { memory.previous = frame.toImageBitmap() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { memory.previous = null }
                    finally { memory.capturing = false }
                }
                translate(origin.x, origin.y) { drawLayer(frame) }
                return@drawWithContent
            }
        }
        if (!compatible || fraction >= 1f) memory.previous = null
        val blending = memory.previous != null
        if (!blending) {
            frame.compositingStrategy = CompositingStrategy.Auto
            frame.blendMode = BlendMode.SrcOver
            frame.record(size = extent) {
                translate(-origin.x, -origin.y) { this@drawWithContent.drawContent() }
            }
            translate(origin.x, origin.y) { drawLayer(frame) }
            memory.size = extent
            memory.origin = origin
            memory.recorded = true
            return@drawWithContent
        }
        current.record(size = extent) {
            translate(-origin.x, -origin.y) { this@drawWithContent.drawContent() }
        }
        // Add the weighted premultiplied images inside an isolated transparent frame.
        // SrcOver between two fading images would darken the opaque midpoint, while
        // leaving the old image opaque would jump when the destination is transparent.
        current.alpha = fraction
        current.blendMode = BlendMode.Plus
        current.compositingStrategy = CompositingStrategy.Offscreen
        frame.compositingStrategy = CompositingStrategy.Offscreen
        frame.blendMode = BlendMode.SrcOver
        frame.record(size = extent) {
            memory.previous?.let { drawImage(it, alpha = 1f - fraction) }
            drawLayer(current)
        }
        translate(origin.x, origin.y) { drawLayer(frame) }
        memory.size = extent
        memory.origin = origin
        memory.recorded = true
    }
}
