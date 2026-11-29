package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.orbis.theme.*

@Composable internal fun ThemeContextMeterView(
    meter: ThemeContextMeter?, ratio: Double?, foreground: Color, track: Color, modifier: Modifier,
) {
    val style = meter ?: ThemeContextMeter()
    val nodes = remember(style.path) { style.path?.let(::parseThemePath) }
    Canvas(modifier) {
        val width = style.width.dp.toPx()
        val path = nodes?.asThemePath((size.width - width) / 100f, (size.height - width) / 100f)?.apply {
            translate(androidx.compose.ui.geometry.Offset(width / 2, width / 2))
        } ?: Path().apply {
            val bounds = Rect(width / 2, width / 2, size.width - width / 2, size.height - width / 2)
            // Android/Skia may normalize a single 360-degree arc to an empty contour.
            arcTo(bounds, -90f, 180f, true)
            arcTo(bounds, 90f, 180f, false)
            close()
        }
        val measure = PathMeasure().apply { setPath(path, false) }
        val cap = when (style.cap) { "round" -> StrokeCap.Round; "square" -> StrokeCap.Square; else -> StrokeCap.Butt }
        fun paint(progress: Double?, color: Color) {
            meterSegments(progress, style.segments, style.gap).forEach { (from, to) ->
                val portion = Path()
                if (measure.getSegment(from * measure.length, to * measure.length, portion, true))
                    drawPath(portion, color, style = Stroke(width, cap = cap))
            }
        }
        val trackColor = style.trackColor?.let { Color(themeArgb(it)) } ?: track
        val color = style.color?.let { Color(themeArgb(it)) } ?: foreground
        // A custom path cannot paint over the real two-line numerical label.
        val r = size.minDimension * .30f
        val protected = Path().apply { addOval(Rect(center.x-r,center.y-r,center.x+r,center.y+r)) }
        clipPath(protected, ClipOp.Difference) {
            paint(1.0, trackColor.copy(alpha = trackColor.alpha * style.trackOpacity))
            paint(ratio, color.copy(alpha = color.alpha * style.opacity))
        }
    }
}
