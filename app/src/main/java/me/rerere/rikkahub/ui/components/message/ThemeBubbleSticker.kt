package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.orbis.theme.ThemeSticker
import me.rerere.rikkahub.data.orbis.theme.parseThemePath
import me.rerere.rikkahub.data.orbis.theme.ThemeKeyframe
import me.rerere.rikkahub.data.orbis.theme.edgeX
import me.rerere.rikkahub.ui.pages.orbis.ChatTheme

@Composable internal fun BoxScope.ThemeBubbleSticker(
    sticker: ThemeSticker,
    theme: ChatTheme?,
    clock: State<Long>?,
    bandSize: Int = sticker.size,
    edgeOffsetOverrideDp: Float? = null,
) {
    val alignment = when (sticker.anchor) {
        "topStart" -> Alignment.TopStart
        "topCenter" -> Alignment.TopCenter
        "bottomStart" -> Alignment.BottomStart
        "bottomCenter" -> Alignment.BottomCenter
        "bottomEnd" -> Alignment.BottomEnd
        else -> Alignment.TopEnd
    }
    val signedOffset = edgeOffsetOverrideDp ?: ((bandSize - sticker.size) / 2f + sticker.inset)
    val edgeOffset = (signedOffset * if (sticker.anchor.startsWith("top")) 1f else -1f).dp
    val audio = LocalThemeAudioLevel.current
    val hasTravel = sticker.travel != null
    val hasAudio = sticker.audioResponse != null
    val picture: @Composable BoxScope.() -> Unit = {
    Box(Modifier.size(sticker.size.dp).clipToBounds(), contentAlignment = Alignment.Center) {
        val modifier = Modifier.fillMaxSize().graphicsLayer {
            val frame = if (hasTravel) sticker.travel?.at(clock?.value ?: 0L) ?: ThemeKeyframe(0f) else ThemeKeyframe(0f)
            val sound = if (hasAudio) sticker.audioResponse?.at(audio?.value ?: 0f) ?: ThemeKeyframe(0f) else ThemeKeyframe(0f)
            rotationZ = sticker.rotation + frame.rotation + sound.rotation
            scaleX = sticker.scale * frame.scale * sound.scale; scaleY = scaleX
            translationY = (frame.y + sound.y).coerceIn(-25f,25f) * size.height / 100
            alpha = sticker.opacity * frame.opacity * sound.opacity
        }
        val asset = sticker.asset?.let { theme?.assets?.get(it) }
        if (asset != null) {
          val ready = rememberThemeImageReady(asset)
          AsyncImage(model = asset, contentDescription = null, contentScale = ContentScale.Fit,
            filterQuality = if (sticker.pixelated) androidx.compose.ui.graphics.FilterQuality.None else androidx.compose.ui.graphics.FilterQuality.Low,
            modifier = modifier, onSuccess = { ready() }, onError = { theme?.onImageError?.invoke() })
        }
        sticker.drawing?.let { drawing ->
            val paths = remember(drawing) { drawing.layers.map { parseThemePath(it.path).asThemePath() } }
            val drawingHasMotion = remember(drawing) { drawing.layers.any { it.motion != null } }
            val drawingHasAudio = remember(drawing) { drawing.layers.any { it.audioResponse != null } }
            Canvas(modifier) {
                drawThemeLayers(
                    drawing,
                    paths,
                    if (drawingHasMotion) clock?.value ?: 0L else 0L,
                    1f,
                    if (drawingHasAudio) audio?.value ?: 0f else 0f,
                )
            }
        }
    }
    }
    // A full-width, clipped edge track; its reserved height ends before the first/last text line.
    // Translation updates the layer only, without remeasuring the message or claiming touch events.
    if (sticker.travel == null) Box(Modifier.align(alignment).offset(y = edgeOffset), content = picture) else {
        var width by remember { mutableIntStateOf(0) }
        val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
        Box(Modifier.matchParentSize()) {
            Box(Modifier.align(if(sticker.anchor.startsWith("top")) Alignment.TopStart else Alignment.BottomStart)
                .offset(y = edgeOffset).fillMaxWidth().height(sticker.size.dp).clipToBounds().onSizeChanged { width = it.width }) {
                Box(Modifier.align(Alignment.TopStart).graphicsLayer {
                    val frame = sticker.travel.at(clock?.value ?: 0)
                    val logicalX = sticker.edgeX(width-size.width, frame)
                    translationX = if(rtl) -logicalX else logicalX
                }, content = picture)
            }
        }
    }
}
