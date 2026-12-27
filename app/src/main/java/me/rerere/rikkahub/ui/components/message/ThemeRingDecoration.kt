package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import me.rerere.rikkahub.data.orbis.theme.ThemeDrawing
import me.rerere.rikkahub.data.orbis.theme.parseThemePath

/** Decorative outer ring only. The live meter owns its central numbers, progress and interaction. */
@Composable internal fun ThemeRingDecoration(drawing: ThemeDrawing, modifier: Modifier, animate:Boolean=true) {
    val paths=remember(drawing) {drawing.layers.map {parseThemePath(it.path).asThemePath()}}
    val hasMotion=remember(drawing) {drawing.layers.any {it.motion!=null}}
    val paint: @Composable () -> Unit = {
        val clock=if(hasMotion && (animate || LocalThemePreviewTime.current != null)) LocalThemeMotionClock.current else null
        Canvas(modifier) {
            val radius=size.minDimension*.30f
            val middle=Path().apply {addOval(Rect(center.x-radius,center.y-radius,center.x+radius,center.y+radius))}
            clipPath(middle,ClipOp.Difference) {drawThemeLayers(drawing,paths,if (hasMotion) clock?.value ?: 0L else 0L,1f)}
        }
    }
    if (!animate || LocalThemeMotionClock.current != null) paint()
    else ThemeMotionProvider(hasMotion, paint)
}
