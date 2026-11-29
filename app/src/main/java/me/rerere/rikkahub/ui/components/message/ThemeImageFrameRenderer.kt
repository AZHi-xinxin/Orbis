package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImagePainter
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import me.rerere.rikkahub.data.orbis.theme.ThemeImageFrame
import me.rerere.rikkahub.data.orbis.theme.ThemeFrameSpan
import me.rerere.rikkahub.data.orbis.theme.themeFrameSpans
import me.rerere.rikkahub.ui.pages.orbis.ChatTheme

@Composable internal fun ThemeImageFrameBackground(
    frame: ThemeImageFrame, theme: ChatTheme?, fallback: Color, modifier: Modifier, opacity: Float = 1f,
    centerOnly: Boolean = false,
) {
    val context = LocalContext.current
    val asset = theme?.assets?.get(frame.asset)
    val request = remember(asset, context) { ImageRequest.Builder(context).data(asset).size(1024).build() }
    val ready = rememberThemeImageReady(request)
    val async = rememberAsyncImagePainter(request, onSuccess = { ready() }, onError = { theme?.onImageError?.invoke() })
    val state by async.state.collectAsState()
    val painter = (state as? AsyncImagePainter.State.Success)?.painter
    Box(modifier.drawWithCache {
        fun spans(length: Float) = if (centerOnly && frame.mode == "nineSlice")
            listOf(ThemeFrameSpan(frame.inset, 1f - frame.inset, 0f, length))
            else if (frame.mode == "stretch") listOf(ThemeFrameSpan(0f, 1f, 0f, length))
            else themeFrameSpans(length, frame.inset, frame.edgeDp.dp.toPx())
        val horizontal = spans(size.width)
        val vertical = spans(size.height)
        onDrawBehind {
            val intrinsic = painter?.intrinsicSize
            if (painter == null || intrinsic == null || !intrinsic.width.isFinite() || !intrinsic.height.isFinite() ||
                intrinsic.width <= 0f || intrinsic.height <= 0f) {
                drawRoundRect(fallback.copy(alpha = fallback.alpha * opacity), cornerRadius = CornerRadius(12.dp.toPx()))
            } else for (y in vertical) for (x in horizontal) {
                val sx = (x.end - x.start) / ((x.sourceEnd - x.sourceStart) * intrinsic.width)
                val sy = (y.end - y.start) / ((y.sourceEnd - y.sourceStart) * intrinsic.height)
                if (sx > 0f && sy > 0f) clipRect(x.start, y.start, x.end, y.end) {
                    translate(x.start - x.sourceStart * intrinsic.width * sx, y.start - y.sourceStart * intrinsic.height * sy) {
                        scale(sx, sy, pivot = Offset.Zero) { with(painter) { draw(intrinsic, alpha = opacity) } }
                    }
                }
            }
        }
    })
}
