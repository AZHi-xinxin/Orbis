package me.rerere.rikkahub.ui.pages.orbis

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Records an item's absolute Y position inside a vertically scrollable container, even when the
 * item is nested inside a `CardGroup` or `Surface`.
 */
internal fun Modifier.orbisScrollAnchor(
    key: String,
    scrollState: ScrollState,
    containerWindowTop: () -> Float,
    anchors: MutableMap<String, Int>,
): Modifier = onGloballyPositioned { coords ->
    val top = containerWindowTop()
    if (top.isFinite()) {
        val yInContent = (coords.positionInWindow().y - top + scrollState.value).roundToInt().coerceAtLeast(0)
        if (anchors[key] != yInContent) {
            anchors[key] = yInContent
        }
    }
}

/**
 * Draws a temporary luminous highlight pulse over a targeted settings card or switch row when
 * navigated via a fine-grained `orbis_offer_action(kind="portal")` or `quick_fix` deep link.
 * Stops completely after ~2.8s with zero idle CPU cost.
 */
internal fun Modifier.orbisSectionHighlight(
    highlighted: Boolean,
    cornerRadius: Dp = 18.dp,
    accentColor: Color? = null,
): Modifier = composed {
    if (!highlighted) return@composed this
    val color = accentColor ?: OrbisTheme.colors.indigo
    val pulse = remember(highlighted) { Animatable(0f) }
    LaunchedEffect(highlighted) {
        if (!highlighted) return@LaunchedEffect
        delay(120L)
        pulse.animateTo(1f, animationSpec = tween(durationMillis = 360))
        pulse.animateTo(0.45f, animationSpec = tween(durationMillis = 480))
        pulse.animateTo(0.95f, animationSpec = tween(durationMillis = 420))
        delay(650L)
        pulse.animateTo(0f, animationSpec = tween(durationMillis = 750))
    }
    this.drawWithContent {
        drawContent()
        val strength = pulse.value.coerceIn(0f, 1f)
        if (strength > 0.005f) {
            val radiusPx = cornerRadius.toPx()
            val cr = CornerRadius(radiusPx, radiusPx)
            drawRoundRect(
                color = color.copy(alpha = 0.14f * strength),
                cornerRadius = cr,
            )
            drawRoundRect(
                color = color.copy(alpha = 0.82f * strength),
                cornerRadius = cr,
                style = Stroke(width = 2.2.dp.toPx()),
            )
        }
    }
}
