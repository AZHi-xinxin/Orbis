package me.rerere.rikkahub.ui.pages.chat

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import me.rerere.rikkahub.ui.pages.orbis.LocalOrbisDeepSeekStyle
import me.rerere.rikkahub.ui.pages.orbis.OrbisTheme

/** Scoped to the active chat entry; no polling, delivery, or network-health interpretation. */
internal val LocalOrbisChatAnimationVisible = staticCompositionLocalOf { true }

internal fun shouldAnimateOrbisHeartbeat(
    visible: Boolean,
    resumed: Boolean,
    reduceMotion: Boolean,
    systemAnimationsEnabled: Boolean,
): Boolean = visible && resumed && !reduceMotion && systemAnimationsEnabled

@Composable
internal fun OrbisHeartbeatLoading(
    visible: Boolean,
    reduceMotion: Boolean,
    modifier: Modifier = Modifier,
    textColor: Color? = null,
) {
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val systemAnimations = rememberHeartbeatSystemAnimations()
    OrbisHeartbeatIndicator(
        visible = visible,
        animate = shouldAnimateOrbisHeartbeat(visible, lifecycle.isAtLeast(Lifecycle.State.RESUMED),
            reduceMotion, systemAnimations),
        modifier = modifier,
        textColor = textColor,
    )
}

private val HEARTBEAT_ECG_POINTS = arrayOf(
    0f to 24f, 34f to 24f, 42f to 6f, 50f to 42f,
    58f to 14f, 66f to 24f, 150f to 24f,
)

private class HeartbeatGeometryCache {
    var width: Float = -1f
    var height: Float = -1f
    var left: Float = 0f
    var lineWidth: Float = 0f
    val leftHeart = Path()
    val rightHeart = Path()
    val ecgLine = Path()
    var stroke: Stroke? = null

    fun ensure(w: Float, h: Float, maxHeartPx: Float, maxGapPx: Float, strokePx: Float) {
        if (width == w && height == h && stroke != null) return
        width = w
        height = h
        val heartSize = minOf(maxHeartPx, w * .1f)
        fillHeart(leftHeart, 0f, h, heartSize)
        fillHeart(rightHeart, w - heartSize, h, heartSize)
        left = heartSize + minOf(maxGapPx, w * .05f)
        lineWidth = (w - left * 2f).coerceAtLeast(0f)
        ecgLine.reset()
        HEARTBEAT_ECG_POINTS.forEachIndexed { index, (x, y) ->
            val px = left + x / 150f * lineWidth
            val py = y / 48f * h
            if (index == 0) ecgLine.moveTo(px, py) else ecgLine.lineTo(px, py)
        }
        stroke = Stroke(strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
    }

    private fun fillHeart(path: Path, leftX: Float, totalH: Float, heartSize: Float) {
        path.reset()
        val top = (totalH - heartSize) / 2f
        fun x(v: Float) = leftX + v * heartSize
        fun y(v: Float) = top + v * heartSize
        path.moveTo(x(.5f), y(.9f))
        path.cubicTo(x(.35f), y(.78f), x(.03f), y(.55f), x(.03f), y(.32f))
        path.cubicTo(x(.03f), y(.05f), x(.36f), y(.02f), x(.5f), y(.24f))
        path.cubicTo(x(.64f), y(.02f), x(.97f), y(.05f), x(.97f), y(.32f))
        path.cubicTo(x(.97f), y(.55f), x(.65f), y(.78f), x(.5f), y(.9f))
        path.close()
    }
}

/** Pure presentation also used by synthetic tests. No click action or request callback exists. */
@Composable
internal fun OrbisHeartbeatIndicator(
    visible: Boolean,
    animate: Boolean,
    modifier: Modifier = Modifier,
    textColor: Color? = null,
) {
    if (!visible) return
    val heartbeatColor = if (LocalOrbisDeepSeekStyle.current) OrbisTheme.colors.accent else Color(0xFFE8995C)
    // Defer state read to Canvas draw phase so 60fps ECG sweep never recomposes this Composable.
    val phaseState = if (animate) {
        val transition = rememberInfiniteTransition(label = "Orbis heartbeat")
        transition.animateFloat(
            initialValue = -.25f, targetValue = 1.25f,
            animationSpec = infiniteRepeatable(tween(2500, easing = LinearEasing), RepeatMode.Restart),
            label = "ECG sweep",
        )
    } else null
    val geom = remember { HeartbeatGeometryCache() }
    val sweepColors = remember(heartbeatColor) {
        listOf(heartbeatColor.copy(alpha = 0f), heartbeatColor, heartbeatColor.copy(alpha = 0f))
    }
    Column(
        modifier = modifier.widthIn(max = 220.dp).fillMaxWidth()
            .semantics(mergeDescendants = true) { contentDescription = "等待回复" },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Canvas(Modifier.fillMaxWidth().height(40.dp).testTag("orbis-heartbeat-canvas")) {
            val peach = heartbeatColor
            geom.ensure(
                w = size.width,
                h = size.height,
                maxHeartPx = 16.dp.toPx(),
                maxGapPx = 8.dp.toPx(),
                strokePx = 1.8.dp.toPx(),
            )
            drawPath(geom.leftHeart, peach)
            drawPath(geom.rightHeart, peach)
            val stroke = geom.stroke ?: return@Canvas
            drawPath(geom.ecgLine, peach.copy(alpha = if (animate) .32f else .85f), style = stroke)
            if (animate && geom.lineWidth > 0f) {
                val phase = phaseState?.value ?: .5f
                val center = geom.left + phase * geom.lineWidth
                val half = geom.lineWidth * .16f
                drawPath(geom.ecgLine, Brush.linearGradient(
                    sweepColors,
                    start = Offset(center - half, 0f), end = Offset(center + half, 0f),
                ), style = stroke)
            }
        }
        Text("等待回复", style = MaterialTheme.typography.labelSmall,
            color = textColor ?: MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun rememberHeartbeatSystemAnimations(): Boolean {
    val resolver = LocalContext.current.contentResolver
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var enabled by remember(resolver, lifecycle) { mutableStateOf(false) }
    DisposableEffect(resolver, lifecycle) {
        fun refresh() {
            enabled = runCatching {
                Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
            }.getOrDefault(false)
        }
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = refresh()
        }
        val registered = runCatching {
            resolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, observer)
        }.isSuccess
        val lifecycleObserver = LifecycleEventObserver { _, _ -> if (registered) refresh() }
        lifecycle.addObserver(lifecycleObserver)
        if (registered) refresh()
        onDispose {
            lifecycle.removeObserver(lifecycleObserver)
            if (registered) resolver.unregisterContentObserver(observer)
        }
    }
    return enabled
}
