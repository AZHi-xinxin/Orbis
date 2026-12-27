package me.rerere.rikkahub.ui.components.message

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.orbis.theme.ThemeAvatarFrame
import me.rerere.rikkahub.data.orbis.theme.ThemeKeyframe
import me.rerere.rikkahub.data.orbis.theme.parseThemePath

internal data class ResolvedAvatarFrames(
    val assistant: ThemeAvatarFrame? = null,
    val user: ThemeAvatarFrame? = null,
    val assets: Map<String, String> = emptyMap(),
) {
    fun forRole(user: Boolean): ThemeAvatarFrame? = if (user) this.user else this.assistant
    fun hasMotion(): Boolean = assistant?.hasMotion() == true || user?.hasMotion() == true
}

internal val LocalAvatarFrames = staticCompositionLocalOf { ResolvedAvatarFrames() }

/** Exact drawn box width/height of an avatar frame centered over the avatar. */
internal fun computeOrbisAvatarFrameBoxSizeDp(avatarSizeDp: Float, scale: Float): Float =
    avatarSizeDp * scale.coerceIn(1.0f, 1.85f)

/**
 * Renders an avatar with an optional static or animated [ThemeAvatarFrame].
 *
 * Strictly adheres to the cross-end avatar_frame rendering contract:
 * 1. Bottom: avatar clipped by frame.shape ("circle" -> CircleShape, else 10dp rounded); never rotated/scaled by frame motion.
 * 2. Middle: optional frame.asset image (ContentScale.Fit) inside the centered `avatarSize * frame.scale` box.
 * 3. Top: optional frame.drawing.layers painted via drawThemeLayers on top of the image.
 * Whole-frame motion, audioResponse, and opacity transform around TransformOrigin.Center of the frame box.
 */
@Composable
internal fun OrbisAvatarWithFrame(
    avatarSize: Dp,
    frame: ThemeAvatarFrame?,
    assets: Map<String, String>,
    modifier: Modifier = Modifier,
    animate: Boolean = true,
    avatarContent: @Composable (Modifier) -> Unit,
) {
    val avatarClipShape = when (frame?.shape) {
        "circle" -> CircleShape
        else -> RoundedCornerShape(10.dp)
    }

    Box(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        avatarContent(
            Modifier
                .size(avatarSize)
                .clip(avatarClipShape),
        )
        if (frame != null) {
            val renderOverlay: @Composable () -> Unit = {
                val clock = if (animate || LocalThemePreviewTime.current != null) LocalThemeMotionClock.current else null
                val audio = if (animate) LocalThemeAudioLevel.current else null
                val frameHasMotion = frame.motion != null
                val frameHasAudio = frame.audioResponse != null
                val drawingHasMotion = remember(frame.drawing) {
                    frame.drawing?.layers?.any { it.motion != null } == true
                }
                val drawingHasAudio = remember(frame.drawing) {
                    frame.drawing?.layers?.any { it.audioResponse != null } == true
                }
                val frameBoxSize = computeOrbisAvatarFrameBoxSizeDp(avatarSize.value, frame.scale).dp
                val offsetXDp = avatarSize * (frame.offsetX / 100f)
                val offsetYDp = avatarSize * (frame.offsetY / 100f)
                val paths = remember(frame.drawing) {
                    frame.drawing?.layers.orEmpty().map { parseThemePath(it.path).asThemePath() }
                }

                Box(
                    modifier = Modifier
                        .requiredSize(frameBoxSize)
                        .offset(x = offsetXDp, y = offsetYDp)
                        .graphicsLayer {
                            transformOrigin = TransformOrigin.Center
                            val keyframe = if (frameHasMotion) {
                                frame.motion?.at(clock?.value ?: 0L) ?: ThemeKeyframe(0f)
                            } else {
                                ThemeKeyframe(0f)
                            }
                            val sound = if (frameHasAudio) {
                                frame.audioResponse?.at(audio?.value ?: 0f) ?: ThemeKeyframe(0f)
                            } else {
                                ThemeKeyframe(0f)
                            }
                            rotationZ = keyframe.rotation + sound.rotation
                            scaleX = (keyframe.scale * sound.scale).coerceIn(0.1f, 3f)
                            scaleY = scaleX
                            translationX = (keyframe.x + sound.x) * size.width / 100f
                            translationY = (keyframe.y + sound.y) * size.height / 100f
                            alpha = (frame.opacity * keyframe.opacity * sound.opacity).coerceIn(0f, 1f)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    // Layer 2: optional PNG/WebP/JPG frame asset
                    val assetPath = frame.asset?.let { assets[it] }
                    if (assetPath != null) {
                        val ready = rememberThemeImageReady(assetPath)
                        AsyncImage(
                            model = assetPath,
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                            onSuccess = { ready() },
                        )
                    }
                    // Layer 3: optional animated vector decoration layers drawn above asset
                    val drawing = frame.drawing
                    if (drawing != null && paths.isNotEmpty()) {
                        Canvas(Modifier.fillMaxSize()) {
                            drawThemeLayers(
                                drawing = drawing,
                                paths = paths,
                                elapsedMs = if (drawingHasMotion) clock?.value ?: 0L else 0L,
                                opacity = 1f,
                                audioLevel = if (drawingHasAudio) audio?.value ?: 0f else 0f,
                            )
                        }
                    }
                }
            }

            if (!animate || LocalThemeMotionClock.current != null) {
                renderOverlay()
            } else {
                ThemeMotionProvider(frame.hasMotion(), renderOverlay)
            }
        }
    }
}
